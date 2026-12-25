use crate::{
    client::{Data, Interface, QualityStatus},
    input::{
        MOUSE_BUTTON_BACK, MOUSE_BUTTON_FORWARD, MOUSE_BUTTON_LEFT, MOUSE_BUTTON_RIGHT,
        MOUSE_BUTTON_WHEEL, MOUSE_TYPE_DOWN, MOUSE_TYPE_MOVE, MOUSE_TYPE_MOVE_RELATIVE,
        MOUSE_TYPE_UP, MOUSE_TYPE_WHEEL,
    },
    ui_session_interface::{io_loop, InvokeUiSession, Session},
};
use base::message_proto::*;
use hbb_common::{
    config::{self, LocalConfig},
    log,
    protobuf::Message as _,
    rendezvous_proto::{
        punch_hole_response::Failure, rendezvous_message::Union, ConnType, OnlineRequest,
        PunchHoleRequest, RendezvousMessage, TestNatRequest,
    },
    socket_client::{connect_tcp_local, split_host_port},
    sodiumoxide::base64,
    tokio::{self, sync::Notify, time::timeout},
    ResultType, Stream,
};
use jni::{
    objects::{GlobalRef, JClass, JIntArray, JObject, JString, JValue},
    sys::{jboolean, jint, jlong, jstring},
    JNIEnv, JavaVM,
};
use serde_json::json;
use std::{
    error::Error,
    io::{self, ErrorKind},
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Condvar, Mutex, Once, RwLock,
    },
    time::{Duration, Instant},
};

type AndroidSession = Arc<Session<AndroidUi>>;

struct ActiveSession {
    token: jlong,
    session: AndroidSession,
    sink: UiSink,
}

static INIT: Once = Once::new();
static ACTIVE: Mutex<Option<ActiveSession>> = Mutex::new(None);

#[derive(Clone)]
pub(crate) struct UiSink(Arc<UiCallbacks>);

#[derive(Clone, Default)]
pub(crate) struct AndroidUi {
    sink: Option<UiSink>,
}

const RESUME_PROBE_SEND_TIMEOUT: Duration = Duration::from_secs(2);
const RESUME_PROBE_REPLY_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_DISCONNECT_RETRIES: u32 = 3;
const STABLE_CONNECTION_DURATION: Duration = Duration::from_secs(60);

#[derive(Default)]
struct ResumeState {
    in_background: bool,
    probe_id: i64,
    needs_probe: bool,
    disconnected: bool,
}

struct UiCallbacks {
    vm: JavaVM,
    target: GlobalRef,
    token: jlong,
    cancelled: AtomicBool,
    cancelled_signal: Notify,
    reconnect_after_restart: AtomicBool,
    connection_interrupted: AtomicBool,
    secure: AtomicBool,
    trace_keys: AtomicBool,
    resume_state: Mutex<ResumeState>,
    foreground_changed: Condvar,
    picture_format: Mutex<PictureFormat>,
}

impl UiSink {
    pub(crate) fn cancelled(&self) -> bool {
        self.0.cancelled.load(Ordering::Acquire)
    }

    pub(crate) async fn wait_cancelled(&self) {
        if !self.cancelled() {
            self.0.cancelled_signal.notified().await;
        }
    }

    fn cancel(&self) {
        let _state = self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner());
        self.0.cancelled.store(true, Ordering::Release);
        self.0.cancelled_signal.notify_one();
        self.0.foreground_changed.notify_all();
    }

    fn set_foreground(&self, foreground: bool) {
        let mut state = self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner());
        let in_background = !foreground;
        if state.in_background == in_background {
            return;
        }
        state.in_background = in_background;
        if in_background {
            state.probe_id = state.probe_id.wrapping_add(1);
            state.needs_probe = true;
        } else {
            self.0.foreground_changed.notify_all();
        }
    }

    fn take_resume_disconnect(&self) -> bool {
        std::mem::take(&mut self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner()).disconnected)
    }

    fn wait_for_foreground(&self) -> bool {
        let state = self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner());
        let mut state = self
            .0
            .foreground_changed
            .wait_while(state, |state| state.in_background && !self.cancelled())
            .unwrap_or_else(|e| e.into_inner());
        // 工作线程接下来会建立新连接，旧连接无需再探测。
        state.needs_probe = false;
        !self.cancelled()
    }

    pub(crate) fn record_resume_disconnect(&self, expected_probe_id: Option<i64>) -> bool {
        if self.0.reconnect_after_restart.load(Ordering::Acquire) {
            return false;
        }
        let mut state = self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner());
        if !state.needs_probe
            || expected_probe_id.is_some_and(|id| state.in_background || state.probe_id != id)
        {
            return false;
        }
        state.disconnected = true;
        true
    }

    pub(crate) fn acknowledge_resume_probe(&self, probe_id: i64) {
        let mut state = self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner());
        if !state.in_background && state.probe_id == probe_id {
            state.needs_probe = false;
        }
    }

    pub(crate) async fn check_resume_connection(
        &self,
        peer: &mut Stream,
        probe: &mut Option<(i64, Instant)>,
    ) -> bool {
        let probe_id = {
            let state = self.0.resume_state.lock().unwrap_or_else(|e| e.into_inner());
            if state.in_background
                || !state.needs_probe
                || self.0.reconnect_after_restart.load(Ordering::Acquire)
            {
                return false;
            }
            state.probe_id
        };
        if let Some((_, deadline)) = (*probe).filter(|(id, _)| *id == probe_id) {
            return Instant::now() >= deadline && self.record_resume_disconnect(Some(probe_id));
        }

        // 使用现有的 RustDesk 心跳回包确认旧连接的收发是否正常。
        let mut message = Message::new();
        message.set_test_delay(TestDelay {
            time: probe_id,
            from_client: true,
            ..Default::default()
        });
        if !matches!(
            timeout(RESUME_PROBE_SEND_TIMEOUT, peer.send(&message)).await,
            Ok(Ok(()))
        ) {
            return self.record_resume_disconnect(None);
        }
        *probe = Some((probe_id, Instant::now() + RESUME_PROBE_REPLY_TIMEOUT));
        false
    }

    pub(crate) fn record_transport_error(
        &self,
        error: &(dyn Error + 'static),
        connected: bool,
    ) -> bool {
        if self.0.reconnect_after_restart.load(Ordering::Acquire) {
            return false;
        }
        let interrupted = std::iter::successors(Some(error), |&cause| cause.source())
            .filter_map(|cause| cause.downcast_ref::<io::Error>())
            .any(|cause| {
                matches!(
                    cause.kind(),
                    ErrorKind::ConnectionAborted
                        | ErrorKind::ConnectionReset
                        | ErrorKind::BrokenPipe
                        | ErrorKind::UnexpectedEof
                )
            });
        // 上游的部分握手错误只保留系统错误文字。
        let detail = error.to_string().to_ascii_lowercase();
        let interrupted = interrupted
            || [
                "(os error 103)", "(os error 104)", "(os error 32)",
                "software caused connection abort", "connection reset", "reset by the peer",
                "reset by peer", "broken pipe", "unexpected eof",
            ]
            .iter()
            .any(|message| detail.contains(*message));
        if (connected || interrupted) && self.record_resume_disconnect(None) {
            log::warn!("uuRustDesk connection lost around resume: {error}");
            return true;
        }
        if interrupted {
            log::warn!("uuRustDesk connection interrupted: {error}");
            self.0.connection_interrupted.store(true, Ordering::Release);
        }
        interrupted
    }

    pub(crate) fn tracing_keys(&self) -> bool {
        self.0.trace_keys.load(Ordering::Relaxed)
    }

    pub(crate) fn record_key_queue(&self, queued: Option<bool>) {
        self.event(&json!({"name": "input_key_queue", "queued": queued}).to_string());
    }

    pub(crate) fn record_input_send(&self, message: &Message, sent: bool) {
        if !self.tracing_keys() {
            return;
        }
        if let Some(message::Union::KeyEvent(event)) = &message.union {
            let mode = if event.press { 2 } else if event.down { 1 } else { 0 };
            self.event(&json!({"name": "input_key_delivery", "mode": mode, "sent": sent}).to_string());
        }
    }

    pub(crate) fn event(&self, event: &str) {
        if let Ok(mut env) = self.0.vm.attach_current_thread_as_daemon() {
            let result = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
                let json = JObject::from(env.new_string(event)?);
                env.call_method(
                    self.0.target.as_obj(),
                    "onNativeEvent",
                    "(JLjava/lang/String;)V",
                    &[JValue::Long(self.0.token), JValue::Object(&json)],
                )?;
                Ok(())
            });
            if result.is_err() && env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
        }
    }

    pub(crate) fn frame(&self, display: usize, rgba: &mut scrap::ImageRgb) {
        let (width, height) = (rgba.w, rgba.h);
        if self.cancelled() || width == 0 || height == 0 || width > 8192 || height > 8192 {
            return;
        }
        let len = width * height * 4;
        if !matches!(rgba.fmt, scrap::ImageFormat::ABGR) || len != rgba.raw.len() {
            return;
        }
        if let Ok(mut env) = self.0.vm.attach_current_thread_as_daemon() {
            let result = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
                // 回调返回前 Java 同步复制像素，解码缓冲区随后交还给 RustDesk。
                let bytes = unsafe { env.new_direct_byte_buffer(rgba.raw.as_mut_ptr(), len)? };
                env.call_method(
                    self.0.target.as_obj(),
                    "onNativeFrame",
                    "(JIIILjava/nio/ByteBuffer;)V",
                    &[
                        JValue::Long(self.0.token),
                        JValue::Int(display as jint),
                        JValue::Int(width as jint),
                        JValue::Int(height as jint),
                        JValue::Object(bytes.as_ref()),
                    ],
                )?;
                Ok(())
            });
            if result.is_err() && env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
        }
    }
}

fn java_string(env: &mut JNIEnv, value: &JString) -> jni::errors::Result<String> {
    Ok(env.get_string(value)?.into())
}

pub(crate) fn current_session() -> Option<AndroidSession> {
    ACTIVE
        .lock().unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .filter(|current| !current.sink.cancelled())
        .map(|current| current.session.clone())
}

fn session_for(token: jlong) -> Option<AndroidSession> {
    ACTIVE.lock().unwrap_or_else(|e| e.into_inner()).as_ref().and_then(|current| {
        (current.token == token && !current.sink.cancelled()).then(|| current.session.clone())
    })
}

fn keyboard_allowed(session: &AndroidSession) -> bool {
    *session.server_keyboard_enabled.read().unwrap_or_else(|e| e.into_inner())
        && !session.get_toggle_option("view-only".to_owned())
        && session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.is_some()
}

fn controls_for(token: jlong) -> Option<AndroidSession> {
    session_for(token).filter(keyboard_allowed)
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeInit(
    mut env: JNIEnv,
    class: JClass,
    context: JObject,
    app_dir: JString,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(app_dir) = java_string(&mut env, &app_dir) else {
            return;
        };
        INIT.call_once(|| {
            scrap::android::ffi::Java_ffi_FFI_onAppStart(env, class, context);
            *config::APP_DIR.write().unwrap_or_else(|e| e.into_inner()) = app_dir;
            #[cfg(debug_assertions)]
            android_logger::init_once(android_logger::Config::default().with_tag("uuRustDesk"));
            #[cfg(not(debug_assertions))]
            crate::platform::android_log::initialize();
            crate::common::global_init();
        });
    }))
    .unwrap_or(())
}

#[repr(i32)]
enum ServerCheck {
    Verified = 0,
    KeyRejected = 1,
    KeyUnverified = 2,
    Unreachable = 3,
}

const SERVER_PROBE_TIMEOUT: u64 = 4_000;

async fn open_server_probe(address: &str) -> ResultType<Stream> {
    let mut stream = timeout(
        Duration::from_millis(SERVER_PROBE_TIMEOUT),
        connect_tcp_local(address, None, SERVER_PROBE_TIMEOUT),
    )
    .await??;
    stream.set_send_timeout(SERVER_PROBE_TIMEOUT);
    stream.set_max_packet_length(64 * 1024);
    Ok(stream)
}

async fn legacy_key_probe(stream: &mut Stream, key: &str) -> Option<Failure> {
    // 空设备 ID 只触发服务端的 Key 检查，不向真实设备发起连接。
    let mut message = RendezvousMessage::new();
    message.set_punch_hole_request(PunchHoleRequest {
        licence_key: key.to_owned(),
        version: crate::VERSION.to_owned(),
        ..Default::default()
    });
    stream.send(&message).await.ok()?;
    let response = stream.next_timeout(SERVER_PROBE_TIMEOUT).await?.ok()?;
    match RendezvousMessage::parse_from_bytes(&response).ok()?.union? {
        Union::PunchHoleResponse(response)
            if response.socket_addr.is_empty() && response.other_failure.is_empty() =>
        {
            response.failure.enum_value().ok()
        }
        _ => None,
    }
}

async fn check_server(address: &str, key: &str) -> ServerCheck {
    let Ok(mut stream) = open_server_probe(address).await else {
        return ServerCheck::Unreachable;
    };
    match timeout(
        Duration::from_millis(800),
        crate::common::key_exchange(&mut stream, key, false),
    )
    .await
    {
        Ok(Ok(true)) => {
            let mut message = RendezvousMessage::new();
            message.set_test_nat_request(TestNatRequest::default());
            if stream.send(&message).await.is_ok()
                && matches!(
                    crate::get_next_nonkeyexchange_msg(&mut stream, Some(SERVER_PROBE_TIMEOUT))
                        .await
                        .and_then(|response| response.union),
                    Some(Union::TestNatResponse(_))
                )
            {
                return ServerCheck::Verified;
            }
            return ServerCheck::KeyUnverified;
        }
        Ok(Err(error)) if error.to_string().contains("Signature mismatch") => {
            return ServerCheck::KeyRejected;
        }
        Ok(_) => return ServerCheck::KeyUnverified,
        Err(_) => {}
    }

    // 旧版 hbbs 不主动发握手。比较有 Key 与无 Key 的响应，避免误判未启用校验的服务。
    match legacy_key_probe(&mut stream, key).await {
        Some(Failure::LICENSE_MISMATCH) => return ServerCheck::KeyRejected,
        Some(Failure::ID_NOT_EXIST) => {}
        _ => return ServerCheck::KeyUnverified,
    }
    drop(stream);
    if let Ok(mut control) = open_server_probe(address).await {
        if legacy_key_probe(&mut control, "").await == Some(Failure::LICENSE_MISMATCH) {
            return ServerCheck::Verified;
        }
    }
    ServerCheck::KeyUnverified
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeCheckServer(
    mut env: JNIEnv,
    _class: JClass,
    address: JString,
    key: JString,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let (Ok(address), Ok(key)) = (java_string(&mut env, &address), java_string(&mut env, &key))
        else {
            return ServerCheck::Unreachable as jint;
        };
        if address.trim().is_empty() {
            return ServerCheck::Unreachable as jint;
        }
        if crate::get_rs_pk(&key).is_none() {
            return ServerCheck::KeyRejected as jint;
        }
        let Ok(runtime) = tokio::runtime::Builder::new_current_thread().enable_all().build() else {
            return ServerCheck::Unreachable as jint;
        };
        let result = runtime.block_on(check_server(&address, &key));
        runtime.shutdown_background();
        result as jint
    }))
    .unwrap_or(ServerCheck::Unreachable as jint)
}

async fn check_peers(address: &str, peers: Vec<String>) -> ResultType<serde_json::Value> {
    let peers: Vec<(String, String)> = peers
        .into_iter()
        .filter_map(|id| {
            let peer = id.strip_suffix("/r").unwrap_or(&id).to_owned();
            // 直连地址不参与服务端设备 ID 查询，保留为状态未知。
            if peer.is_empty() || hbb_common::is_ip_str(&peer) || peer.contains([':', '@', '/']) {
                None
            } else {
                Some((id, peer))
            }
        })
        .collect();
    if peers.is_empty() {
        return Ok(json!({}));
    }
    let Some((host, port)) = split_host_port(address) else {
        hbb_common::bail!("无效的在线状态查询地址");
    };
    if port <= 1 || port > u16::MAX as i32 {
        hbb_common::bail!("无效的在线状态查询端口");
    }
    // 沿用 RustDesk 在线查询协议，hbbs 在线服务使用主端口减一的 TCP 端口。
    let mut stream = open_server_probe(&format!("{}:{}", host, port - 1)).await?;
    let mut message = RendezvousMessage::new();
    message.set_online_request(OnlineRequest {
        id: config::Config::get_id(),
        peers: peers.iter().map(|(_, peer)| peer.clone()).collect(),
        ..Default::default()
    });
    stream.send(&message).await?;
    for _ in 0..2 {
        let response = crate::get_next_nonkeyexchange_msg(&mut stream, Some(SERVER_PROBE_TIMEOUT))
            .await
            .and_then(|message| message.union);
        match response {
            Some(Union::OnlineResponse(response)) => {
                if response.states.len() < (peers.len() + 7) / 8 {
                    hbb_common::bail!("在线状态响应不完整");
                }
                let states: serde_json::Map<String, serde_json::Value> = peers
                    .iter()
                    .enumerate()
                    .map(|(index, (id, _))| {
                        let online = response.states[index / 8] & (0x80 >> (index % 8)) != 0;
                        (id.clone(), json!(online))
                    })
                    .collect();
                return Ok(serde_json::Value::Object(states));
            }
            None => break,
            _ => {}
        }
    }
    hbb_common::bail!("未收到在线状态响应");
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeCheckPeers(
    mut env: JNIEnv,
    _class: JClass,
    address: JString,
    peers: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let mut run = || -> Option<jstring> {
            let address = java_string(&mut env, &address).ok()?;
            let peers = java_string(&mut env, &peers).ok()?;
            let peers: Vec<String> = serde_json::from_str(&peers).ok()?;
            let runtime = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .ok()?;
            let result = runtime.block_on(async {
                timeout(Duration::from_secs(8), check_peers(&address, peers)).await
            });
            runtime.shutdown_background();
            let statuses = result.ok()?.ok()?;
            Some(env.new_string(statuses.to_string()).ok()?.into_raw())
        };
        run().unwrap_or(ptr::null_mut())
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeOpenSelfHosted(
    mut env: JNIEnv,
    target: JObject,
    token: jlong,
    peer: JString,
    id_server: JString,
    key: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let mut run = || -> hbb_common::ResultType<()> {
            let peer = java_string(&mut env, &peer)?;
            let id_server = java_string(&mut env, &id_server)?;
            let key = java_string(&mut env, &key)?;
            if id_server.trim().is_empty() || crate::get_rs_pk(&key).is_none() {
                hbb_common::bail!("请先配置自建服务地址和 Key");
            }
            if peer.contains('@') {
                hbb_common::bail!("请输入当前自建服务上的设备 ID");
            }
            let mut active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
            if active.is_some() {
                hbb_common::bail!("上一会话仍在结束，请稍候重试");
            }

            let sink = UiSink(Arc::new(UiCallbacks {
                vm: env.get_java_vm()?,
                target: env.new_global_ref(target)?,
                token,
                cancelled: AtomicBool::new(false),
                cancelled_signal: Notify::new(),
                reconnect_after_restart: AtomicBool::new(false),
                connection_interrupted: AtomicBool::new(false),
                secure: AtomicBool::new(false),
                trace_keys: AtomicBool::new(false),
                resume_state: Mutex::new(ResumeState::default()),
                foreground_changed: Condvar::new(),
                picture_format: Mutex::new(PictureFormat::default()),
            }));
            config::Config::set_option("custom-rendezvous-server".to_owned(), id_server);
            config::Config::set_option("key".to_owned(), key);
            LocalConfig::set_remote_id(&peer);
            let session = Session {
                ui_handler: AndroidUi {
                    sink: Some(sink.clone()),
                },
                server_keyboard_enabled: Arc::new(RwLock::new(true)),
                server_file_transfer_enabled: Arc::new(RwLock::new(false)),
                server_clipboard_enabled: Arc::new(RwLock::new(true)),
                ..Session::default()
            };
            session.lc.write().unwrap_or_else(|e| e.into_inner()).initialize(
                peer,
                ConnType::DEFAULT_CONN,
                None,
                false,
                None,
                None,
                None,
                "",
            );
            if session.get_option("uu-clipboard-set".to_owned()).is_empty()
                && !session.get_toggle_option("disable-clipboard".to_owned())
            {
                session.toggle_option("disable-clipboard".to_owned());
            }
            if !session.get_toggle_option("show-remote-cursor".to_owned()) {
                session.toggle_option("show-remote-cursor".to_owned());
            }
            let session = Arc::new(session);
            *active = Some(ActiveSession {
                token,
                session: session.clone(),
                sink: sink.clone(),
            });

            let worker = std::thread::Builder::new()
                .name("uu-rustdesk-session".to_owned())
                .spawn(move || {
                    let mut connection_interrupted = false;
                    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        let mut restart_retry_started = None;
                        let mut disconnect_retries = 0;
                        let mut retrying_after_resume = false;
                        while !sink.cancelled() {
                            sink.0.secure.store(false, Ordering::Release);
                            let round = session.connection_round_state.lock().unwrap_or_else(|e| e.into_inner()).new_round();
                            let round_started = Instant::now();
                            io_loop((*session).clone(), round);
                            sink.0.secure.store(false, Ordering::Release);
                            connection_interrupted =
                                sink.0.connection_interrupted.swap(false, Ordering::AcqRel);
                            if sink.cancelled() {
                                break;
                            }
                            if sink.take_resume_disconnect() {
                                session.lc.write().unwrap_or_else(|e| e.into_inner()).peer_info = None;
                                sink.event(r#"{"name":"reconnecting_after_resume"}"#);
                                if !sink.wait_for_foreground() {
                                    break;
                                }
                                retrying_after_resume = true;
                                continue;
                            }
                            if session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.is_some() {
                                retrying_after_resume = false;
                                // 短暂连上后立刻断开仍累计次数，避免无限重连。
                                if round_started.elapsed() >= STABLE_CONNECTION_DURATION {
                                    disconnect_retries = 0;
                                }
                            }
                            let (event, wait_intervals) =
                                if sink.0.reconnect_after_restart.load(Ordering::Acquire) {
                                    let started = restart_retry_started.get_or_insert_with(Instant::now);
                                    if started.elapsed() >= Duration::from_secs(120) {
                                        break;
                                    }
                                    (r#"{"name":"reconnecting_after_restart"}"#, 12)
                                } else if connection_interrupted
                                    && disconnect_retries < MAX_DISCONNECT_RETRIES
                                    && !retrying_after_resume
                                {
                                    disconnect_retries += 1;
                                    (
                                        r#"{"name":"reconnecting_after_disconnect"}"#,
                                        4 * disconnect_retries,
                                    )
                                } else {
                                    break;
                                };
                            session.lc.write().unwrap_or_else(|e| e.into_inner()).peer_info = None;
                            sink.event(event);
                            for _ in 0..wait_intervals {
                                if sink.cancelled() {
                                    break;
                                }
                                std::thread::sleep(Duration::from_millis(250));
                            }
                        }
                    }));
                    if result.is_err() {
                        log::error!("uuRustDesk session loop stopped unexpectedly");
                    }
                    *ACTIVE.lock().unwrap_or_else(|e| e.into_inner()) = None;
                    if !sink.cancelled() {
                        sink.event(if result.is_ok() && connection_interrupted {
                            r#"{"name":"native_closed","reason":"connection_interrupted"}"#
                        } else {
                            r#"{"name":"native_closed"}"#
                        });
                    }
                });
            if let Err(error) = worker {
                *active = None;
                return Err(error.into());
            }
            Ok(())
        };
        match run() {
            Ok(()) => ptr::null_mut(),
            Err(error) => env
                .new_string(error.to_string())
                .map(JString::into_raw)
                .unwrap_or(ptr::null_mut()),
        }
    }));
    match result {
        Ok(result) => result,
        Err(_) => env
            .new_string("Native session failed unexpectedly")
            .map(JString::into_raw)
            .unwrap_or(ptr::null_mut()),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeSetForeground(
    _env: JNIEnv,
    _class: JClass,
    token: jlong,
    foreground: jboolean,
) {
    catch_unwind(AssertUnwindSafe(|| {
        if let Some(current) = ACTIVE.lock().unwrap_or_else(|e| e.into_inner()).as_ref().filter(|s| s.token == token) {
            current.sink.set_foreground(foreground != 0);
        }
    }))
    .unwrap_or(())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeClose(
    _env: JNIEnv,
    _class: JClass,
    token: jlong,
) {
    catch_unwind(AssertUnwindSafe(|| {
        if let Some(current) = ACTIVE.lock().unwrap_or_else(|e| e.into_inner()).as_ref().filter(|s| s.token == token) {
            current.sink.cancel();
            current.session.close();
        }
    }))
    .unwrap_or(())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeAuthenticate(
    mut env: JNIEnv,
    _class: JClass,
    token: jlong,
    kind: jint,
    first: JString,
    second: JString,
    third: JString,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = session_for(token) else {
            return;
        };
        let (Ok(first), Ok(second), Ok(third)) = (
            java_string(&mut env, &first),
            java_string(&mut env, &second),
            java_string(&mut env, &third),
        ) else {
            return;
        };
        match kind {
            // 通过认证后由 RustDesk 核心保存对应设备的密码。
            0 => session.login(first, second, third, true),
            1 if !first.is_empty() => session.send2fa(first, false),
            2 => session.continue_insecure_connection(first == "yes"),
            3 => session.send_selected_session_id(first),
            4 => {
                if let Ok(index) = first.parse::<i32>() {
                    session.switch_display(index);
                }
            }
            _ => {}
        }
    }))
    .unwrap_or(())
}

fn supports_windows_login(peer: &PeerInfo) -> bool {
    peer.platform == crate::common::PLATFORM_WINDOWS
        && hbb_common::get_version_number(&peer.version) >= hbb_common::get_version_number("1.5.1")
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeWindowsLogin(
    mut env: JNIEnv,
    _class: JClass,
    token: jlong,
    password: JString,
    activate: jboolean,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = controls_for(token) else { return 0; };
        let Some(sink) = &session.ui_handler.sink else { return 0; };
        if !sink.0.secure.load(Ordering::Acquire)
            || !session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.as_ref().is_some_and(supports_windows_login)
        {
            return 0;
        }
        if activate != 0 {
            // 沿用核心自动登录的唤醒方式，等待锁屏封面收起后再单独提交密码。
            let left = MOUSE_BUTTON_LEFT << 3;
            for (mask, x, y) in [
                (left | MOUSE_TYPE_UP, 0, 0),
                (MOUSE_TYPE_MOVE, 0, 0),
                (MOUSE_TYPE_MOVE, 3, 3),
                (left | MOUSE_TYPE_DOWN, 0, 0),
                (left | MOUSE_TYPE_UP, 0, 0),
            ] {
                session.send_mouse(mask, x, y, false, false, false, false);
            }
        } else {
            let Ok(password) = java_string(&mut env, &password) else { return 0; };
            // 不回退为普通按键输入：被控端须在输入瞬间确认仍处于登录或锁屏界面。
            let mut message = Message::new();
            message.set_os_login(OSLogin { password, ..Default::default() });
            session.send(Data::Message(message));
        }
        1
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativePointer(
    _env: JNIEnv,
    _class: JClass,
    token: jlong,
    kind: jint,
    button: jint,
    x: jint,
    y: jint,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = controls_for(token) else {
            return;
        };
        let mask = match kind {
            0 => MOUSE_TYPE_MOVE,
            1 | 2 => {
                let Some(button) = mouse_button(button) else { return };
                if kind == 1 {
                    session.send_mouse(MOUSE_TYPE_MOVE, x, y, false, false, false, false);
                }
                (button << 3)
                    | if kind == 1 {
                        MOUSE_TYPE_DOWN
                    } else {
                        MOUSE_TYPE_UP
                    }
            }
            3 => MOUSE_TYPE_WHEEL,
            4 => MOUSE_TYPE_MOVE_RELATIVE,
            _ => return,
        };
        session.send_mouse(mask, x, y, false, false, false, false);
    }))
    .unwrap_or(())
}

fn mouse_button(button: jint) -> Option<i32> {
    match button {
        1 => Some(MOUSE_BUTTON_LEFT),
        2 => Some(MOUSE_BUTTON_RIGHT),
        3 => Some(MOUSE_BUTTON_WHEEL),
        4 => Some(MOUSE_BUTTON_BACK),
        5 => Some(MOUSE_BUTTON_FORWARD),
        _ => None,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeMappingButton(
    _env: JNIEnv,
    _class: JClass,
    token: jlong,
    button: jint,
    down: jboolean,
    relative: jboolean,
    x: jint,
    y: jint,
    modifiers: jint,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let (Some(session), Some(button)) = (controls_for(token), mouse_button(button)) else {
            return;
        };
        let alt = modifiers & 1 != 0;
        let ctrl = modifiers & 2 != 0;
        let shift = modifiers & 4 != 0;
        let command = modifiers & 8 != 0;
        let (x, y) = if relative != 0 { (0, 0) } else { (x, y) };
        let kind = if down != 0 { MOUSE_TYPE_DOWN } else { MOUSE_TYPE_UP };
        session.send_mouse((button << 3) | kind, x, y, alt, ctrl, shift, command);
    }))
    .unwrap_or(())
}

fn supports_extension(peer: &PeerInfo, key: &str) -> bool {
    serde_json::from_str::<serde_json::Value>(&peer.platform_additions)
        .ok()
        .and_then(|options| options[key].as_u64())
        == Some(1)
}

fn supports_tablet_touch(peer: &PeerInfo) -> bool {
    supports_extension(peer, "uu_tablet_touch")
}

pub(crate) fn receive_cursor_visibility(sink: &UiSink, visible: bool) {
    sink.event(&json!({"name": "cursor_visibility", "visible": visible}).to_string());
}

pub(crate) fn receive_gamepad_rumble(sink: &UiSink, strength: u32) {
    sink.event(&json!({"name": "gamepad_rumble", "strength": strength.min(255)}).to_string());
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeTabletTouch(
    env: JNIEnv,
    _class: JClass,
    token: jlong,
    contacts: JIntArray,
    count: jint,
    origin_x: jint,
    origin_y: jint,
    cancelled: jboolean,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let session = if cancelled != 0 { session_for(token) } else { controls_for(token) };
        let Some(session) = session else { return };
        if !(0..=10).contains(&count)
            || !session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.as_ref().map_or(false, supports_tablet_touch)
        {
            return;
        }
        let mut frame = UuTabletFrame::new();
        frame.cancelled = cancelled != 0;
        if !frame.cancelled && count > 0 {
            let mut values = [0; 30];
            let values = &mut values[..count as usize * 3];
            if env.get_int_array_region(&contacts, 0, values).is_err() {
                return;
            }
            for contact in values.chunks_exact(3) {
                frame.contacts.push(UuTabletContact {
                    id: contact[0] as u32,
                    x: contact[1].saturating_add(origin_x),
                    y: contact[2].saturating_add(origin_y),
                    ..Default::default()
                });
            }
        }
        let mut touch = TouchEvent::new();
        touch.set_uu_tablet_frame(frame);
        let mut pointer = PointerDeviceEvent::new();
        pointer.set_touch_event(touch);
        crate::client::send_pointer_device_event(pointer, false, false, false, false, &*session);
    }))
    .unwrap_or(())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeKey(
    mut env: JNIEnv,
    _class: JClass,
    token: jlong,
    key: JString,
    mode: jint,
    modifiers: jint,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = session_for(token) else { return; };
        if !keyboard_allowed(&session) {
            if let Some(sink) = session.ui_handler.sink.as_ref().filter(|sink| sink.tracing_keys()) {
                sink.event(&json!({"name": "input_key_blocked"}).to_string());
            }
            return;
        }
        if !(0..=2).contains(&mode) {
            return;
        }
        let Ok(key) = java_string(&mut env, &key) else { return; };
        let control_key = match key.as_str() {
            "CTRL_ALT_DEL" if mode == 2 => {
                session.ctrl_alt_del();
                return;
            }
            "LOCK_SCREEN" if mode == 2 => {
                session.lock_screen();
                return;
            }
            "VK_NUMLOCK" => Some(ControlKey::NumLock),
            "VK_NUMPAD_ENTER" => Some(ControlKey::NumpadEnter),
            _ => None,
        };
        let alt = modifiers & 1 != 0;
        let ctrl = modifiers & 2 != 0;
        let shift = modifiers & 4 != 0;
        let command = modifiers & 8 != 0;
        if let Some(control_key) = control_key {
            let mut event = KeyEvent::new();
            event.set_control_key(control_key);
            event.mode = KeyboardMode::Legacy.into();
            event.down = mode == 1;
            event.press = mode == 2;
            crate::keyboard::client::legacy_modifiers(&mut event, alt, ctrl, shift, command);
            session.send_key_event(&event);
        } else {
            session.input_key(&key, mode != 0, mode == 2, alt, ctrl, shift, command);
        }
    }))
    .unwrap_or(())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeSetKeyTracing(
    _env: JNIEnv,
    _class: JClass,
    token: jlong,
    enabled: jboolean,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = session_for(token) else { return 0; };
        let Some(sink) = &session.ui_handler.sink else { return 0; };
        sink.0.trace_keys.store(enabled != 0, Ordering::Relaxed);
        1
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeSetVoiceCapture(
    env: JNIEnv,
    class: JClass,
    token: jlong,
    enabled: jboolean,
) {
    catch_unwind(AssertUnwindSafe(|| {
        if session_for(token).is_none() {
            return;
        }
        if let Ok(name) = env.new_string("audio") {
            scrap::android::ffi::Java_ffi_FFI_setFrameRawEnable(env, class, name, enabled);
        }
    }))
    .unwrap_or(())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeVoiceFrame(
    env: JNIEnv,
    class: JClass,
    token: jlong,
    buffer: JObject,
) {
    catch_unwind(AssertUnwindSafe(|| {
        if session_for(token).is_some() {
            scrap::android::ffi::Java_ffi_FFI_onAudioFrameUpdate(env, class, buffer);
        }
    }))
    .unwrap_or(())
}

// RustDesk 自定义画质按 0.02 倍基准码率步进，服务端最高接受 40 倍。
const PICTURE_MIN_QUALITY: i32 = 10;
const PICTURE_MAX_QUALITY: i32 = 2000;
const PICTURE_MODE: &str = "uu-picture-mode";
const PICTURE_PRESET: &str = "uu-picture-preset";
const PICTURE_BITRATE: &str = "uu-picture-bitrate-kbps";

#[derive(Clone, Default, PartialEq)]
struct PictureFormat {
    width: u32,
    height: u32,
    codec: String,
}

impl PictureFormat {
    fn bitrate(&self, quality: i32) -> Option<i32> {
        if self.width == 0 || self.height == 0 || self.width.checked_mul(self.height).is_none() {
            return None;
        }
        let codec = self.codec.to_ascii_lowercase().replace('.', "");
        if !matches!(codec.as_str(), "vp8" | "vp9" | "av1" | "h264" | "h265") {
            return None;
        }
        // 此客户端的安卓屏幕缩放系数不适用于远端桌面。
        let base = scrap::codec::base_bitrate(self.width, self.height)
            / u32::from(scrap::Display::fix_quality().max(1));
        let base = base as f64 * quality as f64 * 0.02;
        let factor = match codec.as_str() {
            "h264" => 1.0,
            "h265" => 0.5,
            _ => 0.0,
        };
        // 和桌面 HwRamEncoder、VPx、AV1 的目标码率公式保持一致。
        let rate = if base > 2000.0 {
            base * (1.0 + factor / (1.0 + (base - 2000.0) * 0.001))
        } else {
            base * (1.0 + factor)
        };
        Some((rate as i32).max(1))
    }

    fn quality(&self, bitrate: i32) -> Option<i32> {
        self.bitrate(PICTURE_MIN_QUALITY)?;
        let (mut lower, mut upper) = (PICTURE_MIN_QUALITY, PICTURE_MAX_QUALITY);
        while lower < upper {
            let mid = (lower + upper + 1) / 2;
            if self.bitrate(mid)? <= bitrate {
                lower = mid;
            } else {
                upper = mid - 1;
            }
        }
        Some(lower)
    }
}

fn picture_format(session: &AndroidSession) -> PictureFormat {
    session.ui_handler.sink.as_ref()
        .map(|sink| sink.0.picture_format.lock().unwrap_or_else(|e| e.into_inner()).clone())
        .unwrap_or_default()
}

fn picture_max_fps(session: &AndroidSession) -> i32 {
    session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.as_ref()
        .and_then(|peer| serde_json::from_str::<serde_json::Value>(&peer.platform_additions).ok())
        .and_then(|options| options["uu_max_fps"].as_i64())
        .map(|fps| fps.clamp(1, 144) as i32)
        .unwrap_or(120)
}

fn picture_fps(session: &AndroidSession) -> i32 {
    session.get_option("custom-fps".to_owned()).parse::<i32>().unwrap_or(30)
        .clamp(1, picture_max_fps(session))
}

fn picture_custom(session: &AndroidSession) -> bool {
    let mode = session.get_option(PICTURE_MODE.to_owned());
    mode == "custom" || (mode.is_empty() && session.get_image_quality() == "custom")
}

fn picture_preset(session: &AndroidSession) -> String {
    let preset = session.get_option(PICTURE_PRESET.to_owned());
    if matches!(preset.as_str(), "auto" | "hd" | "ultra" | "original") {
        return preset;
    }
    match session.get_image_quality().as_str() {
        "low" => "hd",
        "best" => "ultra",
        _ => "auto",
    }.to_owned()
}

fn picture_bitrate_supported(session: &AndroidSession, format: &PictureFormat) -> bool {
    // 安卓被控端可能另外缩小采集画面，无法从桌面公式推算其目标码率。
    session.peer_platform() != "Android" && format.bitrate(PICTURE_MAX_QUALITY).is_some()
}

fn picture_settings(session: &AndroidSession) -> serde_json::Value {
    let format = picture_format(session);
    let min = format.bitrate(PICTURE_MIN_QUALITY).unwrap_or_default();
    let max = format.bitrate(PICTURE_MAX_QUALITY).unwrap_or_default();
    let quality = session.get_custom_image_quality().first().copied().unwrap_or(50)
        .clamp(PICTURE_MIN_QUALITY, PICTURE_MAX_QUALITY);
    let bitrate = session.get_option(PICTURE_BITRATE.to_owned()).parse::<i32>().ok()
        .or_else(|| format.bitrate(quality)).unwrap_or(min).clamp(min, max);
    json!({
        "supported": true,
        "fps": picture_fps(session),
        "max_fps": picture_max_fps(session),
        "custom": picture_custom(session),
        "preset": picture_preset(session),
        "bitrate_supported": picture_bitrate_supported(session, &format),
        "bitrate_hint": if session.peer_platform() == "Android" {
            "此设备暂不支持自定义目标码率"
        } else {
            "画面就绪后可调整自定义码率"
        },
        "min_bitrate_kbps": min,
        "max_bitrate_kbps": max,
        "bitrate_kbps": bitrate,
    })
}

fn apply_picture_preset(session: &AndroidSession, preset: &str) {
    match preset {
        "auto" => session.save_image_quality("balanced".to_owned()),
        "hd" => session.save_custom_image_quality(50),
        "ultra" => session.save_custom_image_quality(100),
        "original" => session.save_custom_image_quality(PICTURE_MAX_QUALITY),
        _ => return,
    }
    session.set_option(PICTURE_MODE.to_owned(), "preset".to_owned());
    session.set_option(PICTURE_PRESET.to_owned(), preset.to_owned());
    // 上游切回预设会重置到 30 帧，重新发送用户独立选择的帧率。
    session.set_custom_fps(picture_fps(session));
}

fn apply_picture_bitrate(session: &AndroidSession, bitrate: Option<i32>) {
    let format = picture_format(session);
    if !picture_bitrate_supported(session, &format) {
        return;
    }
    let (Some(min), Some(max)) = (format.bitrate(PICTURE_MIN_QUALITY), format.bitrate(PICTURE_MAX_QUALITY)) else {
        return;
    };
    let current = session.get_custom_image_quality().first().copied().unwrap_or(50)
        .clamp(PICTURE_MIN_QUALITY, PICTURE_MAX_QUALITY);
    let requested = bitrate
        .or_else(|| session.get_option(PICTURE_BITRATE.to_owned()).parse::<i32>().ok())
        .unwrap_or_else(|| format.bitrate(current).unwrap_or(min));
    let bitrate = requested.clamp(min, max);
    if let Some(quality) = format.quality(bitrate) {
        session.save_custom_image_quality(quality);
        session.set_option(PICTURE_MODE.to_owned(), "custom".to_owned());
        // 保留用户的目标，切换分辨率或编码器后重新换算，避免滑杆变成画质百分比。
        session.set_option(PICTURE_BITRATE.to_owned(), requested.to_string());
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeSettings(
    env: JNIEnv,
    _class: JClass,
    token: jlong,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = session_for(token) else {
            return ptr::null_mut();
        };
        let (vp8, av1, h264, h265) = session.alternative_codecs();
        let value = json!({
            "codec": session.get_option("codec-preference".to_owned()),
            "vp8": vp8, "av1": av1, "h264": h264, "h265": h265,
            "view_only": session.get_toggle_option("view-only".to_owned()),
            "quality": session.get_image_quality(),
            "picture": picture_settings(&session),
            "bitrate": session.get_custom_image_quality().first().copied().unwrap_or(50),
            "fps": session.get_option("custom-fps".to_owned()).parse::<i32>().unwrap_or(30),
            "audio": !session.get_toggle_option("disable-audio".to_owned()),
            "clipboard": !session.get_toggle_option("disable-clipboard".to_owned()),
            "lock_after": session.get_toggle_option("lock-after-session-end".to_owned()),
            "privacy": session.get_toggle_option("privacy-mode".to_owned()),
            "windows_login": session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.as_ref().is_some_and(supports_windows_login),
        });
        env.new_string(value.to_string())
            .map(JString::into_raw)
            .unwrap_or(ptr::null_mut())
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeLocalId(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let id = config::Config::get_id();
        env.new_string(id)
            .map(JString::into_raw)
            .unwrap_or(ptr::null_mut())
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_uurustdesk_NativeSession_nativeCommand(
    mut env: JNIEnv,
    _class: JClass,
    token: jlong,
    command: JString,
    value: JString,
    first: jint,
    second: jint,
    third: jint,
) {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(session) = session_for(token) else {
            return;
        };
        let (Ok(command), Ok(value)) = (java_string(&mut env, &command), java_string(&mut env, &value)) else {
            return;
        };
        if session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.is_none() {
            return;
        }
        match command.as_str() {
            "picture_format" if first > 0 && second > 0 => {
                let Some(sink) = &session.ui_handler.sink else { return; };
                let format = PictureFormat { width: first as u32, height: second as u32, codec: value };
                let changed = {
                    let mut current = sink.0.picture_format.lock().unwrap_or_else(|e| e.into_inner());
                    if *current == format { false } else { *current = format; true }
                };
                if changed {
                    if picture_custom(&session) {
                        apply_picture_bitrate(&session, None);
                    }
                    session.set_custom_fps(picture_fps(&session));
                }
            }
            "picture_fps" if (1..=picture_max_fps(&session)).contains(&first) => {
                session.set_custom_fps(first);
            }
            "picture_preset" => apply_picture_preset(&session, &value),
            "picture_mode" if value == "custom" => apply_picture_bitrate(&session, None),
            "picture_mode" if value == "preset" => {
                let preset = picture_preset(&session);
                apply_picture_preset(&session, &preset);
            }
            "picture_bitrate" if first > 0 => apply_picture_bitrate(&session, Some(first)),
            "quality" if matches!(value.as_str(), "low" | "balanced" | "best") => {
                session.save_image_quality(value);
            }
            "custom_quality" if (10..=100).contains(&first) && (5..=120).contains(&second) => {
                session.save_custom_image_quality(first);
                session.set_custom_fps(second);
            }
            "fps" if (5..=120).contains(&first) => {
                if session.get_image_quality() != "custom" {
                    let quality = session.get_custom_image_quality().first().copied().unwrap_or(50);
                    session.save_custom_image_quality(quality);
                }
                session.set_custom_fps(first);
            }
            "codec" => {
                let (vp8, av1, h264, h265) = session.alternative_codecs();
                let supported = match value.as_str() {
                    "auto" | "vp9" => true,
                    "vp8" => vp8,
                    "av1" => av1,
                    "h264" => h264,
                    "h265" => h265,
                    _ => false,
                };
                if supported {
                    session.set_option("codec-preference".to_owned(), value);
                    session.update_supported_decodings();
                }
            }
            "resolution" if controls_for(token).is_some() && first >= 0 && second > 0 && third > 0 => {
                session.change_resolution(first, second, third);
            }
            "refresh" if first >= 0 => session.refresh_video(first),
            "audio" => session.toggle_option("disable-audio".to_owned()),
            "voice_start" => session.request_voice_call(),
            "voice_stop" => session.close_voice_call(),
            "clipboard" if controls_for(token).is_some() => {
                session.set_option("uu-clipboard-set".to_owned(), "Y".to_owned());
                session.toggle_option("disable-clipboard".to_owned());
            }
            "view_only" if *session.server_keyboard_enabled.read().unwrap_or_else(|e| e.into_inner()) => {
                session.toggle_option("view-only".to_owned());
            }
            "lock_after" if controls_for(token).is_some() => session.toggle_option("lock-after-session-end".to_owned()),
            "privacy" if controls_for(token).is_some() && session.is_privacy_mode_supported() => {
                let enabled = session.get_toggle_option("privacy-mode".to_owned());
                let implementation = session.get_option("privacy-mode-impl-key".to_owned());
                session.toggle_privacy_mode(implementation, !enabled);
            }
            "restart" if controls_for(token).is_some() => {
                if let Some(sink) = session.ui_handler.android_cancel_sink() {
                    sink.0.reconnect_after_restart.store(true, Ordering::Release);
                }
                session.restart_remote_device();
            }
            "key_mapping_gamepad" | "key_mapping_gamepad_reset" => {
                let disconnect = command == "key_mapping_gamepad_reset";
                if !disconnect && controls_for(token).is_none() {
                    return;
                }
                if !session.lc.read().unwrap_or_else(|e| e.into_inner()).peer_info.as_ref()
                    .is_some_and(|peer| supports_extension(peer, "uu_virtual_gamepad"))
                {
                    return;
                }
                let mut message = Message::new();
                message.set_uu_gamepad_state(UuGamepadState {
                    digital: first as u32,
                    left: second as u32,
                    right: third as u32,
                    disconnect,
                    ..Default::default()
                });
                session.send(Data::Message(message));
            }
            "clipboard_text" if session.is_text_clipboard_required() && value.len() <= 256 * 1024 => {
                let mut message = Message::new();
                message.set_clipboard(Clipboard { content: value.into_bytes().into(), ..Default::default() });
                session.send(Data::Message(message));
            }
            _ => {}
        }
    }))
    .unwrap_or(())
}

// 安卓精简核心通过当前会话传递文本剪贴板，不需要 Flutter 的剪贴板管理对象。
pub(crate) fn receive_clipboard(sink: &UiSink, clipboards: &[Clipboard]) {
    let Some(clip) = clipboards.iter().find(|clip| clip.format.enum_value() == Ok(ClipboardFormat::Text)) else {
        return;
    };
    let bytes = if clip.compress {
        hbb_common::compress::decompress(&clip.content)
    } else {
        clip.content.to_vec()
    };
    if bytes.len() <= 256 * 1024 {
        if let Ok(text) = String::from_utf8(bytes) {
            sink.event(&json!({"name": "clipboard_text", "text": text}).to_string());
        }
    }
}

impl AndroidUi {
    fn event(&self, value: serde_json::Value) {
        if let Some(sink) = self.sink.as_ref().filter(|sink| !sink.cancelled()) {
            sink.event(&value.to_string());
        }
    }

    fn resolutions(resolutions: &[Resolution]) -> serde_json::Value {
        json!(resolutions.iter().filter(|mode| mode.width > 0 && mode.height > 0)
            .map(|mode| [mode.width, mode.height]).collect::<Vec<_>>())
    }

    fn displays(displays: &[DisplayInfo]) -> String {
        serde_json::Value::Array(displays.iter().map(|display| json!({
            "x": display.x, "y": display.y, "width": display.width,
            "height": display.height, "cursor_embedded": i32::from(display.cursor_embedded),
        })).collect()).to_string()
    }
}

impl InvokeUiSession for AndroidUi {
    fn android_cancel_sink(&self) -> Option<UiSink> {
        self.sink.clone()
    }

    fn set_cursor_data(&self, cursor: CursorData) {
        if cursor.width < 1 || cursor.width > 512 || cursor.height < 1 || cursor.height > 512
            || cursor.colors.len() != cursor.width as usize * cursor.height as usize * 4
        {
            return;
        }
        self.event(json!({
            "name": "cursor_data", "id": cursor.id.to_string(),
            "width": cursor.width, "height": cursor.height,
            "hot_x": cursor.hotx, "hot_y": cursor.hoty,
            "rgba": base64::encode(cursor.colors.as_ref(), base64::Variant::Original),
        }));
    }

    fn set_cursor_id(&self, id: String) {
        self.event(json!({"name": "cursor_id", "id": id}));
    }

    fn set_cursor_position(&self, cursor: CursorPosition) {
        self.event(json!({"name": "cursor_position", "x": cursor.x, "y": cursor.y}));
    }

    fn switch_display(&self, display: &SwitchDisplay) {
        self.event(json!({"name": "switch_display", "display": display.display,
            "x": display.x, "y": display.y, "cursor_embedded": i32::from(display.cursor_embedded),
            "width": display.width, "height": display.height,
            "resolutions": Self::resolutions(&display.resolutions.resolutions)}));
    }

    fn set_peer_info(&self, peer: &PeerInfo) {
        if let Some(sink) = &self.sink {
            // 重连后等待首帧确认分辨率，再恢复目标码率与帧率。
            *sink.0.picture_format.lock().unwrap_or_else(|e| e.into_inner()) = PictureFormat::default();
            if sink.0.reconnect_after_restart.swap(false, Ordering::AcqRel) {
                if let Some(session) = session_for(sink.0.token) {
                    session.lc.write().unwrap_or_else(|e| e.into_inner()).clear_restarting_remote_device();
                }
            }
        }
        self.event(
            json!({"name": "peer_info", "current_display": peer.current_display,
                "platform": &peer.platform, "version": &peer.version,
            "displays": Self::displays(&peer.displays),
            "privacy_supported": peer.features.privacy_mode,
            "tablet_touch_supported": supports_tablet_touch(peer),
            "cursor_state_supported": supports_extension(peer, "uu_cursor_state"),
            "virtual_gamepad_supported": supports_extension(peer, "uu_virtual_gamepad"),
            "resolutions": Self::resolutions(&peer.resolutions.resolutions)}),
        );
    }

    fn set_displays(&self, displays: &Vec<DisplayInfo>) {
        self.event(json!({"name": "sync_peer_info", "displays": Self::displays(displays)}));
    }

    fn set_permission(&self, name: &str, value: bool) {
        self.event(json!({"name": "permission", (name): value}));
    }

    fn set_connection_type(&self, secure: bool, direct: bool, stream: &str) {
        if let Some(sink) = &self.sink {
            sink.0.secure.store(secure, Ordering::Release);
        }
        self.event(
            json!({"name": "connection_ready", "secure": secure, "direct": direct,
            "stream_type": stream}),
        );
    }

    fn on_rgba(&self, display: usize, pixels: &mut scrap::ImageRgb) {
        if let Some(sink) = &self.sink {
            sink.frame(display, pixels);
        }
    }

    fn msgbox(&self, kind: &str, title: &str, text: &str, link: &str, retry: bool) {
        if kind == "error" && self.sink.as_ref().is_some_and(|sink| {
            sink.0.reconnect_after_restart.load(Ordering::Acquire)
        }) {
            return;
        }
        self.event(
            json!({"name": "msgbox", "type": kind, "title": title, "text": text,
            "link": link, "hasRetry": retry}),
        );
    }

    fn cancel_msgbox(&self, tag: &str) {
        self.event(json!({"name": "cancel_msgbox", "tag": tag}));
    }

    fn set_multiple_windows_session(&self, sessions: Vec<WindowsSession>) {
        let windows = serde_json::Value::Array(
            sessions
                .iter()
                .map(|session| json!({"sid": session.sid, "name": session.name}))
                .collect(),
        );
        self.event(json!({"name": "set_multiple_windows_session", "windows_sessions": windows.to_string()}));
    }

    // 首版只显示桌面和发送输入，保留 RustDesk 会话接口中其余通知的空实现。
    fn set_display(&self, _x: i32, _y: i32, _w: i32, _h: i32, _embedded: bool, _scale: f64) {}
    fn set_platform_additions(&self, _data: &str) {}
    fn on_connected(&self, _kind: ConnType) {}
    fn update_privacy_mode(&self) {
        self.event(json!({"name": "session_settings"}));
    }
    fn close_success(&self) {}
    fn update_quality_status(&self, status: QualityStatus) {
        self.event(json!({"name": "quality_status", "speed": status.speed,
            "fps": status.fps, "delay": status.delay, "target_bitrate": status.target_bitrate,
            "codec": status.codec_format.map(|codec| format!("{codec:?}")), "chroma": status.chroma}));
    }
    fn set_fingerprint(&self, _fingerprint: String) {}
    fn job_error(&self, _id: i32, _error: String, _file: i32) {}
    fn job_done(&self, _id: i32, _file: i32) {}
    fn clear_all_jobs(&self) {}
    fn new_message(&self, _message: String) {}
    fn update_transfer_list(&self) {}
    fn load_last_job(&self, _count: i32, _job: &str, _auto_start: bool) {}
    fn update_folder_files(
        &self,
        _id: i32,
        _entries: &Vec<FileEntry>,
        _path: String,
        _local: bool,
        _only_count: bool,
    ) {
    }
    fn confirm_delete_files(&self, _id: i32, _index: i32, _name: String) {}
    fn override_file_confirm(
        &self,
        _id: i32,
        _index: i32,
        _target: String,
        _upload: bool,
        _identical: bool,
    ) {
    }
    fn update_block_input_state(&self, _blocked: bool) {}
    fn job_progress(&self, _id: i32, _file: i32, _speed: f64, _done: f64) {}
    fn adapt_size(&self) {}
    fn clipboard(&self, _content: String) {}
    fn switch_back(&self, _id: &str) {}
    fn portable_service_running(&self, _running: bool) {}
    fn on_voice_call_started(&self) {
        self.event(json!({"name": "voice_status", "status": "started"}));
    }
    fn on_voice_call_closed(&self, _reason: &str) {
        self.event(json!({"name": "voice_status", "status": "closed"}));
    }
    fn on_voice_call_waiting(&self) {
        self.event(json!({"name": "voice_status", "status": "waiting"}));
    }
    fn on_voice_call_incoming(&self) {}
    fn get_rgba(&self, _display: usize) -> *const u8 {
        ptr::null()
    }
    fn next_rgba(&self, _display: usize) {}
    fn set_current_display(&self, _display: i32) {}
    fn update_record_status(&self, _recording: bool) {}
    fn printer_request(&self, _id: i32, _path: String) {}
    fn handle_screenshot_resp(&self, _id: String, _message: String) {}
    fn handle_terminal_response(&self, _response: TerminalResponse) {}
}
