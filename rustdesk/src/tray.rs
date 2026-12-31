use crate::client::translate;
#[cfg(windows)]
use crate::ipc::Data;
#[cfg(windows)]
use hbb_common::tokio;
use hbb_common::{allow_err, log};
use base::config::keys;
#[cfg(windows)]
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
#[cfg(windows)]
use std::time::Duration;

pub fn start_tray() {
    if crate::ui_interface::get_builtin_option(keys::OPTION_HIDE_TRAY) == "Y" {
        #[cfg(not(target_os = "macos"))]
        {
            return;
        }
    }

    #[cfg(target_os = "linux")]
    crate::server::check_zombie();

    allow_err!(make_tray());
}

fn make_tray() -> hbb_common::ResultType<()> {
    // https://github.com/tauri-apps/tray-icon/blob/dev/examples/tao.rs
    use hbb_common::anyhow::Context;
    use tao::event_loop::{ControlFlow, EventLoopBuilder};
    use tray_icon::{
        menu::{Menu, MenuEvent, MenuItem},
        TrayIcon, TrayIconBuilder, TrayIconEvent as TrayEvent,
    };

    // Duplicated tray icons kept piling up through the blind spots of
    // `check_process("--tray", ..)`. https://github.com/rustdesk/rustdesk/issues/15689
    #[cfg(windows)]
    if !crate::platform::windows::try_lock_tray_single_instance() {
        log::info!("Another tray process is already running in this session, exit");
        return Ok(());
    }

    let icon;
    #[cfg(target_os = "macos")]
    {
        icon = include_bytes!("../res/mac-tray-dark-x2.png"); // use as template, so color is not important
    }
    #[cfg(not(target_os = "macos"))]
    {
        icon = include_bytes!("../res/tray-icon.ico");
    }

    let (icon_rgba, icon_width, icon_height) = {
        let image = load_icon_from_asset()
            .unwrap_or(image::load_from_memory(icon).context("Failed to open icon path")?)
            .into_rgba8();
        let (width, height) = image.dimensions();
        let rgba = image.into_raw();
        (rgba, width, height)
    };
    let icon = tray_icon::Icon::from_rgba(icon_rgba, icon_width, icon_height)
        .context("Failed to open icon")?;

    #[cfg_attr(not(target_os = "macos"), allow(unused_mut))]
    let mut event_loop = EventLoopBuilder::new().build();

    let tray_menu = Menu::new();
    #[cfg(windows)]
    let is_service_mode = crate::platform::is_self_service_running()
        && crate::platform::is_cur_exe_the_installed();
    #[cfg(target_os = "linux")]
    let is_service_mode = crate::check_process("--server", false);
    #[cfg(target_os = "macos")]
    let is_service_mode = crate::platform::is_installed_daemon(false);

    let quit_i = MenuItem::new(translate("Quit".to_owned()), true, None);
    let open_i = MenuItem::new(translate("Open".to_owned()), true, None);
    tray_menu.append_items(&[&open_i, &quit_i]).ok();
    let tooltip = |count: usize| {
        if count == 0 {
            format!(
                "{} {}",
                crate::get_app_name(),
                translate("Service is running".to_owned()),
            )
        } else {
            format!(
                "{} - {}\n{}",
                crate::get_app_name(),
                translate("Ready".to_owned()),
                translate("{".to_string() + &format!("{count}") + "} sessions"),
            )
        }
    };
    let mut _tray_icon: Arc<Mutex<Option<TrayIcon>>> = Default::default();

    let menu_channel = MenuEvent::receiver();
    let tray_channel = TrayEvent::receiver();
    #[cfg(windows)]
    let (ipc_sender, ipc_receiver) = std::sync::mpsc::channel::<Data>();
    #[cfg(windows)]
    let should_exit = Arc::new(AtomicBool::new(false));

    let open_func = move || {
        if cfg!(not(feature = "flutter")) {
            crate::run_me::<&str>(vec![]).ok();
            return;
        }
        #[cfg(target_os = "macos")]
        crate::platform::macos::handle_application_should_open_untitled_file();
        #[cfg(target_os = "windows")]
        {
            // Do not use "start uni link" way, it may not work on some Windows, and pop out error
            // dialog, I found on one user's desktop, but no idea why, Windows is shit.
            // Use `run_me` instead.
            // `allow_multiple_instances` in `flutter/windows/runner/main.cpp` allows only one instance without args.
            crate::run_me::<&str>(vec![]).ok();
        }
        #[cfg(target_os = "linux")]
        {
            // Do not use "xdg-open", it won't read the config.
            if crate::dbus::invoke_new_connection(crate::get_uri_prefix()).is_err() {
                if let Ok(task) = crate::run_me::<&str>(vec![]) {
                    crate::server::CHILD_PROCESS.lock().unwrap().push(task);
                }
            }
        }
    };

    #[cfg(windows)]
    {
        let should_exit = should_exit.clone();
        std::thread::spawn(move || {
            start_query_session_count(ipc_sender.clone(), is_service_mode, should_exit);
        });
    }
    #[cfg(windows)]
    let mut last_click = std::time::Instant::now();
    #[cfg(target_os = "macos")]
    {
        use tao::platform::macos::EventLoopExtMacOS;
        event_loop.set_activation_policy(tao::platform::macos::ActivationPolicy::Accessory);
    }
    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::WaitUntil(
            std::time::Instant::now() + std::time::Duration::from_millis(100),
        );

        if let tao::event::Event::NewEvents(tao::event::StartCause::Init) = event {
            // for fixing https://github.com/rustdesk/rustdesk/discussions/10210#discussioncomment-14600745
            // so we start tray, but not to show it
            if crate::ui_interface::get_builtin_option(keys::OPTION_HIDE_TRAY) == "Y" {
                return;
            }
            // We create the icon once the event loop is actually running
            // to prevent issues like https://github.com/tauri-apps/tray-icon/issues/90
            let mut builder = TrayIconBuilder::new()
                .with_id(crate::get_app_name().to_lowercase())
                .with_menu(Box::new(tray_menu.clone()))
                .with_tooltip(tooltip(0))
                .with_icon(icon.clone());
            #[cfg(target_os = "macos")]
            {
                builder = builder.with_icon_as_template(true);
            }
            #[cfg(target_os = "windows")]
            {
                // Required since tray-icon 0.17
                // Fixes #15215, #15222, #15410
                builder = builder.with_menu_on_left_click(false);
            }
            let tray = builder.build();
            match tray {
                Ok(tray) => _tray_icon = Arc::new(Mutex::new(Some(tray))),
                Err(err) => {
                    log::error!("Failed to create tray icon: {}", err);
                }
            };

            // We have to request a redraw here to have the icon actually show up.
            // Tao only exposes a redraw method on the Window so we use core-foundation directly.
            #[cfg(target_os = "macos")]
            unsafe {
                use core_foundation::runloop::{CFRunLoopGetMain, CFRunLoopWakeUp};

                let rl = CFRunLoopGetMain();
                CFRunLoopWakeUp(rl);
            }
        }

        if let Ok(event) = menu_channel.try_recv() {
            if event.id == quit_i.id() {
                // Hide first: `uninstall_service()` or ControlFlow::Exit ends this process
                // without running the tray icon destructor.
                #[cfg(windows)]
                let _ = _tray_icon
                    .lock()
                    .unwrap()
                    .as_mut()
                    .map(|t| t.set_visible(false));
                if is_service_mode {
                    if !crate::platform::uninstall_service(false, false) {
                        *control_flow = ControlFlow::Exit;
                    }
                    // Still alive, so stopping the service failed or was cancelled
                    // in the UAC prompt. Show the icon again.
                    #[cfg(windows)]
                    let _ = _tray_icon
                        .lock()
                        .unwrap()
                        .as_mut()
                        .map(|t| t.set_visible(true));
                } else {
                    #[cfg(windows)]
                    quit_portable_from_tray();
                    *control_flow = ControlFlow::Exit;
                }
            } else if event.id == open_i.id() {
                open_func();
            }
        }

        if let Ok(_event) = tray_channel.try_recv() {
            #[cfg(target_os = "windows")]
            match _event {
                TrayEvent::Click {
                    button,
                    button_state,
                    ..
                } => {
                    if button == tray_icon::MouseButton::Left
                        && button_state == tray_icon::MouseButtonState::Up
                    {
                        if last_click.elapsed() < std::time::Duration::from_secs(1) {
                            return;
                        }
                        open_func();
                        last_click = std::time::Instant::now();
                    }
                }
                _ => {}
            }
        }

        #[cfg(windows)]
        if should_exit.load(Ordering::Relaxed) {
            if let Ok(mut guard) = _tray_icon.lock() {
                if let Some(t) = guard.as_mut() {
                    let _ = t.set_visible(false);
                }
            }
            *control_flow = ControlFlow::Exit;
        }

        #[cfg(windows)]
        if let Ok(data) = ipc_receiver.try_recv() {
            match data {
                Data::ControlledSessionCount(count) => {
                    _tray_icon
                        .lock()
                        .unwrap()
                        .as_mut()
                        .map(|t| t.set_tooltip(Some(tooltip(count))));
                }
                _ => {}
            }
        }
    });
}

#[cfg(windows)]
fn normalize_exe_path(path: &std::path::Path) -> String {
    let resolved = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    let text = resolved.to_string_lossy().replace('/', "\\");
    let stripped = text.strip_prefix(r"\\?\").unwrap_or(&text);
    stripped.to_ascii_lowercase()
}

#[cfg(windows)]
fn running_same_exe_pids() -> Vec<u32> {
    let Ok(current_exe) = std::env::current_exe() else {
        return Vec::new();
    };
    let target = normalize_exe_path(&current_exe);
    let mut sys = hbb_common::sysinfo::System::new();
    sys.refresh_processes();
    let my_pid = std::process::id();
    let mut pids: Vec<u32> = sys
        .processes()
        .iter()
        .filter_map(|(pid, process)| {
            let pid = pid.as_u32();
            if pid == my_pid {
                return None;
            }
            let exe = process.exe();
            let matches = if !exe.as_os_str().is_empty() {
                normalize_exe_path(exe) == target
            } else {
                crate::platform::windows::get_process_executable_path(pid)
                    .map(|path| normalize_exe_path(&path) == target)
                    .unwrap_or(false)
            };
            if matches {
                Some(pid)
            } else {
                None
            }
        })
        .collect();
    pids.sort_unstable();
    pids.dedup();
    pids
}

#[cfg(windows)]
fn taskkill_pid(pid: u32, force: bool) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x08000000;
    let mut cmd = std::process::Command::new("taskkill");
    cmd.creation_flags(CREATE_NO_WINDOW);
    if force {
        cmd.arg("/F");
    }
    cmd.arg("/PID").arg(pid.to_string());
    match cmd.status() {
        Ok(status) if status.success() => {}
        Ok(status) => log::warn!(
            "taskkill pid {} (force={}) exited with {}",
            pid,
            force,
            status
        ),
        Err(err) => log::warn!("failed to run taskkill for pid {}: {}", pid, err),
    }
}

#[cfg(windows)]
fn send_close_to_main_ipc() -> bool {
    std::thread::spawn(|| {
        #[tokio::main(flavor = "current_thread")]
        async fn run() -> bool {
            hbb_common::timeout(2000, async {
                let Ok(mut conn) = crate::ipc::connect(1000, "").await else {
                    return false;
                };
                conn.send(&Data::Close).await.is_ok()
            })
            .await
            .unwrap_or(false)
        }
        run()
    })
    .join()
    .unwrap_or(false)
}

#[cfg(windows)]
fn quit_portable_from_tray() {
    let close_sent = send_close_to_main_ipc();
    log::info!(
        "Tray quit requested, sent IPC close to main process: {}",
        close_sent
    );

    // Main GUI exits via std::process::exit on Data::Close, running its atexit
    // headless_shutdown_hook (restores physical topology, unplugs virtual display);
    // --portable-service then exits on IPC disconnect. Give both time to finish.
    let deadline = std::time::Instant::now() + Duration::from_secs(8);
    loop {
        if running_same_exe_pids().is_empty() {
            return;
        }
        if std::time::Instant::now() >= deadline {
            break;
        }
        std::thread::sleep(Duration::from_millis(250));
    }

    // Never match by image name: restrict to processes running the exact same
    // executable path as this tray instance, re-validated before /F so a reused
    // PID cannot hit an unrelated process.
    for pid in running_same_exe_pids() {
        taskkill_pid(pid, false);
    }
    std::thread::sleep(Duration::from_secs(2));
    for pid in running_same_exe_pids() {
        taskkill_pid(pid, true);
    }
}

#[cfg(any(windows, test))]
const TRAY_IPC_FAILURE_LIMIT: u32 = 15;

#[cfg(any(windows, test))]
fn should_exit_portable_tray(consecutive_failures: u32, is_service_mode: bool) -> bool {
    !is_service_mode && consecutive_failures >= TRAY_IPC_FAILURE_LIMIT
}

#[cfg(windows)]
#[tokio::main(flavor = "current_thread")]
async fn start_query_session_count(
    sender: std::sync::mpsc::Sender<Data>,
    is_service_mode: bool,
    should_exit: Arc<AtomicBool>,
) {
    let mut last_count = 0;
    let mut consecutive_failures: u32 = 0;
    loop {
        if let Ok(mut c) = crate::ipc::connect(1000, "").await {
            consecutive_failures = 0;
            let mut timer = crate::rustdesk_interval(tokio::time::interval(Duration::from_secs(1)));
            loop {
                tokio::select! {
                    res = c.next() => {
                        match res {
                            Err(err) => {
                                log::error!("ipc connection closed: {}", err);
                                break;
                            }

                            Ok(Some(Data::ControlledSessionCount(count))) => {
                                if count != last_count {
                                    last_count = count;
                                    sender.send(Data::ControlledSessionCount(count)).ok();
                                }
                            }
                            Ok(None) => break,
                            _ => {}
                        }
                    }

                    _ = timer.tick() => {
                        if c.send(&Data::ControlledSessionCount(0)).await.is_err() {
                            break;
                        }
                    }
                }
            }
        } else {
            consecutive_failures = consecutive_failures.saturating_add(1);
        }
        if should_exit_portable_tray(consecutive_failures, is_service_mode) {
            should_exit.store(true, Ordering::Relaxed);
            return;
        }
        hbb_common::sleep(1.).await;
    }
}

fn load_icon_from_asset() -> Option<image::DynamicImage> {
    let Some(path) = std::env::current_exe().map_or(None, |x| x.parent().map(|x| x.to_path_buf()))
    else {
        return None;
    };
    #[cfg(target_os = "macos")]
    let path = path.join("../Frameworks/App.framework/Resources/flutter_assets/assets/icon.png");
    #[cfg(windows)]
    let path = path.join(r"data\flutter_assets\assets\icon.png");
    #[cfg(target_os = "linux")]
    let path = path.join(r"data/flutter_assets/assets/icon.png");
    if path.exists() {
        if let Ok(image) = image::open(path) {
            return Some(image);
        }
    }
    None
}

#[cfg(test)]
mod uu_tray_tests {
    use super::{should_exit_portable_tray, TRAY_IPC_FAILURE_LIMIT};

    #[test]
    fn portable_tray_tolerates_brief_ipc_drops_but_service_tray_stays() {
        assert!(!should_exit_portable_tray(0, true));
        assert!(!should_exit_portable_tray(100, true));
        assert!(!should_exit_portable_tray(1, false));
        assert!(!should_exit_portable_tray(TRAY_IPC_FAILURE_LIMIT - 1, false));
        assert!(should_exit_portable_tray(TRAY_IPC_FAILURE_LIMIT, false));
    }
}
