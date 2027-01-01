<div align="center">

<img src="docs/assets/hero.png" alt="Manoe 支持直接描述 Android 任务，或通过 MCP 连接外部 Agent" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.9.5-0EA5A4?style=flat-square)](app/README.md)
[![Android](https://img.shields.io/badge/系统要求-Android_11_--_17-3DDC84?style=flat-square&logo=android&logoColor=white)](app/README.md)
[![Core](https://img.shields.io/badge/内核协议-MCP_Streamable_HTTP-0EA5A4?style=flat-square)](docs/mcp-tools.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-D9A441?style=flat-square)](LICENSE)

<p align="center">
  <strong>中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong>把完整的 Agent 手机操控引擎与标准 MCP 服务端装进 ~2.8 MB 零依赖单 APK——免电脑、免 ADB、免 Root，开箱即用</strong><br/>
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

**Manoe**（`manoe`，源自法语 *manœuvre* 灵巧操纵 × *manus* 手）将 **内置流式 AI 执行器、端侧精准视觉定位与开放 MCP 内核** 全部打包进了一个 **~2.8 MB 的纯 Kotlin 安卓单 APK**，无需电脑后端、无需数据线/ADB/Root：

- **🤖 独立 AI 执行 + 实时屏幕可视化**：支持多模型预设与一键测活拉模型，填入任意 OpenAI 兼容 API 即可在首页下达自然语言任务；执行时实时展示思考摘要与手势轨迹，内置自动上下文压缩、任务历史续跑与调试包导出。
- **🔌 精简而强大的 MCP 内核**：内置与外部共用 `device`、`app`、`act`、`ask_user`、`memory` 五个工具，支持批量手势（点击/长按/双击/拖动/多指）、选择器与毫秒延时，并默认开放 **Streamable HTTP MCP** 接口——手机本机 `dsh` / Termux 走 `127.0.0.1` 零延迟直连，局域网电脑上的 Claude / Cursor / Codex 无线直连，搭配 Tailscale 更可安全跨公网远程操控。
- **应用记忆**。内置 Agent 和外部 MCP 客户端共用手机上的应用笔记。你可以在「记忆」页按应用搜索、编辑和删除笔记，也可以设置到期日。
- **视觉定位与稳定等待**。Manoe 结合无障碍控件（`T`）、按钮填色和边缘轮廓（`V`）定位目标。批量操作后默认等待控件位置稳定，切屏时遇到暂时黑屏会自动重试截图。详见[精准页面定位](#-精准页面定位)。
- **🛡️ 本地安全护栏**：所有密钥经硬件加密存储，密码框自动脱敏并纯黑遮盖，内置两档本地安全策略（`balanced` / `full-access`）与单次窗口审查机制。

### 相比同类项目的优势

| 对比维度 | 同类常见方案（如 mobile-mcp / DroidPod / Open-AutoGLM） | **Manoe 的优势** |
| --- | --- | --- |
| **体积与部署** | 依赖电脑 + ADB/云端，或内嵌重型运行时（动辄数十至 ~200 MB） | **~2.8 MB 零依赖纯 Kotlin 单 APK**，免电脑、免 ADB、免 Root |
| **使用形态** | 要么只做 MCP 服务端（无内置 AI），要么是封闭 App（不开放 MCP） | **二合一**：内置流式 AI 与屏幕实时可视化，同时原生开放标准 MCP 内核 |
| **复杂界面定位** | 纯控件树遇画布/游戏易失明，或依赖专用视觉模型盲猜像素 | 端侧融合 **控件树 `T` + 视觉轮廓 `V` + 3×3 分区 `R` + 全图标尺 + 批量 `act`** |
| **主力机安全** | 多面向闲置机/测试机，或由 ADB 暴露过高系统权限 | **主力机友好**：密码区自动遮黑、Keystore 加密、两档本地不可篡改策略、无 Shell |

---

## 📱 界面预览

<div align="center">
  <img src="docs/assets/app-screens.png" alt="Manoe 的任务输入、按应用管理记忆、MCP 连接和权限设置" width="100%">
</div>

<p align="center">
  <sub>Manoe v0.9.5 在 Redroid 15 上的界面，从左到右依次为<strong>任务</strong>、<strong>记忆</strong>、<strong>连接</strong>和<strong>设置</strong>。截图使用演示数据。</sub>
</p>

---

## 🚀 快速开始

### 只需 3 步，让手机开始自主干活

#### 第 1 步：安装 Manoe APK（Android 11–17）

- 从 [Releases](../../releases) 下载已发布的 APK 并安装到手机。
- 也可以在 Linux、macOS 或 WSL 上用 JDK 21、curl、unzip 和 Python 3 构建当前源码版本 v0.9.5。
  ```bash
  git clone https://github.com/RickT34/Manoe.git && cd Manoe
  bash app/build.sh
  # 产物位于 app/build/manoe.apk
  ```

#### 第 2 步：开启权限并选择安全策略

1. 首次打开 **Manoe** 会自动弹出 2 步新手引导（也可随时在底部 **设置** 标签页查看），开启 **无障碍服务** 与 **前台通知**（Android 13+ 或小米手机若提示受限，先点 **打开应用详情** → 右上角 `⋮` → **允许受限设置**；建议同步将电池优化设为无限制）。
2. 在 **设置** 标签页选择安全策略：日常自动化默认使用 `balanced`，受控设备全权操控可选 `full-access`（完全控制，需弹窗确认）。

#### 第 3 步：直接下达任务，或接入外部 Agent

- **在手机里直接跑 AI 任务**：在默认首页 **任务** → 点 **配置模型 API** 填入 OpenAI 兼容接口地址/Key/模型名 → 输入任务点 **执行任务**，手机自动切回后台执行并在屏幕上方实时展示思考与操作轨迹。

**配置模型 API → 协议** 可手动切换。切换提供商时会选择对应的默认协议。升级时保留已保存的协议，旧配置缺少协议时先看地址末尾的 `/responses` 或 `/chat/completions`，再按提供商推断。

- **OpenAI、通义千问（中国内地和国际）** 默认使用 Responses API，通过 `previous_response_id` 续接。自定义地址手动选择 Responses 时也会尝试续接。请求设置 `store: true`，服务商可能保存对话和截图。若上一响应失效，本次任务会改用本地历史。
- **DeepSeek、Kimi、OpenRouter、Ollama（0.13.3 起）** 默认使用无状态 Responses API，设置 `store: false`，每轮发送本地上下文。
- **Gemini、硅基流动、自定义地址** 默认使用 Chat Completions。若模型或网关不支持 Responses，可手动切换到该协议。模型列表测试只检查 `/models`，不能确认协议或续接能力。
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
- **两档本地安全策略（仅本机可改，MCP 永远无法修改）**：
  - **`balanced`（平衡模式 · 默认）**：放行常规应用、桌面、通知栏读取与 `home`/`back` 脱困，仍拦截锁屏与敏感授权页。内置 AI 遇到可审查的窗口遮挡时，可在手机上选择仅允许一次、允许该会话或拒绝。决定只限当前任务轮次，外部 MCP 不共享授权。
  - **`full-access`（完全控制）**：需弹窗二次确认开启，跳过包名黑名单、敏感词与浮层拦截，并允许在 Manoe 主界面截屏；**仍保留锁屏校验、密码自动遮黑，以及禁止 MCP 点击或读取 Manoe 自身设置与密钥弹窗**。
- **明确不开放高危能力**：不开放 Shell 命令、文件读写、APK 安装/卸载、强制停止应用与剪贴板读取；屏幕浮窗与通知栏均提供 **「停止」** 按钮随时一键终止。
- **文本输入能力边界说明**：`type` 基于 Android 原生无障碍 `ACTION_SET_TEXT` 实现，在绝大多数标准原生输入框中稳定可用；但在部分**复杂 WebView、纯画布游戏输入框或金融/自定义安全键盘**下，系统或宿主控件可能忽略 `ACTION_SET_TEXT`（密码框亦会被安全策略主动拦截），此类场景建议交由用户手动输入或改用点击界面元素完成。

---

## 🎯 精准页面定位

调用 `act({"steps":[]})` 查看当前页面。下图中，弹窗下移后，原来「25 分钟」的位置已经变成「15 分钟」。在最新截图上确认目标编号，再调用 `act({"steps":[{"tap":"V01"}]})` 选择 25 分钟。外部客户端需保留初始化响应中的 `Mcp-Session-Id`。

<div align="center">
  <img src="docs/assets/page-targeting.png" alt="计时器弹窗下移，Manoe 将 15、25 和 45 分钟三个相邻按钮分别标注为 V03、V01 和 V02" width="100%">
  <br>
  <sub>计时器测试画面。右图由 Manoe v0.9.5 在 Redroid 15 上生成。<code>V</code> 表示视觉候选区域，标题等不可点击内容也可能被标注。</sub>
</div>

- **稳定等待**。单次 `act` 最多执行 20 步。批次结束或打开应用后，Manoe 默认比较连续采样的控件位置，纯视觉页面会检查较长边缘的移动。背景动画可以继续播放。末尾指定 `{"wait":0}` 可立即观察，指定 0 至 60000 毫秒可覆盖自动等待。
- **目标复核**。同一张原图的裁剪尽量沿用已有编号。点击视觉目标前，若检测到边界明显移位，Manoe 会取消该步并返回 `visual_target_changed`。相似按钮互换位置时可能漏检，布局变化后应使用最新截图重新定位。
- **截图重试**。切屏或加载时遇到暂时黑屏或临时截屏故障，最多重试三次，只重读画面，避免重复启动或点击。锁屏、受保护页面和系统明确禁止截图时立即停止。
- **全图坐标系与区域放大**：放大裁剪（`observe.region` 支持 `T`/`V` 编号、九宫格 `R01`–`R09` 或像素框）后仍统一使用最近全屏截图坐标，边缘标尺直接给出全图像素位置；所有截图统一使用 `standard`，默认显示标尺。区域内可操作控件不超过 2 个时自动标注，也可用 `observe.annotate:true` 开启标注。可传 `{"steps":[],"observe":{"annotate":false,"ruler":false}}` 关闭。
- **点击反馈与人工接管**：点击未引起界面变化时会在截图上标记落点并支持连续点空自动局部放大；调用 `ask_user` 时外部端应展示提示并等待用户完成操作后再继续。详见 [工具参考](docs/mcp-tools.md)。

## 🔧 开发者文档

<details>
<summary>点击展开：项目结构、构建与测试、技术文档</summary>

### 仓库结构

```text
Manoe/
├── app/                     # 纯 Kotlin 独立安卓 App（零第三方运行时依赖，~2.8 MB APK）
│   ├── src/                 # MiniHarness / ToolSession / DeviceExecutor / McpHttpServer / UiEngine / Vision / AndroidRenderer / Bridge / Policy / WindowReview / DeviceProfile / OverlayHud / TaskHistory / DebugTrace / Vault / Dashboard
│   ├── test/                # Kotlin JVM + 本地 HTTP + SSE MiniHarness 集成测试
│   ├── build.sh             # 一键测试、编译、dex 与 v3 签名（产物 app/build/manoe.apk）
│   └── toolchain.lock       # SHA-256 锁定的 Kotlin 2.1.21 与 Android Build Tools
├── tests/
│   └── test_mcp_interop.py  # 官方 Python MCP SDK Streamable HTTP 互操作测试
├── docs/                    # 产品功能清单、架构设计、MCP 工具参考与排错指南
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

- [产品功能清单](docs/product-spec.md)
- [Android App 模块说明](app/README.md)
- [MCP 内核与工具参考](docs/mcp-tools.md)
- [端侧架构与安全设计](docs/architecture.md)
- [常见问题与排错（含 Tailscale 远程与输入边界）](docs/troubleshooting.md)

</details>

---

## 📄 开源协议与致谢

本项目基于 **[Apache License 2.0](LICENSE)** 开源协议发布（Copyright 2026 RickT34）。

Manoe Android App **运行时零第三方库依赖**，构建与互操作测试使用：

- **构建工具链**：[Kotlin Compiler & Standard Library 2.1.21](https://kotlinlang.org/)（Apache-2.0）、[Android SDK Platform 34 & Build Tools](https://developer.android.com/)（Apache-2.0）
- **互操作测试**：[Model Context Protocol Python SDK](https://github.com/modelcontextprotocol/python-sdk)（MIT）
