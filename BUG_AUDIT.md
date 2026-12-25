# 系统隐藏 BUG 巡查报告（已复核修正）

> - 巡查日期：2026-12-25
> - 基准分支 / 提交：`dev` @ `f961927`
> - 巡查与复核方式：4 路并行定制代码深查 + 跨端契约核对 + 全量条目对照仓库源码、历史提交与本地锁定依赖源码（`clap 2.34.0`、`axum 0.5.5`、`jsonwebtoken 8.1.0`、`bcrypt 0.13.0`）二次独立复核修正
> - 行号说明：本文所有 `文件:行号` 均对应上述提交的工作树状态；代码仅做只读审查，未修改任何源码文件。

本次巡查聚焦本项目相对上游的定制改动（账号/票据、设备同步、Windows 服务与便携后台、无头虚拟显示、Android 桥接与补丁、NAS 部署与构建脚本）及三端契约交互。

复核后共确认 **高危 6 项、中危 12 项、低危与工程健康问题 13 项**（已剔除 1 项误报归入第四节，并将桌面无直接可见影响的地址簿 405 项下调为低危、将运行期内无需重启即可重放的免密票据漏洞上调为中危）。很多高影响问题现有测试全部漏过（实测服务端 `cargo test --lib` 22/22 通过、4 个 Dart 定向测试 26/26 通过）。

---

## 一、高危问题（建议优先修复）

### H1. [rustdesk] 画面静止约 0.1 秒就切 GDI，VRAM 下触发 `SWITCH` 并永久降级为非 VRAM + GDI
- **置信度**：确认（源码链路完全闭合）｜**引入提交**：`fe9112f`（无头接管改动顺带破坏通用采集门控），`a9fd0e7` 新增 GDI 创建失败时 `bail!`
- **位置**：
  - `rustdesk/src/server/video_service.rs:928-929`（`Ok` 分支把 `dxgi_would_block_count` 清零）
  - `rustdesk/src/server/video_service.rs:942-983`（连续 4 次 `WouldBlock` 即 `c.set_gdi()`，GDI 创建失败且为 monitor 时 `:974` 执行 `bail!("Failed to create GDI fallback...")`）
  - `rustdesk/src/server/video_service.rs:815-819`（`c.is_gdi() && encoder.input_texture()` → `VRamEncoder::set_fallback_gdi(sp.name(), true)` + `bail!("SWITCH")`）
  - `rustdesk/libs/scrap/src/common/vram.rs:219-223, 299-309`（`FALLBACK_GDI_DISPLAYS` 禁用后续 VRAM 编码）
  - `rustdesk/libs/scrap/src/common/dxgi.rs:52-56` 与 `rustdesk/libs/scrap/src/dxgi/mod.rs:470, 622`
- **因果链**：
  1. 上游 `TraitCapturer for Capturer` 把 DXGI `AcquireNextFrame` 超时返回的 `TimedOut` 统一转成 **`WouldBlock`**；鼠标移动但画面未变（`LastPresentTime == 0` / `AccumulatedFrames == 0`）时也直接返回 `WouldBlock`。这是上游正常行为，供 `static_refresh` 重复编码旧画面维持连接。
  2. 上游原代码用 `try_gdi`（基线 `467d089` `video_service.rs:718,908-914`）**只在从未出过首帧时**允许 `WouldBlock` 回退 GDI，出过一帧后永不因静止回退。
  3. `fe9112f` 改成每次 `Ok` 清零的连续计数器后，**屏幕只要静止超过 4 帧超时（60fps 约 67ms，30fps 约 133ms）或鼠标在静态画面上晃动**，就触发 `c.set_gdi()`：
     - **非 VRAM**：`!c.is_gdi()` 之后永假，会话**永久退回 CPU GDI BitBlt 抓屏**，CPU 飙升、延迟增大。
     - **VRAM**（`.\build.cmd exe` 默认 `--vram`）：首次静止触发一次 `bail!("SWITCH")` 并将该显示器加入 `FALLBACK_GDI_DISPLAYS`；重建采集与编码链路后 VRAM 编码器被禁用（`encoder.input_texture() == false`），再次静止转 GDI 后**永久降级为非 VRAM + CPU GDI**（不会在每次停鼠时反复 `SWITCH`）。但如果 GDI 创建失败（`!c.is_gdi()`），则采集服务每约 1 秒崩溃重启一次。
  4. **影响范围**：在 `--portable-service` 生效的主屏上，`CapturerPortable::is_gdi()` 恒为 `true` 且 VRAM 本身不启用，不触发此分支；**已安装 Windows 服务（`--server`）、未提权便携模式以及便携模式副屏**均直接命中。
- **修复方向**：恢复"仅首帧成功前允许 `WouldBlock` 触发 GDI 回退"的门控（用 `first_dxgi_frame` / `ever_had_frame` 标志，`Ok` 分支置位后不再进 `set_gdi` 分支）；无头虚拟屏采集也应跳过该误判；`bail!("Failed to create GDI...")` 仅保留在真正的连接/桌面恢复失败路径。

### H2. [server] `/api/login` 同步执行 `bcrypt::verify` 阻塞 `hbbs` tokio worker，且限流可并发穿透
- **置信度**：确认
- **位置**：`server/src/account_api.rs:537-563`；对比同文件改密接口 `:650-654`（用了 `spawn_blocking`）；`server/src/rendezvous_server.rs:171, 244-246`（API 用 `tokio::spawn` 跑在 `hbbs` 主 runtime 上）；`server/src/account_api.rs:1221-1255`（无并发/限流/超时中间件，裸 `hbbs` 默认绑 `0.0.0.0`）。
- **问题三点**：
  1. **未认证远程 CPU DoS**：`bcrypt::verify`（`bcrypt 0.13.0` 默认 cost 12，NAS 低功耗 CPU 单次可达数百 ms）直接在 async handler 同步执行，未走 `spawn_blocking`。并发几十个请求即可占满 tokio worker，使 `hbbs` 的设备心跳、ID 注册、打洞协调大面积超时（即使 NAS Compose 默认把 `21114` 绑在 `127.0.0.1`，配置推荐的 HTTPS 反代后 `/api/login` 依然对外部未认证暴露）。
  2. **限流 TOCTOU 穿透**：限流是"加锁检查 `entry.len()` → 释放锁后 `.await` 查库并同步执行 `bcrypt::verify` → 失败后才重新加锁 push 计数"。攻击者对同一账号同时发大量请求，在第一批验证完成记账前，所有请求读到的计数都 `< 10`，全部放行（`handle_change_password` `:642-661` 同理）。
  3. **用户名时序枚举**：用户不存在（`:546-550`）不做 bcrypt 立即返回 401，存在则跑完 cost 12 bcrypt 才返回，响应时差数百毫秒，攻击者可先精确筛出有效账号再定向打击。
- **修复方向**：用 `spawn_blocking` 执行 `bcrypt::verify`；限流在首次拿锁的同一临界区"检查+预占计数"（失败不扣减、成功清除）；对不存在的用户执行一次预置 dummy hash 的 `verify` 消除时间差；限制 `username`/`password` 长度及并发数。

### H3. [server] 限流表 `login_failures` 永不删除空 key、`username` 无长度上限，且 `axum 0.5.5` 无默认请求体上限 → 未认证 OOM 崩溃
- **置信度**：确认（实际风险高于常见 Axum 0.6+ 默认场景）
- **位置**：`server/src/account_api.rs:531-565, 672, 1221-1252`；`server/Cargo.toml:76`（release `panic = 'abort'`）；`server/Cargo.lock:288-289`（锁定 `axum 0.5.5` / `axum-core 0.2.4`）。
- **因果链**：
  1. `:538` 用 `map.entry(rate_key).or_default()` 一进来就插入 key；`retain` 只清理该 key 内部的过期时间戳；`map.remove` 仅在登录成功（`:565`）或改密成功（`:672`）时执行。不存在的随机 `username` 永远不可能成功，每个随机 `username` 都在全局 HashMap 中永久驻留到重启。
  2. `username` 无长度限制，且实查 `axum 0.5.5` / `axum-core 0.2.4` 源码：**该版本没有默认的 2MB JSON 请求体上限**（`DefaultBodyLimit` 是 Axum 0.6 才引入），`build_router` 也未挂 `ContentLengthLimit` 或 `RequestBodyLimitLayer`，单次未认证请求体完全不受限。
  3. 外部无需任何认证即可让 `hbbs` 内存快速无限增长，耗尽时进程 `abort`，整机远控服务瘫痪。
- **修复方向**：在路由层增加全局请求体大小限制（如 64KB~256KB）；校验 `username` 长度上限（如 ≤ 64 字节）后再进 map；为 `login_failures` 设容量上限和定期全表过期清扫（清理空 Vec entry）；超限直接拒绝新 key。

### H4. [rustdesk/server] 已安装服务模式下账号 token 被持久化到 SYSTEM 共享 `LocalConfig`，切换 Windows 用户后免密授权残留串号
- **置信度**：代码链确认（未实机做多用户快速切换测试）｜**影响范围**：已安装 Windows 服务模式（`is_installed == true`；便携模式不触发该 IPC 同步）
- **位置**：
  - `rustdesk/src/ui_interface.rs:257-292`（GUI 写 `access_token` 时在 `is_installed` 下通过 `ipc::set_config("account-access-token", value)` 推给服务进程；另 `rustdesk/src/core_main.rs:804-810` 导入配置也会写入）
  - `rustdesk/src/ipc.rs:1096-1098`（服务进程执行 `LocalConfig::set_option("access_token", ...)` 与 `"uu-account-token"` 落盘）
  - `rustdesk/src/server/connection.rs:2688-2696`（被控验票读 `--server` 进程自己的 `LocalConfig` 和 `Config`）
  - `rustdesk/flutter/lib/models/account_sync_model.dart:141-147`（`restoreSession` 本地 token 为空时直接 return，不发 IPC 清理服务侧；`user_model.dart:57-61` 同样直接 return）
- **触发场景**：已安装服务模式下，Windows 用户 A 登录 uu 账号并开启免密 → 服务拉起的被控 `--server` 以 SYSTEM 运行，读取/写入的是 **`systemprofile` 下所有 Windows 用户共享的 `RustDesk_local.toml` 和 `RustDesk2.toml`**。A 未在客户端退出账号就切换/注销到 Windows 用户 B：即使 B 打开 GUI，B 读自己 profile 没有 token，界面显示"未登录"且不触发任何 IPC 清理（未打开 GUI 时更无从清理），`--server` 里仍存着 **A 的有效 token** 和 `'Y'` 的免密开关。结果 **A 账号下其他设备可以用免密票据远程连入 B 当前桌面会话**，B 界面上完全无感知。
- **修复方向**：不要把可签发/验证免密的 token 持久化到 SYSTEM 共享 `LocalConfig`（移除时应连同 `ipc.rs:1097-1098` 的 `access_token` 与 `uu-account-token` 一并移出，不可单独删后者以免 `ui_session_interface.rs:2080` 误透传独立账号 token）；被控验票前应核对当前活跃 Windows 会话用户身份或按会话隔离存储；并在 `restoreSession` 本地 token 为空时同步清理服务侧状态作为补充防御。

### H5. [rustdesk] 托盘仍保留 "Stop service"，点击即删除 Windows 服务并强杀进程，重启后彻底失联
- **置信度**：确认｜**说明**：菜单项是上游托盘原生代码，但与 `c85de91` "移除停止服务入口"的既定目标直接冲突，精简时被遗漏。
- **位置**：`rustdesk/src/tray.rs:70-89`（`hide_stop_service` 在 `:70-72` 取 `get_builtin_option("hide-stop-service")`，全仓未内置 `"Y"`，菜单默认可见）、`tray.rs:226-229`、`rustdesk/src/platform/windows.rs:3562-3611, 4303`。
- **后果链**：已安装且服务在运行时，右键托盘点 **Stop service** → 调 `uninstall_service(false, false)`（非提权时会先弹 UAC，用户取消则中止；确认或已提权则执行）：运行 `RemoveService`（`StopService` + `DeleteService`）或 `sc stop` + `sc delete` **从系统中删除服务而非仅停止**，同时删除 `Startup` 里的托盘快捷方式，执行 `taskkill /F` 强杀 GUI 与 `--server`，随后 `exit(0)`。服务被删除后，下次开机不会自启，**远端机器永久离线，只能人到现场重装服务**。
- **修复方向**：Windows 托盘直接去掉该菜单分支（或内置 `hide-stop-service = "Y"`，建议直接删干净代码入口）。

### H6. [rustdesk] 便携 EXE 在旧后台服务运行时升级：覆盖被锁文件静默失败且写入新时间戳 → 旧进程存活期间持续新旧混杂/升级无效
- **置信度**：确认｜**说明**：覆盖代码是上游 `libs/portable` 固有机制，但本项目"默认常驻 `--portable-service` + 开机自启"使"升级前旧进程已退出"的前提不再成立。
- **位置**：`rustdesk/libs/portable/src/main.rs:41-67, 176-191`、`rustdesk/libs/portable/src/bin_reader.rs:212-234`、`rustdesk/libs/portable/generate.py:78-82`（每次构建生成新毫秒时间戳）、`rustdesk/build.py:893`（内层 exe 固定 `rustdesk.exe`）。
- **因果链**：内层程序固定解压到 `%LOCALAPPDATA%\rustdesk\` 且内层 exe 名为 `rustdesk.exe`。只要旧 `--portable-service` 或旧 GUI 还在运行，该 `rustdesk.exe`（及已加载 DLL）就被 Windows 锁定：
  1. `remove_dir_all(&dir).ok()` 删不掉被锁 exe/DLL，但会删掉未锁资源/DLL；`.ok()` 吞掉错误。
  2. `write_to_file` 覆盖被锁 `rustdesk.exe` 失败，`let _ = fs::write(...)`（`:233`）**静默忽略**，而未锁文件被写入新版。
  3. `write_meta(&dir, ts, ...)` 中的 `ts` 是 `is_timestamp_matches` 写出的**新包时间戳**，照样写入成功。
  4. **后果**：虽然 `for file in reader.files.iter() { file.write_to_file(&dir); }`（`main.rs:186-188`）位于 `if !is_timestamp_matches` 之外（重启或彻底杀掉旧进程后，再次启动新包仍会按 MD5 覆盖更新 `rustdesk.exe`），但**只要常驻的旧后台服务/旧 GUI 仍在运行**，每次双击新包都会静默覆盖失败，实际运行的仍是**旧版 exe 配新版资源/DLL**（轻则升级无效，重则 ABI 不匹配启动即崩），且因为 `meta.toml` 已记成新时间戳，后续启动不再触发 `remove_dir_all`，旧版已移除的残留非清单文件也会长期遗留。
- **修复方向**：检测到内层宿主/后台服务在运行时先走 IPC 请求退出并等待进程消失；或解压到独立新目录（如 `<dir>.<新ts>`）完整校验写入成功后再原子切换并启动；任何文件写入失败时绝不写新时间戳；wrapper 加互斥锁防并发解压。

---

## 二、中危问题

### M1. [跨端] API Base URL 存在三套推导规则互相打架，且桌面未配服务器时会把账号密码发往官方 `admin.rustdesk.com`
- **位置与分歧**：
  - **桌面 Dart 登录/设备同步/改密**：`account_sync_model.dart:93-113` 优先用 `bind.mainGetApiServer()`（底层 `common.rs:1309-1322` 用 `increase_port(custom_rendezvous, -2)` 推导端口）。
  - **桌面 Rust 免密票据签发/被控验票**：`client.rs:134-174`（`connection.rs:2697` 共用）在 `api-server` 显式配置时可保留 `https://`（仅受低危 4 剥离 `:21114` 影响），但在 `api-server` 为空时**忽略 `custom-rendezvous-server` 端口并硬编码 `http://<host>:21114`**（若用户把 `https://` 误填入 `custom-rendezvous-server` 也会被降级为 `http://`）。
  - **Android**：虽支持可选的显式 `api_server` 配置（`MainActivity.java:82, 1150-1153`，填写时可保留 `https://` 与自定义端口），但默认留空时 `AccountSyncClient.java:66` 忽略 `idServerAddress` 端口，同样硬编码 `http://<host>:21114`。
- **后果 a（端口分叉）**：当 ID 服务器为非默认端口（如 `nas.example.com:22116`，API 在 22114）且未单独填 `api-server` 时：桌面 Dart 登录同步走 `22114` 正常，但桌面免密取票/验票和 Android 所有账号请求都打到 `21114` → **出现"桌面登录/同步完全正常但免密必失败"或"桌面正常、Android 登录全失败"**，极难排查。
- **后果 b（凭证外泄）**：桌面 `api-server` 和 `custom-rendezvous-server` 都没配时，`mainGetApiServer()`（`common.rs:1322`）兜底返回 `https://admin.rustdesk.com`（非空），导致 `account_sync_model.dart:105` 判空失效，登录请求 `POST /api/login` **携带用户输入的账号密码发往 RustDesk 官方商业服务器**，然后报一个莫名其妙的登录失败。
- **修复方向**：三端统一为一个共享推导规则（`api-server` 优先并补全 scheme；否则从 `custom-rendezvous-server` 解析 host，端口统一按 `port - 2` 推导；空配置一律返回空串并阻止发请求）。

### M2. [server] 限流只按 `username` 且登录与改密共用计数器 → 任意未认证者可无限期锁死他人账号登录和改密
- **位置**：`server/src/account_api.rs:535-543, 564-565` 及 `:640-648`（`:1327-1328` 单测也确认了共用）。
- **因果链**：`rate_key = username.to_lowercase()`，限流检查在 `bcrypt::verify` **之前**，达到 10 次后直接返回 429，即使密码正确也不放行（受害者无法通过"登录成功清除计数"自救）。且 `handle_change_password` 复用同一个 `login_failures` map 和同一个 `rate_key`，攻击者刷 `/api/login` 的失败次数还会让已登录的受害者无法改密自救。攻击者每 5 分钟补 10 次（或错峰约每 30 秒 1 次）即可永久锁死目标账号。
- **修复方向**：限流维度改为 `源 IP + username`（用 `ConnectInfo<SocketAddr>` 真实连接 IP，谨慎对待 XFF）；改密接口用独立的计数命名空间（如 `pwd:<username>`）或独立 map。

### M3. [跨端] 自研 `AccountSyncModel` 与上游 `UserModel` 双写共享 `access_token`，状态撕裂且异步请求无代次保护
- **位置**：`rustdesk/flutter/lib/models/user_model.dart:85-87, 138-148, 170-189`、`rustdesk/flutter/lib/common.dart:3675-3681`、`rustdesk/flutter/lib/models/account_sync_model.dart:178, 194-197, 249-276, 301-304, 331-372, 405-428, 452-497`、`rustdesk/flutter/lib/desktop/widgets/uu_desktop_home.dart:68-70, 322, 843, 876, 1125-1129, 1363, 1628`（`main.dart:145, 195` 会自动调 `userModel.refreshCurrentUser()`，上游自动逻辑始终活着）。
- **三种确定触发的表现**：
  1. **401 后"假登录、按钮误报成功"**：token 在服务端失效（他端改密/登出吊销，或切服触发 `userModel.logOut()`）后，`userModel.refreshCurrentUser` / `abModel` / `groupModel` 收到 401 调 `userModel.reset()` → 只清 `access_token`、`user_info`、`userModel.userName`，**不清 `AccountSyncModel.username`、`devices`、`uu-account-token`**。自绘主页仍显示"已登录"和旧设备列表，点刷新/同步/重命名/删除时 `AccountSyncModel` 因 `token.isEmpty` 直接 `return null`，UI 反而弹出**虚假成功 toast**（"设备列表与状态已刷新"等），免密取票也静默返回 `null`（点击"退出"按钮可触发 `_clearLocalSession()` 恢复，并非必须重启 App）。
  2. **在途旧请求的迟到 401 误杀新登录**：账号 A 的 `refreshDevices`（20s 轮询）/`syncPeer` 等请求在途时，用户登出 A 并登录 B 成功；A 的请求随后返回 401，客户端不核对当前 token 就调 `_clearLocalSession()`，把 B 的 token 和登录态全部清掉。慢登录响应（无 `.timeout()`）同样会在晚到时覆盖后一次登录或登出状态（`uu_desktop_home.dart:68-70` 登录弹窗 `busy` 时仍可点遮罩或按 Esc 关闭）。
  3. **切换服务器时未 `await` 的 `logOut` 引发状态撕裂或误清新 token**：`setServerConfig`（`common.dart:3676-3680`）不 `await` 直接调用 `gFFI.userModel.logOut(apiServer: oldApiServer)` 并立刻 `return true`；`logOut` 虽会先弹可取消的 `Waiting` 遮罩，但在 2 秒超时后 `finally`（`user_model.dart:186`）仍会无条件执行 `reset()`。在桌面端这会**稳定触发表现 1**；若用户取消遮罩、退出并在 2 秒内完成新服登录（或在移动端/程序化切服流中），新会话的 `access_token` 会被旧 `logOut` 清除。
- **修复方向**：统一登录态单一数据源（或 `UserModel.reset` 联动清理 `AccountSyncModel`）；`AccountSyncModel` 引入单调递增会话代次 `gen`，登录/登出/清会话递增，`await` 回来写状态前校验 `gen` 未变，401 时仅当 `当前 access_token == 请求时 token` 才清会话；`setServerConfig` 登出必须 `await` 且带会话代次保护；登录弹窗 `busy` 时禁止遮罩关闭。

### M4. [跨端] `peer_id` 规范化不统一：`@server` 后缀入库后与纯 ID 不匹配，导致设备永显离线且免密 403
- **位置**：`server/src/account_api.rs:334-344, 357, 462, 802, 832, 852, 856, 902, 919, 923, 1130`；`server/src/peer.rs:190-196`；`rustdesk/flutter/lib/desktop/widgets/uu_design.dart:134-136`、`uu_desktop_home.dart:198, 213-226`；`rustdesk/src/client.rs:125-132, 216`。
- **因果链**：服务端 `normalize_peer_id` 只去空白（不去 `@`），`strip_peer_server_suffix` 才剥 `@`；服务端仅在两处 `requester_peer_id`（`:357, 923`）用了后者，绑定/改名/删除/查在线/`target_peer_id` 全用前者。客户端 `normalizeUuPeerId` 也只去空白。
- **触发后果**：用户在桌面"连接新设备"输入 `123456@myserver` → `uu_desktop_home` 把它原样 `syncPeer`/`renameDevice` 存进 `account_device.peer_id = "123456@myserver"`：
  - 列表页查在线用 `"123456@myserver"` 去查 hbbs `PeerMap`（key 是纯 ID `"123456"`）→ **`online` 永远为 false，界面显示离线但点它能连上**（连接层 strip 了 `@`）。
  - 取票时 Rust `request_same_account_ticket` 用 `strip_peer_server_suffix` 发 `target_peer_id = "123456"` → 服务端 `get_account_device("123456")` 查不到 `"123456@myserver"` → **403 "目标设备未绑定当前账号"**；即便签出了带 `@` 的票，被控验票传 `Config::get_id()`（纯数字）也会在 `:919` 比对失败。
  - 同一台物理设备产生 `"123456"` 和 `"123456@myserver"` 两条记录，改名/删除只命中一条。另外 `"127.0.0.1"` 这类非 ID 也会被 `syncPeer` 当 `peer_id` 存进账号设备表（服务端只校验长度 `1..=253`）。
- **修复方向**：服务端所有 `peer_id` 读写与票据字段统一用 `strip_peer_server_suffix`（并校验 ID 字符合法性）；客户端 `syncPeer`/`renameDevice` 前同样先剥离 `@` 后缀并拒绝非合法 ID。

### M5. [server/app] `account_device` 备注与地址簿写入语义冲突：地址簿改备注失效/被覆盖、空名在 `/api/ab*` 锁死、未校验 `peer_id`
- **位置**：`server/src/database.rs:396-418, 438-456, 675-680`、`server/src/account_api.rs:499-505, 802-815, 1092-1118, 1174-1210`、`app/app/src/main/java/com/uurustdesk/HomeView.java:495-509`、`MainActivity.java:887-930`。
- **三个问题**：
  1. **地址簿改备注语义损坏（且会静默忽略）**：新版/legacy 地址簿改别名（`PUT /api/ab/peer/update/:guid`、`POST /api/ab`）走 `bind_device_if_present` → `upsert_account_device`，既**不设置 `custom_name = 1`**（后续自动同步会把备注覆盖掉），又在 `alias` 清空时回退成 `hostname`（`:1101-1105, :1204`）导致别名清不掉；更严重的是，若该设备此前已被重命名置为 `custom_name = 1`，`database.rs:408` 会**直接静默忽略**来自地址簿的所有改名操作。
  2. **空名称写 `custom_name = 1` 在部分场景锁死**：重命名允许传空字符串（`account_api.rs:806-810`），写入 `device_name = ''` 且 `custom_name = 1`。对于 `/api/account/devices`，因 `build_device_responses`（`:499-505`）会在 `device_name` 为空时回退显示 `rec.hostname` 且 `upsert` 仍更新 `hostname`，常规设备仍可恢复显示主机名；但在 `hostname` 为空或 `/api/ab*` 接口（直接暴露 `alias: rec.device_name`）下，空备注会永久锁死无法由同步恢复。空名应清除自定义标记（`custom_name = 0`）。
  3. **重命名未校验 `peer_id` 合法性且静默绑定未同步设备**：`rename_account_device` 使用 `insert ... on conflict do update`（提交 `483e2b8` 与单测 `database.rs:679-680` 刻意支持给最近设备加备注并同步入库，且默认 `allow_same_account_passwordless = 0` 无提权风险）。但 Android 对任何最近设备（含刚"从账号移除"或直连 IP 记录）均显示"重命名"而不提示"将重新加入账号同步列表"，且服务端只校验长度不校验 ID 字符合法性，导致脏 ID/已删设备被静默重新绑回账号。
- **修复方向**：地址簿更新别名接口改用显式备注更新逻辑（正确维护 `custom_name`）；重命名传空串时清零 `custom_name = 0` 并回填当前 `hostname`；对 `peer_id` 增加合法 ID 字符校验，Android 对未绑定设备重命名给出明确提示或区分本地备注与账号绑定。

### M6. [rustdesk/server] 票据被签发但被控拒验时误报 `Wrong Password`，不自动回退已保存密码；退出账号不清理服务端免密标志
- **位置**：`rustdesk/src/server/connection.rs:3254-3274`、`rustdesk/src/client.rs:3170-3172, 3259-3267, 4829-4832, 5002-5016, 5046-5050`、`rustdesk/src/ui_session_interface.rs:80-105, 1970-2000`、`rustdesk/src/client/io_loop.rs:208-235, 1790-1808, 1830`、`rustdesk/flutter/lib/models/account_sync_model.dart:316-345`、`server/src/account_api.rs:683-708, 857-870`。
- **因果链**：
  - 被控退出账号时 `logout()`/`_clearLocalSession()` 只清本地 token，服务端 `/api/logout` 也不碰 `account_device`，**服务端 DB 里 `allow_same_account_passwordless` 仍为 true**；服务端 `handle_issue_same_account_ticket` 只查 DB 标志，照样给这台已无 token 验票的设备签发票据。
  - 主控本地即使保存了正确的设备密码（`lc.config.password`），预取条件 `has_session_password` 只检查 `lc.password`（仅 `conn_token` 填充），认为没密码 → 优先用票据登录。
  - 被控验票失败（token 为空返回 `false`，或本地开关已关）统一回 `LOGIN_MSG_PASSWORD_WRONG`（`:3269`）；主控 `handle_login_error` 收到后只弹 `re-input-password` "Wrong Password"，**不会自动尝试 `config.password` 里正确的密码**。用户没输错密码却看到密码错误，必须手动重输。
  - 附带：只要本地已登录账号，连普通未开免密设备也会并发发起票据预取 HTTP（connect 2s / 总 timeout 3s，`io_loop.rs:230-235` 与 `Client::start()` 并行），API 不可达且连接建立快于 3s 时会卡住剩余等待时间（非预取回退路径 `ui_session_interface.rs:1992` 则同步阻塞最多 3s）。
- **修复方向**：被控登出时向服务端同步关闭该设备的 `allow_same_account_passwordless`（或由 `/api/logout` 按 `peer_id` 清理）；被控区分票据拒验错误码，主控在票据登录失败且本地存有 `config.password` 时自动静默回退一次保存密码。

### M7. [app/rustdesk] 中继补丁单向丢弃内网中继且无候选回退；Android 清空 `relay-server` 使配置候选恒空
- **位置**：`app/native/rustdesk-relay-android.patch:42-60, 67-79, 80-159`、`app/native/overlay/src/uu_android.rs:588`（桌面 `rustdesk/src/client.rs:1292, 2023, 2096-2114` 亦含同款 `resolve_effective_relay_server` 逻辑，仅未清空 `relay-server`）。
- **问题分析**：`resolve_effective_relay_server` 发现 `reported_relay` 是非全局 IP 就直接换成公网推导值（`increase_port(rendezvous, 1)`），随后只拿这一个结果去 `create_relay`，**原 `reported_relay` 不再保留为候选，失败后也不回退**。同时 `uu_android.rs:588` 每次开 session 把 `relay-server` 清空，使补丁里的 `configured_relay` 分支（`:150-153`）恒为空。
- **触发后果**：
  - 当客户端经域名可以连到 `hbbs:21116`（如公网域名经 VPS/反代/选择性端口转发或内网 split-DNS 到达 `21116`），但该域名的 `21117` 未映射、被防火墙丢包，或 `hbbr` 运行在独立内网/VPN IP（`-r <lan_ip>`）或非 `port+1` 端口时：原本可达的内网 `reported_relay` 被强行丢弃，换成不可达的 `域名:21117`，每个解析 IP 阻塞 18s（双栈最坏 36s）后直接失败且不回退。
  - 内网中继若是主机名（如 `nas.lan:21117`），`parse::<IpAddr>()` 失败返回 `false`，被当成公网地址原样下发，外网手机解析失败后直接失败；`is_non_global_ip` 也同样漏判 CGNAT `100.64.0.0/10`。
- **修复方向**：保留原始 `reported_relay` 与公网推导地址作为双候选（并行竞争或失败后回退），而非单向丢弃前者；补全 CGNAT 网段判断并对内网主机名结合解析 IP 判断归属。

### M8. [rustdesk] 无头接管重试与拓扑恢复多处失效：防抖吃掉重试预算、快照提前 `take` 丢失、GDI 错误循环退回 DXGI
- **三个独立且已核实的子问题**：
  1. **虚拟屏插入 20 次重试被防抖大量吞掉 & `reset_all` 跨进程无效**（`rustdesk/src/virtual_display_manager.rs:563-568, 614-632, 667-690, 924-977` + `rustdesk/src/server/display_service.rs:1141-1161, 1468-1485`）：`plug_in_headless` 一开始还没干活就先刷新 `LAST_PLUG_IN_HEADLESS_TIME`，3 秒内后续调用全报 `"Plugging in too frequently."`；外层重试睡 200ms × 20 次（约 3.8s），快速失败时约 15+ 次全被防抖吃掉，真正调驱动的只有 `t≈0` 和 `t≈3.2s` 两次（首次异步安装时第 0 次内部 `ERROR_NO_MORE_ITEMS` 最多自旋 3s，驱动注册就绪后 `is_driver_installed()` 变真不再自旋，后续仍会被防抖吞掉）。另外 `reset_all()` 依赖进程内原子计数 `VIRTUAL_DISPLAY_COUNT`（新进程里为 0），跨服务重启清不掉残留虚拟屏却返回 `Ok(())`，使重建分支（`display_service.rs:1473-1484`）误把状态标志全重置。
  2. **拓扑恢复快照先 `take()` 再恢复，失败即永久丢快照**（`display_service.rs:1211-1248` + `rustdesk/src/virtual_display_manager.rs:1529-1556`）：`HEADLESS_TOPOLOGY.take()` 先把快照删了，内部 `restore_headless_display` 返回 `()` 且把 `ChangeDisplaySettingsExW` 错误仅记 warn 吞掉，外层只看线程是否 panic 就打印 `"Restored physical display topology..."`。在锁屏/UAC 安全桌面等 `DISP_CHANGE_FAILED` 场景下恢复失败后**不重试且快照丢失**，物理屏停留在错误位置/非主屏。另外开盖后只要还有远程连接（`:1232-1248`）就不恢复物理主屏，本地用户掀开盖子看到桌面图标/开始菜单都在不可见的虚拟屏上，直到远程全断；恢复时也会盲套旧快照覆盖期间手动调整。
  3. **便携服务 GDI 偶发一次错误就被踢回未就绪 DXGI 死循环**（`rustdesk/src/server/portable_service.rs:515-525, 590, 604-619, 1049-1054`）：GDI 模式下只要一次非 `WouldBlock` 错误（如切分辨率瞬间 BitBlt 失败），`if gdi || ...` 就 `c = None` 销毁采集器；但 `dxgi_failed_times` 此前被成功帧清零为 0 且 GDI 下不累加，下一轮重建 `dxgi_failed_times > MAX_DXGI_FAIL_TIME`（`5`）为 false 不 `set_gdi()` → **退回本来不通的 DXGI，连续失败 6 次（或 4 次初始 `WouldBlock` + 500ms）后再回 GDI，循环往复**。同时销毁时把 `ADDR_CAPTURE_WOULDBLOCK` 写 `FALSE`（`:616`）使客户端收到 `ErrorKind::Other` 连编码器也一起重建，放大卡顿闪断。
- **修复方向**：`plug_in_headless` 只在实际下发插拔后更新节流时间，外层重试按总 deadline（建议 15~30s）等待；`reset_all` 按实际枚举到的 Amyuni 数量拔除并如实返回结果；`restore_headless_display` 返回 `Result`，成功后才清快照，失败退避重试，开盖后优先把主屏标志还给物理屏；便携 GDI 错误保持 GDI 重试（仅连续 GDI 失败超阈值才重建且重建后仍用 GDI），重建间隙写 `WOULDBLOCK=TRUE`。

### M9. [rustdesk] "禁止连接本机"只比字符串，用 `@server`、`/r` 后缀或本机 IP 即可绕过自连
- **位置**：`rustdesk/flutter/lib/desktop/widgets/uu_desktop_home.dart:198-206, 224-231`、`rustdesk/flutter/lib/models/account_sync_model.dart:212-221`、`rustdesk/flutter/lib/desktop/widgets/uu_design.dart:134-136`、`rustdesk/flutter/lib/common.dart:2577-2650`、`rustdesk/src/client.rs:601-633`。
- **触发后果**：
  - 输入 `<本机ID>/r`、`<本机ID>\r`（`connect()` 后续调 `mainHandleRelayId` 识别为强制中继，直接走已配置的服务器与 key 立即自连成功）或 `<本机ID>@<服务器>` 均可绕过 `cleanId == effectiveMyId` 检查，Rust 底层无自机校验；自连成功后出现屏幕无限套娃、键鼠回环、CPU/GPU 打满，甚至触发无头拓扑切换。
  - 输入 `127.0.0.1` 或本机局域网 IP 同样绕过前端检查并把 `"127.0.0.1"` 等脏 ID 同步进账号设备表（与 M4 联动）；若本机开启了直连端口 21118（`direct-server = "Y"`，默认关闭），还会直接建立本地 TCP 自连。
- **修复方向**：把自连拦截下沉到公共 `connect()` / Rust `Client` 入口：剥离 `@...` 与 `/r` / `\r` 后缀后与 `Config::get_id()` 比对，同时拒绝 loopback 和本机网卡 IP；同步到账号前校验 ID 合法性。

### M10. [app] 按键方案云端合并与本地保存在不同线程无锁"读-改-写" `SharedPreferences`，会丢方案甚至反向抹掉云端数据
- **位置**：`app/app/src/main/java/com/uurustdesk/KeyMappingPlan.java:466-512, 530-543, 576-590`、`app/app/src/main/java/com/uurustdesk/MainActivity.java:108, 385-386, 1306-1307, 1419, 1430-1442`（在后台单线程 `accountTasks` 里调 `mergeRemoteKeymaps`）。
- **触发后果**：
  - 当用户在首页触发账号同步后快速进入远程会话（`syncAccountKeymaps` 排在 `refreshAccountDevices` 之后仍在途），后台 `mergeRemoteKeymaps` 与主线程 `Store.persist` 会无锁并发读改写同一个 prefs key `"plans"`，后写覆盖先写。
  - `mergeRemoteKeymaps` 是静态方法，不会刷新当前会话已创建的 `keyMappingStore.own`（`Store` 仅在构造时加载，无 reload 方法；`notifySyncChanged()` 只负责触发 `uploadAccountKeymaps()` 上传而非重载）。用户本次看不到新同步方案，随后会话内任意一次保存/删除都会用过期的 `own` 调用 `persist()`，**不仅覆盖本地刚合并的新方案，还会紧接着调用 `PUT /api/account/keymaps` 把过期列表上传反向抹掉服务端方案**。
  - 合并策略本身也是同 `id` 远端无条件覆盖本地未上传修改，远端删除的方案被本地 union 合并"复活"并重新上传。
- **修复方向**：对方案读写加统一串行锁并在 `Store` 增加从 prefs 重新加载 `own` 的方法（合并不触发回写覆盖），合并策略引入方案级更新时间与墓碑（tombstone）避免删后复活。

### M11. [app] Android 票据交互三处状态漏洞（漏 401 清理、重连跨轮次回调串扰、普通设备阻塞取票）
- **位置**：`app/app/src/main/java/com/uurustdesk/MainActivity.java:108, 526-551, 798-821, 1391-1401, 1423-1441`、`AccountSyncClient.java:23-24, 155-157, 294-295`、`RemoteView.java:140-150`。
- **问题**：
  1. **漏 `res.unauthorized()` 处理**：免密取票回调（`:812-817`）以及 `syncConnectedDeviceToAccount`（`:1391-1401`）、`uploadAccountKeymaps`（`:1437-1441`）、`syncAccountKeymaps` 上传分支（`:1423-1425`）均未在 `unauthorized` 时调 `clearLocalAccountState()`。账号在他端改密或登出后，在会话内多次重连会反复以失效 token 请求 401（直到退回首页触发 `refreshAccountDevices` 才清理）。
  2. **重连重置标志但未作废在途请求且缺少 `!authenticated` 校验**（`:528` + `:808-818`）：重连复用了同一个 `connection` 对象，回调只比对 `connection == owner` 与 `targetId`，不校轮次也不校 `!authenticated`。尽管 `accountTasks` 为单线程 FIFO，旧轮次请求 A 仍在途时发起轮次 2 的请求 B，若 A 失败（如断网触发重连）会在轮次 2 弹出密码框并在随后被 B 覆盖清空输入；若 A 先成功认证轮次 2 而 B 随后失败，B 仍会在**已认证的远程画面上弹出密码输入框**；A 也可能在轮次 2 尚未收到 `input-password` 时提前触发回调。
  3. **未开启免密的设备也先阻塞取票才弹密码框**（`:798` 未前置优化）：API 网络黑洞时单次请求最坏等满 connect 6s + read 8s = 14s（排在慢 `fetchDevices`/`fetchKeymaps` 之后时更久），期间界面只显示无取消按钮的 `"正在使用同账号免密认证"`（仅系统返回键可断开整个连接，无法跳过取票直接输密码）。
- **修复方向**：补齐上述回调的 `unauthorized()` 处理；给票据请求分配递增轮次序号并在重连/已认证/手动提交密码/断线时递增作废在途回调；取票等待期间提供可跳过/并行弹密码输入框的交互。

### M12. [server] 免密票据可在运行期内 `[exp, exp+60]` 窗口被二次重放，且先消费后查库
- **位置**：`server/src/account_api.rs:24, 34, 906-956`；`server/Cargo.lock:2297-2298`（锁定 `jsonwebtoken 8.1.0`）。
- **因果链**：
  1. **无需重启即可重放（关键漏洞）**：免密票据 TTL 为 60s（`:24`），`:906` 使用 `Validation::new(Algorithm::HS256)`，在 `jsonwebtoken 8.1.0` 中默认 `leeway = 60`（允许 `exp` 过期后 60 秒内仍通过验签，实际有效期 120s）。然而 `:935` 清理已消费表 `consumed_tickets` 时写的是 `consumed.retain(|_, exp_ts| *exp_ts > now_ts)`，按**原始 `decoded.exp`** 剔除记录。这意味着一张已被使用过的票据在到达 `exp` 时立即从 `consumed_tickets` 中被删除，但在 `[exp, exp + 60]` 这 60 秒窗口内仍能通过 JWT 校验，**无需重启 `hbbs` 即可被二次重放**。
  2. **内存存储 + 先消费后查库**：`consumed_tickets` 仅存内存，重启可重放；且 `:940` 在查询 DB 开关（`:942-956`）之前就 `insert` 标记已消费，DB 临时 500 会白白烧掉合法票据。
  3. **`requester_peer_id` 校验可传空绕过**：`:923-929` 含 `&& !requester_peer_id.is_empty()`，且被控传入的 `lr.my_id`（`connection.rs:2708, 3260`）本就是主控自报字段，无法防票据盗用（`target_peer_id`、`sub` 和签名才是有效防线）。另 `:933` 的 `if let Ok` 虽在源码层面呈 fail-open 写法，但因 release 构建设置了 `panic = 'abort'`，锁中毒仅在 debug/test 构建可达。
- **修复方向**：设置 `validation.leeway = 0`（并确保清理阈值 ≥ `exp + leeway`）；把消费记录移到全部校验通过之后，并将已消费 `jti` 持久化到 SQLite（定期清理过期项）。

---

## 三、低危与工程健康问题

### 服务端与跨端边角
1. **地址簿 `/api/ab/personal` 注册成 `GET`（客户端发 `POST`）→ 405 阻断 404 legacy 降级**：`server/src/account_api.rs:1242` 注册 `get(handle_ab_personal)`，而客户端 `rustdesk/flutter/lib/models/ab_model.dart:265-292` 发 `POST` 且仅在 404 时降级拉取已实现的 legacy `GET /api/ab`。对本仓自绘桌面端**无用户可见影响**（`connection_page.dart:307-320` 已替换为 `UuDesktopDevicePane`，`autocomplete.dart:183` 在桌面端是不可达死 UI，仅在每次 `refreshCurrentUser` 后后台白跑一次 405）；但当原版/第三方 RustDesk 客户端或 Flutter Mobile 对接本服务端时地址簿会彻底失效（若仅改为支持 `POST` 返回 `guid`，后续还会因缺失 `POST /api/ab/tags/:guid`、`POST /api/ab/settings`、`POST /api/ab/shared/profiles` 继续报错）。如意图走 legacy，直接删除 `/api/ab/personal` 路由即可。
2. **字段配额与 CLI 密码长度校验不一致**：`device_name`/`hostname`/`platform` 及 `devices[]` 数组无长度/条数上限，结合 `axum 0.5.5` 无默认请求体上限，合法账号可写超大 TEXT 拖慢共享 SQLite（`database.rs:81` 连接池默认仅 1 连接）；CLI `rustdesk-utils` 允许密码 73–128 字节（`utils.rs:162`，按 UTF-8 字节判断）被 `bcrypt 0.13` 静默截断为 72 字节，而 API 是 `>72` 拒绝且最小长度按字符数（`account_api.rs:633-634`），两端不一致。
3. **迁移吞错与内网判断漏 CGNAT**：`database.rs:165-174` 两条 `ALTER TABLE` 用 `let _ =` 吞掉所有错误（升级旧库遇到磁盘满/锁冲突会带残缺列启动，后续 SQL 报 `no such column`，新库不受影响），建议照 `:175` 用 `pragma_table_info` 判断后再迁移；`rendezvous_server.rs:1424-1434` 的 `is_non_global_ip` 漏 RFC 6598 CGNAT `100.64.0.0/10`（Tailscale/运营商大内网），会把 `100.64.x.x` 中继当公网地址下发。
4. **HTTP 明文 + 永久 token 架构提醒（刻意设计，但部署风险高）**：服务端关掉了 `validate_exp` 且不签 `exp`（`account_api.rs:46-47, 370-375, 386-395`），token 长期有效；客户端自动推导默认 `http://` 明文且 Android `usesCleartextTraffic=true`（`AndroidManifest.xml:9`）。只要 `-ExposeApi` 对外暴露 `21114` 或不走 HTTPS 反代，账号密码和永久 token 在链路上裸奔，嗅探到 token 即可给所有开启免密的设备签票据。另外 `rustdesk/src/common.rs:1289-1294` 对 `https://...:21114` 且未开 `allow-https-21114` 会自动剥掉 `:21114`（打到 443），手动配 HTTPS API 端口时需避开 21114。

### 桌面端其他已核实小 bug
5. **开启"跟随控制端分辨率"会删用户已存的自定义分辨率配置**：`rustdesk/src/ui_session_interface.rs:1596-1603, 1632-1636` 在开启跟随时调 `set_custom_resolution(display, None)`，而 `client.rs:3935-3950` 的 `None` 分支是**从 `PeerConfig.custom_resolutions` 删除并 `save_config` 落盘**，每次收到对端 `SwitchDisplay` 都会触发。关闭跟随后用户原来的自定义分辨率已永久丢失。跟随分支直接 `return` 即可（`try_change_init_resolution` `:1646` 已跳过应用）。
6. **免密开关同步失败不回滚本地显示**：`account_sync_model.dart:163-173` 先改本地 option 和 `Rx` 值再上传服务端，返回非 2xx 错误时 UI 只 toast（`uu_desktop_home.dart:937-950`）不回滚 Switch；快速连拨两次还可能因并发 `syncPeer()` 无序到达写入旧值。建议失败回滚或成功后再提交状态，并加防抖/串行保护。
7. **非服务模式托盘 "Quit" 用 `taskkill /F` 强杀**（`rustdesk/src/tray.rs:235-258`）：`/F` 不执行 Rust 析构与 `headless_shutdown_hook`（`display_service.rs:1098-1102`）→ 合盖接管中退出会留下"虚拟屏主屏 + 物理屏移位"的错乱布局；内层 exe 固定名 `rustdesk.exe` 且无路径/会话过滤，会把同机正在运行的其他 `rustdesk.exe`（如安装版）一并强杀。（注：非提权退出不会留下"无界面孤儿 `--portable-service`"——主 GUI 退出后 `portable_service.rs:704-754` 监听的 IPC 断开会触发退出与 3s watchdog；若主 GUI 本身也提权，则 GUI 与服务一同存活，仅托盘自身退出。）
8. **便携托盘 IPC 巡检过脆与 `AuthedConnID::drop` 阻塞 Tokio worker**（`rustdesk/src/tray.rs:313-375`、`rustdesk/src/server/connection.rs:7477`）：非服务模式下，托盘只要连上过一次 IPC，断联后 `:366` 即把 `consecutive_failures` 置为 1，1s 后重试连接只要**单次失败**（共约 2s，拓扑切换卡顿时极易发生）就会累计到 2 永久退出托盘，自启隐藏窗口场景失去从托盘恢复窗口的入口；`AuthedConnID::drop`（`:7477`）在 Tokio worker 线程上同步跑 `reset_virtual_displays_for_disconnect`（含互斥锁、线程 `.join()`、IOCTL 与 `sleep`），建议改为投递到专用工作线程异步执行。

### Android 其他已核实小 bug
9. **首页未同步"最近设备"在线状态在账号同步时被重置闪烁**（`MainActivity.java:1359-1383`、`HomeView.java:385-404`、`NativeSession.java:77-95`）：`applySyncedDevices` 构造的 `serverStatuses` 只含账号同步设备，传给 `setPeerStatuses` 后它对未包含的设备一律取 `UNKNOWN` 并 `clear()` 清空缓存；紧接着 `startPeerChecks()` 把这些刚被清空的"最近连接"设备又标为 `CHECKING`（`7eb43e9` 只修了比较顺序，没修部分 map 全量清空缓存的根子）。至于 `checkPeers` 8s 超时/失败返回空 map 刷成 `UNKNOWN`，`NativeSession.java:93` 注明是有意避免网络故障时误显示旧在线态。建议拆出"合并更新"与"全量清空"两个方法（保留 `MainActivity.java:1033` 切服清空语义）。
10. **JNI 入口缺少 `catch_unwind` 与 `.lock().unwrap()`（仅 debug/unwind 构建适用）**（`app/native/overlay/src/uu_android.rs:324, 326, 568, 600, 629-692` 等）：worker 循环外的 `*ACTIVE.lock().unwrap() = None`（`:692`）和全部 17 个 `extern "system"` JNI 入口未包 `catch_unwind` 且广泛使用 `.lock().unwrap()`。**但需注意**：正式 APK 通过 `app/scripts/build-rustdesk-core.sh:129-130` 以 `--release` 构建，上游 `Cargo.toml` 设为 `panic = 'abort'`，在 release 构建中任何 panic 都会直接 abort、不会发生锁中毒，`catch_unwind` 和 `PoisonError::into_inner` 在 release APK 中无运行时效果（仅 debug 构建或改用 `panic = 'unwind'` 时有效）。

### 测试与脚本（已实测/源码确认）
11. **全量 `flutter test` 与 `flutter analyze` 目前必失败**：`rustdesk/flutter/test/cursor_size_test.dart:314-321` 创建 `ImagePaint` 缺少必填参数 `showRemoteCursor`（定义在 `lib/desktop/pages/remote_page.dart:1133`），导致 `flutter test` 跑不全量、`flutter analyze` 恒有 1 个 `error`（CI/回归门禁形同虚设）。补上参数即可恢复。
12. **定制遗留孤儿死代码/未用项**（按规范只提醒，未删）：
    - Dart warning：`lib/desktop/widgets/remote_toolbar.dart:343-344, 348-349` 4 个未使用字段、`lib/desktop/pages/connection_page.dart:19` 与 `lib/common.dart:3` 未使用 import。
    - `AccountSyncModel.requestSameAccountTicket`（`account_sync_model.dart:175-210`）无任何**生产代码**调用方（但被 `test/account_device_sync_test.dart:369, 373` 单测覆盖，清理时需同步调整测试），且内部 `target_peer_id` 未 strip `@`（若日后启用会踩 M4 的坑）；`_deriveApiFromIdServer` 在常规桌面运行时被 `mainGetApiServer()` 短路。
    - Rust `server` warning：`peer.rs:185 is_in_memory` 与 `rendezvous_server.rs:999 handle_udp_punch_hole_request` 均自上游初始导入起即未调用。
13. **辅助脚本小 bug**：
    - `scripts/mstsc-keep-rendering.ps1:8, 24`：`$path` 注册表键不存在时 `Get-Item` 直接抛错终止（`ErrorActionPreference='Stop'`），全新机器首次运行报错；修复时应在 `-Action Enable` 且受 `ShouldProcess` 保护下创建父键（不要在只读 `Status`/`Undo`/`-WhatIf` 中改写注册表）。
    - `scripts/test-live-relay.py:133, 135, 148, 183, 204, 214`：`host = options["custom-rendezvous-server"].split(":")[0]` 对 IPv6 直接切坏且忽略 ID 服务器自定义端口，21114/21115/21116/21117 全部写死，且忽略 `relay-server` 配置与服务端下发的 `relay_response.relay_server`。

---

## 四、已核查并排除的疑点（确认没有问题，避免重复排查）

- **`hbbs --api-port` 不会用默认值覆盖环境变量或配置文件（已证伪的初版疑点）**：`server/src/main.rs:20` 的 `--api-port=[NUMBER(default=21114)]` 通过 `clap 2.34.0` 的 `args_from_usage` 解析。实查 `clap-2.34.0/src/usage_parser.rs:75-107` 证实，`UsageParser` 不解析 `(default=...)`，整个方括号内容仅作为帮助文档的占位符存入 `val_names`，`default_val` 始终为 `None`。未显式传入 `--api-port` 时 `matches.args` 中根本不包含 `"api-port"`，因此环境变量 / `.env` / `--config` 中的 `API_PORT=0` 可以正常关闭 API，`rendezvous_server.rs:238` 的 `default_api_port = (port - 2).max(0)` 在自定义 `-p` 时也真实生效（仅存在非法非数字值会 `.unwrap_or` 静默回退默认端口与帮助文本写死 `21114` 的微小瑕疵）。
- **Android JNI 签名与补丁构建顺序**：`NativeSession.java` 全部 17 个 native 方法 + 2 个回调与 `uu_android.rs` 导出符号、描述符、`onNativeFrame`/`onNativeEvent` 参数逐一匹配；未开 R8 不会混淆回调；`build-rustdesk-core.sh` 先复制 overlay 再顺序 `git apply`，各 patch 行段不相交，`release.sh` 在独立 `--network none` 容器离线签名并校验 `.so`。
- **票据认证安全主骨架正确**：票据传输在加密连接内直发不哈希、不写 `PeerConfig.password`（`remember=false`）、不污染已存密码；票据与登录 JWT 因必填字段和 `purpose` 不同不能互换，HS256 算法固定防 `alg=none`；改密 CAS 自增 `token_version` 使旧 token 全失效，原密码输错返回 400 不会误登出；验票后仍正常走 2FA 检查。
- **数据库与服务端 SQL**：自定义 SQL 全部 `?` 参数绑定无注入；非测试代码无违规 `.unwrap()`/`.expect()`，无跨 `.await` 持锁死锁；改密 CAS 与 JWT 密钥数据库持久化收敛逻辑正确。
- **NAS `-PortOffset` 部署端口映射本身自洽**：compose 右侧固定容器端口 `21114/21116`，左侧宿主机端口加偏移，`PortOffset` 上限 `44416` 恰好保证 `21119 + offset ≤ 65535`；`RUSTDESK_API_BIND=127.0.0.1` 绑在宿主机映射侧配置正确（前提：重跑脚本时参数保持一致，因脚本每次重写 `rustdesk.env`，此点 `AGENTS.md` 已声明）。
- **帧确认/FPS/重连细节**：`eb69348` 的 std mpsc 跑在独立 OS 采集线程、非阻塞 `send`，无 tokio 卡死与 ACK 死锁，FPS `clamp` 无除零；桌面断线重连会重新请求新 `jti` 票据而非重放旧票（旧任务会 `abort`）；Android 重连重置票据标志**不会**形成无限重连死循环（密码/票据被拒走 `re-input-password` 不置 `connection_interrupted`，断线重试上限 3 次）；打洞超时 `[800,1600,3000,6000]` 为桌面与 Android 一致的有意调参（测试明确要求覆盖 hbbs 窗口 ≥10s），不计为缺陷；`--autostart` 不提权时不拉便携服务属 `AGENTS.md` 明确声明的既定取舍（但建议在 UI `'Start on boot'` 旁提示"未安装系统服务时，自启后在锁屏/UAC 界面不可远控"，避免用户误当无人值守开关）。

---

## 五、建议的修复顺序

1. **第一批（止血与防事故）**：H1（静止 0.1s 切 GDI 与 VRAM 降级）、H2 + H3（服务端未认证 bcrypt 阻塞/穿透/内存泄漏 + `axum 0.5.5` 请求体上限）、M12（免密票据运行期内 60s 窗口可重放 + 先消费后查库）、H5（托盘 Stop service 删服务）。
2. **第二批（升级与连接正确性）**：H6（便携覆盖锁文件新旧混杂）、H4（已安装服务 SYSTEM token 跨用户残留）、M1（API base URL 统一 + 防发去官方服务器）、M2（限流改 IP+账号并拆分登录/改密计数）、M6（票据被拒回退已存密码与退出账号同步关免密）、M4/M5（`peer_id` 规范化与地址簿/重命名备注语义）。
3. **第三批（状态一致性与无头稳定性）**：M3（双模型状态撕裂与代次保护）、M7（中继候选回退）、M8（无头防抖/快照/GDI 循环）、M9/M10/M11 及低危项；同时先修 `cursor_size_test.dart`（低危 11）让全量测试和 `analyze` 恢复可用作回归门禁。

---

## 六、修复执行与验证记录（2026-12-25）

> 由 7 个并行 subagent 按互斥文件白名单分组修复并逐组自测，随后在主工作树统一做跨组回归与契约核对。所有改动均在工作树中（未提交）。

| 条目 | 状态 | 关键落点与说明 |
|---|---|---|
| H1 | 已修复 | `video_service.rs`：仅首帧有效编码成功前允许 `WouldBlock` 切 GDI，无头跳过；删除首帧前 GDI 失败 `bail!`（改 3s 冷却重试 + 日志节流）；`portable_service.rs` 改用会话级 `ever_captured_frame`。 |
| H2 | 已修复 | `account_api.rs`：`bcrypt` 全部走 `spawn_blocking`（并发上限 6）+ 临界区预占限流（防穿透）+ dummy bcrypt 防时序枚举 + 长度上限。 |
| H3 | 已修复 | 全局 `from_fn` 请求体上限 1MB（含 chunked 累积与 413/Connection close）、`login_failures` 每次清扫空/过期项 + 1 万 key 容量上限。 |
| H4 | 已修复 | 服务进程 token 仅驻内存（写内存并记录活跃控制台 SessionId，切 Windows 用户验票拒绝），清理 SYSTEM `LocalConfig` 磁盘残留；GUI 仍写当前用户私有 `LocalConfig` 保留免登；Dart `restoreSession` 幂等回灌非空 token / 单次清理空 token。 |
| H5 | 已修复 | `tray.rs` 彻底删除 `"Stop service"` 菜单构建与处理分支及孤儿变量。 |
| H6 | 已修复 | `libs/portable`：命名互斥锁防并发解压；覆盖前按精确映像路径优雅/终止旧进程；文件 MD5 与写入结果强校验、失败中止且不写新 `meta.toml`、不启动残缺内层 exe。 |
| M1 | 已修复 | 桌面 Rust、桌面 Dart、Android 三端统一契约 1 推导；空配置返回空串并全链路禁止发请求（不再发往 `admin.rustdesk.com`）；Dart 改用 `mainGetOption` 读原始 `api-server` 不剥 `:21114`。 |
| M2 | 已修复 | 限流改 `IP + username`（`into_make_service_with_connect_info`；仅 loopback 反代对端采纳 XFF 首段 IP）；`login:` 与 `pwd:` 独立计数命名空间。 |
| M3 | 已修复 | `UserModel.reset` 单向联动 `AccountSyncModel`（防循环）；`AccountSyncModel` 代次 `_gen` + token 快照校验防迟到 401/慢登录覆盖新会话；`logOut`/`refreshCurrentUser` token 快照保护；`setServerConfig` `await logOut`；登录弹窗 busy 禁遮罩/Esc 关闭；失败不再弹成功 toast。 |
| M4 | 已修复 | 服务端与三端统一契约 2 规范化与 `1..=64` 字母数字合法性校验；在线查询/票据/改名/删除统一纯 ID 并兼容历史带 `@` 记录；IP 等脏 ID 不再入库。 |
| M5 | 已修复 | 服务端新增 `set_account_device_alias` 区分地址簿显式改名（`custom_name=1` 可覆盖）与自动同步保护；空名清 `custom_name=0` 并回填 `hostname`；Android 未绑定设备重命名弹确认框、非法 ID 拦截提示。 |
| M6 | 已修复 | 被控票据拒验仍回 `PASSWORD_WRONG`（保 Android/旧主控兼容）；桌面主控用票据失败且已存 `config.password` 非空时自动回退一次已存密码，预取判断纳入已存密码、预取等待收敛；`/api/logout` 容错解析可选 `peer_id` 关闭免密，桌面 Dart 与 Android（新增带兜底的 `nativeLocalId` JNI 获取本机 ID）均携带 `peer_id`。 |
| M7 | 已修复 | Android 补丁与桌面 `client.rs` 均改多候选按序回退（`reported_relay` / `configured_relay` / 公网推导，单次超时收敛）；删除 `uu_android.rs` 无条件清空 `relay-server`；三处（含服务端）`is_non_global_ip` 补 CGNAT `100.64.0.0/10`。 |
| M8 | 已修复 | `plug_in_headless` 仅实际下发 IOCTL 前记节流时间，外层 25s deadline 重试区分节流；`reset_all` 按实际枚举拔除并如实报错；拓扑快照成功才清除 + 2/5/10/30s 退避 + 开盖归还物理主屏且不盲套旧相对位置；便携 GDI 原地重试（>10 次才重建且保持 GDI）与 `WOULDBLOCK=TRUE`。 |
| M9 | 已修复 | Dart 公共 `connect()` 与 Rust `Client::start` 双层拦截自连（剥 `@`、`/r`、`\r` 后比本机 ID，拦 `localhost`、loopback、本机网卡 IP）。 |
| M10 | 已修复 | `KeyMappingPlan` 全局 `PLANS_LOCK` 串行化、`Store.reload()` 合并后刷新活动实例且不回写；`updatedAt` + 独立本地墓碑（云端 `plans` 数组内嵌兼容墓碑对象，旧客户端读取自动跳过）；实测 3 线程并发读写零丢失。 |
| M11 | 已修复 | 补齐取票/同步/方案上传/合并的 401 清理；`ticketAttemptGen` 轮次 + `!authenticated` 校验作废在途回调；已知未开免密设备直接走密码流程，未知设备提供带“输入密码/断开”可跳过弹窗，独立取票线程池与 4s/6s 超时。 |
| M12 | 已修复 | 票据 `leeway = 0`；消费记录移到全部校验（含 DB 开关）通过后；`consumed_tickets` 落 SQLite 并在重启后防重放，`ticket_consume_lock` 防并发同时验票；验票端 `requester_peer_id` 必填非空（兼容签发端历史空值票据）。 |
| 低危 1/2/3 | 已修复 | 删除 `/api/ab/personal` GET 路由使客户端 404 降级 legacy `GET /api/ab`；字段/数组配额与 CLI 密码 ≤72 字节对齐 API；`ALTER TABLE` 改 `pragma_table_info` 判断后迁移并传播真实错误；服务端补 CGNAT。 |
| 低危 4 | 不改代码 | 刻意设计（HTTP 明文 + 长期 token），属部署侧提醒，保留架构不变。 |
| 低危 5/6 | 已修复 | 跟随控制端分辨率不再 `set_custom_resolution(None)` 删已存配置；免密开关先上传成功再改本地、失败不改本地并加序号防乱序。 |
| 低危 7/8 | 已修复 | 托盘 Quit 删除 `/IM` 强杀，先发 IPC `Data::Close` 触发主 GUI `atexit` 无头恢复，8s 后按精确路径 PID 兜底；托盘 IPC 巡检阈值放宽到 15 次且断联归零累计；`AuthedConnID::drop` 改独立 OS 线程执行重置。 |
| 低危 9/10 | 已修复 | `HomeView.mergePeerStatuses`（合并不清空最近设备）与 `setPeerStatuses`（切服全量）拆分，消除同步闪烁；`uu_android.rs` 全部锁操作改中毒恢复、17 个既有 JNI 入口包 `catch_unwind` 并保留各自返回语义。 |
| 低危 11 | 已修复 | `cursor_size_test.dart` 补 `showRemoteCursor: false.obs`，`flutter analyze` 恢复 0 error、全量 `flutter test` 可跑通。 |
| 低危 12 | 部分处理 | `requestSameAccountTicket` 的 `target_peer_id` 已规范化；死代码/未用字段按仓库规范只提醒不删（analyze 剩余 10 warning/309 info 与基线完全一致）。 |
| 低危 13 | 已修复 | `mstsc-keep-rendering.ps1` 支持键不存在幂等 Status/Undo 与 Enable 自动建键（保留 PS 5.1 兼容）；`test-live-relay.py` 支持 IPv6/自定义端口偏移与 `relay_response`/`relay-server` 优先。 |

### 统一验证结果
- **服务端**：`cargo test --locked` 全部通过（lib 35/35 含 13 项新增回归、hbbr 12/12、`protobuf_recursion` 等全绿）；`cargo clippy --locked --all-targets` exit 0 无新增警告。
- **桌面 Rust**（Rust `1.75.0`）：`cargo test --locked --lib -- --test-threads=1` **277 通过 / 0 失败**；`--features flutter,hwcodec,vram` 全量 **306 通过 / 0 失败**（并行默认跑时 `trusted_devices` 共享 `Config2` 写盘竞争 flake 已在单线程与单测复跑中确认通过）；`cargo check --locked --lib --features vram` 通过。
- **桌面 Flutter**：`flutter analyze` **0 error**（无新增 warning/info）；`flutter test` **258 通过 / 3 skipped / 0 失败**。
- **Android Java**：Gradle `:app:compileDebugJavaWithJavac` **BUILD SUCCESSFUL**；JDK 17 `javac` 全量 31 个源文件编译通过；353 项 JVM 断言（含并发合并与契约边界）全部通过。后补的 `NativeSession.java` `javac` 复验 rc=0。
- **Android 补丁与 JNI**：模拟 Linux 构建流程（CRLF→LF、按 `build-rustdesk-core.sh` 顺序叠加 overlay 与 7 份补丁）全部干净 `git apply` 通过；新增中继逻辑抽取后 `rustc --test` 5/5 通过；`uu_android.rs` AST 解析通过。
- **编码与换行**：所有改动文件保持原有换行风格与 BOM 状态，`git diff --stat` 与 `git diff --ignore-cr-at-eol --stat` 完全一致，无换行噪音；未改动 `Cargo.toml`/`Cargo.lock`/`pubspec.lock` 或 `src/lang/`。

### 生效构建与待实机验证提醒
1. **必须重编产物才会生效**：
   - Android：本次改了 `app/native/rustdesk-relay-android.patch` 与 `uu_android.rs`，**必须执行 `.\build.cmd apk`（Docker 重编原生核心）重新打包安装 APK**，Java 层已做 `LinkageError` 兜底防止混用旧 `.so` 崩溃，但不重编 `.so` 则 M7、低危 10、`localPeerId` 不会生效。
   - 桌面：执行 `.\build.cmd exe` 重打便携 EXE（已安装服务模式的被控需同步升级服务）。
   - 服务端：重新 `cargo build --release` 或通过 `server/docker/deploy-nas.ps1`（带齐原有 `-PortOffset`/`-ExposeApi` 参数）重新构建部署到 NAS。
2. **需人工实机验证的场景**：安装服务下 `--vram` 画面长时间静止不降级；合盖/开盖、锁屏/UAC 安全桌面下的拓扑恢复与拔屏；多 Windows 用户快速切换下被控拒验与 GUI 重启免登；便携 EXE 在旧后台服务运行时覆盖升级。