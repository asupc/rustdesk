# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 先确定改动落在哪一端

根目录不是统一的构建工作区。遵循根目录 `AGENTS.md`；改动 `server/` 或 `rustdesk/` 前先读对应目录的 `AGENTS.md`。下列命令均从标注的目录执行。

- **独立 Android 客户端 `app/`** 使用 Java View/Canvas，不走 Flutter。`app/app/src/main/java/com/uurustdesk/NativeSession.java` 通过 JNI 把连接、认证和输入交给 `app/native/overlay/src/uu_android.rs` 实现的 `InvokeUiSession`，解码画面反向传回视图。修改桥接时同时核对 `app/native/rustdesk-jni.patch`。
- **完整客户端 `rustdesk/`** 的现代 UI 在 `flutter/`，桌面和移动端共享 `flutter/lib/models/`；`src/ui/` 是旧 Sciter UI。`src/client.rs` 和 `src/client/io_loop.rs` 处理主控会话，`src/rendezvous_mediator.rs` 与 ID 服务通信。这里的 `src/server/` 是被控设备上的音视频等服务，不是独立部署的服务端。客户端专用共享逻辑放 `libs/base`，不要为此修改跨端的 `hbb_common`。
- **独立服务端 `server/`** 的 `hbbs` 负责设备注册、发现和打洞协调，`hbbr` 负责中继。`src/rendezvous_server.rs` 还会启动 `src/account_api.rs` 的 HTTP 服务。账号登录、设备同步和同账号票据走这条 API（客户端默认端口 `21114`），不是中继协议。改接口时对照 Android 的 `AccountSyncClient.java` 和 `rustdesk/flutter/lib/models/account_sync_model.dart`；Android 键位同步也走该 API。

## 构建与验证

**依赖前置条件**：`server/Cargo.toml` 和 `rustdesk/Cargo.toml` 各自通过相对路径引用 `libs/hbb_common`。当前快照两处均为空，先确认对应目录有匹配版本的 `Cargo.toml` 和源码，否则 Cargo 无法加载依赖。独立 Android 原生构建另有 Git 历史要求。

### `app/`

Windows 用 `.\gradlew.bat assembleDebug` 打包、`.\gradlew.bat lintDebug` 检查；Linux 用 `./gradlew`。产物是相对该目录的 `app/build/outputs/apk/debug/app-debug.apk`。**打包成功不代表能连接**：Gradle 不负责构建原生核心。

完整构建在 Linux x86_64 上使用 JDK 17、SDK 36、NDK r28c 和 `README.md` 列出的原生工具链：

```bash
RUSTDESK_SOURCE=/path/to/rustdesk ANDROID_NDK_HOME=/path/to/android-ndk-r28c ./scripts/build-rustdesk-core.sh
./gradlew assembleDebug
```

脚本用 `git archive` 导出 RustDesk 1.5.3 的固定提交 `95cca3f661f635b3cc85c04935fe8d96d8f432ef` 及该提交记录的 `libs/hbb_common` 子模块，再在 `.native-build/rustdesk` 叠加补丁和 JNI 源码，生成 arm64-v8a 库。`RUSTDESK_SOURCE` 必须能解析这些 Git 对象；修改相邻 `rustdesk/` 工作树不会自动进入 APK。不要直接改构建副本。用 Android Studio 在设备上验证连接、输入、横竖屏和受影响的控件。

### `server/`

```bash
cargo build --release
cargo clippy --all-targets
cargo test
cargo test --test protobuf_recursion
cargo test --test protobuf_recursion deeply_nested_unknown_groups_are_rejected_without_aborting -- --exact
```

本地联调在两个终端分别运行 `cargo run --bin hbbs` 和 `cargo run --bin hbbr`。生产代码不新增 `unwrap()` / `expect()`，测试和锁中毒处理的例外见 `AGENTS.md`；不要运行全仓格式化。

### `rustdesk/` 与 `rustdesk/flutter/`

- 在 `rustdesk/` 按 `README.md` 配置 vcpkg、平台依赖和 Sciter 动态库后，用 `cargo run` 启动旧 UI；这不是验证 Flutter 桌面改动的入口。
- 在 `rustdesk/flutter/` 用 `flutter pub get` 安装依赖，`flutter analyze` 静态检查，`flutter test` 跑测试，`flutter test test/account_password_login_test.dart` 单跑账号测试文件。Dart 测试放在 `test/*_test.dart`。
- 新增 `src/flutter_ffi.rs` 接口时手写对应 Dart 包装，**不要运行 `flutter_rust_bridge_codegen`**。Web 桥接直接改 `flutter/lib/web/bridge.dart`；原生桥接文件由 CI 生成且被 Git 忽略，本地改动不会随提交保留。Flutter Android 的 JNI 声明放在 `ffi.FFI`，Rust 导出用 `Java_ffi_FFI_*`，不要套用独立 `app/` 的 JNI 包名。
