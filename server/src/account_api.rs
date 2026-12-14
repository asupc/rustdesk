use crate::common::get_arg_opt;
use crate::database::{AccountDeviceRecord, AccountRecord};
use crate::peer::PeerMap;
use axum::{
    extract::{Extension, Path},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{delete, get, post, put},
    Json, Router,
};
use chrono::{Duration, Utc};
use hbb_common::log;
use jsonwebtoken::{decode, encode, Algorithm, DecodingKey, EncodingKey, Header, Validation};
use serde_derive::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, Mutex};
use tower_http::cors::CorsLayer;

const DEFAULT_REG_TIMEOUT_MS: i64 = 30_000;
const JWT_EXPIRATION_DAYS: i64 = 30;
const SAME_ACCOUNT_TICKET_TTL_SECS: i64 = 60;
const SAME_ACCOUNT_TICKET_PURPOSE: &str = "same_account_login";
const MAX_KEYMAP_PAYLOAD_BYTES: usize = 2 * 1024 * 1024;
const LOGIN_RATE_LIMIT_WINDOW_SECS: i64 = 300;
const LOGIN_RATE_LIMIT_MAX_FAILURES: usize = 10;

#[derive(Clone)]
struct ApiState {
    pm: PeerMap,
    jwt_secret: Arc<String>,
    consumed_tickets: Arc<Mutex<HashMap<String, i64>>>,
    revoked_tokens: Arc<Mutex<HashMap<String, i64>>>,
    login_failures: Arc<Mutex<HashMap<String, Vec<i64>>>>,
}

#[derive(Debug, Serialize, Deserialize)]
struct Claims {
    sub: String,
    username: String,
    #[serde(default)]
    jti: String,
    #[serde(default = "default_token_version")]
    ver: i64,
    exp: usize,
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

fn load_or_create_jwt_secret() -> String {
    if let Some(env_secret) = get_arg_opt("API_JWT_SECRET") {
        let trimmed = env_secret.trim().to_owned();
        if !trimmed.is_empty() {
            return trimmed;
        }
    }
    let path = "./api_jwt_secret";
    if let Ok(existing) = std::fs::read_to_string(path) {
        let trimmed = existing.trim().to_owned();
        if !trimmed.is_empty() {
            return trimmed;
        }
    }
    let generated = format!("{}{}", uuid::Uuid::new_v4().simple(), uuid::Uuid::new_v4().simple());
    if let Err(err) = std::fs::write(path, &generated) {
        log::warn!("Failed to persist {}: {}", path, err);
    }
    generated
}

fn normalize_peer_id(raw: &str) -> String {
    raw.chars().filter(|c| !c.is_whitespace()).collect()
}

fn strip_peer_server_suffix(raw: &str) -> String {
    let clean = normalize_peer_id(raw);
    match clean.split_once('@') {
        Some((id, _)) => id.to_owned(),
        None => clean,
    }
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
        target_peer_id: target_peer_id.to_owned(),
        requester_peer_id: strip_peer_server_suffix(requester_peer_id),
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

fn issue_token(account: &AccountRecord, secret: &str) -> Result<String, String> {
    let now = Utc::now();
    let exp = (now + Duration::days(JWT_EXPIRATION_DAYS)).timestamp();
    let claims = Claims {
        sub: account.id.clone(),
        username: account.username.clone(),
        jti: uuid::Uuid::new_v4().to_string(),
        ver: account.token_version,
        exp: usize::try_from(exp).unwrap_or(usize::MAX),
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
    let validation = Validation::new(Algorithm::HS256);
    let data = decode::<Claims>(
        &token,
        &DecodingKey::from_secret(state.jwt_secret.as_bytes()),
        &validation,
    )
    .map_err(|_| json_error(StatusCode::UNAUTHORIZED, "登录凭证无效或已过期"))?;

    if !data.claims.jti.is_empty() {
        if let Ok(mut revoked) = state.revoked_tokens.lock() {
            let now_ts = Utc::now().timestamp();
            revoked.retain(|_, exp_ts| *exp_ts > now_ts);
            if revoked.contains_key(&data.claims.jti) {
                return Err(json_error(StatusCode::UNAUTHORIZED, "登录凭证已注销，请重新登录"));
            }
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
    if peer_id.is_empty() || peer_id.len() > crate::peer::MAX_PEER_ID_LEN {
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
        let online = state
            .pm
            .is_peer_online(&rec.peer_id, DEFAULT_REG_TIMEOUT_MS)
            .await;
        let display_name = if !rec.device_name.trim().is_empty() {
            rec.device_name
        } else if !rec.hostname.trim().is_empty() {
            rec.hostname.clone()
        } else {
            String::new()
        };
        devices.push(SyncedDeviceResponse {
            id: rec.peer_id,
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
    Json(payload): Json<LoginPayload>,
) -> Response {
    let username = payload.username.trim().to_owned();
    if username.is_empty() || payload.password.is_empty() {
        return json_error(StatusCode::BAD_REQUEST, "请输入账号和密码");
    }
    let rate_key = username.to_lowercase();
    let now_ts = Utc::now().timestamp();
    if let Ok(mut map) = state.login_failures.lock() {
        let entry = map.entry(rate_key.clone()).or_default();
        entry.retain(|ts| now_ts - *ts < LOGIN_RATE_LIMIT_WINDOW_SECS);
        if entry.len() >= LOGIN_RATE_LIMIT_MAX_FAILURES {
            return json_error(StatusCode::TOO_MANY_REQUESTS, "登录失败次数过多，请 5 分钟后再试");
        }
    }
    let account = match state.pm.db.get_account_by_username(&username).await {
        Ok(Some(acc)) => acc,
        Ok(None) => {
            if let Ok(mut map) = state.login_failures.lock() {
                map.entry(rate_key).or_default().push(now_ts);
            }
            return json_error(StatusCode::UNAUTHORIZED, "账号或密码错误");
        }
        Err(err) => {
            log::error!("Failed to query account on login: {}", err);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误");
        }
    };
    let verified = bcrypt::verify(&payload.password, &account.password_hash).unwrap_or(false);
    if !verified {
        if let Ok(mut map) = state.login_failures.lock() {
            map.entry(rate_key).or_default().push(now_ts);
        }
        return json_error(StatusCode::UNAUTHORIZED, "账号或密码错误");
    }
    if let Ok(mut map) = state.login_failures.lock() {
        map.remove(&rate_key);
    }

    if !payload.id.trim().is_empty() {
        let (name, os, dev_user) = match payload.device_info {
            Some(info) => (info.name, info.os, info.username),
            None => (String::new(), payload.platform.clone(), String::new()),
        };
        let platform = if !payload.platform.trim().is_empty() {
            payload.platform.as_str()
        } else {
            os.as_str()
        };
        bind_device_if_present(&state, &account.id, &payload.id, &name, platform, &name, &dev_user, payload.allow_same_account_passwordless)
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
            bind_device_if_present(
                &state,
                &account.id,
                &body.id,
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
    headers: HeaderMap,
    Json(payload): Json<ChangePasswordPayload>,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(account) => account,
        Err(response) => return response,
    };
    if payload.old_password.is_empty() || payload.new_password.chars().count() < 6
        || payload.new_password.len() > 72 {
        return json_error(StatusCode::BAD_REQUEST, "请输入原密码，新密码至少 6 个字符，最多 72 字节");
    }
    if payload.old_password == payload.new_password {
        return json_error(StatusCode::BAD_REQUEST, "新密码不能与原密码相同");
    }
    let rate_key = account.username.to_lowercase();
    let now_ts = Utc::now().timestamp();
    if let Ok(mut map) = state.login_failures.lock() {
        let entry = map.entry(rate_key.clone()).or_default();
        entry.retain(|ts| now_ts - *ts < LOGIN_RATE_LIMIT_WINDOW_SECS);
        if entry.len() >= LOGIN_RATE_LIMIT_MAX_FAILURES {
            return json_error(StatusCode::TOO_MANY_REQUESTS, "密码错误次数过多，请 5 分钟后再试");
        }
    }
    let old_hash = account.password_hash.clone();
    let result = hbb_common::tokio::task::spawn_blocking(move || {
        if !bcrypt::verify(&payload.old_password, &old_hash)? {
            return Ok(None);
        }
        bcrypt::hash(&payload.new_password, bcrypt::DEFAULT_COST).map(Some)
    }).await;
    let new_hash = match result {
        Ok(Ok(Some(hash))) => hash,
        Ok(Ok(None)) => {
            if let Ok(mut map) = state.login_failures.lock() {
                map.entry(rate_key).or_default().push(now_ts);
            }
            return json_error(StatusCode::BAD_REQUEST, "原密码错误");
        }
        other => {
            log::error!("Failed to hash account password: {:?}", other);
            return json_error(StatusCode::INTERNAL_SERVER_ERROR, "修改密码失败");
        }
    };
    match state.pm.db.change_account_password(&account.id, account.token_version, &new_hash).await {
        Ok(true) => {
            if let Ok(mut map) = state.login_failures.lock() {
                map.remove(&rate_key);
            }
            Json(json!({"ok": true})).into_response()
        }
        Ok(false) => json_error(StatusCode::UNAUTHORIZED, "账号密码已变更，请重新登录"),
        Err(err) => {
            log::error!("Failed to change account password: {}", err);
            json_error(StatusCode::INTERNAL_SERVER_ERROR, "服务端数据库错误")
        }
    }
}

async fn handle_logout(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
) -> Response {
    if let Some(token) = extract_bearer_token(&headers) {
        let validation = Validation::new(Algorithm::HS256);
        if let Ok(data) = decode::<Claims>(
            &token,
            &DecodingKey::from_secret(state.jwt_secret.as_bytes()),
            &validation,
        ) {
            if !data.claims.jti.is_empty() {
                if let Ok(mut revoked) = state.revoked_tokens.lock() {
                    let exp_ts = i64::try_from(data.claims.exp).unwrap_or(i64::MAX);
                    revoked.insert(data.claims.jti, exp_ts);
                }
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

    if !payload.id.trim().is_empty() {
        let name = if !payload.device_name.trim().is_empty() {
            payload.device_name.as_str()
        } else {
            payload.alias.as_str()
        };
        bind_device_if_present(
            &state,
            &account.id,
            &payload.id,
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
        bind_device_if_present(
            &state,
            &account.id,
            &item.id,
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
    if peer_id.is_empty() || peer_id.len() > crate::peer::MAX_PEER_ID_LEN {
        return json_error(StatusCode::BAD_REQUEST, "无效的设备 ID");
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
    Json(json!({ "status": "ok", "id": peer_id, "device_name": name })).into_response()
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
    if peer_id.is_empty() {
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
    if target_peer_id.is_empty() {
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
    if target_peer_id.is_empty() || payload.ticket.trim().is_empty() {
        return json_error(StatusCode::BAD_REQUEST, "参数不完整");
    }
    let validation = Validation::new(Algorithm::HS256);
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
        || decoded.target_peer_id != target_peer_id
    {
        return json_error(StatusCode::FORBIDDEN, "免密票据与当前账号或设备不匹配");
    }
    let requester_peer_id = strip_peer_server_suffix(&payload.requester_peer_id);
    if !decoded.requester_peer_id.is_empty()
        && !requester_peer_id.is_empty()
        && decoded.requester_peer_id != requester_peer_id
    {
        return json_error(StatusCode::FORBIDDEN, "免密票据与发起端设备不匹配");
    }
    if decoded.jti.trim().is_empty() {
        return json_error(StatusCode::FORBIDDEN, "免密票据缺少唯一标识");
    }
    if let Ok(mut consumed) = state.consumed_tickets.lock() {
        let now_ts = Utc::now().timestamp();
        consumed.retain(|_, exp_ts| *exp_ts > now_ts);
        if consumed.contains_key(&decoded.jti) {
            return json_error(StatusCode::FORBIDDEN, "免密票据已使用，请重新发起连接");
        }
        let exp_ts = i64::try_from(decoded.exp).unwrap_or(now_ts + SAME_ACCOUNT_TICKET_TTL_SECS);
        consumed.insert(decoded.jti, exp_ts);
    }
    match state
        .pm
        .db
        .get_account_device(&host_account.id, &target_peer_id)
        .await
    {
        Ok(Some(device)) if device.allow_same_account_passwordless => Json(json!({
            "authorized": true,
            "account": host_account.username,
        }))
        .into_response(),
        Ok(_) => json_error(StatusCode::FORBIDDEN, "当前设备未开启同账号免密登录"),
        Err(err) => {
            log::error!("Failed to verify account device for ticket: {}", err);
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

async fn handle_ab_personal(
    Extension(state): Extension<ApiState>,
    headers: HeaderMap,
) -> Response {
    let account = match authenticate(&headers, &state).await {
        Ok(acc) => acc,
        Err(resp) => return resp,
    };
    Json(json!({
        "guid": format!("personal-{}", account.id),
        "name": "我的设备",
        "rule": 3,
    }))
    .into_response()
}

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
                "id": rec.peer_id,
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
    let name = if !payload.alias.trim().is_empty() {
        payload.alias.as_str()
    } else {
        payload.hostname.as_str()
    };
    bind_device_if_present(
        &state,
        &account.id,
        &payload.id,
        name,
        &payload.platform,
        &payload.hostname,
        &payload.username,
        None,
    )
    .await;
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
        if !peer_id.is_empty() {
            let _ = state.pm.db.delete_account_device(&account.id, &peer_id).await;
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
                "id": rec.peer_id,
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
                // Intentionally ignore password/hash fields: server never stores device passwords.
                let name = if !alias.trim().is_empty() { alias } else { hostname };
                bind_device_if_present(&state, &account.id, id, name, platform, hostname, username, None)
                    .await;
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
        .route("/api/ab/personal", get(handle_ab_personal))
        .route("/api/ab/peers", post(handle_ab_peers))
        .route("/api/ab/peer/add/:guid", post(handle_ab_peer_upsert))
        .route("/api/ab/peer/update/:guid", put(handle_ab_peer_upsert))
        .route("/api/ab/peer/:guid", delete(handle_ab_peer_delete))
        .route("/api/ab", get(handle_ab_legacy_get).post(handle_ab_legacy_post))
        .route("/api/sysinfo", post(handle_ok_noop))
        .route("/api/heartbeat", post(handle_ok_noop))
        .layer(Extension(state))
        .layer(CorsLayer::permissive())
}

pub(crate) async fn start_api_server(bind_addr: Option<IpAddr>, api_port: u16, pm: PeerMap) {
    let ip = bind_addr.unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED));
    let addr = SocketAddr::new(ip, api_port);
    let state = ApiState {
        pm,
        jwt_secret: Arc::new(load_or_create_jwt_secret()),
        consumed_tickets: Arc::new(Mutex::new(HashMap::new())),
        revoked_tokens: Arc::new(Mutex::new(HashMap::new())),
        login_failures: Arc::new(Mutex::new(HashMap::new())),
    };
    let app = build_router(state);
    log::info!("Listening on http {} for account & device sync API", addr);
    let server = match axum::Server::try_bind(&addr) {
        Ok(builder) => builder.serve(app.into_make_service()),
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

    #[tokio::test]
    async fn password_change_requires_old_password_and_invalidates_all_tokens() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("password-api.sqlite3");
        let db = crate::database::Database::new(path.to_str().unwrap()).await.unwrap();
        let hash = bcrypt::hash("old password", 4).unwrap();
        let account = db.create_account("alice", &hash, "Alice").await.unwrap();
        let state = ApiState {
            pm: PeerMap::with_database(db),
            jwt_secret: Arc::new("test-secret".to_owned()),
            consumed_tickets: Default::default(),
            revoked_tokens: Default::default(),
            login_failures: Default::default(),
        };
        let headers_for = |token: String| {
            let mut headers = HeaderMap::new();
            headers.insert("Authorization", format!("Bearer {token}").parse().unwrap());
            headers
        };
        let first = headers_for(issue_token(&account, &state.jwt_secret).unwrap());
        let second = headers_for(issue_token(&account, &state.jwt_secret).unwrap());
        let change = |headers, old: &str, new: &str| handle_change_password(
            Extension(state.clone()), headers,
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
        let fresh = headers_for(issue_token(&updated, &state.jwt_secret).unwrap());
        assert!(authenticate(&fresh, &state).await.is_ok());
        state.login_failures.lock().unwrap().insert("alice".into(), vec![Utc::now().timestamp(); LOGIN_RATE_LIMIT_MAX_FAILURES]);
        assert_eq!(change(fresh, " new password ", "another password").await.status(), StatusCode::TOO_MANY_REQUESTS);
    }
}
