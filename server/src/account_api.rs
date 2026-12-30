use crate::common::get_arg_opt;
use crate::database::{AccountDeviceRecord, AccountRecord};
use crate::peer::PeerMap;
use axum::{
    body::{Bytes, HttpBody},
    extract::{ConnectInfo, Extension, Path},
    http::{header, HeaderMap, Request, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, post, put},
    Json, Router,
};
use chrono::{Duration, Utc};
use hbb_common::{log, tokio};
use jsonwebtoken::{decode, encode, Algorithm, DecodingKey, EncodingKey, Header, Validation};
use serde_derive::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, Mutex};
use tower_http::cors::CorsLayer;

const DEFAULT_REG_TIMEOUT_MS: i64 = 30_000;
const API_JWT_SECRET_CONFIG_KEY: &str = "api_jwt_secret";
const API_JWT_SECRET_FILE: &str = "./api_jwt_secret";
const SAME_ACCOUNT_TICKET_TTL_SECS: i64 = 120;
const CONSUMED_TICKET_KEEP_MARGIN_SECS: i64 = 60;
const SAME_ACCOUNT_TICKET_PURPOSE: &str = "same_account_login";
const MAX_KEYMAP_PAYLOAD_BYTES: usize = 2 * 1024 * 1024;
const LOGIN_RATE_LIMIT_WINDOW_SECS: i64 = 300;
const LOGIN_RATE_LIMIT_MAX_FAILURES: usize = 10;
const LOGIN_FAILURES_MAX_KEYS: usize = 10_000;
const MAX_USERNAME_BYTES: usize = 64;
const MAX_PASSWORD_BYTES: usize = 72;
const MAX_DEVICE_NAME_CHARS: usize = 255;
const MAX_HOSTNAME_CHARS: usize = 255;
const MAX_PLATFORM_CHARS: usize = 64;
const MAX_DEVICE_USERNAME_CHARS: usize = 255;
const MAX_SYNC_DEVICES: usize = 2000;
const MAX_REQUEST_BODY_BYTES: usize = 1024 * 1024;
const BCRYPT_MAX_CONCURRENCY: usize = 6;
// Precomputed bcrypt hash at cost 12 used to equalize login timing for unknown usernames.
const DUMMY_BCRYPT_HASH: &str = "$2b$12$BVE1n8X2YuwidL0Kw2kQHeERlMBszWpmUhU4WpLpn7gA/Uu0W8WhS";

#[derive(Clone)]
struct ApiState {
    pm: PeerMap,
    jwt_secret: Arc<String>,
    consumed_tickets: Arc<Mutex<HashMap<String, i64>>>,
    login_failures: Arc<Mutex<HashMap<String, Vec<i64>>>>,
    bcrypt_semaphore: Arc<tokio::sync::Semaphore>,
    ticket_consume_lock: Arc<tokio::sync::Mutex<()>>,
}

#[derive(Debug, Serialize, Deserialize)]
struct Claims {
    sub: String,
    username: String,
    #[serde(default)]
    jti: String,
    #[serde(default = "default_token_version")]
    ver: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    exp: Option<usize>,
    #[serde(default)]
    iat: usize,
}

fn default_token_version() -> i64 {
    1
}

#[derive(Debug, Serialize, Deserialize)]
struct SameAccountTicketClaims {
    sub: String,
    target_peer_id: String,
    requester_peer_id: String,
    purpose: String,
    jti: String,
    exp: usize,
    iat: usize,
}

#[derive(Debug, Serialize)]
struct UserResponse {
    name: String,
    display_name: String,
    avatar: String,
    email: String,
    note: String,
    status: i32,
    is_admin: bool,
}

impl From<&AccountRecord> for UserResponse {
    fn from(account: &AccountRecord) -> Self {
        Self {
            name: account.username.clone(),
            display_name: if account.display_name.is_empty() {
                account.username.clone()
            } else {
                account.display_name.clone()
            },
            avatar: String::new(),
            email: String::new(),
            note: String::new(),
            status: 1,
            is_admin: false,
        }
    }
}

#[derive(Debug, Deserialize)]
struct DeviceInfoPayload {
    #[serde(default)]
    name: String,
    #[serde(default)]
    os: String,
    #[serde(default)]
    username: String,
}

#[derive(Debug, Deserialize)]
struct LoginPayload {
    username: String,
    password: String,
    #[serde(default)]
    id: String,
    #[serde(default)]
    platform: String,
    #[serde(default, rename = "deviceInfo")]
    device_info: Option<DeviceInfoPayload>,
    #[serde(default)]
    allow_same_account_passwordless: Option<bool>,
}

#[derive(Debug, Deserialize)]
struct ChangePasswordPayload {
    old_password: String,
    new_password: String,
}

#[derive(Debug, Deserialize)]
struct CurrentUserPayload {
    #[serde(default)]
    id: String,
    #[serde(default)]
    device_name: String,
    #[serde(default)]
    platform: String,
    #[serde(default)]
    hostname: String,
    #[serde(default)]
    allow_same_account_passwordless: Option<bool>,
}

#[derive(Debug, Deserialize)]
struct SyncDeviceItem {
    id: String,
    #[serde(default)]
    device_name: String,
    #[serde(default)]
    alias: String,
    #[serde(default)]
    platform: String,
    #[serde(default)]
    hostname: String,
    #[serde(default)]
    username: String,
    #[serde(default)]
    allow_same_account_passwordless: Option<bool>,
}

#[derive(Debug, Deserialize)]
struct SyncDevicesPayload {
    #[serde(default)]
    id: String,
    #[serde(default)]
    device_name: String,
    #[serde(default)]
    alias: String,
    #[serde(default)]
    platform: String,
    #[serde(default)]
    hostname: String,
    #[serde(default)]
    username: String,
    #[serde(default)]
    allow_same_account_passwordless: Option<bool>,
    #[serde(default)]
    devices: Vec<SyncDeviceItem>,
}

#[derive(Debug, Deserialize)]
struct IssueSameAccountTicketPayload {
    target_peer_id: String,
    #[serde(default)]
    requester_peer_id: String,
}

#[derive(Debug, Deserialize)]
struct VerifySameAccountTicketPayload {
    ticket: String,
    target_peer_id: String,
    #[serde(default)]
    requester_peer_id: String,
}

#[derive(Debug, Deserialize)]
struct SyncKeymapsPayload {
    #[serde(default)]
    plans: Option<Value>,
    #[serde(default)]
    selections: Option<Value>,
}

#[derive(Debug, Deserialize)]
struct RenameDevicePayload {
    #[serde(default)]
    device_name: String,
    #[serde(default)]
    alias: String,
}

#[derive(Debug, Serialize)]
struct SyncedDeviceResponse {
    id: String,
    device_name: String,
    platform: String,
    hostname: String,
    username: String,
    online: bool,
    allow_same_account_passwordless: bool,
    updated_at: String,
}

#[derive(Debug, Deserialize)]
struct AbPeerPayload {
    id: String,
    #[serde(default)]
    alias: String,
    #[serde(default)]
    hostname: String,
    #[serde(default)]
    platform: String,
    #[serde(default)]
    username: String,
}

#[derive(Debug, Deserialize)]
struct LegacyAbPayload {
    #[serde(default)]
    data: String,
}

fn json_error(status: StatusCode, message: impl Into<String>) -> Response {
    (status, Json(json!({ "error": message.into() }))).into_response()
}

fn write_jwt_secret_file_if_missing(path: &std::path::Path, secret: &str) {
    use std::io::Write;
    if let Ok(existing) = std::fs::read_to_string(path) {
        if !existing.trim().is_empty() {
            return;
        }
    }
    let tmp_name = format!(
        "{}.tmp.{}",
        path.file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("api_jwt_secret"),
        uuid::Uuid::new_v4().simple()
    );
    let tmp_path = match path.parent() {
        Some(parent) if !parent.as_os_str().is_empty() => parent.join(tmp_name),
        _ => std::path::PathBuf::from(tmp_name),
    };
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let write_res = options.open(&tmp_path).and_then(|mut file| {
        file.write_all(secret.as_bytes())?;
        file.sync_all()
    });
    if let Err(err) = write_res {
        let _ = std::fs::remove_file(&tmp_path);
        log::warn!("Failed to write temp secret file {}: {}", tmp_path.display(), err);
        return;
    }
    if let Ok(existing) = std::fs::read_to_string(path) {
        if !existing.trim().is_empty() {
            let _ = std::fs::remove_file(&tmp_path);
            return;
        }
        #[cfg(not(unix))]
        let _ = std::fs::remove_file(path);
    }
    if let Err(err) = std::fs::rename(&tmp_path, path) {
        let _ = std::fs::remove_file(&tmp_path);
        log::warn!("Failed to atomically persist {}: {}", path.display(), err);
    }
}

async fn resolve_jwt_secret(
    db: &crate::database::Database,
    env_secret: Option<String>,
    secret_path: &std::path::Path,
) -> String {
    if let Some(env_secret) = env_secret {
        let trimmed = env_secret.trim().to_owned();
        if !trimmed.is_empty() {
            log::info!("Loaded API JWT secret from API_JWT_SECRET environment/argument");
            return trimmed;
        }
    }
    match db.get_server_config(API_JWT_SECRET_CONFIG_KEY).await {
        Ok(Some(existing)) => {
            let trimmed = existing.trim().to_owned();
            if !trimmed.is_empty() {
                write_jwt_secret_file_if_missing(secret_path, &trimmed);
                log::info!("Loaded persisted API JWT secret from database");
                return trimmed;
            }
        }
        Ok(None) => {}
        Err(err) => {
            log::warn!("Failed to read JWT secret from database: {}", err);
        }
    }
    if let Ok(existing) = std::fs::read_to_string(secret_path) {
        let trimmed = existing.trim().to_owned();
        if !trimmed.is_empty() {
            log::info!("Loaded API JWT secret from {}, migrating to database", secret_path.display());
            match db
                .set_server_config_if_absent(API_JWT_SECRET_CONFIG_KEY, &trimmed)
                .await
            {
                Ok(stored) if !stored.is_empty() => return stored,
                Ok(_) => return trimmed,
                Err(err) => {
                    log::warn!("Failed to migrate JWT secret into database: {}", err);
                    return trimmed;
                }
            }
        }
    }
    let generated = format!(
        "{}{}",
        uuid::Uuid::new_v4().simple(),
        uuid::Uuid::new_v4().simple()
    );
    let resolved = match db
        .set_server_config_if_absent(API_JWT_SECRET_CONFIG_KEY, &generated)
        .await
    {
        Ok(stored) if !stored.is_empty() => stored,
        Ok(_) => generated,
        Err(err) => {
            log::warn!("Failed to persist JWT secret to database: {}", err);
            generated
        }
    };
    write_jwt_secret_file_if_missing(secret_path, &resolved);
    log::info!("Generated and persisted new API JWT secret to database and {}", secret_path.display());
    resolved
}

async fn load_or_create_jwt_secret(db: &crate::database::Database) -> String {
    resolve_jwt_secret(
        db,
        get_arg_opt("API_JWT_SECRET"),
        std::path::Path::new(API_JWT_SECRET_FILE),
    )
    .await
}

fn normalize_peer_id(raw: &str) -> String {
    let compact: String = raw.chars().filter(|c| !c.is_whitespace()).collect();
    let before_at = match compact.split_once('@') {
        Some((id, _)) => id,
        None => compact.as_str(),
    };
    let bytes = before_at.as_bytes();
    let mut end = bytes.len();
    while end >= 2 {
        let sep = bytes[end - 2];
        let r = bytes[end - 1];
        if (sep == b'/' || sep == b'\\') && (r == b'r' || r == b'R') {
            end -= 2;
        } else {
            break;
        }
    }
    before_at[..end].trim().to_owned()
}

fn is_valid_peer_id(peer_id: &str) -> bool {
    !peer_id.is_empty() && peer_id.len() <= 64 && peer_id.bytes().all(|b| b.is_ascii_alphanumeric())
}

fn valid_peer_id(raw: &str) -> Option<String> {
    let peer_id = normalize_peer_id(raw);
    if is_valid_peer_id(&peer_id) {
        Some(peer_id)
    } else {
        None
    }
}

fn validate_device_field_limits(
    device_name: &str,
    hostname: &str,
    platform: &str,
    device_username: &str,
) -> Result<(), Response> {
    if device_name.chars().count() > MAX_DEVICE_NAME_CHARS
        || hostname.chars().count() > MAX_HOSTNAME_CHARS
        || platform.chars().count() > MAX_PLATFORM_CHARS
        || device_username.chars().count() > MAX_DEVICE_USERNAME_CHARS
    {
        return Err(json_error(StatusCode::BAD_REQUEST, "设备字段长度超出限制"));
    }
    Ok(())
}

fn rate_limit_check_and_reserve(
    failures: &Mutex<HashMap<String, Vec<i64>>>,
    key: &str,
    now_ts: i64,
) -> bool {
    if let Ok(mut map) = failures.lock() {
        // Sweep expired timestamps and drop empty Vec entries so random usernames cannot leak keys.
        map.retain(|_, v| {
            v.retain(|ts| now_ts - *ts < LOGIN_RATE_LIMIT_WINDOW_SECS);
            !v.is_empty()
        });
        if let Some(entry) = map.get(key) {
            if entry.len() >= LOGIN_RATE_LIMIT_MAX_FAILURES {
                return false;
            }
        } else if map.len() >= LOGIN_FAILURES_MAX_KEYS {
            return false;
        }
        map.entry(key.to_owned()).or_default().push(now_ts);
        true
    } else {
        true
    }
}

fn rate_limit_clear(failures: &Mutex<HashMap<String, Vec<i64>>>, key: &str) {
    if let Ok(mut map) = failures.lock() {
        map.remove(key);
    }
}

fn rate_limit_release(failures: &Mutex<HashMap<String, Vec<i64>>>, key: &str, now_ts: i64) {
    if let Ok(mut map) = failures.lock() {
        if let Some(entry) = map.get_mut(key) {
            if let Some(pos) = entry.iter().rposition(|ts| *ts == now_ts) {
                entry.remove(pos);
            } else {
                entry.pop();
            }
            if entry.is_empty() {
                map.remove(key);
            }
        }
    }
}

fn resolve_client_ip(peer_addr: SocketAddr, headers: &HeaderMap) -> IpAddr {
    let peer_ip = peer_addr.ip();
    if peer_ip.is_loopback() {
        if let Some(xff) = headers.get("x-forwarded-for").and_then(|v| v.to_str().ok()) {
            if let Some(first) = xff.split(',').next().map(str::trim) {
                if let Ok(ip) = first.parse::<IpAddr>() {
                    return ip;
                }
            }
        }
    }
    peer_ip
}

async fn run_bcrypt_blocking<F, T>(state: &ApiState, f: F) -> Result<T, String>
where
    F: FnOnce() -> Result<T, bcrypt::BcryptError> + Send + 'static,
    T: Send + 'static,
{
    let permit = state
        .bcrypt_semaphore
        .clone()
        .acquire_owned()
        .await
        .map_err(|err| format!("bcrypt semaphore closed: {err}"))?;
    let result = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        f()
    })
    .await;
    match result {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(err)) => Err(format!("bcrypt error: {err}")),
        Err(err) => Err(format!("bcrypt task join error: {err}")),
    }
}

async fn reject_large_body(mut body: axum::body::Body) -> Response {
    // Best-effort bounded drain lets clients receive the 413 response instead of a TCP RST
    // from closing a socket with unread request bytes; never blocks indefinitely.
    let _ = tokio::time::timeout(std::time::Duration::from_secs(3), async {
        let mut drained = 0usize;
        while let Some(chunk) = body.data().await {
            match chunk {
                Ok(bytes) => {
                    drained = drained.saturating_add(bytes.len());
                    if drained > 4 * MAX_REQUEST_BODY_BYTES {
                        break;
                    }
                }
                Err(_) => break,
            }
        }
    })
    .await;
    let mut resp = json_error(StatusCode::PAYLOAD_TOO_LARGE, "请求体超出大小限制");
    resp.headers_mut().insert(header::CONNECTION, header::HeaderValue::from_static("close"));
    resp
}

async fn limit_request_body(
    req: Request<axum::body::Body>,
    next: Next<axum::body::Body>,
) -> Response {
    if let Some(content_length) = req.headers().get(header::CONTENT_LENGTH) {
        match content_length.to_str().ok().and_then(|s| s.trim().parse::<u64>().ok()) {
            Some(len) if len <= MAX_REQUEST_BODY_BYTES as u64 => {}
            Some(_) => {
                let (_, body) = req.into_parts();
                return reject_large_body(body).await;
            }
            None => return json_error(StatusCode::BAD_REQUEST, "无效的 Content-Length"),
        }
    }

    let (parts, mut body) = req.into_parts();
    let mut buf = Vec::with_capacity(body.size_hint().lower().min(MAX_REQUEST_BODY_BYTES as u64) as usize);
    while let Some(chunk) = body.data().await {
        match chunk {
            Ok(bytes) => {
                if buf.len().saturating_add(bytes.len()) > MAX_REQUEST_BODY_BYTES {
                    return reject_large_body(body).await;
                }
                buf.extend_from_slice(&bytes);
            }
            Err(_) => return json_error(StatusCode::BAD_REQUEST, "读取请求体失败"),
        }
    }
    next.run(Request::from_parts(parts, axum::body::Body::from(buf))).await
}

fn issue_same_account_ticket(
    account_id: &str,
    target_peer_id: &str,
    requester_peer_id: &str,
    secret: &str,
) -> Result<String, String> {
    let now = Utc::now();
    let exp = (now + Duration::seconds(SAME_ACCOUNT_TICKET_TTL_SECS)).timestamp();
    let claims = SameAccountTicketClaims {
        sub: account_id.to_owned(),
        target_peer_id: normalize_peer_id(target_peer_id),
        requester_peer_id: normalize_peer_id(requester_peer_id),
        purpose: SAME_ACCOUNT_TICKET_PURPOSE.to_owned(),
        jti: uuid::Uuid::new_v4().to_string(),
        exp: usize::try_from(exp).unwrap_or(usize::MAX),
        iat: usize::try_from(now.timestamp()).unwrap_or(0),
    };
    encode(
        &Header::new(Algorithm::HS256),
        &claims,
        &EncodingKey::from_secret(secret.as_bytes()),
    )
    .map_err(|err| format!("Failed to sign same-account ticket: {err}"))
}

fn access_token_validation() -> Validation {
    let mut validation = Validation::new(Algorithm::HS256);
    validation.validate_exp = false;
    validation.required_spec_claims.clear();
    validation
}

fn token_revocation_key(token: &str, claims: &Claims) -> String {
    if !claims.jti.trim().is_empty() {
        claims.jti.trim().to_owned()
    } else {
        let digest = sodiumoxide::crypto::hash::sha256::hash(token.as_bytes());
        format!("legacy:{}", base64::encode(digest.as_ref()))
    }
}

fn issue_token(account: &AccountRecord, secret: &str) -> Result<String, String> {
    let now = Utc::now();
    let claims = Claims {
        sub: account.id.clone(),
        username: account.username.clone(),
        jti: uuid::Uuid::new_v4().to_string(),
        ver: account.token_version,
        exp: None,
        iat: usize::try_from(now.timestamp()).unwrap_or(0),
    };
    encode(
        &Header::new(Algorithm::HS256),
        &claims,
        &EncodingKey::from_secret(secret.as_bytes()),
    )
    .map_err(|err| format!("Failed to sign token: {err}"))
}

fn extract_bearer_token(headers: &HeaderMap) -> Option<String> {
    let value = headers.get(axum::http::header::AUTHORIZATION)?;
    let text = value.to_str().ok()?.trim();
    let token = text
        .strip_prefix("Bearer ")
        .or_else(|| text.strip_prefix("bearer "))?;
    let trimmed = token.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_owned())
    }
}

async fn authenticate(headers: &HeaderMap, state: &ApiState) -> Result<AccountRecord, Response> {
    let token = extract_bearer_token(headers)
        .ok_or_else(|| json_error(StatusCode::UNAUTHORIZED, "未登录或登录凭证缺失"))?;
    let validation = access_token_validation();
    let data = decode::<Claims>(
        &token,
        &DecodingKey::from_secret(state.jwt_secret.as_bytes()),
        &validation,
    )
    .map_err(|_| json_error(StatusCode::UNAUTHORIZED, "登录凭证无效，请重新登录"))?;

    let revocation_key = token_revocation_key(&token, &data.claims);
    match state.pm.db.is_token_revoked(&revocation_key).await {
        Ok(true) => {
            return Err(json_error(StatusCode::UNAUTHORIZED, "登录凭证已注销，请重新登录"));
        }
        Ok(false) => {}
        Err(err) => {
            log::error!("Database error checking revoked token: {}", err);
            return Err(json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误"));
        }
    }
    match state.pm.db.get_account_by_id(&data.claims.sub).await {
        Ok(Some(account)) if data.claims.ver == account.token_version => Ok(account),
        Ok(Some(_)) => Err(json_error(StatusCode::UNAUTHORIZED, "账号密码已变更，请重新登录")),
        Ok(None) => Err(json_error(StatusCode::UNAUTHORIZED, "账号不存在")),
        Err(err) => {
            log::error!("Database error authenticating account: {}", err);
            Err(json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误"))
        }
    }
}

async fn bind_device_if_present(
    state: &ApiState,
    account_id: &str,
    raw_id: &str,
    device_name: &str,
    platform: &str,
    hostname: &str,
    device_username: &str,
    allow_same_account_passwordless: Option<bool>,
) {
    let peer_id = normalize_peer_id(raw_id);
    if !is_valid_peer_id(&peer_id) {
        return;
    }
    let resolved_name = if !device_name.trim().is_empty() {
        device_name.trim()
    } else {
        hostname.trim()
    };
    if let Err(err) = state
        .pm
        .db
        .upsert_account_device(
            account_id,
            &peer_id,
            resolved_name,
            platform.trim(),
            hostname.trim(),
            device_username.trim(),
            allow_same_account_passwordless,
        )
        .await
    {
        log::warn!("Failed to bind device {} to account: {}", peer_id, err);
    }
}

async fn build_device_responses(
    state: &ApiState,
    records: Vec<AccountDeviceRecord>,
) -> Vec<SyncedDeviceResponse> {
    let mut devices = Vec::with_capacity(records.len());
    for rec in records {
        let clean_id = normalize_peer_id(&rec.peer_id);
        let online = state
            .pm
            .is_peer_online(&clean_id, DEFAULT_REG_TIMEOUT_MS)
            .await;
        let display_name = if !rec.device_name.trim().is_empty() {
            rec.device_name
        } else if !rec.hostname.trim().is_empty() {
            rec.hostname.clone()
        } else {
            String::new()
        };
        devices.push(SyncedDeviceResponse {
            id: clean_id,
            device_name: display_name,
            platform: rec.platform,
            hostname: rec.hostname,
            username: rec.device_username,
            online,
            allow_same_account_passwordless: rec.allow_same_account_passwordless,
            updated_at: rec.updated_at,
        });
    }
    devices
}

async fn handle_register() -> Response {
    json_error(
        StatusCode::FORBIDDEN,
        "服务端已关闭公开注册，请联系管理员在服务端使用 rustdesk-utils account add 添加账号",
    )
}

async fn handle_login(
    Extension(state): Extension<ApiState>,
    ConnectInfo(peer_addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(payload): Json<LoginPayload>,
) -> Response {
    let username = payload.username.trim().to_owned();
    if username.is_empty() || payload.password.is_empty() {
        return json_error(StatusCode::BAD_REQUEST, "请输入账号和密码");
    }
    if username.len() > MAX_USERNAME_BYTES || payload.password.len() > MAX_PASSWORD_BYTES {
        return json_error(StatusCode::BAD_REQUEST, "账号或密码长度超出限制");
    }
    let bind_id = normalize_peer_id(&payload.id);
    if !bind_id.is_empty() {
        if !is_valid_peer_id(&bind_id) {
            return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
        }
        let (dev_name, platform, dev_user) = match payload.device_info.as_ref() {
            Some(info) => {
                let platform = if !payload.platform.trim().is_empty() {
                    payload.platform.as_str()
                } else {
                    info.os.as_str()
                };
                (info.name.as_str(), platform, info.username.as_str())
            }
            None => ("", payload.platform.as_str(), ""),
        };
        if let Err(resp) = validate_device_field_limits(dev_name, dev_name, platform, dev_user) {
            return resp;
        }
    }
    let rate_key = format!("login:{}:{}", resolve_client_ip(peer_addr, &headers), username.to_lowercase());
    let now_ts = Utc::now().timestamp();
    if !rate_limit_check_and_reserve(&state.login_failures, &rate_key, now_ts) {
        return json_error(StatusCode::TOO_MANY_REQUESTS, "登录失败次数过多，请 5 分钟后再试");
    }
    let account = match state.pm.db.get_account_by_username(&username).await {
        Ok(acc) => acc,
        Err(err) => {
            log::error!("Failed to query account on login: {}", err);
            rate_limit_release(&state.login_failures, &rate_key, now_ts);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误");
        }
    };
    let hash_to_verify = account
        .as_ref()
        .map(|acc| acc.password_hash.as_str())
        .unwrap_or(DUMMY_BCRYPT_HASH)
        .to_owned();
    let password = payload.password.clone();
    let verified = run_bcrypt_blocking(&state, move || bcrypt::verify(&password, &hash_to_verify)).await;
    let verified = match verified {
        Ok(ok) => ok,
        Err(err) => {
            log::error!("Failed to verify password on login: {}", err);
            rate_limit_release(&state.login_failures, &rate_key, now_ts);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "登录校验失败");
        }
    };
    let account = match (verified, account) {
        (true, Some(account)) => account,
        _ => return json_error(StatusCode::UNAUTHORIZED, "账号或密码错误"),
    };
    rate_limit_clear(&state.login_failures, &rate_key);

    if !bind_id.is_empty() {
        let (name, os, dev_user) = match payload.device_info {
            Some(info) => (info.name, info.os, info.username),
            None => (String::new(), payload.platform.clone(), String::new()),
        };
        let platform = if !payload.platform.trim().is_empty() {
            payload.platform.as_str()
        } else {
            os.as_str()
        };
        bind_device_if_present(&state, &account.id, &bind_id, &name, platform, &name, &dev_user, payload.allow_same_account_passwordless)
            .await;
    }

    let token = match issue_token(&account, &state.jwt_secret) {
        Ok(t) => t,
        Err(err) => {
            log::error!("{}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "签发登录凭证失败");
        }
    };
    Json(json!({
        "type": "access_token",
        "access_token": token,
        "user": UserResponse::from(&account),
    }))
    .into_response()
}

async fn handle_current_user(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    payload: Option<Json<CurrentUserPayload>>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    if let Some(Json(body)) = payload {
        if !body.id.trim().is_empty() {
            let Some(peer_id) = valid_peer_id(&body.id) else {
                return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
            };
            if let Err(resp) = validate_device_field_limits(&body.device_name, &body.hostname, &body.platform, "") {
                return resp;
            }
            bind_device_if_present(
                &state,
                &account.id,
                &peer_id,
                &body.device_name,
                &body.platform,
                &body.hostname,
                "",
                body.allow_same_account_passwordless,
            )
            .await;
        }
    }
    Json(UserResponse::from(&account)).into_response()
}

async fn handle_change_password(
    Extension(state): Extension<ApiState>,
    ConnectInfo(peer_addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(payload): Json<ChangePasswordPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(account) => account,
        Err(response) => return response,
    };
    if payload.old_password.is_empty()
        || payload.old_password.len() > MAX_PASSWORD_BYTES
        || payload.new_password.chars().count() < 6
        || payload.new_password.len() > MAX_PASSWORD_BYTES
    {
        return json_error(StatusCode::BAD_REQUEST, "请输入正确的原密码（最多 72 字节），新密码至少 6 个字符且最多 72 字节");
    }
    if payload.old_password == payload.new_password {
        return json_error(StatusCode::BAD_REQUEST, "新密码不能与原密码相同");
    }
    let rate_key = format!("pwd:{}:{}", resolve_client_ip(peer_addr, &headers), account.username.to_lowercase());
    let now_ts = Utc::now().timestamp();
    if !rate_limit_check_and_reserve(&state.login_failures, &rate_key, now_ts) {
        return json_error(StatusCode::TOO_MANY_REQUESTS, "密码错误次数过多，请 5 分钟后再试");
    }
    let old_hash = account.password_hash.clone();
    let old_password = payload.old_password.clone();
    let new_password = payload.new_password.clone();
    let result = run_bcrypt_blocking(&state, move || {
        if !bcrypt::verify(&old_password, &old_hash)? {
            return Ok(None);
        }
        bcrypt::hash(&new_password, bcrypt::DEFAULT_COST).map(Some)
    }).await;
    let new_hash = match result {
        Ok(Some(hash)) => hash,
        Ok(None) => {
            return json_error(StatusCode::BAD_REQUEST, "原密码错误");
        }
        Err(err) => {
            log::error!("Failed to hash account password: {}", err);
            rate_limit_release(&state.login_failures, &rate_key, now_ts);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "修改密码失败");
        }
    };
    match state.pm.db.change_account_password(&account.id, account.token_version, &new_hash).await {
        Ok(true) => {
            rate_limit_clear(&state.login_failures, &rate_key);
            Json(json!({"ok": true})).into_response()
        }
        Ok(false) => {
            rate_limit_release(&state.login_failures, &rate_key, now_ts);
            json_error(StatusCode::UNAUTHORIZED, "账号密码已变更，请重新登录")
        }
        Err(err) => {
            log::error!("Failed to change account password: {}", err);
            rate_limit_release(&state.login_failures, &rate_key, now_ts);
            json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误")
        }
    }
}

async fn handle_logout(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let body_peer_id = serde_json::from_slice::<Value>(&body)
        .ok()
        .and_then(|v| v.get("peer_id").and_then(|p| p.as_str()).map(str::to_owned));
    if let Some(token) = extract_bearer_token(&headers) {
        let validation = access_token_validation();
        if let Ok(data) = decode::<Claims>(
            &token,
            &DecodingKey::from_secret(state.jwt_secret.as_bytes()),
            &validation,
        ) {
            if let Some(raw_id) = body_peer_id.as_deref() {
                let peer_id = normalize_peer_id(raw_id);
                if !peer_id.is_empty() {
                    if let Err(err) = state
                        .pm
                        .db
                        .disable_same_account_passwordless(&data.claims.sub, &peer_id)
                        .await
                    {
                        log::warn!("Failed to disable passwordless on logout for {}: {}", peer_id, err);
                    }
                }
            }
            let revocation_key = token_revocation_key(&token, &data.claims);
            if let Err(err) = state
                .pm
                .db
                .revoke_token(&revocation_key, &data.claims.sub, data.claims.ver)
                .await
            {
                log::error!("Failed to persist revoked token: {}", err);
                return json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误");
            }
        }
    }
    Json(json!({ "status": "ok" })).into_response()
}

async fn handle_login_options() -> Response {
    Json(json!([])).into_response()
}

async fn handle_list_devices(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let records = match state.pm.db.list_account_devices(&account.id).await {
        Ok(list) => list,
        Err(err) => {
            log::error!("Failed to list account devices: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "读取设备列表失败");
        }
    };
    let devices = build_device_responses(&state, records).await;
    Json(json!({ "devices": devices })).into_response()
}

async fn handle_sync_devices(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(payload): Json<SyncDevicesPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };

    if payload.devices.len() > MAX_SYNC_DEVICES {
        return json_error(StatusCode::BAD_REQUEST, "单次同步设备数量超出限制");
    }
    if let Err(resp) = validate_device_field_limits(&payload.device_name, &payload.hostname, &payload.platform, &payload.username) {
        return resp;
    }
    if payload.alias.chars().count() > MAX_DEVICE_NAME_CHARS {
        return json_error(StatusCode::BAD_REQUEST, "设备字段长度超出限制");
    }

    let top_id = normalize_peer_id(&payload.id);
    if !top_id.is_empty() {
        if !is_valid_peer_id(&top_id) {
            return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
        }
        let name = if !payload.device_name.trim().is_empty() {
            payload.device_name.as_str()
        } else {
            payload.alias.as_str()
        };
        bind_device_if_present(
            &state,
            &account.id,
            &top_id,
            name,
            &payload.platform,
            &payload.hostname,
            &payload.username,
            payload.allow_same_account_passwordless,
        )
        .await;
    }

    for item in payload.devices {
        let name = if !item.device_name.trim().is_empty() {
            item.device_name.as_str()
        } else {
            item.alias.as_str()
        };
        if let Err(resp) = validate_device_field_limits(name, &item.hostname, &item.platform, &item.username) {
            return resp;
        }
        let Some(item_id) = valid_peer_id(&item.id) else {
            continue;
        };
        bind_device_if_present(
            &state,
            &account.id,
            &item_id,
            name,
            &item.platform,
            &item.hostname,
            &item.username,
            item.allow_same_account_passwordless,
        )
        .await;
    }

    let records = match state.pm.db.list_account_devices(&account.id).await {
        Ok(list) => list,
        Err(err) => {
            log::error!("Failed to list account devices after sync: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "同步设备列表失败");
        }
    };
    let devices = build_device_responses(&state, records).await;
    Json(json!({ "devices": devices })).into_response()
}

async fn handle_rename_device(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Path(peer_id): Path<String>,
    Json(payload): Json<RenameDevicePayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let peer_id = normalize_peer_id(&peer_id);
    if !is_valid_peer_id(&peer_id) {
        return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
    }
    if payload.device_name.chars().count() > MAX_DEVICE_NAME_CHARS
        || payload.alias.chars().count() > MAX_DEVICE_NAME_CHARS
    {
        return json_error(StatusCode::BAD_REQUEST, "设备名称长度超出限制");
    }
    let name = if !payload.device_name.trim().is_empty() {
        payload.device_name.trim()
    } else {
        payload.alias.trim()
    };
    if let Err(err) = state
        .pm
        .db
        .rename_account_device(&account.id, &peer_id, name)
        .await
    {
        log::error!("Failed to rename device {}: {}", peer_id, err);
        return json_error(StatusCode::INTERNAL_SERVER_ERROR, "重命名设备失败");
    }
    let stored_name = state
        .pm
        .db
        .get_account_device(&account.id, &peer_id)
        .await
        .ok()
        .flatten()
        .map(|rec| rec.device_name)
        .unwrap_or_else(|| name.to_owned());
    Json(json!({ "status": "ok", "id": peer_id, "device_name": stored_name })).into_response()
}

async fn handle_delete_device(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Path(peer_id): Path<String>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let peer_id = normalize_peer_id(&peer_id);
    if !is_valid_peer_id(&peer_id) {
        return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
    }
    if let Err(err) = state.pm.db.delete_account_device(&account.id, &peer_id).await {
        log::error!("Failed to delete device {}: {}", peer_id, err);
        return json_error(StatusCode::INTERNAL_SERVER_ERROR, "移除设备失败");
    }
    Json(json!({ "status": "ok", "id": peer_id })).into_response()
}

async fn handle_issue_same_account_ticket(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(payload): Json<IssueSameAccountTicketPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let target_peer_id = normalize_peer_id(&payload.target_peer_id);
    if !is_valid_peer_id(&target_peer_id) {
        return json_error(StatusCode::BAD_REQUEST, "无效的目标设备 ID");
    }
    let requester_peer_id = normalize_peer_id(&payload.requester_peer_id);
    match state
        .pm
        .db
        .get_account_device(&account.id, &target_peer_id)
        .await
    {
        Ok(Some(device)) if device.allow_same_account_passwordless => {}
        Ok(Some(_)) => {
            return json_error(StatusCode::FORBIDDEN, "目标设备未开启同账号免密远程登录");
        }
        Ok(None) => {
            return json_error(StatusCode::FORBIDDEN, "目标设备未绑定当前账号");
        }
        Err(err) => {
            log::error!("Failed to query account device for ticket: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误");
        }
    }
    match issue_same_account_ticket(
        &account.id,
        &target_peer_id,
        &requester_peer_id,
        &state.jwt_secret,
    ) {
        Ok(ticket) => Json(json!({
            "ticket": ticket,
            "expires_in": SAME_ACCOUNT_TICKET_TTL_SECS,
        }))
        .into_response(),
        Err(err) => {
            log::error!("{}", err);
            json_error(StatusCode::INTERNAL_SERVER_ERROR, "签发免密票据失败")
        }
    }
}

async fn handle_verify_same_account_ticket(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(payload): Json<VerifySameAccountTicketPayload>,
) -> Response {
    let host_account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let target_peer_id = normalize_peer_id(&payload.target_peer_id);
    if !is_valid_peer_id(&target_peer_id) || payload.ticket.trim().is_empty() {
        return json_error(StatusCode::BAD_REQUEST, "参数不完整");
    }
    let mut validation = Validation::new(Algorithm::HS256);
    validation.leeway = 10;
    let decoded = match decode::<SameAccountTicketClaims>(
        payload.ticket.trim(),
        &DecodingKey::from_secret(state.jwt_secret.as_bytes()),
        &validation,
    ) {
        Ok(data) => data.claims,
        Err(_) => {
            return json_error(StatusCode::FORBIDDEN, "免密票据无效或已过期");
        }
    };
    if decoded.purpose != SAME_ACCOUNT_TICKET_PURPOSE
        || decoded.sub != host_account.id
        || normalize_peer_id(&decoded.target_peer_id) != target_peer_id
    {
        return json_error(StatusCode::FORBIDDEN, "免密票据与当前账号或设备不匹配");
    }
    let requester_peer_id = normalize_peer_id(&payload.requester_peer_id);
    // The verify caller (controlled end) must present a non-empty requester id and match
    // the ticket's requester binding whenever the ticket recorded one. Android clients issue
    // tickets with an empty requester_peer_id, so an empty ticket binding imposes no id match.
    if requester_peer_id.is_empty()
        || (!decoded.requester_peer_id.is_empty()
            && normalize_peer_id(&decoded.requester_peer_id) != requester_peer_id)
    {
        return json_error(StatusCode::FORBIDDEN, "免密票据与发起端设备不匹配");
    }
    let jti = decoded.jti.trim().to_owned();
    if jti.is_empty() {
        return json_error(StatusCode::FORBIDDEN, "免密票据缺少唯一标识");
    }

    // Serialize consume check + write so concurrent verifications of one ticket cannot both pass.
    let _consume_guard = state.ticket_consume_lock.lock().await;
    let now_ts = Utc::now().timestamp();
    let cutoff_ts = now_ts - CONSUMED_TICKET_KEEP_MARGIN_SECS;
    let exp_ts = i64::try_from(decoded.exp).unwrap_or(now_ts + SAME_ACCOUNT_TICKET_TTL_SECS);
    let in_memory_consumed = if let Ok(mut consumed) = state.consumed_tickets.lock() {
        consumed.retain(|_, ts| *ts >= cutoff_ts);
        consumed.contains_key(&jti)
    } else {
        false
    };
    if in_memory_consumed {
        return json_error(StatusCode::FORBIDDEN, "免密票据已使用，请重新发起连接");
    }
    match state.pm.db.is_ticket_consumed(&jti, cutoff_ts).await {
        Ok(true) => {
            if let Ok(mut consumed) = state.consumed_tickets.lock() {
                consumed.insert(jti.clone(), exp_ts);
            }
            return json_error(StatusCode::FORBIDDEN, "免密票据已使用，请重新发起连接");
        }
        Ok(false) => {}
        Err(err) => {
            log::error!("Failed to query consumed ticket: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误");
        }
    }
    match state
        .pm
        .db
        .get_account_device(&host_account.id, &target_peer_id)
        .await
    {
        Ok(Some(device)) if device.allow_same_account_passwordless => {}
        Ok(_) => return json_error(StatusCode::FORBIDDEN, "当前设备未开启同账号免密登录"),
        Err(err) => {
            log::error!("Failed to verify account device for ticket: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误");
        }
    }
    match state.pm.db.record_consumed_ticket(&jti, exp_ts, cutoff_ts).await {
        Ok(true) => {
            if let Ok(mut consumed) = state.consumed_tickets.lock() {
                consumed.insert(jti, exp_ts);
            }
            Json(json!({
                "authorized": true,
                "account": host_account.username,
            }))
            .into_response()
        }
        Ok(false) => json_error(StatusCode::FORBIDDEN, "免密票据已使用，请重新发起连接"),
        Err(err) => {
            log::error!("Failed to record consumed ticket: {}", err);
            json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误")
        }
    }
}

async fn handle_get_keymaps(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    match state.pm.db.get_account_keymap(&account.id).await {
        Ok(Some(rec)) => {
            let plans: Value = serde_json::from_str(&rec.plans_json).unwrap_or_else(|_| json!([]));
            let selections: Value =
                serde_json::from_str(&rec.selections_json).unwrap_or_else(|_| json!({}));
            Json(json!({
                "plans": plans,
                "selections": selections,
                "updated_at": rec.updated_at,
            }))
            .into_response()
        }
        Ok(None) => Json(json!({
            "plans": [],
            "selections": {},
            "updated_at": "",
        }))
        .into_response(),
        Err(err) => {
            log::error!("Failed to load account keymaps: {}", err);
            json_error(StatusCode::INTERNAL_SERVER_ERROR, "读取按键映射失败")
        }
    }
}

async fn handle_put_keymaps(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(payload): Json<SyncKeymapsPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let plans_val = payload.plans.unwrap_or_else(|| json!([]));
    if !plans_val.is_array() {
        return json_error(StatusCode::BAD_REQUEST, "按键映射方案格式无效");
    }
    let selections_val = payload.selections.unwrap_or_else(|| json!({}));
    if !selections_val.is_object() {
        return json_error(StatusCode::BAD_REQUEST, "设备默认方案映射格式无效");
    }
    let plans_json = match serde_json::to_string(&plans_val) {
        Ok(s) => s,
        Err(_) => return json_error(StatusCode::BAD_REQUEST, "按键映射序列化失败"),
    };
    let selections_json = match serde_json::to_string(&selections_val) {
        Ok(s) => s,
        Err(_) => return json_error(StatusCode::BAD_REQUEST, "设备选择序列化失败"),
    };
    if plans_json.len() + selections_json.len() > MAX_KEYMAP_PAYLOAD_BYTES {
        return json_error(StatusCode::PAYLOAD_TOO_LARGE, "按键映射数据超出大小限制");
    }
    if let Err(err) = state
        .pm
        .db
        .upsert_account_keymap(&account.id, &plans_json, &selections_json)
        .await
    {
        log::error!("Failed to save account keymaps: {}", err);
        return json_error(StatusCode::INTERNAL_SERVER_ERROR, "保存按键映射失败");
    }
    Json(json!({
        "status": "ok",
        "plans": plans_val,
        "selections": selections_val,
    }))
    .into_response()
}

// --- RustDesk Address Book compatibility endpoints (strictly without storing passwords) ---

async fn handle_ab_peers(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let records = match state.pm.db.list_account_devices(&account.id).await {
        Ok(list) => list,
        Err(err) => {
            log::error!("Failed to list ab peers: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "读取设备列表失败");
        }
    };
    let data: Vec<Value> = records
        .into_iter()
        .map(|rec| {
            json!({
                "id": normalize_peer_id(&rec.peer_id),
                "username": rec.device_username,
                "hostname": rec.hostname,
                "alias": rec.device_name,
                "platform": rec.platform,
                "tags": [],
            })
        })
        .collect();
    Json(json!({
        "total": data.len(),
        "data": data,
    }))
    .into_response()
}

async fn handle_ab_peer_upsert(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(payload): Json<AbPeerPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let Some(peer_id) = valid_peer_id(&payload.id) else {
        return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
    };
    if let Err(resp) = validate_device_field_limits(&payload.alias, &payload.hostname, &payload.platform, &payload.username) {
        return resp;
    }
    // Address book alias is an explicit user remark: non-empty sets custom_name=1 and
    // overrides existing custom_name; empty clears custom_name and restores hostname.
    if let Err(err) = state
        .pm
        .db
        .set_account_device_alias(
            &account.id,
            &peer_id,
            &payload.alias,
            &payload.platform,
            &payload.hostname,
            &payload.username,
        )
        .await
    {
        log::error!("Failed to upsert ab peer {}: {}", peer_id, err);
        return json_error(StatusCode::INTERNAL_SERVER_ERROR, "保存地址簿失败");
    }
    Json(json!({ "status": "ok" })).into_response()
}

async fn handle_ab_peer_delete(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(ids): Json<Vec<String>>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    for raw_id in ids {
        let peer_id = normalize_peer_id(&raw_id);
        if is_valid_peer_id(&peer_id) {
            if let Err(err) = state.pm.db.delete_account_device(&account.id, &peer_id).await {
                log::warn!("Failed to delete ab peer {}: {}", peer_id, err);
            }
        }
    }
    Json(json!({ "status": "ok" })).into_response()
}

async fn handle_ab_legacy_get(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    let records = match state.pm.db.list_account_devices(&account.id).await {
        Ok(list) => list,
        Err(err) => {
            log::error!("Failed to list legacy ab: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "读取设备列表失败");
        }
    };
    let peers: Vec<Value> = records
        .into_iter()
        .map(|rec| {
            json!({
                "id": normalize_peer_id(&rec.peer_id),
                "username": rec.device_username,
                "hostname": rec.hostname,
                "alias": rec.device_name,
                "platform": rec.platform,
                "tags": [],
            })
        })
        .collect();
    let serialized = json!({
        "tags": [],
        "peers": peers,
    })
    .to_string();
    Json(json!({ "data": serialized })).into_response()
}

async fn handle_ab_legacy_post(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
    Json(payload): Json<LegacyAbPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    if let Ok(parsed) = serde_json::from_str::<Value>(&payload.data) {
        if let Some(peers) = parsed.get("peers").and_then(|v| v.as_array()) {
            for peer in peers {
                let id = peer.get("id").and_then(|v| v.as_str()).unwrap_or_default();
                let Some(peer_id) = valid_peer_id(id) else {
                    continue;
                };
                let alias = peer.get("alias").and_then(|v| v.as_str()).unwrap_or_default();
                let hostname = peer
                    .get("hostname")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let platform = peer
                    .get("platform")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let username = peer
                    .get("username")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if let Err(resp) = validate_device_field_limits(alias, hostname, platform, username) {
                    return resp;
                }
                // Intentionally ignore password/hash fields: server never stores device passwords.
                if let Err(err) = state
                    .pm
                    .db
                    .set_account_device_alias(&account.id, &peer_id, alias, platform, hostname, username)
                    .await
                {
                    log::warn!("Failed to upsert legacy ab peer {}: {}", peer_id, err);
                }
            }
        }
    }
    Json(json!({ "status": "ok" })).into_response()
}

async fn handle_ok_noop() -> Response {
    Json(json!({ "status": "ok" })).into_response()
}

fn build_router(state: ApiState) -> Router {
    Router::new()
        .route("/api/register", post(handle_register))
        .route("/api/login", post(handle_login))
        .route("/api/currentUser", post(handle_current_user))
        .route("/api/logout", post(handle_logout))
        .route("/api/account/password", post(handle_change_password))
        .route("/api/login-options", get(handle_login_options))
        .route("/api/account/devices", get(handle_list_devices))
        .route("/api/account/devices/sync", post(handle_sync_devices))
        .route(
            "/api/account/devices/:peer_id",
            put(handle_rename_device).delete(handle_delete_device),
        )
        .route(
            "/api/account/same-account-ticket",
            post(handle_issue_same_account_ticket),
        )
        .route(
            "/api/account/verify-same-account-ticket",
            post(handle_verify_same_account_ticket),
        )
        .route(
            "/api/account/keymaps",
            get(handle_get_keymaps)
                .put(handle_put_keymaps)
                .post(handle_put_keymaps),
        )
        .route("/api/ab/peers", post(handle_ab_peers))
        .route("/api/ab/peer/add/:guid", post(handle_ab_peer_upsert))
        .route("/api/ab/peer/update/:guid", put(handle_ab_peer_upsert))
        .route("/api/ab/peer/:guid", delete(handle_ab_peer_delete))
        .route("/api/ab", get(handle_ab_legacy_get).post(handle_ab_legacy_post))
        .route("/api/sysinfo", post(handle_ok_noop))
        .route("/api/heartbeat", post(handle_ok_noop))
        .layer(Extension(state))
        .layer(middleware::from_fn(limit_request_body))
        .layer(CorsLayer::permissive())
}

pub(crate) async fn start_api_server(bind_addr: Option<IpAddr>, api_port: u16, pm: PeerMap) {
    let ip = bind_addr.unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED));
    let addr = SocketAddr::new(ip, api_port);
    let jwt_secret = Arc::new(load_or_create_jwt_secret(&pm.db).await);
    if let Err(err) = pm.db.prune_consumed_tickets(Utc::now().timestamp() - CONSUMED_TICKET_KEEP_MARGIN_SECS).await {
        log::warn!("Failed to prune expired consumed tickets on startup: {}", err);
    }
    let state = ApiState {
        pm,
        jwt_secret,
        consumed_tickets: Arc::new(Mutex::new(HashMap::new())),
        login_failures: Arc::new(Mutex::new(HashMap::new())),
        bcrypt_semaphore: Arc::new(tokio::sync::Semaphore::new(BCRYPT_MAX_CONCURRENCY)),
        ticket_consume_lock: Arc::new(tokio::sync::Mutex::new(())),
    };
    let app = build_router(state);
    log::info!("Listening on http {} for account & device sync API", addr);
    let server = match axum::Server::try_bind(&addr) {
        Ok(builder) => builder.serve(app.into_make_service_with_connect_info::<SocketAddr>()),
        Err(err) => {
            log::error!("Failed to bind account API server on {}: {}", addr, err);
            return;
        }
    };
    if let Err(err) = server.await {
        log::error!("Account API server stopped with error: {}", err);
    }
}

#[cfg(test)]
mod password_tests {
    use super::*;
    use hbb_common::tokio;

    fn make_state(db: crate::database::Database, jwt_secret: String) -> ApiState {
        ApiState {
            pm: PeerMap::with_database(db),
            jwt_secret: Arc::new(jwt_secret),
            consumed_tickets: Default::default(),
            login_failures: Default::default(),
            bcrypt_semaphore: Arc::new(tokio::sync::Semaphore::new(BCRYPT_MAX_CONCURRENCY)),
            ticket_consume_lock: Arc::new(tokio::sync::Mutex::new(())),
        }
    }

    fn headers_for(token: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert("Authorization", format!("Bearer {token}").parse().unwrap());
        headers
    }

    #[tokio::test]
    async fn password_change_requires_old_password_and_invalidates_all_tokens() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("password-api.sqlite3");
        let db = crate::database::Database::new(path.to_str().unwrap()).await.unwrap();
        let hash = bcrypt::hash("old password", 4).unwrap();
        let account = db.create_account("alice", &hash, "Alice").await.unwrap();
        let state = make_state(db, "test-secret".to_owned());
        let first = headers_for(&issue_token(&account, &state.jwt_secret).unwrap());
        let second = headers_for(&issue_token(&account, &state.jwt_secret).unwrap());
        let change = |headers, old: &str, new: &str| handle_change_password(
            Extension(state.clone()), ConnectInfo(SocketAddr::from(([127, 0, 0, 1], 45678))), headers,
            Json(ChangePasswordPayload { old_password: old.into(), new_password: new.into() }),
        );
        assert_eq!(change(HeaderMap::new(), "old password", "new password").await.status(), StatusCode::UNAUTHORIZED);
        assert_eq!(change(first.clone(), "wrong password", "new password").await.status(), StatusCode::BAD_REQUEST);
        assert_eq!(change(first.clone(), "old password", "short").await.status(), StatusCode::BAD_REQUEST);
        assert_eq!(change(first.clone(), "old password", &"a".repeat(73)).await.status(), StatusCode::BAD_REQUEST);
        assert_eq!(change(first.clone(), "old password", "old password").await.status(), StatusCode::BAD_REQUEST);
        assert!(authenticate(&first, &state).await.is_ok());
        assert_eq!(change(first.clone(), "old password", " new password ").await.status(), StatusCode::OK);
        assert!(authenticate(&first, &state).await.is_err());
        assert!(authenticate(&second, &state).await.is_err());
        assert_eq!(change(second, " new password ", "another password").await.status(), StatusCode::UNAUTHORIZED);
        let updated = state.pm.db.get_account_by_id(&account.id).await.unwrap().unwrap();
        assert!(!bcrypt::verify("old password", &updated.password_hash).unwrap());
        assert!(bcrypt::verify(" new password ", &updated.password_hash).unwrap());
        let fresh = headers_for(&issue_token(&updated, &state.jwt_secret).unwrap());
        assert!(authenticate(&fresh, &state).await.is_ok());
        state.login_failures.lock().unwrap().insert("pwd:127.0.0.1:alice".into(), vec![Utc::now().timestamp(); LOGIN_RATE_LIMIT_MAX_FAILURES]);
        assert_eq!(change(fresh, " new password ", "another password").await.status(), StatusCode::TOO_MANY_REQUESTS);
    }

    #[tokio::test]
    async fn access_tokens_never_expire_and_survive_server_restart_or_upgrade() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("persistent-auth.sqlite3");
        let secret_path = dir.path().join("api_jwt_secret");

        // Fresh server creates secret in DB (and fallback file), issues token without exp.
        let db = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        let secret = resolve_jwt_secret(&db, None, &secret_path).await;
        let state = make_state(db, secret.clone());

        let token = issue_token(&account, &state.jwt_secret).unwrap();
        let decoded = decode::<Claims>(
            &token,
            &DecodingKey::from_secret(state.jwt_secret.as_bytes()),
            &access_token_validation(),
        )
        .unwrap();
        assert_eq!(decoded.claims.exp, None);
        assert!(authenticate(&headers_for(&token), &state).await.is_ok());

        // Pre-upgrade token with past exp and legacy token without jti/ver also authenticate.
        let past_exp_token = encode(
            &Header::new(Algorithm::HS256),
            &json!({
                "sub": account.id,
                "username": account.username,
                "jti": "pre-upgrade-jti",
                "ver": account.token_version,
                "exp": 1,
                "iat": 1,
            }),
            &EncodingKey::from_secret(state.jwt_secret.as_bytes()),
        )
        .unwrap();
        let legacy_no_jti_token = encode(
            &Header::new(Algorithm::HS256),
            &json!({
                "sub": account.id,
                "username": account.username,
                "exp": 1,
                "iat": 1,
            }),
            &EncodingKey::from_secret(state.jwt_secret.as_bytes()),
        )
        .unwrap();
        assert!(authenticate(&headers_for(&past_exp_token), &state).await.is_ok());
        assert!(authenticate(&headers_for(&legacy_no_jti_token), &state).await.is_ok());

        // Simulate server upgrade / restart even if ./api_jwt_secret file is missing.
        drop(state);
        let _ = std::fs::remove_file(&secret_path);
        let db_reopened = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let restored_secret = resolve_jwt_secret(&db_reopened, None, &secret_path).await;
        assert_eq!(restored_secret, secret);
        assert_eq!(std::fs::read_to_string(&secret_path).unwrap(), secret);
        let state_after_upgrade = make_state(db_reopened, restored_secret);

        assert!(authenticate(&headers_for(&token), &state_after_upgrade).await.is_ok());
        assert!(authenticate(&headers_for(&past_exp_token), &state_after_upgrade).await.is_ok());
        assert!(authenticate(&headers_for(&legacy_no_jti_token), &state_after_upgrade).await.is_ok());
    }

    #[tokio::test]
    async fn legacy_secret_file_is_migrated_into_db_and_env_overrides() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("migrate-secret.sqlite3");
        let secret_path = dir.path().join("api_jwt_secret");
        std::fs::write(&secret_path, "  legacy-file-secret \n").unwrap();

        let db = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        assert_eq!(
            resolve_jwt_secret(&db, None, &secret_path).await,
            "legacy-file-secret"
        );
        assert_eq!(
            db.get_server_config(API_JWT_SECRET_CONFIG_KEY).await.unwrap().as_deref(),
            Some("legacy-file-secret")
        );
        assert_eq!(
            resolve_jwt_secret(&db, Some("  env-override-secret ".to_owned()), &secret_path).await,
            "env-override-secret"
        );
    }

    #[tokio::test]
    async fn logout_permanently_revokes_only_logged_out_token_across_restarts() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("logout-revoke.sqlite3");
        let db = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        let state = make_state(db, "test-secret".to_owned());

        let token_a = issue_token(&account, &state.jwt_secret).unwrap();
        let token_b = issue_token(&account, &state.jwt_secret).unwrap();
        let legacy_token = encode(
            &Header::new(Algorithm::HS256),
            &json!({
                "sub": account.id,
                "username": account.username,
                "exp": 1,
                "iat": 1,
            }),
            &EncodingKey::from_secret(state.jwt_secret.as_bytes()),
        )
        .unwrap();

        assert_eq!(handle_logout(Extension(state.clone()), headers_for(&token_a), Bytes::new()).await.status(), StatusCode::OK);
        assert_eq!(handle_logout(Extension(state.clone()), headers_for(&legacy_token), Bytes::from("{}")).await.status(), StatusCode::OK);

        assert!(authenticate(&headers_for(&token_a), &state).await.is_err());
        assert!(authenticate(&headers_for(&legacy_token), &state).await.is_err());
        assert!(authenticate(&headers_for(&token_b), &state).await.is_ok());

        // Revocations survive server restart / upgrade.
        drop(state);
        let db_reopened = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let restarted = make_state(db_reopened, "test-secret".to_owned());
        assert!(authenticate(&headers_for(&token_a), &restarted).await.is_err());
        assert!(authenticate(&headers_for(&legacy_token), &restarted).await.is_err());
        assert!(authenticate(&headers_for(&token_b), &restarted).await.is_ok());
    }

    #[tokio::test]
    async fn same_account_tickets_remain_short_lived_and_invalid_as_access_tokens() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("tickets.sqlite3");
        let db = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        db.upsert_account_device(&account.id, "123456789", "PC", "Windows", "PC", "", Some(true))
            .await
            .unwrap();
        let state = make_state(db, "test-secret".to_owned());
        let access_token = issue_token(&account, &state.jwt_secret).unwrap();

        let ticket = issue_same_account_ticket(&account.id, "123456789", "987654321", &state.jwt_secret).unwrap();
        assert_eq!(
            authenticate(&headers_for(&ticket), &state).await.unwrap_err().status(),
            StatusCode::UNAUTHORIZED
        );

        let expired_ticket = encode(
            &Header::new(Algorithm::HS256),
            &SameAccountTicketClaims {
                sub: account.id.clone(),
                target_peer_id: "123456789".to_owned(),
                requester_peer_id: "987654321".to_owned(),
                purpose: SAME_ACCOUNT_TICKET_PURPOSE.to_owned(),
                jti: "expired-ticket-jti".to_owned(),
                exp: 1,
                iat: 1,
            },
            &EncodingKey::from_secret(state.jwt_secret.as_bytes()),
        )
        .unwrap();
        let resp = handle_verify_same_account_ticket(
            Extension(state.clone()),
            headers_for(&access_token),
            Json(VerifySameAccountTicketPayload {
                ticket: expired_ticket,
                target_peer_id: "123456789".to_owned(),
                requester_peer_id: "987654321".to_owned(),
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
    }
}

#[cfg(test)]
mod security_tests {
    use super::*;
    use hbb_common::tokio;

    fn make_state(db: crate::database::Database, jwt_secret: &str) -> ApiState {
        ApiState {
            pm: PeerMap::with_database(db),
            jwt_secret: Arc::new(jwt_secret.to_owned()),
            consumed_tickets: Default::default(),
            login_failures: Default::default(),
            bcrypt_semaphore: Arc::new(tokio::sync::Semaphore::new(BCRYPT_MAX_CONCURRENCY)),
            ticket_consume_lock: Arc::new(tokio::sync::Mutex::new(())),
        }
    }

    fn test_peer() -> ConnectInfo<SocketAddr> {
        ConnectInfo(SocketAddr::from(([127, 0, 0, 1], 45678)))
    }

    fn headers_for(token: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert("Authorization", format!("Bearer {token}").parse().unwrap());
        headers
    }

    async fn body_json(resp: Response) -> Value {
        let mut body = resp.into_body();
        let mut bytes = Vec::new();
        while let Some(chunk) = body.data().await {
            if let Ok(b) = chunk {
                bytes.extend_from_slice(&b);
            }
        }
        serde_json::from_slice(&bytes).unwrap_or(Value::Null)
    }

    async fn spawn_test_server(state: ApiState) -> (String, tokio::task::JoinHandle<()>) {
        let builder = axum::Server::try_bind(&"127.0.0.1:0".parse().unwrap()).unwrap();
        let app = build_router(state);
        let server = builder.serve(app.into_make_service_with_connect_info::<SocketAddr>());
        let addr = server.local_addr();
        let handle = tokio::spawn(async move {
            let _ = server.await;
        });
        (format!("http://{addr}"), handle)
    }

    #[tokio::test]
    async fn login_rate_limit_reservation_is_atomic_and_namespaces_isolated() {
        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("login.sqlite3").to_str().unwrap()).await.unwrap();
        let hash = bcrypt::hash("correct-pass", 4).unwrap();
        db.create_account("alice", &hash, "Alice").await.unwrap();
        let state = make_state(db, "test-secret");
        let (base, handle) = spawn_test_server(state.clone()).await;
        let client = reqwest::Client::new();

        // 25 concurrent wrong-password requests must not all bypass the 10-failure limit.
        let mut tasks = Vec::new();
        for _ in 0..25 {
            let client = client.clone();
            let url = format!("{base}/api/login");
            tasks.push(tokio::spawn(async move {
                client.post(url).json(&json!({"username": "alice", "password": "wrong-pass"})).send().await.unwrap().status().as_u16()
            }));
        }
        let mut unauthorized = 0;
        let mut limited = 0;
        for t in tasks {
            match t.await.unwrap() {
                s if s == StatusCode::UNAUTHORIZED.as_u16() => unauthorized += 1,
                s if s == StatusCode::TOO_MANY_REQUESTS.as_u16() => limited += 1,
                other => panic!("unexpected status {other}"),
            }
        }
        assert!(unauthorized <= LOGIN_RATE_LIMIT_MAX_FAILURES, "401 count {unauthorized}");
        assert_eq!(limited + unauthorized, 25);
        assert!(limited >= 15, "concurrent requests pierced rate limit: limited={limited}");
        {
            let map = state.login_failures.lock().unwrap();
            assert_eq!(map.get("login:127.0.0.1:alice").map(|v| v.len()), Some(LOGIN_RATE_LIMIT_MAX_FAILURES));
        }

        // Same source IP is now blocked even with correct password; loopback peer honors XFF with another IP.
        let res = client.post(format!("{base}/api/login")).json(&json!({"username": "alice", "password": "correct-pass"})).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::TOO_MANY_REQUESTS.as_u16());
        let res = client.post(format!("{base}/api/login")).header("X-Forwarded-For", "203.0.113.10").json(&json!({"username": "alice", "password": "correct-pass"})).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::OK.as_u16());
        let token = res.json::<Value>().await.unwrap()["access_token"].as_str().unwrap().to_owned();

        // Login failures on `login:<ip>:alice` do not block password change under `pwd:<ip>:alice`.
        let pwd_resp = handle_change_password(
            Extension(state.clone()),
            test_peer(),
            headers_for(&token),
            Json(ChangePasswordPayload { old_password: "correct-pass".into(), new_password: "new-correct-pass".into() }),
        ).await;
        assert_eq!(pwd_resp.status(), StatusCode::OK);

        // Non-loopback TCP peer ignores spoofed X-Forwarded-For.
        let mut spoof_headers = HeaderMap::new();
        spoof_headers.insert("X-Forwarded-For", "6.6.6.6".parse().unwrap());
        let public_peer = ConnectInfo(SocketAddr::from(([198, 51, 100, 7], 1234)));
        for i in 0..11 {
            let resp = handle_login(
                Extension(state.clone()),
                public_peer,
                spoof_headers.clone(),
                Json(LoginPayload {
                    username: "alice".into(), password: "wrong-pass".into(), id: "".into(),
                    platform: "".into(), device_info: None, allow_same_account_passwordless: None,
                }),
            ).await;
            if i < 10 {
                assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
            } else {
                assert_eq!(resp.status(), StatusCode::TOO_MANY_REQUESTS);
            }
        }
        {
            let map = state.login_failures.lock().unwrap();
            assert!(map.contains_key("login:198.51.100.7:alice"));
            assert!(!map.contains_key("login:6.6.6.6:alice"));
        }

        // Over-length username/password rejected before touching map or bcrypt.
        let before_len = state.login_failures.lock().unwrap().len();
        let resp = handle_login(
            Extension(state.clone()),
            test_peer(),
            HeaderMap::new(),
            Json(LoginPayload {
                username: "x".repeat(65), password: "whatever".into(), id: "".into(),
                platform: "".into(), device_info: None, allow_same_account_passwordless: None,
            }),
        ).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        let resp = handle_login(
            Extension(state.clone()),
            test_peer(),
            HeaderMap::new(),
            Json(LoginPayload {
                username: "alice".into(), password: "p".repeat(73), id: "".into(),
                platform: "".into(), device_info: None, allow_same_account_passwordless: None,
            }),
        ).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        assert_eq!(state.login_failures.lock().unwrap().len(), before_len);

        handle.abort();
    }

    #[test]
    fn rate_limit_map_sweeps_empty_and_enforces_key_capacity() {
        let now = Utc::now().timestamp();
        let map = Mutex::new(HashMap::new());
        {
            let mut m = map.lock().unwrap();
            for i in 0..(LOGIN_FAILURES_MAX_KEYS - 2) {
                m.insert(format!("key-{i}"), vec![now]);
            }
            m.insert("stale".into(), vec![now - LOGIN_RATE_LIMIT_WINDOW_SECS - 10]);
            m.insert("empty".into(), Vec::new());
        }
        // Sweep removes stale/empty entries before capacity check, freeing room for new keys.
        assert!(rate_limit_check_and_reserve(&map, "new-after-sweep", now));
        {
            let mut m = map.lock().unwrap();
            assert!(!m.contains_key("stale"));
            assert!(!m.contains_key("empty"));
            assert_eq!(m.get("new-after-sweep").map(|v| v.len()), Some(1));
            m.remove("new-after-sweep");
            let mut fill = 0;
            while m.len() < LOGIN_FAILURES_MAX_KEYS {
                m.insert(format!("fill-{fill}"), vec![now]);
                fill += 1;
            }
        }
        assert!(!rate_limit_check_and_reserve(&map, "brand-new-key", now));
        assert!(rate_limit_check_and_reserve(&map, "key-0", now));
        rate_limit_release(&map, "key-0", now);
        rate_limit_clear(&map, "key-0");
        assert!(!map.lock().unwrap().contains_key("key-0"));
    }

    #[tokio::test]
    async fn request_body_limit_and_ab_personal_404_over_http() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("http.sqlite3").to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        let state = make_state(db, "test-secret");
        let token = issue_token(&account, &state.jwt_secret).unwrap();
        let (base, handle) = spawn_test_server(state).await;
        let client = reqwest::Client::new();

        // Client POST /api/ab/personal must get 404 (not 405) so it falls back to legacy GET /api/ab.
        let res = client.post(format!("{base}/api/ab/personal")).bearer_auth(&token).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::NOT_FOUND.as_u16());
        let res = client.get(format!("{base}/api/ab")).bearer_auth(&token).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::OK.as_u16());

        // GET with Content-Length: 0 and logout without JSON body must work normally.
        let res = client.get(format!("{base}/api/account/devices")).header("Content-Length", "0").bearer_auth(&token).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::OK.as_u16());
        let res = client.post(format!("{base}/api/logout")).bearer_auth(&token).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::OK.as_u16());

        // Oversized Content-Length rejected with 413.
        let res = client.post(format!("{base}/api/login")).body(vec![b'a'; MAX_REQUEST_BODY_BYTES + 1]).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::PAYLOAD_TOO_LARGE.as_u16());

        // Oversized chunked body without Content-Length also rejected with 413.
        let addr: SocketAddr = base.trim_start_matches("http://").parse().unwrap();
        let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
        let head = b"POST /api/login HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
        stream.write_all(head).await.unwrap();
        let chunk_data = vec![b'a'; 65536];
        for _ in 0..17 {
            stream.write_all(b"10000\r\n").await.unwrap();
            stream.write_all(&chunk_data).await.unwrap();
            stream.write_all(b"\r\n").await.unwrap();
        }
        stream.write_all(b"0\r\n\r\n").await.unwrap();
        let mut buf = Vec::new();
        let mut tmp = [0u8; 1024];
        let _ = tokio::time::timeout(std::time::Duration::from_secs(5), async {
            loop {
                match stream.read(&mut tmp).await {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        buf.extend_from_slice(&tmp[..n]);
                        if buf.windows(4).any(|w| w == b"413 ") { break; }
                    }
                }
            }
        }).await;
        assert!(String::from_utf8_lossy(&buf).starts_with("HTTP/1.1 413"), "got: {:?}", String::from_utf8_lossy(&buf));

        handle.abort();
    }

    #[tokio::test]
    async fn ticket_replay_window_restart_and_consume_after_validation() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("ticket-sec.sqlite3");
        let db = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        db.upsert_account_device(&account.id, "123456789", "PC", "Windows", "PC", "", Some(true)).await.unwrap();
        let state = make_state(db, "test-secret");
        let access_token = issue_token(&account, &state.jwt_secret).unwrap();

        let issue = |req: &str| {
            let state = state.clone();
            let token = access_token.clone();
            let req = req.to_owned();
            async move {
                let resp = handle_issue_same_account_ticket(
                    Extension(state), headers_for(&token),
                    Json(IssueSameAccountTicketPayload { target_peer_id: "123456789".into(), requester_peer_id: req }),
                ).await;
                assert_eq!(resp.status(), StatusCode::OK);
                body_json(resp).await["ticket"].as_str().unwrap().to_owned()
            }
        };
        let verify = |state: ApiState, ticket: String, req_id: &str| {
            let token = access_token.clone();
            let req_id = req_id.to_owned();
            async move {
                handle_verify_same_account_ticket(
                    Extension(state), headers_for(&token),
                    Json(VerifySameAccountTicketPayload { ticket, target_peer_id: "123456789".into(), requester_peer_id: req_id }),
                ).await.status()
            }
        };

        // Verify-side empty requester cannot bypass a non-empty binding, and rejected attempts do not burn the ticket.
        let t1 = issue("987654321@desk").await;
        assert_eq!(verify(state.clone(), t1.clone(), "").await, StatusCode::FORBIDDEN);
        assert_eq!(verify(state.clone(), t1.clone(), "555555555").await, StatusCode::FORBIDDEN);
        assert_eq!(verify(state.clone(), t1.clone(), "987654321@other").await, StatusCode::OK);

        // Switch check runs before consumption: ticket issued while enabled is not burned by a later disable.
        let t2 = issue("987654321").await;
        state.pm.db.upsert_account_device(&account.id, "123456789", "", "", "", "", Some(false)).await.unwrap();
        assert_eq!(verify(state.clone(), t2.clone(), "987654321").await, StatusCode::FORBIDDEN);
        state.pm.db.upsert_account_device(&account.id, "123456789", "", "", "", "", Some(true)).await.unwrap();
        assert_eq!(verify(state.clone(), t2.clone(), "987654321").await, StatusCode::OK);

        // Android-style ticket issued with empty requester binds no specific requester, but verify still needs non-empty.
        let t_android = issue("").await;
        assert_eq!(verify(state.clone(), t_android.clone(), "").await, StatusCode::FORBIDDEN);
        assert_eq!(verify(state.clone(), t_android, "987654321").await, StatusCode::OK);

        // Consumed ticket stays invalid after server restart (SQLite persistence).
        let t3 = issue("987654321").await;
        assert_eq!(verify(state.clone(), t3.clone(), "987654321").await, StatusCode::OK);
        assert_eq!(verify(state.clone(), t3.clone(), "987654321").await, StatusCode::FORBIDDEN);
        drop(state);
        let db2 = crate::database::Database::new(db_path.to_str().unwrap()).await.unwrap();
        let state2 = make_state(db2, "test-secret");
        assert_eq!(verify(state2.clone(), t3, "987654321").await, StatusCode::FORBIDDEN);

        // Ticket expired 5s ago (within default 60s leeway) must be rejected.
        let now_ts = Utc::now().timestamp();
        let past_ticket = encode(
            &Header::new(Algorithm::HS256),
            &SameAccountTicketClaims {
                sub: account.id.clone(),
                target_peer_id: "123456789".into(),
                requester_peer_id: "987654321".into(),
                purpose: SAME_ACCOUNT_TICKET_PURPOSE.into(),
                jti: uuid::Uuid::new_v4().to_string(),
                exp: (now_ts - 5) as usize,
                iat: (now_ts - 65) as usize,
            },
            &EncodingKey::from_secret(state2.jwt_secret.as_bytes()),
        ).unwrap();
        assert_eq!(verify(state2, past_ticket, "987654321").await, StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn concurrent_verification_of_same_ticket_only_authorizes_once() {
        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("ticket-race.sqlite3").to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        db.upsert_account_device(&account.id, "123456789", "PC", "Windows", "PC", "", Some(true)).await.unwrap();
        let state = make_state(db, "test-secret");
        let token = issue_token(&account, &state.jwt_secret).unwrap();
        let ticket = issue_same_account_ticket(&account.id, "123456789", "987654321", &state.jwt_secret).unwrap();

        let mut tasks = Vec::new();
        for _ in 0..8 {
            let st = state.clone();
            let tk = ticket.clone();
            let tok = token.clone();
            tasks.push(tokio::spawn(async move {
                handle_verify_same_account_ticket(
                    Extension(st), headers_for(&tok),
                    Json(VerifySameAccountTicketPayload { ticket: tk, target_peer_id: "123456789".into(), requester_peer_id: "987654321".into() }),
                ).await.status()
            }));
        }
        let mut ok_count = 0;
        for t in tasks {
            if t.await.unwrap() == StatusCode::OK {
                ok_count += 1;
            }
        }
        assert_eq!(ok_count, 1);
    }

    #[tokio::test]
    async fn peer_id_normalization_online_lookup_and_field_quotas() {
        assert_eq!(normalize_peer_id(" 12 34@myserver/r "), "1234");
        assert_eq!(normalize_peer_id("123456/r"), "123456");
        assert_eq!(normalize_peer_id("123456\\R"), "123456");
        assert_eq!(normalize_peer_id("123456/R@host"), "123456");
        assert!(is_valid_peer_id("abcDEF123456"));
        assert!(!is_valid_peer_id("127.0.0.1"));
        assert!(!is_valid_peer_id("peer-1"));
        assert!(!is_valid_peer_id("fe80::1"));
        assert!(!is_valid_peer_id(&"a".repeat(65)));

        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("peers.sqlite3").to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        let state = make_state(db, "test-secret");

        // Register peer "123456" online in hbbs PeerMap.
        let peer = state.pm.get_or("123456").await;
        peer.write().await.last_reg_time = std::time::Instant::now();

        let sync = |payload: SyncDevicesPayload| {
            let state = state.clone();
            let token = issue_token(&account, &state.jwt_secret).unwrap();
            async move {
                handle_sync_devices(Extension(state), headers_for(&token), Json(payload)).await
            }
        };

        // Legacy DB row with `@server` suffix shows online under pure ID.
        state.pm.db.upsert_account_device(&account.id, "123456@legacy", "OldHost", "Windows", "OldHost", "", Some(true)).await.unwrap();
        let list_resp = handle_list_devices(Extension(state.clone()), headers_for(&issue_token(&account, &state.jwt_secret).unwrap())).await;
        let list = body_json(list_resp).await;
        let arr = list["devices"].as_array().unwrap();
        assert!(arr.iter().any(|d| d["id"] == "123456" && d["online"] == true), "got: {list}");

        // Syncing `123456@myserver` normalizes to pure ID in DB and response.
        let resp = sync(SyncDevicesPayload {
            id: "123456@myserver".into(), device_name: "PC".into(), platform: "Windows".into(),
            hostname: "PC".into(), alias: "".into(), username: "".into(), allow_same_account_passwordless: Some(true), devices: vec![],
        }).await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert!(state.pm.db.get_account_device(&account.id, "123456").await.unwrap().is_some());

        // Invalid top-level IDs (IP) rejected 400; invalid items in devices[] skipped while valid ones sync.
        let mk_payload = |id: &str, devices: Vec<SyncDeviceItem>| SyncDevicesPayload {
            id: id.into(), device_name: "".into(), alias: "".into(), platform: "".into(),
            hostname: "".into(), username: "".into(), allow_same_account_passwordless: None, devices,
        };
        assert_eq!(sync(mk_payload("127.0.0.1", vec![])).await.status(), StatusCode::BAD_REQUEST);

        let resp = sync(mk_payload("", vec![
            SyncDeviceItem { id: "192.168.1.5".into(), device_name: "".into(), alias: "".into(), platform: "".into(), hostname: "".into(), username: "".into(), allow_same_account_passwordless: None },
            SyncDeviceItem { id: "222333444@relay".into(), device_name: "".into(), alias: "".into(), platform: "".into(), hostname: "".into(), username: "".into(), allow_same_account_passwordless: None },
        ])).await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert!(state.pm.db.get_account_device(&account.id, "222333444").await.unwrap().is_some());
        assert!(state.pm.db.get_account_device(&account.id, "192.168.1.5").await.unwrap().is_none());

        // Quotas: >2000 items, >255 char device_name, >64 char platform rejected 400.
        let mut many = Vec::new();
        for i in 0..(MAX_SYNC_DEVICES + 1) {
            many.push(SyncDeviceItem { id: format!("{:08}", i % 100_000_000), device_name: "".into(), alias: "".into(), platform: "".into(), hostname: "".into(), username: "".into(), allow_same_account_passwordless: None });
        }
        assert_eq!(sync(mk_payload("", many)).await.status(), StatusCode::BAD_REQUEST);
        let mut p = mk_payload("123456", vec![]);
        p.device_name = "测".repeat(256);
        assert_eq!(sync(p).await.status(), StatusCode::BAD_REQUEST);
        let mut p = mk_payload("123456", vec![]);
        p.platform = "p".repeat(65);
        assert_eq!(sync(p).await.status(), StatusCode::BAD_REQUEST);

        // Rename and delete accept `@server` and clean legacy suffix rows too.
        let token = issue_token(&account, &state.jwt_secret).unwrap();
        let resp = handle_rename_device(
            Extension(state.clone()), headers_for(&token), Path("123456@legacy".into()),
            Json(RenameDevicePayload { device_name: "Renamed".into(), alias: "".into() }),
        ).await;
        assert_eq!(resp.status(), StatusCode::OK);
        let resp = handle_delete_device(
            Extension(state.clone()), headers_for(&token), Path("123456@myserver".into()),
        ).await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert!(state.pm.db.get_account_device(&account.id, "123456").await.unwrap().is_none());
        assert!(state.pm.db.list_account_devices(&account.id).await.unwrap().iter().all(|r| normalize_peer_id(&r.peer_id) != "123456"));

        // Issue ticket rejects non-alphanumeric / IP targets.
        let resp = handle_issue_same_account_ticket(
            Extension(state.clone()), headers_for(&token),
            Json(IssueSameAccountTicketPayload { target_peer_id: "127.0.0.1".into(), requester_peer_id: "".into() }),
        ).await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn remark_semantics_for_ab_rename_and_auto_sync() {
        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("remarks.sqlite3").to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        let state = make_state(db, "test-secret");
        let token = issue_token(&account, &state.jwt_secret).unwrap();

        async fn stored_name(state: &ApiState, account_id: &str, peer_id: &str) -> String {
            state.pm.db.get_account_device(account_id, peer_id).await.unwrap().unwrap().device_name
        }
        async fn sync_one(state: &ApiState, token: &str, id: &str, name: &str, hostname: &str) {
            let resp = handle_sync_devices(
                Extension(state.clone()), headers_for(token),
                Json(SyncDevicesPayload {
                    id: id.into(), device_name: name.into(), alias: "".into(), platform: "Windows".into(),
                    hostname: hostname.into(), username: "".into(), allow_same_account_passwordless: None, devices: vec![],
                }),
            ).await;
            assert_eq!(resp.status(), StatusCode::OK);
        }

        sync_one(&state, &token, "123456789", "PC-1", "PC-1").await;
        // Rename via API -> custom remark protected from auto-sync.
        assert_eq!(handle_rename_device(
            Extension(state.clone()), headers_for(&token), Path("123456789".into()),
            Json(RenameDevicePayload { device_name: "Office".into(), alias: "".into() }),
        ).await.status(), StatusCode::OK);
        sync_one(&state, &token, "123456789", "PC-2", "PC-2").await;
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "Office");

        // Address book alias overrides existing custom_name and survives subsequent auto-sync.
        assert_eq!(handle_ab_peer_upsert(
            Extension(state.clone()), headers_for(&token),
            Json(AbPeerPayload { id: "123456789".into(), alias: "FromAB".into(), hostname: "PC-2".into(), platform: "Windows".into(), username: "".into() }),
        ).await.status(), StatusCode::OK);
        sync_one(&state, &token, "123456789", "PC-3", "PC-3").await;
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "FromAB");

        // Legacy POST /api/ab explicit alias also overrides custom_name.
        let data = json!({"peers": [{"id": "123456789@server", "alias": "LegacyAlias", "hostname": "PC-3"}]}).to_string();
        assert_eq!(handle_ab_legacy_post(
            Extension(state.clone()), headers_for(&token),
            Json(LegacyAbPayload { data }),
        ).await.status(), StatusCode::OK);
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "LegacyAlias");

        // Empty AB alias clears custom_name and restores hostname, then auto-sync can update it.
        handle_ab_peer_upsert(
            Extension(state.clone()), headers_for(&token),
            Json(AbPeerPayload { id: "123456789".into(), alias: "".into(), hostname: "PC-3".into(), platform: "Windows".into(), username: "".into() }),
        ).await;
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "PC-3");
        sync_one(&state, &token, "123456789", "PC-4", "PC-4").await;
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "PC-4");

        // Empty rename clears custom_name and backfills hostname (no permanent empty lock).
        handle_rename_device(
            Extension(state.clone()), headers_for(&token), Path("123456789".into()),
            Json(RenameDevicePayload { device_name: "".into(), alias: "".into() }),
        ).await;
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "PC-4");
        sync_one(&state, &token, "123456789", "PC-5", "PC-5").await;
        assert_eq!(stored_name(&state, &account.id, "123456789").await, "PC-5");

        // Un-synced device rename still inserts with passwordless disabled; invalid IDs rejected 400.
        assert_eq!(handle_rename_device(
            Extension(state.clone()), headers_for(&token), Path("777888999".into()),
            Json(RenameDevicePayload { device_name: "RemarkOnly".into(), alias: "".into() }),
        ).await.status(), StatusCode::OK);
        let inserted = state.pm.db.get_account_device(&account.id, "777888999").await.unwrap().unwrap();
        assert_eq!(inserted.device_name, "RemarkOnly");
        assert!(!inserted.allow_same_account_passwordless);

        assert_eq!(handle_rename_device(
            Extension(state.clone()), headers_for(&token), Path("127.0.0.1".into()),
            Json(RenameDevicePayload { device_name: "Bad".into(), alias: "".into() }),
        ).await.status(), StatusCode::BAD_REQUEST);
        assert_eq!(handle_rename_device(
            Extension(state.clone()), headers_for(&token), Path("123456789".into()),
            Json(RenameDevicePayload { device_name: "x".repeat(256), alias: "".into() }),
        ).await.status(), StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn logout_with_peer_id_disables_passwordless_and_tolerates_bodies() {
        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("logout-pwd.sqlite3").to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "hash", "Alice").await.unwrap();
        db.upsert_account_device(&account.id, "123456789", "PC1", "Windows", "PC1", "", Some(true)).await.unwrap();
        db.upsert_account_device(&account.id, "222333444", "PC2", "Windows", "PC2", "", Some(true)).await.unwrap();
        let state = make_state(db, "test-secret");

        let token_a = issue_token(&account, &state.jwt_secret).unwrap();
        let resp = handle_logout(
            Extension(state.clone()), headers_for(&token_a),
            Bytes::from(r#"{"peer_id":" 123456789@server "}"#),
        ).await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(body_json(resp).await["status"], "ok");
        assert!(authenticate(&headers_for(&token_a), &state).await.is_err());
        assert!(!state.pm.db.get_account_device(&account.id, "123456789").await.unwrap().unwrap().allow_same_account_passwordless);
        assert!(state.pm.db.get_account_device(&account.id, "222333444").await.unwrap().unwrap().allow_same_account_passwordless);

        // Empty body, `{}`, and malformed JSON all return 200 {"status":"ok"}.
        for body in [Bytes::new(), Bytes::from("{}"), Bytes::from("not-json")] {
            let t = issue_token(&account, &state.jwt_secret).unwrap();
            let resp = handle_logout(Extension(state.clone()), headers_for(&t), body).await;
            assert_eq!(resp.status(), StatusCode::OK);
            assert_eq!(body_json(resp).await["status"], "ok");
        }
        // Logout with no body over HTTP (no Content-Length header) also succeeds.
        let (base, handle) = spawn_test_server(state).await;
        let t = issue_token(&account, "test-secret").unwrap();
        let res = reqwest::Client::new().post(format!("{base}/api/logout")).bearer_auth(&t).send().await.unwrap();
        assert_eq!(res.status().as_u16(), StatusCode::OK.as_u16());
        handle.abort();
    }

    #[tokio::test]
    async fn unknown_username_runs_dummy_bcrypt_and_rejects_with_401() {
        assert_eq!(DUMMY_BCRYPT_HASH.len(), 60);
        assert!(DUMMY_BCRYPT_HASH.starts_with("$2b$12$"));
        let dir = tempfile::tempdir().unwrap();
        let db = crate::database::Database::new(dir.path().join("dummy.sqlite3").to_str().unwrap()).await.unwrap();
        db.create_account("alice", &bcrypt::hash("correct", 4).unwrap(), "Alice").await.unwrap();
        let state = make_state(db, "test-secret");
        let resp = handle_login(
            Extension(state.clone()),
            ConnectInfo(SocketAddr::from(([203, 0, 113, 99], 2222))),
            HeaderMap::new(),
            Json(LoginPayload {
                username: "no-such-user".into(), password: "guess".into(), id: "".into(),
                platform: "".into(), device_info: None, allow_same_account_passwordless: None,
            }),
        ).await;
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
        assert_eq!(state.login_failures.lock().unwrap().get("login:203.0.113.99:no-such-user").map(|v| v.len()), Some(1));
    }
}
