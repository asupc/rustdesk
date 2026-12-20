# AGENTS.md

本仓库为 `uuRustDesk` 三端合一工程，包含独立 Android 客户端 `app/`、桌面/完整客户端 `rustdesk/`、独立服务端 `server/`，以及根目录构建与联调脚本 `build.cmd`、`scripts/`。根目录不是统一的构建工作区；改动 `server/` 或 `rustdesk/` 前先读对应目录的 `AGENTS.md`，如子目录上游说明与本文件冲突（例如语言精简、品牌与打包流程），以本文件为准。

## 先确定改动落在哪一端

- **独立 Android 客户端 `app/`**（`com.uurustdesk`，`arm64-v8a`，`minSdk 26` / `compileSdk 36` / `targetSdk 35`）：使用 Java View/Canvas，不走 Flutter。`app/app/src/main/java/com/uurustdesk/NativeSession.java` 通过 JNI 把连接、认证和输入交给 `app/native/overlay/src/uu_android.rs` 实现的 `InvokeUiSession`，解码画面反向传回视图。原生构建会叠加 `app/native/` 下的 7 份补丁（`rustdesk-jni.patch`、`rustdesk-account-ticket.patch`、`rustdesk-tablet-protocol.patch`、`rustdesk-key-mapping-protocol.patch`、`rustdesk-key-mapping-android.patch`、`rustdesk-picture-android.patch`、`rustdesk-relay-android.patch`）；改动桥接、票据直传或任一补丁后必须重编原生核心再打包 APK。账号登录、改密、设备同步/重命名、同账号免密票据与按键方案同步在 `AccountSyncClient.java`；清单允许明文 HTTP（`usesCleartextTraffic`），主题跟随深浅色（`HomeTheme.java`、`values-night/`）。`app/native/windows/` 与 `rustdesk-*-windows.patch` 仅面向原版 RustDesk Windows 被控端基线，不会在构建本仓 `rustdesk/` 时套用。
- **完整客户端 `rustdesk/`**（品牌已统一为 `uuRustDesk`，当前 `1.5.5`）：现代 UI 在 `flutter/`，桌面端主页与视觉组件定制在 `flutter/lib/desktop/widgets/uu_desktop_home.dart` 与 `uu_design.dart`，共享状态在 `flutter/lib/models/`（账号同步见 `account_sync_model.dart`）；`src/ui/` 是旧 Sciter UI。`src/client.rs` 和 `src/client/io_loop.rs` 处理主控会话，`src/rendezvous_mediator.rs` 与 ID 服务通信，`src/server/` 是被控端音视频、虚拟显示与便携服务（如 `display_service.rs`、`portable_service.rs`），不是独立部署的服务端。客户端专用共享逻辑放 `libs/base`，不要为此修改跨端的 `hbb_common`。
  - **相对上游的关键定制**：`src/lang/` 已精简为仅保留简体中文（`cn.rs`、`template.rs`，`LANGS` 固定 `zh-cn`），**不再维护** `rustdesk/AGENTS.md` 中描述的多语言文件；桌面端默认关闭主窗口最小化到托盘并保留便携后台服务，支持 Windows 开机自启动（`--autostart`，仅在已提权时拉起便携服务避免弹 UAC），禁止连接本机 ID，账号 API 令牌与设备配置隔离。
- **独立服务端 `server/`**（`hbbs`、`hbbr`、`rustdesk-utils`，当前 `1.1.17`）：`hbbs` 负责设备注册、发现和打洞协调，并启动 `src/account_api.rs` 的 HTTP 账号服务（默认端口 `21114`）；`hbbr` 负责中继。公开注册 `/api/register` 已关闭，账号统一通过服务端 `rustdesk-utils account add|list|passwd|delete` 管理。账号 API 涵盖登录/登出/修改密码（`/api/account/password`）、设备列表/同步/重命名/删除（`/api/account/devices*`，含 `custom_name` 避免自动同步覆盖备注）、同账号免密票据签发与校验（`/api/account/same-account-ticket`、`/api/account/verify-same-account-ticket`）、Android 按键方案同步（`/api/account/keymaps`）以及地址簿兼容接口（`/api/ab*`）。改接口时同步核对 Android 的 `app/app/src/main/java/com/uurustdesk/AccountSyncClient.java` 和桌面端的 `rustdesk/flutter/lib/models/account_sync_model.dart`。

## 依赖前置条件与未跟踪目录

- `server/Cargo.toml` 和 `rustdesk/Cargo.toml` 分别通过相对路径引用 `libs/hbb_common`，两处均**不被 Git 跟踪**（`server/.gitignore` 忽略 `/libs/hbb_common/`，桌面端由本地排除）；桌面端原生桥接文件 `rustdesk/src/bridge_generated{,.io}.rs` 与 `rustdesk/flutter/lib/generated_bridge{,.freezed}.dart` 同样被 Git 忽略。新检出仓库前须先确认文件就绪且版本匹配：
  - `server/libs/hbb_common/`：检出 `https://github.com/rustdesk/hbb_common` 提交 `69cea8dafee147848ae88702029f4bf7df7224c3`（匹配 `server/Cargo.lock`，见 `server/README.md`）。
  - `rustdesk/libs/hbb_common/` 与桌面桥接文件：匹配当前 `rustdesk/` 桌面版本，**不要**混用 Android 上游 1.5.3 的 `hbb_common`（见 `BUILD.md`）。
- 根目录 `.signing/`（APK 签名私钥 `release.pk8`、证书 `release.x509.pem`）与 `dist/` 已在 `.gitignore` 中忽略；严禁提交私钥、构建产物以及服务端密钥或数据库文件（`id*`、`db_v2.sqlite3`、`test.*`）。

## 构建、部署与验证

除根目录入口外，下列命令均从标注的子目录执行。

### 根目录一键构建与冒烟测试（Windows）

- **一键发布构建**（`build.cmd` 调用 `scripts/build.ps1`，环境前置见 `BUILD.md`）：

```powershell
.\build.cmd apk  # Docker (linux/amd64) 构建并断网签名 -> dist\uuRustDesk-release.apk
.\build.cmd exe  # Windows x64 本机便携打包 -> dist\uuRustDesk-x64.exe
.\build.cmd all  # 依次构建两端，任一失败返回非零
```

  - APK 构建使用 `app/scripts/Dockerfile` 与 `app/scripts/release.sh`（当前 Docker context 无 Linux 引擎时会回退 `--context kiri`），复用 `uu-android-cache` / `uu-android-native` 卷缓存，按 `app/scripts/build-rustdesk-core.sh` 中的上游提交自动拉取源码，最后在 `--network none` 容器内离线签名并校验 `arm64-v8a` 下的 `librustdesk.so`、`libc++_shared.so`。
  - EXE 构建检测到 `<盘符>:\uu-build\venv\Scripts\python3.exe` 时自动注入工具链、`VCPKG_ROOT`、`LIBCLANG_PATH` 与 `RUSTUP_TOOLCHAIN=1.75.0`，自动下载校验 `usbmmidd_v2` 虚拟显示器驱动（通过 `UU_USBMMIDD_DIR` 传入 `rustdesk/build.py`），执行 `vcpkg install --triplet x64-windows-static`、`flutter pub get` 与 `python3 build.py --portable --flutter --hwcodec --vram`；最终 EXE 由 `libs/portable` 打包器生成。

- **实时中继端到端冒烟测试**（`scripts/test-live-relay.py`）：

```powershell
python scripts/test-live-relay.py --target-id <PEER_ID> --check-remarks
```

  - 依赖 Python 3.11+、`PyNaCl`、`grpcio-tools`，运行时动态编译 `rustdesk/libs/hbb_common/protos/rendezvous.proto` 与 `rustdesk/libs/base/protos/message.proto`。默认读取 `%APPDATA%\RustDesk\config`（可用 `--config-dir` 覆盖）的账号凭证和服务器配置，依次验证账号设备列表、`hbbs` 在线状态、备注同步防覆盖（`--check-remarks`）、节点发现、强制中继 `hbbr`、端到端加密握手、同账号票据（或 `--use-local-password` 本机密码）认证以及视频帧接收。

### `app/`

Windows 用 `.\gradlew.bat assembleDebug` 打包、`.\gradlew.bat lintDebug` 检查；Linux 用 `./gradlew`。产物是 `app/build/outputs/apk/debug/app-debug.apk`。**打包成功不代表能连接**：Gradle 不负责构建原生核心。

完整发布构建优先用根目录 `.\build.cmd apk`。如需在 Linux x86_64 手动构建原生核心（JDK 17、SDK 36、NDK r28c `28.2.13676358` 及 `app/README.md` 列出的工具链）：

```bash
RUSTDESK_SOURCE=/path/to/rustdesk ANDROID_NDK_HOME=/path/to/android-ndk-r28c ./scripts/build-rustdesk-core.sh
./gradlew assembleDebug
```

脚本用 `git archive` 导出上游 RustDesk 1.5.3 固定提交 `95cca3f661f635b3cc85c04935fe8d96d8f432ef` 及该提交记录的 `libs/hbb_common` 子模块，再在 `.native-build/rustdesk` 叠加 overlay 和全部补丁，输出 `arm64-v8a` 的 `librustdesk.so`、`libc++_shared.so` 以及 `app/native-libs/rustls-platform-verifier.aar`。`RUSTDESK_SOURCE` 必须能解析这些 Git 对象；修改相邻 `rustdesk/` 工作树不会自动进入 APK，不要直接改构建副本。用 Android Studio 或真机验证连接、输入、横竖屏和受影响的控件。

### `server/`

```bash
cargo build --release
cargo clippy --all-targets
cargo test
cargo test --test protobuf_recursion
cargo test --test protobuf_recursion deeply_nested_unknown_groups_are_rejected_without_aborting -- --exact
```

本地联调在两个终端分别运行 `cargo run --bin hbbs` 和 `cargo run --bin hbbr`；账号管理使用 `cargo run --bin rustdesk-utils -- account add|list|passwd|delete ...`。生产代码不新增 `unwrap()` / `expect()`，测试和锁中毒处理的例外见 `server/AGENTS.md`；不要运行全仓格式化。

NAS 一键构建部署（在**仓库根目录的 Windows PowerShell** 中运行，勿在 Git Bash 中执行，详见 `server/README.md`）：

```powershell
.\server\docker\deploy-nas.ps1 -Nas <user@host> -DeployPath </path/on/nas> [-SshPort 22] [-PortOffset 0] [-RelayHost <host>] [-UseNamedVolume] [-ExposeApi]
```

脚本按 NAS 架构（`linux/amd64` / `linux/arm64`）通过本机 Docker Buildx 构建并经 SSH 传输镜像，利用 `<DeployPath>/data` 保留密钥与数据库。`21114` 账号 API 默认仅绑 `127.0.0.1`（推荐配置 HTTPS 反代）；重跑脚本会重写 `rustdesk.env`，如需直接暴露必须每次带上 `-ExposeApi`。

### `rustdesk/` 与 `rustdesk/flutter/`

- Windows 发布包使用根目录 `.\build.cmd exe`；在 `rustdesk/` 按上游 `README.md` 配置后用 `cargo run` 启动的是旧 Sciter UI，这不是验证 Flutter 桌面改动的入口。Rust 单元测试可在 `rustdesk/` 执行 `cargo test --lib`（需对应工具链、vcpkg、`libs/hbb_common` 与桥接文件）。
- 在 `rustdesk/flutter/` 用 `flutter pub get` 安装依赖，`flutter analyze` 静态检查，`flutter test` 跑全量测试；常用定向测试包括 `flutter test test/account_password_login_test.dart`、`flutter test test/account_device_sync_test.dart`、`flutter test test/windows_background_service_test.dart`、`flutter test test/remote_id_autocomplete_test.dart`。Dart 测试一律放在 `flutter/test/*_test.dart`。
- 新增 `src/flutter_ffi.rs` 接口时手写对应 Dart 包装，**不要运行 `flutter_rust_bridge_codegen`**。Web 桥接直接改 `flutter/lib/web/bridge.dart`；原生桥接文件被 Git 忽略，本地改动不会随提交保留。Flutter Android 的 JNI 声明放在 `ffi.FFI`，Rust 导出用 `Java_ffi_FFI_*`，不要套用独立 `app/` 的 `com.uurustdesk` JNI 包名。
