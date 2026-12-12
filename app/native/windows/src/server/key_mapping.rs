use super::{connection::ConnInner, service::Subscriber};
use base::message_proto::{Message, UuGamepadRumble, UuGamepadState};
use std::{
    collections::HashMap,
    ffi::c_void,
    os::windows::ffi::OsStrExt,
    ptr::null_mut,
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};
use winapi::{
    shared::minwindef::HMODULE,
    um::libloaderapi::{
        FreeLibrary, GetProcAddress, LoadLibraryExW, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR,
        LOAD_LIBRARY_SEARCH_SYSTEM32,
    },
};

const VIGEM_OK: u32 = 0x2000_0000;
const MAX_CONTROLLERS: usize = 4;
type Handle = *mut c_void;
type Alloc = unsafe extern "C" fn() -> Handle;
type Free = unsafe extern "C" fn(Handle);
type Connect = unsafe extern "C" fn(Handle) -> u32;
type Target = unsafe extern "C" fn(Handle, Handle) -> u32;
type Update = unsafe extern "C" fn(Handle, Handle, Report) -> u32;
type OnRumble = unsafe extern "system" fn(Handle, Handle, u8, u8, u8, Handle);
type Register = unsafe extern "C" fn(Handle, Handle, OnRumble, Handle) -> u32;

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct Report {
    buttons: u16,
    left_trigger: u8,
    right_trigger: u8,
    left_x: i16,
    left_y: i16,
    right_x: i16,
    right_y: i16,
}

struct Api {
    alloc: Alloc,
    free: Free,
    connect: Connect,
    disconnect: Free,
    target_alloc: Alloc,
    target_free: Free,
    target_add: Target,
    target_remove: Target,
    target_update: Update,
    register: Register,
    unregister: Free,
}

impl Api {
    fn load() -> Option<Self> {
        // 使用被控端安装目录中的库，避免从当前工作目录或 PATH 选择同名 DLL。
        let exe = std::env::current_exe().ok()?;
        let path = exe.with_file_name("ViGEmClient.dll");
        let path: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
        unsafe {
            let module: HMODULE = LoadLibraryExW(
                path.as_ptr(),
                null_mut(),
                LOAD_LIBRARY_SEARCH_SYSTEM32 | LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR,
            );
            if module.is_null() {
                return None;
            }
            let api = (|| {
                macro_rules! symbol {
                    ($name:literal, $ty:ty) => {{
                        let address = GetProcAddress(module, concat!($name, "\0").as_ptr().cast());
                        if address.is_null() {
                            return None;
                        }
                        std::mem::transmute::<_, $ty>(address)
                    }};
                }
                Some(Self {
                    alloc: symbol!("vigem_alloc", Alloc),
                    free: symbol!("vigem_free", Free),
                    connect: symbol!("vigem_connect", Connect),
                    disconnect: symbol!("vigem_disconnect", Free),
                    target_alloc: symbol!("vigem_target_x360_alloc", Alloc),
                    target_free: symbol!("vigem_target_free", Free),
                    target_add: symbol!("vigem_target_add", Target),
                    target_remove: symbol!("vigem_target_remove", Target),
                    target_update: symbol!("vigem_target_x360_update", Update),
                    register: symbol!("vigem_target_x360_register_notification", Register),
                    unregister: symbol!("vigem_target_x360_unregister_notification", Free),
                })
            })();
            // 成功时让函数指针在整个进程生命周期内保持有效。
            if api.is_none() {
                FreeLibrary(module);
            }
            api
        }
    }

    fn get() -> Option<&'static Self> {
        static API: OnceLock<Option<Api>> = OnceLock::new();
        API.get_or_init(Api::load).as_ref()
    }

    fn client(&self) -> Option<Handle> {
        unsafe {
            let client = (self.alloc)();
            if client.is_null() {
                return None;
            }
            if (self.connect)(client) == VIGEM_OK {
                return Some(client);
            }
            (self.free)(client);
            None
        }
    }
}

struct Controller {
    api: &'static Api,
    client: Handle,
    target: Handle,
    id: i32,
    notifications: bool,
}

// 客户端和设备句柄只在控制器表的互斥锁内访问，回调使用独立的反馈表。
unsafe impl Send for Controller {}

impl Controller {
    fn new(subscriber: ConnInner) -> Option<Self> {
        let id = subscriber.id();
        let api = Api::get()?;
        let client = api.client()?;
        unsafe {
            let target = (api.target_alloc)();
            if target.is_null() || (api.target_add)(client, target) != VIGEM_OK {
                if !target.is_null() {
                    (api.target_free)(target);
                }
                (api.disconnect)(client);
                (api.free)(client);
                return None;
            }
            // 连接 ID 随回调传递，避免让 DLL 保存对 Rust 对象的裸指针。
            FEEDBACK.lock().unwrap().insert(id, (subscriber, None));
            let notifications = (api.register)(client, target, rumble, id as usize as Handle) == VIGEM_OK;
            Some(Self {
                api,
                client,
                target,
                id,
                notifications,
            })
        }
    }

    fn send(&self, state: &UuGamepadState) -> bool {
        let report = Report {
            buttons: state.digital as u16,
            left_trigger: (state.digital >> 16) as u8,
            right_trigger: (state.digital >> 24) as u8,
            left_x: state.left as i16,
            left_y: (state.left >> 16) as i16,
            right_x: state.right as i16,
            right_y: (state.right >> 16) as i16,
        };
        unsafe { (self.api.target_update)(self.client, self.target, report) == VIGEM_OK }
    }
}

impl Drop for Controller {
    fn drop(&mut self) {
        FEEDBACK.lock().unwrap().remove(&self.id);
        unsafe {
            (self.api.target_update)(self.client, self.target, Report::default());
            if self.notifications {
                (self.api.unregister)(self.target);
            }
            (self.api.target_remove)(self.client, self.target);
            (self.api.target_free)(self.target);
            (self.api.disconnect)(self.client);
            (self.api.free)(self.client);
        }
    }
}

hbb_common::lazy_static::lazy_static! {
    static ref CONTROLLERS: Mutex<HashMap<i32, Controller>> = Mutex::new(HashMap::new());
    static ref FEEDBACK: Mutex<HashMap<i32, (ConnInner, Option<Instant>)>> = Mutex::new(HashMap::new());
}

unsafe extern "system" fn rumble(_: Handle, _: Handle, large: u8, small: u8, _: u8, user: Handle) {
    let mut feedback = FEEDBACK.lock().unwrap();
    let Some((subscriber, last)) = feedback.get_mut(&(user as usize as i32)) else {
        return;
    };
    let strength = large.max(small) as u32;
    let now = Instant::now();
    if strength != 0 && last.map_or(false, |previous| now.duration_since(previous) < Duration::from_millis(32)) {
        return;
    }
    *last = Some(now);
    let mut message = Message::new();
    message.set_uu_gamepad_rumble(UuGamepadRumble { strength, ..Default::default() });
    subscriber.send(Arc::new(message));
}

pub(super) fn supported() -> bool {
    let Some(api) = Api::get() else { return false; };
    let Some(client) = api.client() else { return false; };
    unsafe {
        (api.disconnect)(client);
        (api.free)(client);
    }
    true
}

pub(super) fn update(subscriber: &ConnInner, state: &UuGamepadState) {
    let id = subscriber.id();
    if state.disconnect {
        remove(id);
        return;
    }
    let mut controllers = CONTROLLERS.lock().unwrap();
    if !controllers.contains_key(&id) && controllers.len() < MAX_CONTROLLERS {
        if let Some(controller) = Controller::new(subscriber.clone()) {
            controllers.insert(id, controller);
        }
    }
    // 驱动被移除时释放旧目标，下一份状态会尝试重新连接。
    if controllers.get(&id).is_some_and(|controller| !controller.send(state)) {
        controllers.remove(&id);
    }
}

pub(super) fn remove(id: i32) {
    let controller = CONTROLLERS.lock().unwrap().remove(&id);
    drop(controller);
}
