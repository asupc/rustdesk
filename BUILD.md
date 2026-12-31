# Windows 一键构建

完成下方首次配置后，双击根目录 `build.cmd`，或在 PowerShell 运行：

```powershell
.\build.cmd apk  # dist\uuRustDesk-release.apk
.\build.cmd exe  # dist\uuRustDesk-x64.msi
.\build.cmd all  # 依次构建两端，不暂停
```

两端独立执行，任一失败返回非零。失败时不会替换上次成功的文件，请以本轮控制台结果为准。

## APK：Docker Desktop（Linux 容器）

需要能够访问 Docker Hub、Google SDK、GitHub、Gradle 和 Cargo 依赖源。首次构建会安装 Android SDK 36 和 NDK r28c，并接受 Android SDK 许可；请先确认同意许可。无需在 Windows 安装 Android 工具链。

项目根目录 `.signing/` 存放未加密的 `release.pk8`（PKCS#8 DER 私钥）和 `release.x509.pem`（证书）。无需密码。换机请安全迁移两份文件，更新应用必须沿用原签名。不要把含私钥的项目目录打包分享。

构建阶段从 `app/scripts/build-rustdesk-core.sh` 读取上游提交，不使用本机 `rustdesk/` 工作树。`uu-android-cache` 和 `uu-android-native` 两个 Docker 卷复用下载和编译缓存。只有断网签名容器以只读方式挂载签名目录。脚本校验签名以及 arm64-v8a 的两个 SO，不会退回调试签名。

## EXE：Windows x64 本机

- 安装 Visual Studio C++ 桌面开发组件和 Windows SDK、Rust MSVC、LLVM、CMake、Git、Python 3（`python3`、`pip3` 均可用）。按 `rustdesk/.github/workflows/flutter-build.yml` 的 Windows x64 配置准备 Flutter SDK 和定制引擎，运行 `flutter doctor -v` 检查。脚本不会覆盖 Flutter SDK。
- 设置 `VCPKG_ROOT` 指向已引导生成 `vcpkg.exe` 的 vcpkg 目录（版本见上述工作流的 `VCPKG_COMMIT_ID`）。脚本按 `x64-windows-static` 安装依赖。
- 本快照没有桌面端子模块内容。将与桌面源码匹配的 `hbb_common` 放入 `rustdesk/libs/hbb_common/`，不要直接套用 Android 上游版本。将同一桌面版本的 `rustdesk/.github/workflows/bridge.yml` 产物按原路径解压到 `rustdesk/`，包括 `src/bridge_generated{,.io}.rs` 和 `flutter/lib/generated_bridge{,.freezed}.dart`。
- 脚本构建当前 `rustdesk/` 源码，不向其套用 Android 基线的 Windows 补丁。`build.py` 只编译 Flutter Windows 产物，随后由 `res/msi` 的 WiX 项目生成 MSI 安装包；脚本首次运行会自动下载并校验 `nuget.exe`，并还原 WiX/CustomActions 依赖。最终产物是 `dist\uuRustDesk-x64.msi`，不是便携 EXE。
