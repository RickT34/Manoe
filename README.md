<div align="center">

<img src="docs/assets/hero.svg" alt="DroidBox — 让你的 AI 助手直接帮你操作安卓手机" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.5.0-087763?style=flat-square)](agent/README.md)
[![Platforms](https://img.shields.io/badge/电脑支持-Windows_%7C_macOS_%7C_Linux-334155?style=flat-square)](docs/deploy.md)
[![Android](https://img.shields.io/badge/手机支持-Android_11_--_15-3DDC84?style=flat-square&logo=android&logoColor=white)](docs/agent-mode.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-2563EB?style=flat-square)](LICENSE)

<p align="center">
  <strong>中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong>把安卓手机接入你的 AI 助手（Claude、Cursor、Antigravity、Codex 等）</strong><br/>
</p>

<p align="center">
  <a href="#-为什么选择-droidbox">核心亮点</a> ·
  <a href="#-快速开始">快速开始</a> ·
  <a href="#-界面预览">界面预览</a> ·
  <a href="#-隐私与安全">隐私与安全</a> ·
  <a href="#-精准页面定位">页面定位</a> ·
  <a href="#-开发者与进阶文档">开发者文档</a>
</p>

</div>

---

## 🌟 为什么选择 DroidBox？

相比强依赖 USB 数据线、配置繁琐、盲猜像素坐标的传统手机自动化方案，DroidBox 聚焦做好三件事：

- **⚡ 懒人式部署，独立 App 扫码即连**：支持 Windows / macOS / Linux 免 Docker 原生启动，把仓库链接发给 AI 助手即可全程自动代装；手机无需插线与 ADB，装上独立 App 扫个码 2 秒接入，支持后台保活与断网自动重连（也支持 ADB / Redroid）。
- **🎯 强大的页面定位功能**：融合无障碍控件树、纯视觉轮廓补全、密集画面自动分区，无论是常规应用还是纯画布小游戏，都能先看清再精准点击，操作前自动校验画面防点错（详见 [精准页面定位](#-精准页面定位)）。
- **🧰 精简而强大的工具集**：把繁杂的手机操作收敛为 **12 个高内聚 MCP 工具**，内置 `batch` 单回合批量连招、动画稳定等待与多档客户端画质预设。

---

## 🚀 快速开始

### 最省事的方法：直接让 AI 帮你装

> [!TIP]
> 把本仓库的链接直接发给你的 AI 助手（Antigravity / Claude Code / Cursor / Codex / OpenCode 等），对它说：
>
> **「帮我部署 DroidBox 并连接我的安卓手机」**
>
> AI 会自动读取本仓库内置的 [`AGENTS.md`](AGENTS.md)，帮你检测电脑环境、启动服务、配置好连接，再一步步引导你扫码连手机。

---

### 如果你想自己动手，也只需 3 步

#### 第 1 步：在电脑上启动服务（Windows / macOS / Linux 均可，无需 Docker）

只需要电脑有 **Python 3.11+**（或 [`uv`](https://docs.astral.sh/uv/)），装了 Node.js 22+ 还会自动附带网页控制台：

```bash
# Linux / macOS
git clone https://github.com/RickT34/DroidBox.git && cd DroidBox
./droidbox up --mode native
```

```powershell
# Windows (PowerShell / CMD)
git clone https://github.com/RickT34/DroidBox.git; cd DroidBox
.\droidbox.cmd up --mode native
```

#### 第 2 步：在手机上安装 App 并扫码配对

1. 在 Android 11+ 手机上下载并安装 **DroidBox Agent 0.5.0**（从本仓库 [Releases](../../releases) 下载 `droidbox-agent-v0.5.0.apk`）。
2. 在电脑打开启动后显示的网页控制台地址（在终端运行 `./droidbox login` 查看密码），点 **添加设备** 弹出二维码；或者直接在终端运行 `./droidbox pair` 获取配对链接。
3. 打开手机上的 **DroidBox Agent**，扫一下二维码确认连接。

#### 第 3 步：打开权限并开始使用

1. 在手机 App 首页按 **权限引导卡片** 依次开启 **无障碍服务** 和 **通知权限**（缺哪项点哪项，会自动跳转到对应设置页）。
2. 点击 **开始远程会话**。
3. 把电脑上生成的连接密钥（运行 `./droidbox mcp-key create --name my-ai` 或在网页端点击 **MCP 密钥** 创建）填进你的 AI 助手，就可以开始让 AI 帮你操作手机了！

---

## ✨ 你能用它做什么

| 场景 | 例子 |
| --- | --- |
| **日常效率自动化** | 让 AI 帮你打开笔记查资料、填表单、搜商品比价、整理待办，不再自己反复点屏幕 |
| **连续操作与小游戏** | 支持一次下发一整串点击/滑动动作，玩小游戏、走多步向导流畅不卡顿 |
| **无人值守挂机** | 手机端可开启后台保活、断网自动重连与开机自启，手机放桌面上随时待命 |
| **多台设备统一管** | 一台电脑同时连多台无线手机或有线/模拟器测试机，一个网页全看全管 |

---

## 📸 界面预览

<div align="center">
  <img src="docs/assets/ui-showcase.svg" alt="DroidBox 电脑网页控制台与手机端界面预览" width="100%">
</div>

- **电脑端网页控制台**：一眼看清哪些手机在线、点一下弹 120 秒一次性二维码配对、给不同的 AI 助手分别发独立钥匙（随时单独撤销）。
- **手机端 App（v0.5.0）**：不需要数据线，界面直接显示当前已开的权限、能用的功能，以及三档隐私保护开关。

---

## 🛡️ 隐私与安全

我们把**控制权始终留在你的手机手里**：

- **数据不出局域网**：所有截屏、页面内容和指令只在你的手机和你自己的电脑之间直连，不经过任何第三方云服务器。
- **3 档保护，仅手机本地可改**：
  - **严格模式（默认）**：适合日常主力机，拦截锁屏、系统敏感页和支付相关界面。
  - **平衡模式（推荐）**：允许日常桌面、通知栏和返回操作，仍然拦截锁屏和敏感页面。
  - **测试模式**：适合专门用来折腾的备用测试机（需在手机端手动弹窗确认开启）。
  - **AI 永远无法远程修改这些安全设置**。
- **密码自动遮黑**：遇到密码输入框，内容会自动隐藏、截屏区域自动遮黑。
- **随时一键叫停**：通知栏常驻「立即停止」按钮，点一下立刻断开；也能随时在手机或网页端解除配对。

---

## 🎯 精准页面定位

**把手机画面变成 AI 可以直接按编号点选、按语义查找、或按比例直击的操作目标。** 针对不同复杂度的手机页面，DroidBox 自动提供三种互补定位方式，所有坐标换算和画面防过期校验都由程序完成：

- **密集页面自动分区 + 按编号点击**：页面控件超过 24 个时自动划成 `R01–R09` 九宫格，放大局部区域后标出 `T##`（无障碍控件）与 `V##`（视觉轮廓补全的非原生图标），AI 只需报编号即可精准点击；若期间弹窗覆盖或页面变化会自动拦截，绝不点错。
- **语义选择器直点**：支持直接按按钮文字、无障碍描述或输入框提示词查找并点击（如 `label_contains="安装"`），无需拉取整页 XML。
- **纯画布 / 游戏 `0–1000` 网格**：遇到完全没有控件树的 Canvas 或小游戏，零耗时叠加 `0–1000` 归一化标尺，直接按相对比例点击或用 `batch` 串联连招。

<div align="center">
  <img src="docs/assets/page-targeting.png" alt="DroidBox 页面定位：密集自动分区、T/V 编号标注与 0-1000 网格" width="100%">
</div>

```text
screenshot(annotate=True)                       → 获取快照 S（控件密集时自动分为 R01–R09）
screenshot(snapshot_id=S, region_id="R05")      → 放大局部，自动标出 T## 控件与 V## 视觉候选
click(snapshot_id=S, target_id="T05")           → 校验画面未变后按编号精准点击「安装」
click(x=500, y=820, coord_space="norm1000")     → 纯画布/游戏界面配合 grid=True 按比例直点
```
---

## 🔧 开发者与进阶文档

如果你关心底层架构、全部工具列表、Docker / Redroid / ADB 接入、HTTPS 反向代理或自定义参数，可以展开下方内容或直接查看详细文档：

<details>
<summary><strong>📐 系统架构与安全边界（单端口 · 原生 / Docker 双模式）</strong></summary>

- **单一对外端口（默认 `8080`）**：`/ui/`（Web 控制台，操作员 HTTP Basic 登录）、`/mcp`（MCP Streamable HTTP，Bearer API Key 鉴权）、`/agent/v1/`（Android Agent 出站长轮询，设备独立 Token）。
- **内部管理面隔离**：原生跨平台模式通过 `127.0.0.1` 随机端口 + 启动动态生成的 256-bit `CORE_API_TOKEN` 双向隔离；Docker 模式通过容器间私有 Unix Socket 隔离。
- **HTTPS 反向代理**：需要跨网段加密访问或远端浏览器投屏时，配置 `DROIDBOX_PUBLIC_URL=https://...` 并配合 Nginx/Caddy 终结 TLS，详见 [Android Agent 模式](docs/agent-mode.md)。

</details>

<details>
<summary><strong>🧰 12 个 MCP 工具 &amp; 客户端画质预设（--harness）</strong></summary>

| 分类 | 工具 | 说明 |
| --- | --- | --- |
| **设备** | `device_list` · `device_info` | 列出在线设备与细粒度能力；获取分辨率、前台应用与受保护状态 |
| **看屏** | `screenshot` · `ui_tree` · `find` · `wait_for` | 截图（支持控件标注、0–1000 网格、画面稳定等待）、紧凑 UI 树、元素查找与等待 |
| **操作** | `click` · `swipe` · `input_text` · `key` · `app` | 坐标/控件点击、滑动、文本输入、系统按键、应用启动与列表 |
| **批处理** | `batch` | 单次请求串联 `tap` / `swipe` / `key` / `sleep` 并在末尾统一看屏 |

针对不同 AI 客户端的图片内联体积限制，启动时可通过 `--harness` 一键切换画质预设：
- `standard`（默认均衡） · `agy`（Antigravity 专用，自适应 ≤9.5 KB 内联免二次读图） · `compact`（省流量） · `hd`（1280px 高清）

MCP 客户端配置示例：

```json
{
  "url": "http://<你的电脑局域网IP>:8080/mcp",
  "headers": {
    "Authorization": "Bearer <你的 MCP API Key>"
  }
}
```

</details>

<details>
<summary><strong>🐳 常用命令、Docker Compose、ADB / Redroid 与环境变量</strong></summary>

```bash
./droidbox doctor [--json]                  # 检测环境、网卡与推荐启动方式
./droidbox up --mode native                 # 免 Docker 原生启动（可选 --ip / --port / --harness / --no-web / --adb）
./droidbox up --mode docker                 # Docker Compose 模式启动（需 Compose >= 2.24.4）
./droidbox status / logs / restart / stop   # 运行状态、日志与启停管理
./droidbox login / pair / mcp-key           # 查看 Web 密码、生成配对链接、管理 MCP 密钥
```

- **构建 Android Agent APK**：在 Linux / WSL 执行 `bash agent/build.sh`（需 JDK 21，产出 `agent/build/droidbox-agent-test.apk`）。
- **Docker / Redroid / USB / 网络 ADB**：完整配置、GHCR 镜像与双端口迁移见 [跨平台快速部署指南](docs/deploy.md) 与 [设备与存储示例](docs/examples.md)。

</details>

### 📚 完整文档索引

| 文档 | 适合谁看 |
| --- | --- |
| **[AGENTS.md](AGENTS.md)** | 给 AI Agent 直接读取的 5 步自动部署与引导手册 |
| **[跨平台快速部署指南](docs/deploy.md)** | Windows / macOS / Linux 原生部署、防火墙放行与全部命令 |
| **[Android Agent 模式](docs/agent-mode.md)** | 手机端能力详解、APK 本地构建与 HTTPS 反向代理配置 |
| **[MCP 工具参考](docs/mcp-tools.md)** | 12 个 MCP 工具的完整参数、返回值与错误码 |
| **[内部架构与超时](docs/architecture.md)** | Core / Web / Worker 隔离设计与超时限额 |
| **[设备与存储示例](docs/examples.md)** | Redroid、Linux USB 直通与网络 ADB 接入 |
| **[故障排查](docs/troubleshooting.md)** | 配对、权限拦截、小米/澎湃 OS 受限设置与常见问题 |

---

## 📄 开源协议与致谢

本项目采用 **[Apache License 2.0](LICENSE)** 开源（Copyright © 2026 RickT34）。你可以自由使用、修改和分发本项目代码，在二次分发时请保留原有版权声明与许可证文本。

### 上游组件与依赖

DroidBox 的运行与构建基于以下优秀的开源项目，各组件均遵循其原有许可证：

- **后端与 MCP 服务（`backend/`）**
  - [`mcp`](https://github.com/modelcontextprotocol/python-sdk) — MIT
  - [`starlette`](https://github.com/encode/starlette) / [`uvicorn`](https://github.com/encode/uvicorn) / [`httpx`](https://github.com/encode/httpx) / [`websockets`](https://github.com/python-websockets/websockets) / [`lxml`](https://github.com/lxml/lxml) — BSD-3-Clause
  - [`uiautomator2`](https://github.com/openatx/uiautomator2) / [`adbutils`](https://github.com/openatx/adbutils) — MIT
  - [`pillow`](https://github.com/python-pillow/Pillow) — MIT-CMU
  - [`cryptography`](https://github.com/pyca/cryptography) — Apache-2.0 / BSD-3-Clause
  - [`uv`](https://github.com/astral-sh/uv) — Apache-2.0 / MIT
- **Android Agent 与离线 IME（`agent/`、`ime/`）**
  - [Android SDK / Platform Tools (`adb`、`aapt`)](https://developer.android.com/) — Apache-2.0
  - [Kotlin](https://github.com/JetBrains/kotlin) — Apache-2.0
  - [ZXing Core 3.5.4](https://github.com/zxing/zxing)（手机端离线二维码解码） — Apache-2.0
  - [Eclipse Temurin JDK 21](https://adoptium.net/)（仅构建阶段） — GPL-2.0 with Classpath Exception
- **Web 控制台（`web/`）**
  - [React / React DOM](https://github.com/facebook/react) / [`esbuild`](https://github.com/evanw/esbuild) / [`ws`](https://github.com/websockets/ws) — MIT
  - [Tango ADB (`@yume-chan/adb*`、`@yume-chan/scrcpy*`)](https://github.com/yume-chan/ya-webadb) — MIT
  - [`lucide-react`](https://github.com/lucide-icons/lucide) / [`qrcode.react`](https://github.com/zpao/qrcode.react) — ISC
  - [`Genymobile/scrcpy`](https://github.com/Genymobile/scrcpy)（`scrcpy-server` v3.3.3） — Apache-2.0
- **可选容器示例（`examples/`）**
  - [`redroid/redroid`](https://github.com/remote-android/redroid-doc) — Apache-2.0
