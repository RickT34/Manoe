# AGENTS.md — AI Agent 接入 Manoe 指南

**Manoe**（`manoe`，包名 `io.manoe.agent`）是一款**运行在 Android 手机上的 Agent 自主操控 App**，以标准 **Streamable HTTP MCP** 作为操控内核并对外开放（~2.8 MB 零第三方依赖单 APK，无需电脑后端、无需 ADB/Root）。当用户将本仓库交给 AI Agent 并希望**连接或操控其安卓手机**时，请按以下 3 步完成引导与验收。

---

## Step 1：获取并安装 Manoe APK（Android 11+）

- **直接下载（推荐）**：引导用户从 GitHub Releases 下载已发布的 APK 安装到手机。如需当前源码版本 v0.9.5，可按下方步骤构建。
- **源码构建（Linux / macOS / WSL，仅需 JDK 21 + curl + unzip + python3）**：
  ```bash
  bash app/build.sh
  ```
  产物位于 `app/build/manoe.apk`（若手机已插 USB 且开启调试，征得用户同意后可执行 `adb install -r app/build/manoe.apk`）。

---

## Step 2：引导用户在手机端启用权限并开放 MCP 内核

请用简洁清单指引用户在手机操作：

1. 首次打开 **Manoe** 会进入新手引导（或随时在底部 **设置** 标签页操作），开启：
   - **无障碍服务**（Android 13+ / 小米手机需先点 **打开应用详情** → 右上角 `⋮` → **允许受限设置**，再返回开启无障碍）
   - **前台通知权限**（用于 ForegroundService 保活与通知栏一键停止）
   - **电池优化设为无限制**（推荐，防后台冻结本地服务）
2. 在 **设置** 标签页选择安全策略（仅手机本地可改，MCP 永远不可修改）：
   - `balanced`（默认，放行桌面/通知栏读取与 `home`/`back` 脱困，仍拦截锁屏与敏感页）
   - `full-access`（完全控制，需弹窗确认开启；允许在 Manoe 主界面截屏，但仍禁止点击或读取 Manoe 控件树/密钥弹窗）
3. 若通过外部 Agent 操控：切到底部 **连接** 标签页，点击 **启动 MCP 服务**（默认监听 `0.0.0.0:18080`），点击密钥选择 **复制 Agent 配置 Prompt** 或 **复制 Token**：
   - **手机本机 Harness（如 `dsh` / Termux）**：直连 `http://127.0.0.1:18080/mcp`
   - **局域网电脑端 Agent（Claude / Cursor / Codex 等）**：直连 `http://<手机IP>:18080/mcp`
   - **跨公网远程接入（搭配 Tailscale）**：手机安装官方 Tailscale App 后直连 `http://<Tailscale-IP>:18080/mcp`
4. 若无需外部 Agent：在默认首页 **任务** 标签页填入任意 OpenAI 兼容模型 API 后直接下达自主任务（默认不限步数，屏幕实时展示流式思考与操作轨迹）。

---

## Step 3：配置 MCP 客户端并验收

Streamable HTTP MCP 配置模板：

```json
{
  "url": "http://<手机IP、Tailscale-IP或127.0.0.1>:18080/mcp",
  "headers": {
    "Authorization": "Bearer <App内复制的Token>"
  }
}
```

连通验收：
1. `GET http://<地址>:18080/health` 返回 `{"ok":true,"server":"manoe-standalone","accessibility_ready":true,...}`。
2. 确认 MCP 工具列表为 `device`、`app`、`act`、`ask_user` 和 `memory`。调用 `act({"steps":[],"observe":{"mode":"none"}})`，确认 `ok: true`。

---

## 产品功能与开发参考

开发、审查和测试时参考[产品功能清单](docs/product-spec.md)。实现细节见[架构文档](docs/architecture.md)，接口约定见[MCP 工具参考](docs/mcp-tools.md)。

## 安全红线、能力边界与开发测试

- **禁止试图绕过手机端本地安全策略**；若遇到 `protected_screen`、`screen_locked`、`protected_package` 拦截，向用户说明原因，由用户决定是否在手机本地解锁或调整策略。
- **Manoe 自身界面始终受保护**：不允许通过 MCP 点击或读取 Manoe 内的 API 密钥与模型配置；若前台停留在 Manoe 页面，请先用 `act({"steps":[{"key":"home"}]})` 或 `app({"action":"open","name":"目标应用名"})` 切到目标应用。
- **文本输入边界**：`type` 基于无障碍 `ACTION_SET_TEXT`，在部分复杂 WebView、游戏或自定义安全键盘下可能不被目标控件响应，此时请提示用户手动输入或改用界面交互。
- **禁止将 API Key、模型密钥或构建产物（`app/build/`）提交到 Git**。
- **开发测试命令**：
  - 全量构建与 Kotlin JVM / HTTP / MiniHarness 测试：`bash app/build.sh`
  - 官方 Python MCP SDK 协议互操作测试：`python3 tests/test_mcp_interop.py`
