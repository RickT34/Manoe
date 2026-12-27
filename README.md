# DroidBox

DroidBox 是面向自托管环境的 Android 设备自动化网关，通过 Docker Compose 运行：

- **Core（必选）**：管理共享 ADB、设备注册与隔离 Worker，对外提供 **MCP Streamable HTTP** 接口（`/mcp`），供支持 MCP 的 Agent 直接操作 Android 设备。
- **Web（可选，`--profile web`）**：提供简洁中文设备控制台，支持状态查看、只读投屏、带租约的人工接管（自动暂停 Agent 操作）以及 `Download` 目录文件收发。

> [!WARNING]
> **安全与信任边界**：Core 与 Web 均**不提供用户认证与鉴权**。默认仅绑定本机回环地址（`127.0.0.1:8000`、`127.0.0.1:8080`），管理接口（`9000`）与 ADB 服务（`5037`）仅在 Compose 内部网络暴露。请勿将任何端口直接暴露到不可信网络；如需远程访问 Web，请放在带认证的 HTTPS 反向代理之后并配置 `WEB_ORIGIN`。

## 快速开始

### 1. 准备环境变量与设备配置

```bash
cp .env.example .env
```

按目标设备类型选择一份示例（详见 [设备与存储示例](docs/examples.md)）：

- 单台 Redroid（需要支持 Binder 的 Linux 主机）：`cp examples/compose.redroid.yaml compose.override.yaml`
- 多台 Redroid：`cp examples/compose.multi-redroid.yaml compose.override.yaml`
- Linux USB 直通：`cp examples/compose.usb.yaml compose.override.yaml`
- 已有网络 ADB 设备：无需覆盖文件，在 `.env` 中设置 `ADB_ADDRESSES=192.0.2.10:5555`（或在启动 Web 后动态添加）

### 2. 启动服务

#### 方式 A：发布前本地构建（源码构建）

使用 `compose.build.yaml` 构建本地镜像。注意：显式传入 `-f` 时 Docker Compose **不会**自动加载 `compose.override.yaml`，如有设备覆盖文件需显式追加：

```bash
# 含设备覆盖文件 + Web 控制台
docker compose -f compose.yaml -f compose.build.yaml -f compose.override.yaml --profile web up --build -d

# 仅启动 Core（无设备覆盖文件，使用 .env 中的 ADB_ADDRESSES）
docker compose -f compose.yaml -f compose.build.yaml up --build -d
```

> 构建 `web` 镜像时会自动下载 `scrcpy-server` v3.3.3 并校验 SHA-256。离线环境请先将已校验文件放入 `web/scrcpy-server` 后再执行构建。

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

### 3. 验证与接入

- **MCP 端点**：`http://127.0.0.1:8000/mcp`（Streamable HTTP，无状态 JSON 响应）。可先调用 `device_list` 获取稳定 `id` 与设备状态，完整工具说明见 [MCP 工具参考](docs/mcp-tools.md)。
- **Web 控制台**：浏览器打开 `http://127.0.0.1:8080`（投屏解码需要支持 WebCodecs H.264 的浏览器，且仅在回环地址或 HTTPS 下可用）。

## 配置与升级

### 环境变量（`.env`）

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `IMAGE_NAMESPACE` | `droidbox` | 镜像命名空间（GHCR 发布后设为 `ghcr.io/<owner>/<repo>`） |
| `VERSION` | `0.1.0` | `core` 与 `web` 共用的镜像版本标签 |
| `MCP_PORT` | `8000` | 宿主机回环 MCP 监听端口（绑定 `127.0.0.1`） |
| `WEB_PORT` | `8080` | 宿主机回环 Web 监听端口（绑定 `127.0.0.1`） |
| `ADB_ADDRESSES` | 空 | 逗号或空格分隔的 `host:port` TCP ADB 地址列表（设备覆盖文件会覆盖此值） |
| `WEB_ORIGIN` | 未设置 | 可选，仅给 `web` 服务配置：置于 HTTPS 认证反向代理后时填写精确公开 Origin（无末尾 `/`），代理需透传 `Host` 与 WebSocket 升级 |

### 升级步骤

持久化数据位于 `./data/`（Core 注册表、ADB 密钥、Redroid 数据），升级容器不会清空数据：

```bash
# 预构建镜像：更新 .env 中的 VERSION 后拉取并重建
docker compose --profile web pull
docker compose --profile web up -d

# 本地构建：更新代码后重新构建
docker compose -f compose.yaml -f compose.build.yaml -f compose.override.yaml --profile web up --build -d
```

## 权限、安全与状态约束

- **仅回环受信任访问，无认证**：`compose.yaml` 仅将 `8000` 与 `8080` 映射到 `127.0.0.1`。`web` 默认仅接受回环 `Host`/`Origin` 与同源请求；管理口 `9000` 与 ADB `5037` 不应暴露到宿主机公网。
- **容器权限要求**：
  - Redroid 示例需要 Linux 内核支持 Binder，并使用 `privileged: true` 运行 Android 容器。
  - USB 示例仅适用于 Linux 宿主机，需挂载 `/dev/bus/usb` 并配置 `device_cgroup_rules: ["c 189:* rwm"]`。
- **持久化状态**：
  - `./data/core/devices.sqlite3` 保存设备稳定 ID、自定义名称、启停状态及别名；
  - `./data/adb` 挂载为 `/root/.android`，保存 ADB 密钥对（删除会导致物理机/TCP 设备要求重新授权）；
  - `./data/redroid*` 保存 Redroid Android 用户数据。
- **运行时状态与限制**：
  - 人工接管租约保存在 Core 内存中（TTL 30 秒，Web 持续续期），接管期间 MCP 工具与文件传输返回 `423`；
  - 文件传输仅限设备 `/storage/emulated/0/Download` 目录，单文件上限 `8 MiB`，不支持覆盖已有文件；
  - 执行超时或 Worker 异常时会立即终止 Worker 且**不自动重试**，由调用方先确认画面或 UI 状态。

## 进阶文档

- [MCP 工具参考](docs/mcp-tools.md)：全部 12 个工具参数、校验规则与调用约定
- [内部架构与超时](docs/architecture.md)：Core/Web/ADB/Worker 隔离、设备标识与完整超时/限额表
- [设备与存储示例](docs/examples.md)：单/多 Redroid、USB、TCP 接入与数据目录管理
- [故障排查](docs/troubleshooting.md)：Binder、ADB 授权、接管冲突、投屏与文件传输常见问题

## 上游组件与许可证说明

DroidBox 仓库**尚未选定项目自身的开源许可证**（当前不包含项目 `LICENSE` 文件）。项目运行与构建依赖以下上游组件，均遵循各自原许可证：

- **后端（`backend/`）**：`mcp`（MIT）、`uiautomator2`（MIT）、`adbutils`（MIT）、`starlette`（BSD-3-Clause）、`uvicorn`（BSD-3-Clause）、`pillow`（MIT-CMU）、Android Platform Tools `adb`（Apache-2.0）、`uv`（Apache-2.0 / MIT）。
- **Web 控制台（`web/`）**：Tango ADB 套件 `@yume-chan/adb`、`@yume-chan/adb-scrcpy`、`@yume-chan/adb-server-node-tcp`、`@yume-chan/scrcpy`、`@yume-chan/scrcpy-decoder-webcodecs`（MIT）；`ws`、`react`、`react-dom`、`esbuild`（MIT）；`lucide-react`（ISC）；`Genymobile/scrcpy` `scrcpy-server` v3.3.3（Apache-2.0）。
- **可选 Android 容器示例（`examples/`）**：`redroid/redroid`（Apache-2.0，基于 AOSP）。
