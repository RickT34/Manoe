# 跨平台快速部署指南（Windows / macOS / Linux）

DroidBox 支持**原生部署（免 Docker，推荐快速上手）**与 **Docker Compose 部署**两种模式，所有入口统一收敛至单一端口（默认 `8080`）：`/ui/`（Web 控制台）、`/mcp`（MCP Streamable HTTP）、`/agent/v1/`（Android Agent 通信）。

> **最省事用法**：把本仓库链接直接发给你的 AI 编程助手（Antigravity / Claude Code / Codex / Cursor / OpenCode 等），它会自动读取根目录 [AGENTS.md](../AGENTS.md) 完成环境体检、一键启动、创建 MCP 密钥并一步步引导你配对手机。

---

## 平台与前置要求

| 平台 | 启动命令 | 原生模式必选 | 原生模式可选（Web 控制台） | Docker 模式 |
| --- | --- | --- | --- | --- |
| **Windows 10/11** | `.\droidbox.cmd` 或 `python droidbox` | Python `>= 3.11` 或 [`uv`](https://docs.astral.sh/uv/) | Node.js `>= 22` | Docker Desktop（可选） |
| **macOS (Apple Silicon / Intel)** | `./droidbox` | Python `>= 3.11` 或 `uv` | Node.js `>= 22` | Docker Desktop / OrbStack（可选） |
| **Linux (x86_64 / arm64)** | `./droidbox` | Python `>= 3.11` 或 `uv` | Node.js `>= 22` | Docker Compose `>= 2.24.4`（Redroid/USB 推荐） |

> 未安装 Node.js 22+ 时，原生模式会自动以**纯 Core 无界面模式**启动：`/mcp` 与 `/agent/v1/` 完全可用，通过 `pair` 和 `mcp-key` 子命令即可完成手机配对与 MCP 接入。

---

## 1. 一分钟原生部署（免 Docker）

### 第一步：克隆并体检

```bash
git clone https://github.com/RickT34/DroidBox.git
cd DroidBox

# Linux / macOS
./droidbox doctor

# Windows (PowerShell / CMD)
.\droidbox.cmd doctor
```

`doctor` 会自动检测 Python、`uv`、Node.js、Docker、ADB、本机私有局域网 IPv4 以及推荐启动命令（加 `--json` 可输出结构化 JSON 供脚本或 AI Agent 解析）。

### 第二步：一键启动

```bash
# Linux / macOS（自动创建/同步 backend/.venv，检测到 Node 22+ 时自动构建 Web）
./droidbox up --mode native

# Windows
.\droidbox.cmd up --mode native
```

常用参数：
- `--ip <私有局域网IPv4>`：电脑有多张网卡（如同时连网线、Wi-Fi、VPN 或虚拟机网卡）时显式指定与手机同一网段的 IP。
- `--port <端口>`：自定义对外端口（默认 `8080`，支持如 `18000`，自动拒绝 `10080` 等浏览器禁用端口）。
- `--harness <standard|agy|compact|hd>`：按所用 AI Agent 视觉/内联体积预算选择截图预设：
  - `agy`：面向 Antigravity CLI 等严苛内联阈值客户端，默认 `tiny` + 自适应 ≤9.5 KB JPEG + 细虚线网格，免额外 `read_file` 回合。
  - `compact`：轻量快速（默认 `tiny`）。
  - `standard`：默认平衡档（`low`）。
  - `hd`：高清视觉档（`standard` 1280px）。
- `--no-web`：仅启动 Core（跳过 Node.js 与 Web 控制台）。
- `--adb`：同时启用本机 ADB 设备发现（需要系统 PATH 中有 `adb`）。

### 第三步：签发 MCP API Key

```bash
# Linux / macOS
./droidbox mcp-key create --name my-agent --json

# Windows
.\droidbox.cmd mcp-key create --name my-agent --json
```

将返回的 `mcp_url`（如 `http://192.168.1.10:8080/mcp`）与 `Authorization: Bearer <token>` 写入你的 MCP 客户端配置即可。

### 第四步：手机安装 Agent 0.5.0 并配对

1. **获取 APK**：
   - 从 GitHub Releases 下载 `droidbox-agent-v0.5.0.apk`（无需自己配置 JDK）；
   - 或在 Linux / WSL2 本地构建：`bash agent/build.sh`（产出 `agent/build/droidbox-agent-test.apk`）；
   - 如手机已通过 USB 开启调试连接电脑，可直接 `adb install -r agent/build/droidbox-agent-test.apk`。
2. **配对（二选一）**：
   - **Web 扫码（推荐）**：在交互终端执行 `./droidbox login`（Windows：`.\droidbox.cmd login`）查看 `operator` 密码 -> 浏览器访问 `http://<LAN_IP>:<PORT>/ui/` -> 点击 **添加设备** -> 手机扫码。
   - **终端直出链接**：运行 `./droidbox pair` 获取 120 秒单次有效 `droidbox://pair?...` 链接 -> 手机端点击 **粘贴配对链接**。
3. **手机授权与启动**：
   - 在 Agent 首页按 **权限与系统设置引导** 开启 **无障碍服务**（Android 13+ / MIUI / 澎湃 OS 需先点 **应用详情** -> 右上角 `⋮` -> **允许受限设置**）、**通知权限**、并关闭电池优化。
   - 按需选择本地 **安全策略**（`strict` / `balanced` / `lab`，仅手机端可改，禁止 MCP 远程修改）。
   - 点击 **开始远程会话** 即可。

---

## 2. 常用管理命令

| 操作 | Linux / macOS | Windows |
| --- | --- | --- |
| 环境体检 | `./droidbox doctor` | `.\droidbox.cmd doctor` |
| 启动（原生） | `./droidbox up --mode native` | `.\droidbox.cmd up --mode native` |
| 启动（Docker） | `./droidbox up --mode docker` | `.\droidbox.cmd up --mode docker` |
| 重启 | `./droidbox restart` | `.\droidbox.cmd restart` |
| 停止 | `./droidbox stop` | `.\droidbox.cmd stop` |
| 查看状态 | `./droidbox status` | `.\droidbox.cmd status` |
| 查看日志 | `./droidbox logs --lines 60` | `.\droidbox.cmd logs --lines 60` |
| 查看 Web 密码 | `./droidbox login` | `.\droidbox.cmd login` |
| 生成配对链接 | `./droidbox pair` | `.\droidbox.cmd pair` |
| 创建 MCP 密钥 | `./droidbox mcp-key create --name agy` | `.\droidbox.cmd mcp-key create --name agy` |
| 列出/撤销密钥 | `./droidbox mcp-key list` / `revoke <id>` | `.\droidbox.cmd mcp-key list` / `revoke <id>` |

> 当本机未安装或未启动 Docker 时，省略 `--mode`（默认 `--mode auto`）会自动回退到原生模式。

---

## 3. 平台注意事项

### Windows 防火墙
如果手机和 Windows 电脑在同一个 Wi-Fi 下，但扫码配对超时，通常是 Windows Defender 防火墙拦截了局域网入站端口。在管理员 PowerShell 中运行（假设端口 `8080`）：

```powershell
New-NetFirewallRule -DisplayName "DroidBox" -Direction Inbound -Protocol TCP -LocalPort 8080 -Profile Private -Action Allow
```

### macOS 防火墙与网卡
- 首次启动时若 macOS 弹出「是否允许 python / node 接收传入网络连接」，请点击 **允许**。
- 若同时开启以太网与 Wi-Fi，请通过 `--ip` 指定与手机同网段的 `en0`/`en1` 地址。

### 原生模式安全架构说明
原生模式与 Docker 模式遵循同等安全边界：
- 对外仅暴露单一端口（`DROIDBOX_PORT`）绑定在指定的私有局域网 IPv4（或配合 `DROIDBOX_PUBLIC_URL` 绑定 `127.0.0.1`）。
- Core 内部管理口仅监听 `127.0.0.1:<随机空闲端口>`，并通过每次启动动态生成的 256-bit `CORE_API_TOKEN`（`X-DroidBox-Internal-Token` 常量时间校验）保护，配对与 MCP 密钥管理接口仅接受经过该令牌且已通过 `operator` HTTP Basic 认证的 Web 请求。
- Web 控制台仅监听 `127.0.0.1:<随机空闲端口>`，不直接对外暴露，由 Core 严格代理 `/ui/`。
- 进程 PID 与日志保存在 `./data/run/`（POSIX 权限 `0700`），持久化数据仍在 `./data/core/devices.sqlite3`，原生模式与 Docker 模式共享同一套数据目录结构。
