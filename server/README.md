# RustDesk Server Program

[![build](https://github.com/rustdesk/rustdesk-server/actions/workflows/build.yaml/badge.svg)](https://github.com/rustdesk/rustdesk-server/actions/workflows/build.yaml)

[**Download**](https://github.com/rustdesk/rustdesk-server/releases)

[**Manual**](https://rustdesk.com/docs/en/self-host/)

[**Configuration & environment variables**](docs/environment-variables.md)

[**FAQ**](https://github.com/rustdesk/rustdesk/wiki/FAQ)

[**How to migrate OSS to Pro**](https://rustdesk.com/docs/en/self-host/rustdesk-server-pro/installscript/#convert-from-open-source)

Self-host your own RustDesk server, it is free and open source.

> [!IMPORTANT]
> **Need more features?** [RustDesk Server Pro](https://rustdesk.com/pricing.html) might suit you better.
>
> **Want to develop your own server?** Start with [rustdesk-server-demo](https://github.com/rustdesk/rustdesk-server-demo), a simpler starting point than this repository.

## How to build manually

```bash
cargo build --release
```

Three executables will be generated in target/release.

- hbbs - RustDesk ID/Rendezvous server
- hbbr - RustDesk relay server
- rustdesk-utils - RustDesk CLI utilities

You can find updated binaries on the [Releases](https://github.com/rustdesk/rustdesk-server/releases) page.

## Configuration

`hbbs` and `hbbr` can be configured with command-line flags, environment
variables, or an `.env` / config file. Run `hbbs --help` or `hbbr --help` to see
the available flags.

The most common options:

| Option | Flag | Env var | Applies to | Purpose |
| --- | --- | --- | --- | --- |
| Key | `-k` | `KEY` | hbbs, hbbr | `hbbs` loads/generates one by default |
| Bind address | `-b` | `BIND` | hbbs, hbbr | Local IP address to listen on (default: all interfaces; requires 1.1.17+) |
| Port | `-p` | `PORT` | hbbs, hbbr | Listening port (hbbs `21116`, hbbr `21117`) |
| Relay servers | `-r` | `RELAY-SERVERS` | hbbs | Override when the relay uses a different address or a non-standard port |
| Force relay | — | `ALWAYS_USE_RELAY` | hbbs | `Y` disables direct connections |
| Log level | — | `RUST_LOG` | hbbs, hbbr | e.g. `debug` (default `info`) |

See **[docs/environment-variables.md](docs/environment-variables.md)** for the
full list of variables, the file/flag/env precedence rules, database and relay
bandwidth tuning, Docker image variables, and examples.

## 一键构建并部署到 NAS

在 Windows PowerShell 中从仓库根目录运行（替换 NAS 用户名、地址和独立部署目录）：

```powershell
.\server\docker\deploy-nas.ps1 -Nas nasuser@192.168.1.20 -DeployPath /volume1/docker/rustdesk
```

SSH 不是 22 端口时加 `-SshPort 2222`。请在 Windows PowerShell 中运行，不要在 Git Bash 里执行：Git Bash 会把 `/volume1/...` 改写成 `C:/Program Files/Git/volume1/...`，导致 `-DeployPath` 参数校验失败。部署前确认：

- 本机的 Linux Docker 引擎已启动，且有 Docker Buildx；本机能访问镜像和 Rust 依赖源。`-Nas` 也可使用 SSH 配置中的主机别名；并行部署时若使用别名，建议显式传入 `-RelayHost`。
- NAS 已启用 SSH，安装了 Docker 和支持 `up --wait` 的 Compose v2。SSH 用户无需交互即可运行 `docker`，并能写入部署目录。先用 `ssh` 核对并信任 NAS 主机密钥，配置 SSH 密钥登录。脚本支持 `linux/amd64` 和 `linux/arm64`，自动读取 NAS Docker 的架构；跨架构构建需要本机 Buildx 支持目标平台。
- 当前仓库快照没有 `server/libs/hbb_common`。请将 `https://github.com/rustdesk/hbb_common` 的 `69cea8dafee147848ae88702029f4bf7df7224c3` 提交检出到 `server/libs/hbb_common`，确认该目录下的 `Cargo.toml` 存在。该提交来自与本仓库 `server/Cargo.lock` 一致的上游服务端检出。脚本使用 `Cargo.lock` 构建，不会自动拉取不确定版本的共享源码，也不会回退到官方镜像。
- 选择专用部署目录，并确保 NAS 上没有其他服务占用 RustDesk 端口。脚本会覆盖该目录的 `rustdesk.compose.yml` 和 `rustdesk.env`，更新时会重启容器；请勿同时对同一 NAS 运行多次部署。若要与现有实例并行运行，使用不同目录并加 `-PortOffset 100`（外部端口变为 `21214–21219`）；客户端 ID 服务器和中转服务器需分别带 `:21216` 和 `:21217`。如果 SSH 地址与客户端使用的地址不同，加 `-RelayHost` 指定客户端可达的地址。

脚本从本仓库编译 ID 服务 `hbbs` 和中转服务 `hbbr`，通过 SSH 传输镜像，无需镜像仓库。两个容器共享 `<部署目录>/data`，用于保留密钥和数据库。升级前请备份此目录，重新运行同一命令即可更新，不要删除 `data`。如果 NAS 共享目录会把私钥文件自动改成 `0700`，请在首次部署时加 `-UseNamedVolume`，改用 Docker 命名卷保留数据；之后更新时继续使用该参数，不要用 `down -v` 删除卷。不要在已有数据的部署上直接切换存储模式。

客户端的 **ID 服务器**填写 NAS 的可达地址，**Key** 使用 NAS 上 `data/id_ed25519.pub` 的内容。同一地址上的默认中转端口为 `21117/TCP`，**中转服务器**可留空。原生客户端还需要 `21115/TCP` 和 `21116/TCP+UDP`；Web 客户端另用 `21118–21119/TCP`。

账号同步 API 的 `21114/TCP` 默认只映射到 NAS 的 `127.0.0.1`。需要从其他设备使用账号同步时，推荐在 NAS 上配置 HTTPS 反向代理到 `http://127.0.0.1:21114`，并把 HTTPS 地址填入客户端，不要直接向公网开放明文 API。若确实需要直接暴露（例如光猫已做端口映射且只在内网使用），部署时加 `-ExposeApi`，API 会绑定到 `0.0.0.0`；重跑部署脚本会重写 `rustdesk.env`，因此每次都要带上该参数，否则会退回只绑本机。开启 `-PortOffset` 后，API 会随之改为 `21114 + 偏移量`（默认 `-PortOffset 100` 时为 `21214`），反向代理目标和端口映射也要同步修改。

部署失败时，可在 NAS SSH 会话中进入部署目录，运行：

```sh
docker compose --env-file rustdesk.env -f rustdesk.compose.yml ps
docker compose --env-file rustdesk.env -f rustdesk.compose.yml logs --tail=100 hbbs hbbr
```

## Installation

Please follow this [doc](https://rustdesk.com/docs/en/self-host/rustdesk-server-oss/)

## 修改账号登录密码

独立 Android 客户端在「账号同步 → 修改登录密码」，Flutter 桌面端在首页账号卡片，Flutter 移动端在「设置 → 账号」，Web 端在顶部锁图标，旧 Sciter 客户端在菜单中提供修改入口。输入原密码、新密码和确认新密码即可修改。新密码至少 6 个字符，UTF-8 编码最多 72 字节，不能与原密码相同。

各端统一调用 `POST /api/account/password`，使用 `Authorization: Bearer <access_token>`，JSON 请求体为 `{"old_password":"原密码","new_password":"新密码"}`。成功返回 `{"ok":true}`，账号的所有旧登录凭证立即失效，各客户端需要使用新密码重新登录。此功能需要同步更新 `hbbs` 与客户端。
