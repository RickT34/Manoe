<div align="center">

<img src="docs/assets/hero.png" alt="Manoe 支持直接描述 Android 任务，或通过 MCP 连接外部 Agent" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.8.0-0EA5A4?style=flat-square)](app/README.md)
[![Android](https://img.shields.io/badge/系统要求-Android_11_--_15-3DDC84?style=flat-square&logo=android&logoColor=white)](app/README.md)
[![Core](https://img.shields.io/badge/内核协议-MCP_Streamable_HTTP-0EA5A4?style=flat-square)](docs/mcp-tools.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-D9A441?style=flat-square)](LICENSE)

<p align="center">
  <strong>中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong>把完整的 Agent 手机操控引擎与标准 MCP 服务端装进 ~2.4 MB 零依赖单 APK——免电脑、免 ADB、免 Root，开箱即用</strong><br/>
</p>

<p align="center">
  <a href="#-为什么选择-manoe">核心差异化</a> ·
  <a href="#-界面预览">界面预览</a> ·
  <a href="#-快速开始">快速开始</a> ·
  <a href="#-接入方式与跨公网远程访问">接入与远程</a> ·
  <a href="#-隐私安全与能力边界">安全与边界</a> ·
  <a href="#-精准页面定位">精准定位</a> ·
  <a href="#-开发者文档">开发者文档</a>
</p>

</div>

---

## 🌟 为什么选择 Manoe？

**Manoe**（`manoe`，源自法语 *manœuvre* 灵巧操纵 × *manus* 手）将 **内置流式 AI 执行器、端侧精准视觉定位与开放MCP 内核** 全部打包进了一个 **~2.4 MB 的纯 Kotlin 安卓单 APK**，无需电脑后端、无需数据线/ADB/Root：

- **🤖 独立 AI 执行 + 实时屏幕可视化**：填入任意 OpenAI 兼容模型 API，直接在手机首页下达自然语言任务；执行时实时展示思考摘要与操作。
- **🔌 精简而强大的MCP 内核**：底层由 12 个高内聚标准 MCP 工具驱动，并默认开放 **Streamable HTTP MCP** 接口——手机本机 `dsh` / Termux 走 `127.0.0.1` 零延迟直连，局域网电脑上的 Claude / Cursor / Codex 无线直连，搭配 Tailscale 更可安全跨公网远程操控。
- **🎯 端侧融合视觉补全技术**：融合无障碍控件树（`T`）、端侧边缘轮廓视觉补全（`V`）、密集画面 3×3 分区（`R`）等（详见 [精准页面定位](#-精准页面定位)）。
- **🛡️ 本地安全护栏**：所有密钥经硬件加密存储，密码框自动脱敏并纯黑遮盖，内置 3 档安全策略（`strict` / `balanced` / `full-access`）。

### 相比同类项目的优势

| 对比维度 | 同类常见方案（如 mobile-mcp / DroidPod / Open-AutoGLM） | **Manoe 的优势** |
| --- | --- | --- |
| **体积与部署** | 依赖电脑 + ADB/云端，或内嵌重型运行时（动辄数十至 ~200 MB） | **~2.4 MB 零依赖纯 Kotlin 单 APK**，免电脑、免 ADB、免 Root |
| **使用形态** | 要么只做 MCP 服务端（无内置 AI），要么是封闭 App（不开放 MCP） | **二合一**：内置流式 AI 与屏幕实时可视化，同时原生开放标准 MCP 内核 |
| **复杂界面定位** | 纯控件树遇画布/游戏易失明，或依赖专用视觉模型盲猜像素 | 端侧融合 **控件树 `T` + 视觉轮廓 `V` + 3×3 分区 `R` + 0–1000 网格 + `batch`** |
| **主力机安全** | 多面向闲置机/测试机，或由 ADB 暴露过高系统权限 | **主力机友好**：密码区自动遮黑、Keystore 加密、3 档本地不可篡改策略、无 Shell |

---

## 📱 界面预览

<div align="center">
  <img src="docs/assets/app-screens.png" alt="Manoe 的任务输入与历史搜索、MCP 本机连接和权限与安全策略设置" width="100%">
</div>

<p align="center">
  <sub>在 Redroid 15 上截取的 Manoe v0.8.0 界面，从左到右依次为<strong>任务</strong>、<strong>连接</strong>和<strong>设置</strong>。密钥前缀已遮挡。</sub>
</p>

---

## 🚀 快速开始

### 只需 3 步，让手机开始自主干活

#### 第 1 步：安装 Manoe APK（Android 11–15）

- 从 [Releases](../../releases) 下载最新 `manoe-v0.8.0.apk` 安装到手机；
- 或源码 5 秒本地构建（Linux / macOS / WSL，仅需 JDK 21）：
  ```bash
  git clone https://github.com/RickT34/Manoe.git && cd Manoe
  bash app/build.sh
  # 产物位于 app/build/manoe.apk
  ```

#### 第 2 步：开启权限并选择安全策略

1. 首次打开 **Manoe** 会自动弹出 2 步新手引导（也可随时在底部 **设置** 标签页查看），开启 **无障碍服务** 与 **前台通知**（Android 13+ 或小米手机若提示受限，先点 **打开应用详情** → 右上角 `⋮` → **允许受限设置**；建议同步将电池优化设为无限制）。
2. 在 **设置** 标签页选择安全策略：主力机日常使用 `strict`（默认），日常自动化推荐 `balanced`，受控设备全权操控可选 `full-access`（完全控制，需弹窗确认）。

#### 第 3 步：直接下达任务，或接入外部 Agent

- **在手机里直接跑 AI 任务**：在默认首页 **任务** → 点 **配置模型 API** 填入 OpenAI 兼容接口地址/Key/模型名 → 输入任务点 **执行任务**，手机自动切回后台执行并在屏幕上方实时展示思考与操作轨迹。
- **通过 MCP 内核接入外部 Agent**：切到底部 **连接** 标签页 → 点 **启动 MCP 服务**（默认监听 `0.0.0.0:18080`）→ 点击密钥选择 **复制 Agent 配置 Prompt** 发给你的 AI 助手（或点 **复制 Token** 手动配置）。

---

## 🌐 接入方式与跨公网远程访问

| 接入场景 | 推荐地址 | 说明 |
| --- | --- | --- |
| **手机自主执行（内置 AI 任务）** | 进程内直调 MCP 内核 | 在首页「任务」配置 OpenAI 兼容 API，支持多模态视觉或纯控件树，默认不限步数 |
| **手机本机 Agent（`dsh` / Termux）** | `http://127.0.0.1:18080/mcp` | 零网络跳数、离线可用，与外部客户端共用密钥和本地策略 |
| **局域网电脑（Claude / Cursor / Codex）** | `http://<手机局域网IP>:18080/mcp` | 同一 Wi-Fi 下无线直连，无需 USB 与 ADB |
| **跨公网远程操控（搭配 Tailscale）** | `http://<手机Tailscale-IP>:18080/mcp` | 端到端 WireGuard 加密组网，无需暴露公网端口 |

```json
{
  "url": "http://<手机IP、Tailscale-IP或127.0.0.1>:18080/mcp",
  "headers": {
    "Authorization": "Bearer <App内复制的Token>"
  }
}
```

---

## 🛡️ 隐私安全与能力边界

所有操控权限与安全边界**100% 留在手机本地**：

- **零云端中转**：MCP 服务仅在手机本机回环或私有网络运行；内置 AI 执行器只直连你自己填写的模型 API。
- **强制鉴权 + Keystore 加密**：所有 `/mcp` 请求强制校验 Bearer Token（`mn_...`），支持按客户端创建和单独吊销命名密钥；API Key 与模型密钥均经 Android Keystore AES-256-GCM 加密存储，主界面默认启用 `FLAG_SECURE` 防截屏，敏感弹窗始终防截屏。
- **3 档本地安全策略（仅本机可改，MCP 永远无法修改）**：
  - **`strict`（严格模式 · 默认）**：主力机最高隐私保护，拦截锁屏、系统/权限/支付页、通知栏、敏感词与叠加浮层。
  - **`balanced`（平衡模式 · 推荐）**：放行常规应用、桌面、通知栏读取与 `home`/`back` 脱困，仍拦截锁屏与敏感授权页。
  - **`full-access`（完全控制）**：需弹窗二次确认开启，跳过包名黑名单、敏感词与浮层拦截，并允许在 Manoe 主界面截屏；**仍保留锁屏校验、密码自动遮黑，以及禁止 MCP 点击或读取 Manoe 自身设置与密钥弹窗**。
- **明确不开放高危能力**：不开放 Shell 命令、文件读写、APK 安装/卸载、强制停止应用与剪贴板读取；屏幕浮窗与通知栏均提供 **「停止」** 按钮随时一键终止。
- **文本输入能力边界说明**：`input_text` 基于 Android 原生无障碍 `ACTION_SET_TEXT` 实现，在绝大多数标准原生输入框中稳定可用；但在部分**复杂 WebView、纯画布游戏输入框或金融/自定义安全键盘**下，系统或宿主控件可能忽略 `ACTION_SET_TEXT`（密码框亦会被安全策略主动拦截），此类场景建议交由用户手动输入或改用点击界面元素完成。

---

## 🎯 精准页面定位

传统手机自动化往往只能二选一：要么只看无障碍控件树（遇到纯画布游戏、自绘图标就失明），要么靠模型盲猜原始像素坐标（容易点偏）。Manoe 在端侧原生融合了三套定位能力，让 Agent **先看清，再点准**：

<div align="center">
  <img src="docs/assets/page-targeting.png" alt="时钟应用中放大 R05 分区，定位数字 5 的 T02 按键，输入后显示 15 分钟" width="100%">
  <br>
  <sub>Redroid 15 系统时钟截图。标注按 Manoe 从截图和控件树识别出的区域绘制，编号随画面变化。</sub>
</div>

- **控件 + 视觉双引擎标注（`annotate=true`）**：
  - <kbd>T01</kbd>…<kbd>T05</kbd> **精准青框**：来自无障碍控件树，点击前自动校验控件身份与位置未漂移。
  - <kbd>V01</kbd> **视觉金框**：针对无无障碍节点的自绘按钮/图标，由端侧边缘轮廓检测自动补全，点击前自动比对局部像素。
  - <kbd>R01</kbd>…<kbd>R09</kbd> **蓝色分区**：页面元素过多（>24 个）时自动切成 3×3 区域，可 `region="R05"` 局部高清放大再操作。
- **纯画布坐标网格（`grid=true` + `coord_space="norm1000"`）**：不依赖 UI 树、毫秒级叠加 0–1000 归一化坐标标尺，跨分辨率通用，配合 `batch` 一次下发多步点击/滑动/等待，流畅操控小游戏与复杂画布。
- **防漂移校验 + 画面稳定等待（`wait_stable=true`）**：快照点击前校验前台与旋转未变化；自动等待动画稳定后再回图，默认提供自适应轻量化截屏（需要更高清晰度时随时可显式传入 `quality="low"|"standard"|"high"|"original"`）。

```text
# 定位图中的数字 5，使用放大后返回的快照 ID
screen = screenshot(annotate=true)
zoom = screenshot(snapshot_id=screen.snapshot_id, region="R05", annotate=true)
click(snapshot_id=zoom.snapshot_id, target_id="T02")

# 纯画布 / 游戏页面：打开 0-1000 坐标尺 + 单回合批处理
screenshot(grid=true)      →  batch(steps=[{action:"tap", x:500, y:620, coord_space:"norm1000"}, ...], observe="screenshot", wait_stable=true)
```

---

## 🔧 开发者文档

<details>
<summary>点击展开：项目结构、构建与测试、技术文档</summary>

### 仓库结构

```text
Manoe/
├── app/                     # 纯 Kotlin 独立安卓 App（零第三方运行时依赖，~2.4 MB APK）
│   ├── src/                 # MiniHarness / OverlayHud / McpHttpServer / McpEngine / UiEngine / Vision / AndroidRenderer / Bridge / Policy / Vault / UiKit / Dashboard
│   ├── test/                # Kotlin JVM + 本地 HTTP + SSE MiniHarness 集成测试
│   ├── build.sh             # 一键测试、编译、dex 与 v3 签名（产物 app/build/manoe.apk）
│   └── toolchain.lock       # SHA-256 锁定的 Kotlin 2.1.21 与 Android Build Tools
├── tests/
│   └── test_mcp_interop.py  # 官方 Python MCP SDK Streamable HTTP 互操作测试
├── docs/                    # 架构设计、12 个 MCP 工具参考与排错指南
└── AGENTS.md                # AI Agent 自动接入指南
```

### 构建与测试

```bash
# 1. 运行 Kotlin JVM / HTTP / MiniHarness 测试并构建签名 APK (app/build/manoe.apk)
bash app/build.sh

# 2. 运行官方 Python MCP SDK Streamable HTTP 互操作测试
python3 tests/test_mcp_interop.py
```

### 技术文档

- [Android App 模块说明](app/README.md)
- [MCP 内核与 12 个工具参考](docs/mcp-tools.md)
- [端侧架构与安全设计](docs/architecture.md)
- [常见问题与排错（含 Tailscale 远程与输入边界）](docs/troubleshooting.md)

</details>

---

## 📄 开源协议与致谢

本项目基于 **[Apache License 2.0](LICENSE)** 开源协议发布（Copyright 2026 RickT34）。

Manoe Android App **运行时零第三方库依赖**，构建与互操作测试使用：

- **构建工具链**：[Kotlin Compiler & Standard Library 2.1.21](https://kotlinlang.org/)（Apache-2.0）、[Android SDK Platform 34 & Build Tools](https://developer.android.com/)（Apache-2.0）
- **互操作测试**：[Model Context Protocol Python SDK](https://github.com/modelcontextprotocol/python-sdk)（MIT）
