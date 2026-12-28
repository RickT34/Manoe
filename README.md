<div align="center">

<img src="docs/assets/hero.svg" alt="DroidBox — Agent 自主手机操控，内置开放 MCP 内核" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.6.0-087763?style=flat-square)](app/README.md)
[![Android](https://img.shields.io/badge/系统要求-Android_11_--_15-3DDC84?style=flat-square&logo=android&logoColor=white)](app/README.md)
[![Core](https://img.shields.io/badge/内核协议-MCP_Streamable_HTTP-0EA5E9?style=flat-square)](docs/mcp-tools.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-2563EB?style=flat-square)](LICENSE)

<p align="center">
  <strong>中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong>让安卓手机具备 Agent 自主操控能力——单 App 开箱即用，MCP 作为内核同时向本机与局域网 Agent 开放</strong><br/>
</p>

<p align="center">
  <a href="#-核心亮点">核心亮点</a> ·
  <a href="#-快速开始">快速开始</a> ·
  <a href="#-两种使用方式">使用方式</a> ·
  <a href="#-隐私与安全">隐私与安全</a> ·
  <a href="#-精准页面定位">精准页面定位</a> ·
  <a href="#-开发者文档">开发者文档</a>
</p>

</div>

---

## 🌟 核心亮点

DroidBox 把完整的 **Agent 手机操控引擎、精准视觉定位和 MCP 服务端** 全部装进了一个 **~2.3 MB 的纯 Kotlin 安卓 App**（零第三方运行时依赖、无需电脑后端、无需 USB 数据线与 ADB）：

- **🤖 开箱即用的 Agent 自主操控**：内置轻量 AI 执行器，填入任意 OpenAI 兼容模型 API（OpenAI / DeepSeek / 通义千问 / OpenRouter / Ollama 等），直接在手机上用自然语言下达任务（默认不限步数），手机切回后台自主看屏、决策并一步步完成操作。
- **🔌 MCP 是内核，也是对外开放接口**：底层由 12 个高内聚标准 MCP 工具驱动，并默认开放 **Streamable HTTP MCP** 接口——既可给手机本机运行的 Harness（如 `dsh` / Termux）走 `127.0.0.1` 零延迟调用，也可让局域网电脑上的 Claude / Cursor / Codex 等外部 Agent 无线直连。
- **🎯 端侧精准页面定位与本地可控安全**：融合无障碍控件树、端侧纯视觉轮廓补全、密集画面 3×3 分区与 0–1000 归一化坐标网格（详见 [精准页面定位](#-精准页面定位)）；所有密钥经 Android Keystore 加密，3 档安全策略（`strict` / `balanced` / `full-access`）仅手机本地可改，随时可在通知栏一键停止。

---

## 🚀 快速开始

### 只需 3 步，让你的手机开始自主干活

#### 第 1 步：安装 DroidBox APK（Android 11–15）

- 从 [Releases](../../releases) 下载最新 `droidbox-v0.6.0.apk` 安装到手机；
- 或源码 5 秒本地构建（Linux / macOS / WSL，仅需 JDK 21）：
  ```bash
  git clone https://github.com/RickT34/DroidBox.git && cd DroidBox
  bash app/build.sh
  # 产物位于 app/build/droidbox.apk
  ```

#### 第 2 步：开启权限并选择安全策略

1. 打开 **DroidBox** → 进入 **权限与工具** 标签页，开启 **无障碍服务** 与 **前台通知**（Android 13+ 或小米手机若提示受限，先点 **打开应用详情** → 右上角 `⋮` → **允许受限设置**；建议同步将电池优化设为无限制）。
2. 进入 **密钥与设置** 标签页选择安全策略：主力机日常使用 `strict`（默认），日常自动化推荐 `balanced`，全权操控可选 `full-access`（完全控制，需弹窗确认）。

#### 第 3 步：直接下达任务，或接入你的外部 Agent

- **在手机里直接跑 AI 任务**：切到 **AI 任务** 标签页 → 点 **配置 API** 填入模型地址/Key/名称 → 输入任务点 **执行 AI 任务**，手机自动切回后台完成操作。
- **通过 MCP 内核接入外部 Agent**：点顶部 **启动 MCP 服务**（默认监听 `0.0.0.0:18080`），在 **密钥与设置** 点击密钥 → 点 **复制 Agent 配置 Prompt** 发给你的 AI 助手（或点 **复制 Token** 手动配置）。

---

## 🧭 两种使用方式

| 模式 | 适用场景 | 接入方式 |
| --- | --- | --- |
| **手机自主执行（内置 AI 任务）** | 脱离电脑、随时在手机上用自然语言让 AI 干活 | App 内「AI 任务」填入任意 OpenAI 兼容 API，支持多模态视觉或纯控件树，默认不限步数 |
| **MCP 内核对外开放（本机 / 局域网）** | 接入手机本机 `dsh` / Termux，或电脑上的 Claude / Cursor / Codex 等 Agent | 启动 MCP 服务后，通过 `http://127.0.0.1:18080/mcp`（本机）或 `http://<手机IP>:18080/mcp`（局域网）+ `Bearer Token` 直连 |

```json
{
  "url": "http://<手机局域网IP或127.0.0.1>:18080/mcp",
  "headers": {
    "Authorization": "Bearer <App内复制的Token>"
  }
}
```

> [!TIP]
> 在 App「密钥与设置」点击任意密钥，选择 **复制 Agent 配置 Prompt** 直接发给你的 AI 助手，它就能自动完成配置并用 `device_list` 验收连通性（也支持把本仓库链接发给 AI 按 [`AGENTS.md`](AGENTS.md) 引导操作）。

---

## 🛡️ 隐私与安全

所有操控权限与安全边界**100% 留在手机本地**：

- **零云端中转**：MCP 服务仅在手机本机回环或局域网运行；内置 AI 执行器也只直连你自己填写的模型 API。
- **强制鉴权 + Keystore 加密**：所有 `/mcp` 请求强制校验 Bearer Token，支持按客户端创建和单独吊销命名密钥；API Key 与模型密钥均经 Android Keystore AES-256-GCM 加密存储，主界面启用 `FLAG_SECURE` 防截屏。
- **3 档本地安全策略（仅本机可改，MCP 永远无法修改）**：
  - **`strict`（严格模式 · 默认）**：主力机最高隐私保护，拦截锁屏、系统/权限/支付页、通知栏、敏感词与叠加浮层。
  - **`balanced`（平衡模式 · 推荐）**：放行常规应用、桌面、通知栏读取与 `home`/`back` 脱困，仍拦截锁屏与敏感授权页。
  - **`full-access`（完全控制）**：需弹窗二次确认开启，跳过包名黑名单、敏感词与浮层拦截；**仍保留锁屏校验、密码自动遮黑与 DroidBox 自身界面防操控保护**。
- **明确不开放高危能力**：不开放 Shell 命令、文件读写、APK 安装/卸载、强制停止应用与剪贴板读取；通知栏常驻 **「立即停止」** 按钮可随时终止服务与 AI 任务。

---

## 🎯 精准页面定位

传统手机自动化往往只能二选一：要么只看无障碍控件树（遇到纯画布游戏、自绘图标就失明），要么靠模型盲猜原始像素坐标（容易点偏）。DroidBox 在端侧原生融合了三套定位能力，让 Agent **先看清，再点准**：

<div align="center">
  <img src="docs/assets/page-targeting.png" alt="DroidBox 精准页面定位：T01-T05 控件标注 + V01 视觉轮廓补全 + 0-1000 归一化坐标网格" width="100%">
</div>

- **控件 + 视觉双引擎标注（`annotate=true`）**：
  - <kbd>T01</kbd>…<kbd>T05</kbd> **青色框**：来自无障碍控件树，点击前自动校验控件身份与位置未漂移。
  - <kbd>V01</kbd> **金色框**：针对无无障碍节点的自绘按钮/图标，由端侧边缘轮廓检测自动补全，点击前自动比对局部像素。
  - <kbd>R01</kbd>…<kbd>R09</kbd> **蓝色分区**：页面元素过多（>24 个）时自动切成 3×3 区域，可 `region="R05"` 局部高清放大再操作。
- **纯画布坐标网格（`grid=true` + `coord_space="norm1000"`）**：不依赖 UI 树、毫秒级叠加 0–1000 归一化坐标标尺，跨分辨率通用，配合 `batch` 一次下发多步点击/滑动/等待，流畅操控小游戏与复杂画布。
- **防漂移校验 + 画面稳定等待（`wait_stable=true`）**：快照点击前校验前台与旋转未变化；自动等待动画稳定后再回图，默认提供自适应轻量化截屏（需要更高清晰度时随时可显式传入 `quality="low"|"standard"|"high"|"original"`）。

```text
# 常规页面：直接按标签点（不用算坐标）
screenshot(annotate=true)  →  click(snapshot_id="...", target_id="T05")

# 纯画布 / 游戏页面：打开 0-1000 坐标尺 + 单回合批处理
screenshot(grid=true)      →  batch(steps=[{action:"tap", x:500, y:620, coord_space:"norm1000"}, ...], observe="screenshot", wait_stable=true)
```

---

## 🔧 开发者文档

<details>
<summary>点击展开：项目结构、构建与测试、技术文档</summary>

### 仓库结构

```text
DroidBox/
├── app/                     # 纯 Kotlin 独立安卓 App（零第三方运行时依赖，~2.3 MB APK）
│   ├── src/                 # MiniHarness / McpHttpServer / McpEngine / UiEngine / Vision / AndroidRenderer / Bridge / Policy / Vault / Dashboard
│   ├── test/                # Kotlin JVM + 本地 HTTP + MiniHarness 集成测试
│   ├── build.sh             # 一键测试、编译、dex 与 v3 签名
│   └── toolchain.lock       # SHA-256 锁定的 Kotlin 2.1.21 与 Android Build Tools
├── tests/
│   └── test_mcp_interop.py  # 官方 Python MCP SDK Streamable HTTP 互操作测试
├── docs/                    # 架构设计、12 个 MCP 工具参考与排错指南
└── AGENTS.md                # AI Agent 自动接入指南
```

### 构建与测试

```bash
# 1. 运行 Kotlin JVM / HTTP / MiniHarness 测试并构建签名 APK (app/build/droidbox.apk)
bash app/build.sh

# 2. 运行官方 Python MCP SDK Streamable HTTP 互操作测试
python3 tests/test_mcp_interop.py
```

### 技术文档

- [Android App 模块说明](app/README.md)
- [MCP 内核与 12 个工具参考](docs/mcp-tools.md)
- [端侧架构与安全设计](docs/architecture.md)
- [常见问题与排错](docs/troubleshooting.md)

</details>

---

## 📄 开源协议与致谢

本项目基于 **[Apache License 2.0](LICENSE)** 开源协议发布（Copyright 2026 RickT34）。

DroidBox Android App **运行时零第三方库依赖**，构建与互操作测试使用：

- **构建工具链**：[Kotlin Compiler & Standard Library 2.1.21](https://kotlinlang.org/)（Apache-2.0）、[Android SDK Platform 34 & Build Tools](https://developer.android.com/)（Apache-2.0）
- **互操作测试**：[Model Context Protocol Python SDK](https://github.com/modelcontextprotocol/python-sdk)（MIT）
