# DroidBox

DroidBox 是面向自托管环境的 Android 设备自动化网关，通过 Docker Compose 运行：

- **Core（必选）**：管理共享 ADB、设备注册与隔离 Worker，对外提供 **MCP Streamable HTTP** 接口（`/mcp`），供支持 MCP 的 Agent 直接操作 Android 设备；另支持可选的 **HTTPS Android Agent 模式**（无需 ADB，手机安装独立 Agent 应用并手动开启会话，可独立运行或与 ADB 并存）。
- **Web（可选，`--profile web`）**：提供简洁中文设备控制台，支持状态查看、Agent 一次性二维码配对与网页一键解除配对、ADB 设备只读投屏与带租约人工接管、以及 ADB `Download` 目录文件收发。

> [!WARNING]
> **安全与信任边界**：所有入口共享**单一对外端口**（`DROIDBOX_PORT`，默认 `8080`）：`/ui/`（Web 控制台）、`/mcp`（MCP）、`/agent/v1/`（可选 Agent）。
> - 默认 ADB Compose 仅绑定 `127.0.0.1`，`/mcp` 本机无鉴权，`/ui/` 启用操作员 HTTP Basic 登录（用户名 `operator`，密码每次启动 Web 重新生成）。
> - 启用 Agent 模式（`compose.agent.yaml`）后：`/mcp` 需要独立 Bearer 令牌（`agent_cli mcp-token`），`/agent/v1/` 使用设备令牌，Core 管理口改用私有 Unix 套接字。
> - **直连局域网 HTTP 会明文传输密码、令牌与画面**，仅限隔离可信局域网（且远端 HTTP 下浏览器禁用 WebCodecs 投屏）。如需加密访问，请配置 `DROIDBOX_PUBLIC_URL=https://...` 并在自有反向代理终结 TLS（完整 Nginx 示例见 [Android Agent 模式](docs/agent-mode.md)）。

## 快速开始

### 最短路径：一键启动 + 手机扫码配对（单端口，无需手写配置）

适用于源码目录快速接入手机（默认在唯一私有局域网 IPv4 上启动单端口可信局域网 HTTP：`http://<局域网IP>:8080` 承载 `/ui/`、`/mcp` 与 `/agent/v1/`；未配置 ADB 时默认纯 Agent 模式；需 Docker Compose `>= 2.24.4`）：

```bash
# 1. 一键构建并启动 Core + Web（多网卡时追加 --ip <私有局域网IPv4>）
./droidbox up

# 2. 在本机交互终端查看 Web 登录信息（用户名 operator，密码每次启动 Web 时重新生成）
./droidbox login
```

1. 打开启动器输出的控制台地址（如 `http://<局域网IP>:8080/ui/`）登录，点击 **添加设备** 显示 **120 秒单次有效二维码**（可刷新或 **复制链接**，关闭弹窗自动作废）。
2. 在手机安装并打开 **DroidBox Agent 0.4.1**（构建见 `bash agent/build.sh`）-> 点击 **扫码配对**（或 **粘贴配对链接** / `droidbox://pair?...` 深链）-> 核对地址并勾选明文风险后点击 **允许 HTTP 配对**（反向代理 HTTPS 下核对域名后点击 **确认配对**）。
3. 首次完成一次性配对与系统权限开启（无障碍服务 + 会话通知）后不会自动共享；日常使用时在手机点击 **开始远程会话** 即可接入自动化（停留在 Agent 首页时 Core 也可直接调用 `app(action="open")` 打开普通应用；通知栏常驻 **立即停止**，网页或手机端均可随时 **解除配对**）。

常用启停：`./droidbox restart`、`./droidbox stop`、`./droidbox up --dry-run`。反向代理 HTTPS（Nginx 示例）、双端口迁移与能力对比见 [Android Agent 模式](docs/agent-mode.md)。

---

### 进阶：ADB / Redroid / USB 与手动 Docker Compose 部署

#### 1. 准备环境变量与设备配置

```bash
cp .env.example .env
```

按目标设备类型选择一份示例（详见 [设备与存储示例](docs/examples.md)）：

- 单台 Redroid（需要支持 Binder 的 Linux 主机）：`cp examples/compose.redroid.yaml compose.override.yaml`
- 多台 Redroid：`cp examples/compose.multi-redroid.yaml compose.override.yaml`
- Linux USB 直通：`cp examples/compose.usb.yaml compose.override.yaml`
- 已有网络 ADB 设备：无需覆盖文件，在 `.env` 中设置 `ADB_ADDRESSES=192.0.2.10:5555`（或在启动 Web 后动态添加）
- 可选 Android Agent 模式（无需 ADB，或与 ADB 并存）：配合 `compose.agent.yaml`、HTTPS 局域网地址与手机端 Agent APK 使用，详见 [Android Agent 模式](docs/agent-mode.md)

#### 2. 启动服务

#### 方式 A：发布前本地构建（源码构建）

使用 `compose.build.yaml` 构建本地镜像。注意：显式传入 `-f` 时 Docker Compose **不会**自动加载 `compose.override.yaml`，如有设备覆盖文件需显式追加：

```bash
# 含设备覆盖文件 + Web 控制台
docker compose -f compose.yaml -f compose.build.yaml -f compose.override.yaml --profile web up --build -d

# 仅启动 Core（无设备覆盖文件，使用 .env 中的 ADB_ADDRESSES）
docker compose -f compose.yaml -f compose.build.yaml up --build -d
```

> 构建 `core` 镜像时会在构建阶段编译并打包测试签名的 `droidbox-ime.apk`（拉取并校验 `ime/toolchain.lock` 中的工具链，执行 JVM 单元测试）；构建 `web` 镜像时会自动下载 `scrcpy-server` v3.3.3 并校验 SHA-256。离线构建 `web` 前请先将已校验文件放入 `web/scrcpy-server`。

#### 方式 B：GHCR 发布后使用预构建镜像

发布 `vX.Y.Z` 标签后，CI 会向 GHCR 推送 `linux/amd64` 与 `linux/arm64` 多架构镜像，并生成附带 `compose.yaml`、`examples/` 与 `.env` 的发布包（`droidbox-vX.Y.Z`）。

使用发布包或在本仓库 `.env` 中指定镜像命名空间与版本：

```dotenv
IMAGE_NAMESPACE=ghcr.io/<owner>/<repo>
VERSION=0.1.0
```

然后直接启动（未指定 `-f` 时自动加载 `compose.override.yaml`）：

```bash
# 启动 Core + Web
docker compose --profile web up -d

# 仅启动 Core
docker compose up -d
```

#### 3. 验证与接入

所有路径共享同一端口（默认 `8080`，优先级：`DROIDBOX_PORT` > `MCP_PORT` > `WEB_PORT` > `8080`）：

- **Web 控制台**：`http://127.0.0.1:8080/ui/`（`/ui` 自动 308 跳转至 `/ui/`；用户名为 `operator`，通过 `docker compose --profile web exec web cat /tmp/droidbox-web-password` 或 `./droidbox login` 查看密码；ADB 投屏解码需要支持 WebCodecs H.264 的浏览器，且仅在回环地址或 HTTPS 下可用）。
- **MCP 端点**：默认 ADB 模式为 `http://127.0.0.1:8080/mcp`；启用 Agent 模式后为 `<公开Origin>/mcp`（需先执行 `agent_cli mcp-token` 签发 Bearer 令牌并显式传 `device_id`）。详见 [MCP 工具参考](docs/mcp-tools.md) 与 [Android Agent 模式](docs/agent-mode.md)。
- **Agent 端点**：`<公开Origin>/agent/v1/`（仅 Agent 模式启用）。

## 配置与升级

### 环境变量（`.env`）

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `IMAGE_NAMESPACE` | `droidbox` | 镜像命名空间（GHCR 发布后设为 `ghcr.io/<owner>/<repo>`） |
| `VERSION` | `0.1.0` | `core` 与 `web` 共用的镜像版本标签 |
| `DROIDBOX_PORT` | `8080` | 共享 `/ui/`、`/mcp`、`/agent/v1/` 的宿主机端口；未设时依次回退 `MCP_PORT`、`WEB_PORT`、`8080`（拒绝浏览器禁用端口如 `10080`） |
| `ADB_ADDRESSES` | 空 | 逗号或空格分隔的 `host:port` TCP ADB 地址列表（设备覆盖文件会覆盖此值） |
| `DROIDBOX_IME_TARGETS` | 空 | 可选，逗号或空格分隔的精确 ADB 目标列表，用于**显式启用** DroidBox IME（默认关闭；仅建议在一次性单台 Redroid 中设为 `redroid:5555`） |
| `DROIDBOX_LEGACY_TOOLS` | `0` | 设为 `1` 时恢复 4 个旧版兼容工具名（`open_app`、`xpath_find`、`window_size`、`xpath_click`，总计 15 个）；默认仅暴露 11 个默认工具 |
| `DROIDBOX_INSTALL_APKS` | 空 | 可选，逗号分隔的 `package=<64位小写sha256>` 白名单；仅允许通过 `app(action="install")` 安装 `./data/apks/<package>.apk`（只读挂载至 `/opt/droidbox/apks:ro`） |
| `DROIDBOX_NO_ADB` | `0` | 设为 `1` 时禁用当前 Core 实例的 ADB 守护进程与设备发现（用于纯 Agent 模式） |
| `DROIDBOX_AGENT_BIND` | 空 | Agent 模式绑定地址：直连局域网 HTTP 设私有 IPv4（`./droidbox up` 自动检测）；配 `DROIDBOX_PUBLIC_URL` 时默认 `127.0.0.1` |
| `DROIDBOX_PUBLIC_URL` | 空 | 可选，Agent 模式外部 HTTPS Origin（如 `https://desk.example.org`，无路径）；由自有反向代理终结 TLS 并保留 `Host`、`/ui/`、`/mcp`、`/agent/v1/` |
| `WEB_ORIGIN` | 未设置 | 仅默认 ADB 模式（未启用 `compose.agent.yaml`）置于 HTTPS 反向代理后时填写精确公开 Origin（无末尾 `/`）；Agent 模式请改用 `DROIDBOX_PUBLIC_URL` 并移除不一致的旧 `WEB_ORIGIN` |
| `DROIDBOX_AGENT_ORIGIN` / `DROIDBOX_TLS_CERT` / `DROIDBOX_TLS_KEY` | 空 | 仅旧版内置固定证书 HTTPS 使用；使用局域网 HTTP 或外部反代 HTTPS 时三项均留空 |

### 从旧双端口配置迁移（如 `MCP_PORT=18000`、`WEB_PORT=10080`）

- 端口解析优先级为 **`DROIDBOX_PORT` > `MCP_PORT` > `WEB_PORT` > `8080`**，仅发布一个端口：
  - 若 `.env` 同时保留 `MCP_PORT=18000` 与 `WEB_PORT=10080` 且未设 `DROIDBOX_PORT`，实际端口取 **`18000`**（`/ui/`、`/mcp`、`/agent/v1/` 共用 `18000`），`WEB_PORT=10080` 不再生效；
  - 若仅保留 `WEB_PORT=10080`，启动会被拒绝——**`10080` 属于浏览器 Fetch 禁用端口**。
- 推荐迁移：在 `.env` 改为 `DROIDBOX_PORT=18000`（或 `8080` 等允许端口），删除旧 `MCP_PORT`/`WEB_PORT`，并将客户端地址更新为 `<origin>/ui/` 与 `<origin>/mcp`。

### 升级步骤

持久化数据位于 `./data/`（Core 注册表、ADB 密钥、Redroid 数据），升级容器不会清空数据：

```bash
# 预构建镜像：更新 .env 中的 VERSION 后拉取并重建
docker compose --profile web pull
docker compose --profile web up -d

# 本地构建：更新代码后重新构建
docker compose -f compose.yaml -f compose.build.yaml -f compose.override.yaml --profile web up --build -d
```

> **IME 测试签名与 v0.2.0 升级注意**：`core` 镜像每次全新构建都会在临时 `tmpfs` 中生成新的测试签名密钥（不落盘进镜像），且当前 Core 拒绝覆盖安装并严格校验设备上已安装 `io.droidbox.ime` 的 `versionCode:2`（`0.2.0`）与 APK SHA-256。从旧版 `versionCode:1` 升级或重建 `core` 镜像后，若旧 Redroid/设备仍保留先前安装的 `io.droidbox.ime`，IME 输入会返回 `incompatible_version` 或 `untrusted_apk`，需先卸载旧包（`adb uninstall io.droidbox.ime`）或重置一次性 Redroid 数据目录。

## 权限、安全与状态约束

- **单端口与访问边界**：`compose.yaml` 仅将 `DROIDBOX_PORT`（默认 `8080`）映射到 `127.0.0.1`，`web` 通过 `network_mode: service:core` 共享网络且仅监听容器回环 `127.0.0.1:8080`（Core 代理 `/ui/`）；内部管理口（`127.0.0.1:9000` 或 Agent 模式 Unix 套接字）与 ADB `5037` 不对外暴露。
- **容器权限要求**：
  - Redroid 示例需要 Linux 内核支持 Binder，并使用 `privileged: true` 运行 Android 容器。
  - USB 示例仅适用于 Linux 宿主机，需挂载 `/dev/bus/usb` 并配置 `device_cgroup_rules: ["c 189:* rwm"]`。
- **持久化状态**：
  - `./data/core/devices.sqlite3` 保存设备稳定 ID、自定义名称、启停状态、别名以及 Agent 哈希凭据/MCP 令牌哈希；启用 Agent 模式时默认 TLS 证书 `agent.crt`/`agent.key`（`0600`）也保存在 `./data/core/`；
  - `./data/adb` 挂载为 `/root/.android`，保存 ADB 密钥对（删除会导致物理机/TCP 设备要求重新授权）；
  - `./data/apks` 以只读方式挂载为 `/opt/droidbox/apks:ro`，仅用于存放经 `DROIDBOX_INSTALL_APKS` 声明 SHA-256 的本地待装 APK（拒绝软链接，校验包名与 256 MiB 上限，禁止覆盖已安装应用）；
  - `./data/redroid*` 保存 Redroid Android 用户数据。
- **运行时状态与限制**：
  - 人工接管租约保存在 Core 内存中（TTL 30 秒，Web 持续续期），接管期间 MCP 工具与文件传输返回 `423`；
  - 文件传输仅限设备 `/storage/emulated/0/Download` 目录，单文件上限 `8 MiB`，不支持覆盖已有文件；
  - ADB 执行超时或 Worker 异常时会立即终止 Worker 且**不自动重试**（Agent 模式下只读请求超时返回 `agent_timeout` 而不中断会话，已下发变更结果不确定时则断开会话且不重放），由调用方先确认画面或 UI 状态；
  - `input_text` 默认使用剪贴板。插入时按选区比对完整文本，焦点或选区不明确时可能拒绝或返回未知结果，请勿自动重试。Core 在内存中保留原文本，工作进程退出后仍会检查剪贴板，仅在内容仍匹配本次写入时尝试恢复。剪贴板不可读时拒绝写入。按目标启用的 DroidBox IME 已在 Android 15 Redroid 多行测试框中验证，测试签名仅限测试环境。
  - 若更换传输连接后仍显示 `restore_pending`，请先在设备上恢复之前的键盘和启用列表。管理员可在内部管理接口向 `POST /devices/{id}/recover-ime` 提交当前连接的 `{"transport_id":"数字编号"}`。Core 只读核对 Android 用户、Android ID 和原键盘配置，验证成功后解除阻塞，不会在新连接上自动改写设置。

## 进阶文档

- [MCP 工具参考](docs/mcp-tools.md)：默认 11 个工具（含 `DROIDBOX_LEGACY_TOOLS` 兼容开关）、应用管理与白名单安装、选择器/等待、`include_ui` 联合观察、手势与 IME 编辑器动作
- [Android Agent 模式](docs/agent-mode.md)：独立/并存快速开始、APK 构建安装、TLS 证书与配对、权限/停止/撤销、能力对比与局域网排障
- [内部架构与超时](docs/architecture.md)：Core/Web/ADB/Worker 隔离、快照校验失效机制与完整超时/限额表
- [设备与存储示例](docs/examples.md)：单/多 Redroid、USB、TCP 接入与数据目录管理
- [性能与持续压测](docs/performance-testing.md)：离线并发回归与隔离 Redroid 只读 MCP 压测说明
- [故障排查](docs/troubleshooting.md)：Binder、ADB 授权、接管冲突、投屏与文件传输常见问题

## 上游组件与许可证说明

DroidBox 仓库**尚未选定项目自身的开源许可证**（当前不包含项目 `LICENSE` 文件）。项目运行与构建依赖以下上游组件，均遵循各自原许可证：

- **后端与 Android 构建（`backend/`、`ime/`、`agent/`）**：`mcp`（MIT）、`uiautomator2`（MIT）、`adbutils`（MIT）、`starlette`（BSD-3-Clause）、`uvicorn`（BSD-3-Clause）、`httpx`（BSD-3-Clause）、`websockets`（BSD-3-Clause）、`lxml`（BSD-3-Clause）、`pillow`（MIT-CMU）、`cryptography`（Apache-2.0 / BSD-3-Clause）、Android Platform Tools `adb` 与 `aapt`（Apache-2.0）、`uv`（Apache-2.0 / MIT）；IME 与 Agent APK 构建阶段依赖 Eclipse Temurin JDK 21、Kotlin 2.1.21（Apache-2.0）、Android SDK Platform 34 / Build-Tools r36（以 `ime/toolchain.lock` 校验）与 ZXing Core 3.5.4（Apache-2.0，以 `agent/zxing.lock` 校验，用于 Agent 离线扫码）。
- **Web 控制台（`web/`）**：Tango ADB 套件 `@yume-chan/adb`、`@yume-chan/adb-scrcpy`、`@yume-chan/adb-server-node-tcp`、`@yume-chan/scrcpy`、`@yume-chan/scrcpy-decoder-webcodecs`（MIT）；`ws`、`react`、`react-dom`、`esbuild`（MIT）；`lucide-react`、`qrcode.react`（ISC）；`Genymobile/scrcpy` `scrcpy-server` v3.3.3（Apache-2.0）。
- **可选 Android 容器示例（`examples/`）**：`redroid/redroid`（Apache-2.0，基于 AOSP）。
