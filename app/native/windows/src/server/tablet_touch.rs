use base::message_proto::UuTabletFrame;
use std::{collections::BTreeMap, io, mem, sync::Mutex, thread, time::Duration};
use winapi::{
    shared::minwindef::{BOOL, FARPROC},
    um::{
        libloaderapi::{GetModuleHandleA, GetProcAddress},
        winuser::{
            GetSystemMetrics, HSYNTHETICPOINTERDEVICE, POINTER_FEEDBACK_MODE, POINTER_FEEDBACK_NONE,
            POINTER_FLAG_DOWN, POINTER_FLAG_INCONTACT, POINTER_FLAG_INRANGE, POINTER_FLAG_UP,
            POINTER_FLAG_UPDATE, POINTER_FLAGS, POINTER_INPUT_TYPE, POINTER_TYPE_INFO, PT_TOUCH,
            SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN,
        },
    },
};

const MAX_CONTACTS: usize = 10;
const MAX_ANDROID_POINTER_ID: u32 = 31;
const ERROR_NOT_READY: i32 = 21;
const CONTACT_FLAGS: POINTER_FLAGS = POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT;

type CreateDevice =
    unsafe extern "system" fn(POINTER_INPUT_TYPE, u32, POINTER_FEEDBACK_MODE) -> HSYNTHETICPOINTERDEVICE;
type Inject = unsafe extern "system" fn(HSYNTHETICPOINTERDEVICE, *const POINTER_TYPE_INFO, u32) -> BOOL;
type DestroyDevice = unsafe extern "system" fn(HSYNTHETICPOINTERDEVICE);
type Contacts = BTreeMap<u32, (i32, i32)>;

struct Api {
    create: CreateDevice,
    inject: Inject,
    destroy: DestroyDevice,
}

impl Api {
    fn load() -> Option<Self> {
        // 动态加载，旧版 Windows 上仍可正常启动和使用鼠标模式。
        unsafe {
            let module = GetModuleHandleA(b"user32.dll\0".as_ptr().cast());
            if module.is_null() {
                return None;
            }
            let create = GetProcAddress(module, b"CreateSyntheticPointerDevice\0".as_ptr().cast());
            let inject = GetProcAddress(module, b"InjectSyntheticPointerInput\0".as_ptr().cast());
            let destroy = GetProcAddress(module, b"DestroySyntheticPointerDevice\0".as_ptr().cast());
            if create.is_null() || inject.is_null() || destroy.is_null() {
                return None;
            }
            Some(Self {
                create: mem::transmute::<FARPROC, CreateDevice>(create),
                inject: mem::transmute::<FARPROC, Inject>(inject),
                destroy: mem::transmute::<FARPROC, DestroyDevice>(destroy),
            })
        }
    }
}

struct Device {
    // 保存进程内的不透明句柄，由 DEVICES 串行访问和销毁。
    handle: usize,
    destroy: DestroyDevice,
    contacts: Contacts,
}

impl Device {
    fn new(api: &Api) -> Option<Self> {
        let handle = unsafe { (api.create)(PT_TOUCH, MAX_CONTACTS as u32, POINTER_FEEDBACK_NONE) };
        if handle.is_null() {
            return None;
        }
        Some(Self {
            handle: handle as usize,
            destroy: api.destroy,
            contacts: Contacts::new(),
        })
    }

    fn inject(&mut self, api: &Api, next: Contacts) -> bool {
        let mut frame = Vec::with_capacity(MAX_CONTACTS);
        for (&id, &(x, y)) in &self.contacts {
            if !next.contains_key(&id) {
                frame.push(pointer(id, x, y, POINTER_FLAG_UP));
            }
        }
        for (&id, &(x, y)) in &next {
            let flag = if self.contacts.contains_key(&id) {
                POINTER_FLAG_UPDATE
            } else {
                POINTER_FLAG_DOWN
            };
            frame.push(pointer(id, x, y, flag | CONTACT_FLAGS));
        }
        if frame.is_empty() {
            return true;
        }
        if frame.len() > MAX_CONTACTS {
            return false;
        }
        // 短时间内连续按下和抬起时，系统可能暂时没有准备好接收下一帧。
        for attempt in 0..=2 {
            let ok = unsafe {
                (api.inject)(self.handle as HSYNTHETICPOINTERDEVICE, frame.as_ptr(), frame.len() as u32)
            };
            if ok != 0 {
                self.contacts = next;
                return true;
            }
            if attempt == 2 || io::Error::last_os_error().raw_os_error() != Some(ERROR_NOT_READY) {
                break;
            }
            thread::sleep(Duration::from_millis(1));
        }
        false
    }
}

impl Drop for Device {
    fn drop(&mut self) {
        unsafe { (self.destroy)(self.handle as HSYNTHETICPOINTERDEVICE) };
    }
}

fn pointer(id: u32, x: i32, y: i32, flags: POINTER_FLAGS) -> POINTER_TYPE_INFO {
    // 只写入触摸分支，系统生成时间戳及未指定的触摸属性。
    let mut result: POINTER_TYPE_INFO = unsafe { mem::zeroed() };
    result.type_ = PT_TOUCH;
    unsafe {
        let info = &mut result.u.touchInfo_mut().pointerInfo;
        info.pointerType = PT_TOUCH;
        info.pointerId = id + 1;
        info.pointerFlags = flags;
        info.ptPixelLocation.x = x;
        info.ptPixelLocation.y = y;
    }
    result
}

lazy_static::lazy_static! {
    static ref API: Option<Api> = Api::load();
    static ref DEVICES: Mutex<BTreeMap<i32, Device>> = Mutex::new(BTreeMap::new());
}

pub(super) fn supported() -> bool {
    API.is_some()
}

pub(super) fn handle(conn: i32, frame: &UuTabletFrame) {
    let Some(api) = API.as_ref() else { return };
    let mut devices = DEVICES.lock().unwrap();
    if frame.cancelled || frame.contacts.len() > MAX_CONTACTS {
        devices.remove(&conn);
        return;
    }
    let (left, top, width, height) = unsafe {
        (
            GetSystemMetrics(SM_XVIRTUALSCREEN),
            GetSystemMetrics(SM_YVIRTUALSCREEN),
            GetSystemMetrics(SM_CXVIRTUALSCREEN),
            GetSystemMetrics(SM_CYVIRTUALSCREEN),
        )
    };
    let mut next = Contacts::new();
    for contact in &frame.contacts {
        let x = contact.x.saturating_sub(left);
        let y = contact.y.saturating_sub(top);
        if contact.id > MAX_ANDROID_POINTER_ID || x < 0 || x >= width || y < 0 || y >= height
            || next.insert(contact.id, (x, y)).is_some()
        {
            devices.remove(&conn);
            return;
        }
    }
    if !next.is_empty() && !devices.contains_key(&conn) {
        let Some(device) = Device::new(api) else { return };
        devices.insert(conn, device);
    }
    if let Some(device) = devices.get_mut(&conn) {
        if !device.inject(api, next) {
            devices.remove(&conn);
        }
    }
}
