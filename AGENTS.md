# AGENTS.md — AI Agent 快速部署与引导手册

当用户把本仓库链接交给你并要求**部署 DroidBox 并连接 Android 手机**时，请严格按以下 5 步执行。整个流程支持 **Windows / macOS / Linux 原生一键部署（无需 Docker）**，也兼容 Docker Compose。

## 命令入口约定

- **Linux / macOS**：`./droidbox ...`（或 `python3 droidbox ...`）
- **Windows (PowerShell / CMD)**：`.\droidbox.cmd ...`（或 `python droidbox ...`）

下文以 `<cli>` 代指对应平台命令。

---

## Step 1：环境体检（1 条命令摸清系统现状）

在仓库根目录执行：

```bash
<cli> doctor --json
```

关注返回字段：
- `recommended_mode`：`native`（优先，秒级启动，仅需 Python 3.11+ 或 `uv`，Node.js 22+ 可选）或 `docker`。
- `lan_ips`：若为空或多于 1 个，向用户确认与手机同一 Wi-Fi/局域网的私有 IPv4，并通过 `--ip <LAN_IPV4>` 传入。
- `node.ok`：为 `false` 时自动以纯 Core 无界面模式启动（同样支持 `pair` 与 `mcp-key`），无需强制用户先装 Node。
- `apk.exists`：本地是否已构建 `agent/build/droidbox-agent-test.apk`。

> 若 `python.ok` 和 `uv.installed` 均为 `false` 且无 Docker，先引导用户安装 `uv`（https://docs.astral.sh/uv/）或 Python 3.11+。

---

## Step 2：一键启动服务（原生优先，免 Docker）

根据你当前所在的 AI 客户端/Harness 选择最合适的视觉预设（`--harness`）：
- **Antigravity (`agy`) 或内联图片体积严格受限（≤10 KB）的客户端**：`--harness agy`
- **通用 MCP 客户端（默认均衡）**：`--harness standard`（或更省流量的 `--harness compact`）
- **支持大体积高清内联图的视觉客户端**：`--harness hd`

启动命令：

```bash
# 推荐：跨平台原生模式（自动准备 backend/.venv，若已装 Node 22+ 自动构建 Web 控制台）
<cli> up --mode native --harness <standard|agy|compact|hd>

# 如有多网卡或默认 8080 端口冲突，追加 --ip / --port：
<cli> up --mode native --ip <LAN_IPV4> --port 18000 --harness <preset>

# 仅需容器部署或 Linux Redroid 场景时使用 Docker 模式：
<cli> up --mode docker --harness <preset>
```

记录命令输出的 `MCP http://<LAN_IP>:<PORT>/mcp` 与（如有）`Web http://<LAN_IP>:<PORT>/ui/`。

> **Windows 防火墙提醒**：若手机与电脑在同一 Wi-Fi 但配对连接超时，提醒用户以管理员 PowerShell 放行专用网络入站 TCP 端口：
> `New-NetFirewallRule -DisplayName "DroidBox" -Direction Inbound -Protocol TCP -LocalPort <PORT> -Profile Private -Action Allow`

---

## Step 3：为自己签发独立 MCP API Key 并配置客户端

不要轮换主 `mcp-token`（避免踢掉其他客户端），请创建命名密钥：

```bash
<cli> mcp-key create --name <你的客户端名,如claude/agy/cursor> --json
```

返回值包含 `mcp_url` 与一次性 `token`。用以下 Streamable HTTP 配置接入当前 MCP 客户端（或给用户复制粘贴）：

```json
{
  "url": "<mcp_url>",
  "headers": {
    "Authorization": "Bearer <token>"
  }
}
```

---

## Step 4：引导用户在手机端安装 APK、配对并授权

### 4.1 获取并安装 DroidBox Agent 0.5.0 APK（Android 11+）
- 若用户手机已用 USB 线连电脑且开启 USB 调试（`adb devices` 可见），且本地已有 APK，可征得用户同意后执行：
  `adb install -r agent/build/droidbox-agent-test.apk`
- 否则引导用户从 GitHub Releases 下载 `droidbox-agent-v0.5.0.apk`（或在 Linux/WSL 执行 `bash agent/build.sh` 本地构建），传到手机安装。

### 4.2 提供配对入口（二选一）
- **方式 A（命令行直接出配对链接，120 秒单次有效）**：
  ```bash
  <cli> pair
  ```
  将输出的 `droidbox://pair?...` 链接发给用户粘贴到手机端。
- **方式 B（Web 控制台扫码，最方便）**：
  请用户自己在本机交互终端运行 `<cli> login` 查看 `operator` 密码 -> 浏览器打开 `http://<LAN_IP>:<PORT>/ui/` 登录 -> 点击 **添加设备** -> 手机扫码。

### 4.3 引导用户在手机端完成 4 步点击
请用清晰清单指引用户在手机操作：
1. **配对**：打开 **DroidBox Agent 0.5.0** -> 点击 **扫码配对**（或 **粘贴配对链接**）-> 核对电脑局域网 IP -> 勾选局域网明文确认 -> 点击 **允许 HTTP 配对**。
2. **开权限**：在 Agent 首页 **权限与系统设置引导** 卡片中依次开启：
   - **无障碍服务**（Android 13+ / 小米 MIUI / 澎湃 OS 需先点 **应用详情 (允许受限设置)** -> 右上角 `⋮` -> **允许受限设置**，再返回开启无障碍）
   - **通知权限**（用于前台保活与一键停止按钮）
   - **电池优化设为无限制**（防止后台被杀）
3. **选安全策略（仅手机本地可改，MCP 不可远程修改）**：
   - `strict`（默认，主力机日常安全）
   - `balanced`（推荐，放行桌面/通知栏/脱困按键，仍拦截锁屏与敏感页）
   - `lab`（专用测试机，长按/弹窗确认开启，跳过包名与浮层拦截）
   - 保持 **后台保活 / 自动重连 / 开机自启** 开启即可实现无人值守自动重连。
4. **启动会话**：点击 **开始远程会话**。

---

## Step 5：端到端验收

1. 运行 `<cli> status --json` 确认服务健康与已配对设备数 `>= 1`。
2. 通过 MCP 调用 `device_list`，确认出现 `driver: "agent"` 且 `online: true` 的 `device_id`（格式 `agent_...`）。
3. 调用一次只读 `device_info(device_id="agent_...")` 验证连通，向用户汇报成功及常用管理命令（`<cli> status` / `<cli> logs` / `<cli> stop` / `<cli> restart`）。

---

## Agent 安全红线（必须遵守）

- **禁止读取或打印 Web 操作员密码文件**（`./data/run/web-password` 或 `/tmp/droidbox-web-password`），始终让用户在本机交互终端执行 `<cli> login` 查看。
- **禁止将 `.env`、`data/`、MCP Token 或配对链接提交到 Git**。
- **不得试图绕过手机端本地安全策略**；若实测触发 `protected_screen`、`screen_locked` 等拦截，向用户说明原因并由用户自行在手机上决定是否切换策略或解锁。
- **开发/测试约束**：如需运行完整单元测试，后端 `cd backend && uv run pytest -q`，Web `cd web && npm test`，Android Agent `bash agent/build.sh`。
