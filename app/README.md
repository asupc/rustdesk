# uuRustDesk

这是独立的安卓远控客户端工程。安卓界面以 Java、Android View 和 Canvas 实现，RustDesk 1.5.3 核心通过 JNI 接收连接参数、认证和输入，并把解码后的画面交给原生视图。原生会话直接实现 RustDesk 的 `InvokeUiSession`，构建工具链为 Gradle、Rust、Android NDK 和 vcpkg。

## 已接入的功能

- 支持按设备 ID 远控和最近连接。首次启动填写自建服务地址和 Key，留空端口时使用 `21116`。已有配置时，首页顶部显示本次连接与 Key 校验结果。中继地址由自建服务提供。
- RustDesk 密码与两步验证。通过认证后由核心记住设备的 RustDesk 密码，验证码仅用于本次认证。
- Windows 自动解锁。在「操作 → 安全」录入 Windows 登录密码后，连接时自动提交并完成系统登录。
- 连接后，竖屏固定底栏和横屏右侧工具栏提供展示所有窗口、显示桌面、键盘和操作。虚拟鼠标支持移动、按键拖拽及双向滚动。键盘支持系统输入法、电脑键盘、自定义组合键和实体键盘，实体手柄可启用键盘映射。操作菜单还可启用 UU 风格的触屏按键映射。
- 操作菜单接入画质、帧率、编解码器、远程分辨率、多显示器、网络状态、远端声音、语音请求、剪贴板、防窥、锁屏、重启、截图和小窗。可用性随被控端能力和权限变化。

原生包当前面向 `arm64-v8a`，最低安卓版本为 Android 8.0。文件传输、关机与定时关机、远端系统缩放和方向、云硬盘、云电脑和 MuMu 专属控制暂未适配。

## 输入法问题诊断

在「键盘 → 输入法」里用手机选词。拼音组合保留在手机编辑框，确认的中文、英文、数字和表情按完整 Unicode 码点逐个通过电脑键盘的短按通道发送。空格、回车、Tab 和退格发送对应按键。

如需排查，在「操作 → 外设 → 键盘 → 输入诊断」点击「开始记录」。回到同一个电脑文本框，用手机输入法输入 `abc123` 并选定中文候选词，再用「电脑键盘」输入字母。回到输入诊断可复制两种输入的转发、入队和网络发送记录。记录只包含状态与数量。网络结果表示本地连接是否接受发送，电脑端上屏以实际画面为准。新版原生核心提供入队和网络诊断，搭配旧核心时仍可用同一按键接口输入。

## Windows 自动解锁

连接 Windows 设备后，在「操作 → 安全」开启「自动解锁被控端」，录入当前 Windows 账户的登录密码并点击「保存并登录」。应使用账户密码而非 Windows Hello PIN；未设置密码时可留空。后续连接和断线重连会在认证及画面就绪后自动提交一次。该功能不依赖「远程结束后，被控端锁屏」开关。

密码通过 Android Keystore 的 AES-GCM 在本机加密保存，按自建服务地址、公钥和设备 ID 隔离，仅通过已加密且允许键盘控制的会话发送给当前被控端。关闭开关会删除本机保存的该设备密码。可通过「修改 Windows 登录密码」更新密码，通过「立即解锁」再次提交；切到后台或断开连接会取消尚未发送的密码。

被控端需要 RustDesk 1.5.1 或更新版本，其已有 `OSLogin` 协议会在实际输入前检查 Windows 是否仍处于登录或锁屏界面。桌面已解锁时不输入密码，旧版被控端不开放此功能。它登录当前选中的 Windows 账户；多用户环境需先选择要登录的账户。界面显示「已提交 Windows 登录密码」仅表示请求已发送，密码错误时可更新密码后重新提交。

## 触控和鼠标

连接后在「操作」中切换「屏幕触控」和「鼠标指针」。屏幕触控按画面坐标操作，设有独立的「虚拟鼠标」开关。点右侧鼠标图标展开面板，按住面板下半部分拖动时，面板和远端光标一起移动。键盘弹出时，面板会避让键盘并可继续拖动。左、中、右键可以按住拖拽，按下滚轮即打开十字滚动盘，向上下或左右滑动可持续滚动。鼠标指针以单指滑动相对移动光标，「显示鼠标按键」可打开独立的左、中、右键和滚轮。

画面被虚拟鼠标贴边带偏后，竖屏可从底部等黑色空白区域单指滑动，横屏可直接在画面上单指向右滑动，滑动一小段后松手即可将画面移回中央，保留当前缩放比例和远端光标位置。回中手势仅在画面偏移、键盘未遮挡且未启用按键映射时生效；长按或按住鼠标键仍可拖拽远端对象。

「平板触控模式」传输最多 10 个触点，供远端支持触屏的应用使用。安卓主控端由下文的构建脚本接入触控协议。被控端使用 Windows 10 1809 或更新版本，并在本项目固定的 RustDesk 源码版本上应用平板触控扩展。打开处于基线版本的 RustDesk 源码目录，在 PowerShell 中执行以下命令后按其 Windows 构建流程生成被控端。

```powershell
$project = 'C:\path\to\uuRustDesk'
git apply "$project\native\rustdesk-tablet-protocol.patch" "$project\native\rustdesk-tablet-windows.patch"
Copy-Item "$project\native\windows\src\server\tablet_touch.rs" .\src\server\tablet_touch.rs
```

连到原版 RustDesk 或未声明多点触控能力的被控端时，「平板触控模式」为不可用，仍可通过屏幕触控、虚拟鼠标和鼠标指针控制。

## 帧率与画面

在「操作 → 显示」中直接选择 30、60、90、144 帧，下方通过「预设画质／自定义码率」切换。预设为自动、高清、超清和原画；各项直接生效，每台设备分别保存，切换画质或重新连接时保留帧率。原画档使用核心允许的最高画质，仍属于视频编码，并不代表无损传输。

自定义页沿用 UU 的分段码率滑杆、当前值浮标及省流／超清提示，去掉会员入口和付费限制。「最高支持约 …Mbps」根据当前远端桌面分辨率、编码器和 RustDesk 的最高码率比例换算；滑杆设置目标码率，实际发送码率还受网络、画面内容和编码器能力影响。切换分辨率或编码器后按保存的目标重新换算。安卓被控端的采集缩放另有计算方式，暂不显示自定义码率入口。

原版 RustDesk 被控端最高接受 120 帧，因此会显示该上限并禁用 144 帧。要让 Windows 被控端支持 144 帧，在上述固定版本的 RustDesk 源码中应用以下补丁，再自行按 Windows 构建流程生成被控端。补丁会声明帧率能力，安卓端收到后自动开放该档位；实际帧率仍取决于采集、编码及网络性能。

```powershell
git apply "$project\native\rustdesk-picture-windows.patch"
```

## 按键映射

在远控画面的「操作」中打开「启用按键映射」。内置 UU 远程 4.49.0 的默认方案，包含 WASD 行走轮盘、鼠标左右键、双向滚轮和常用键。按键映射与平板触控模式互斥。

「切换操控方案」可预览和应用方案。「编辑当前方案」可拖动键位、配置组合键、固定或自由摇杆、功能夹、宏、键位大小和不透明度。每个设备记住上次应用的方案。可以导入 UU 方案 JSON，也可以在 uuRustDesk 客户端之间通过分享码交换方案。UU 官方在线方案、网易账号同步和原版分享码依赖网易服务。

键鼠方案通过已有 RustDesk 键鼠协议发送。3D 视角转动使用 RustDesk 的相对鼠标输入。Windows 的光标状态反馈、触屏手柄和手柄震动使用本项目的协议扩展。要加入这些功能，在上节的 Windows 平板触控补丁之后执行：

```powershell
git apply "$project\native\rustdesk-key-mapping-protocol.patch" "$project\native\rustdesk-key-mapping-windows.patch"
Copy-Item "$project\native\windows\src\server\key_mapping.rs" .\src\server\key_mapping.rs
```

手柄方案还需在 Windows 被控端安装 ViGEmBus，将同架构的 `ViGEmClient.dll` 放在 RustDesk 可执行文件旁。ViGEmClient 源码通过 CMake 的 `-DViGEmClient_DLL=ON -DCMAKE_WINDOWS_EXPORT_ALL_SYMBOLS=ON` 生成 DLL。安卓构建脚本会自动应用主控端协议补丁。

同账号免密连接要求被控端启用该选项并登录同一账号。Android 构建脚本会自动应用 `native/rustdesk-account-ticket.patch`，让签名票据直接进入登录消息，避免按设备密码哈希或记住票据。修改此补丁后必须重新执行原生核心构建，再打包 APK；仅运行 Gradle 会继续使用已有原生库。

## 修改账号登录密码

登录后打开「账号同步 → 修改登录密码」，输入原密码、新密码和确认新密码。新密码至少 6 个字符，UTF-8 编码最多 72 字节。修改成功后，所有客户端都需要使用新密码重新登录。服务端需要更新至支持 `/api/account/password` 的版本。

## 源码位置

RustDesk 基线为 `95cca3f661f635b3cc85c04935fe8d96d8f432ef`（`1.5.3`），`libs/hbb_common` 使用该提交记录的子模块版本。下列路径相对于 RustDesk 源码根目录。

| 功能 | 上游源码 |
| --- | --- |
| 直连、打洞、中继、加密握手、密码挑战和登录 | `src/client.rs`、`src/client/io_loop.rs` |
| 密码及会话协议、两步验证 | `libs/base/protos/message.proto`、`src/auth_2fa.rs`、`src/trusted_devices.rs` |
| 视频解码、像素转换和编解码协商 | `libs/scrap/src/common/codec.rs`、`vpx.rs`、`aom.rs`、`hwcodec.rs`、`src/client.rs` |
| 原生事件和像素桥接 | 本工程 `native/overlay/src/uu_android.rs`、`native/rustdesk-jni.patch`、`app/src/main/java/com/uurustdesk/NativeSession.java` |

UU 参考自本地 `uu远程反编译/jadx_out/sources` 的 `ComposeMainActivity`、`ScreenActivity`、`ScreenGestureFragment`、`ScreenToolbarFragment`，以及 APK 解包中的手势说明、布局和图标。操作控件由安卓视图实现，事件通过 RustDesk 会话发送。

## 构建

安卓工程可直接在 Android Studio 中打开。完整 APK 需要先为目标 ABI 构建原生库，再执行 Gradle 打包。

- 准备带 `libs/hbb_common` 子模块的上述 RustDesk 本地源码。脚本会从指定提交导出源码，在 `.native-build/rustdesk` 叠加 JNI 文件和补丁。
- 构建机使用 Linux x86_64、JDK 17、Android SDK 36、Android NDK r28c（`28.2.13676358`）、`rustup`、Clang/libclang、C/C++ 工具链、CMake、Ninja、NASM、`pkg-config` 和 Python 3。其余固定版本见脚本。

```bash
cd uuRustDesk
RUSTDESK_SOURCE=/path/to/rustdesk \
ANDROID_NDK_HOME=/path/to/android-ndk-r28c \
./scripts/build-rustdesk-core.sh

./gradlew assembleDebug
```

脚本会为 `app/src/main/jniLibs/arm64-v8a/` 生成 `librustdesk.so` 和 `libc++_shared.so`，并将证书验证组件放在 `app/native-libs/`。Gradle 输出 `app/build/outputs/apk/debug/app-debug.apk`。只有安卓界面的 APK 会在发起连接时提示缺少原生核心。

## 许可

本工程按 AGPL-3.0 发布。RustDesk 的许可正文见 [LICENSE](LICENSE)，分发 APK 时请按该许可提供与 APK 对应的源码和构建脚本。本工程中的 `uuRustDesk` 是项目名称，应用启动图标为工程内原创。`drawable-nodpi/uu_toolbar_*`、`drawable-nodpi/uu_mouse_*`、`drawable/uu_vk_*` 和 `assets/vkplan/default_vk_plan.json` 来自本地提供的 UU 远程 4.49.0 参考资源，其权利归原权利人。
