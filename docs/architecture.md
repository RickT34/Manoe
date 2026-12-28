# 端侧架构与安全设计

DroidBox 的核心定位是**运行在 Android 手机本地的 Agent 自主操控应用**（`minSdk 30` / Android 11+，`targetSdk 35`），以 **MCP 作为统一操控内核**，向上同时服务内置 AI 执行器与外部 MCP 客户端，运行时零第三方库依赖。

## 整体架构

```text
  ┌─────────────────────────────────────────────────────────────────┐
  │                       DroidBox Android App                      │
  │                                                                 │
  │  内置 AI 执行器 (MiniHarness)      外部 Agent (dsh / 电脑 Agent) │
  │  OpenAI 兼容 API · 不限步数        127.0.0.1 / LAN · Bearer Auth│
  │             │                                   │               │
  │             │ 进程内调用                         ▼               │
  │             │                       McpHttpServer (ServerSocket)│
  │             │                       ForegroundService 保活       │
  │             └───────────────┬───────────────────┘               │
  │                             ▼                                   │
  │                   McpEngine（12 工具 MCP 内核）                  │
  │                   单通道串行执行 · 动作防重放 · 观察重试           │
  │                      ┌──────┴──────┐                            │
  │                      ▼             ▼                            │
  │                  UiEngine     Vision + SnapshotStore            │
  │              (XML/Selector/   (Bitmap T/V/R + 0-1000 Grid       │
  │               XPath/脱敏)      + wait_stable + 自适应 JPEG)      │
  │                      └──────┬──────┘                            │
  │                             ▼                                   │
  │                 Bridge (AccessibilityService)                   │
  │                             +                                   │
  │            Policy (strict / balanced / full-access)             │
  └─────────────────────────────────────────────────────────────────┘
```

## 为什么把 MCP 作为内核？

1. **一套能力，双重形态**：内置 `MiniHarness` 直接消费 `McpEngine` 暴露的 12 个标准工具 Schema（自动转换为 OpenAI `tools` 定义），与外部 Agent 享有完全一致的精准定位、批处理与安全护栏。
2. **零中间转发，延迟更低**：截屏、密码遮黑、边缘轮廓检测、控件标注、JPEG 压缩全部在手机内存内直接基于 `Bitmap` 完成，省去 PNG 编码与跨网络来回传输开销。
3. **本机与局域网无缝切换**：手机上运行 `dsh` / Termux 时直连 `127.0.0.1:18080/mcp`，回到桌边电脑上的 Agent 可直接连 `http://<手机IP>:18080/mcp`，共用同一套密钥与本地策略。

## 安全红线与隐私保障

1. **强制鉴权与硬件密钥库加密**：所有 `POST /mcp` 请求使用 SHA-256 常量时间比对校验 Bearer Token；API Key 与模型 API Key 均通过 Android Keystore AES-256-GCM 加密落盘。
2. **3 档策略仅手机本地可改**：`strict` / `balanced` / `full-access` 仅可在手机端停止服务后修改，`full-access` 需弹窗二次确认，MCP 协议永远不暴露修改策略的接口。
3. **自身界面永久受保护**：`io.droidbox.agent` 始终受 `protected_package` 保护，任何 Agent 均无法点击、输入、截屏或读取 DroidBox 界面（`Dashboard` 同时启用 `FLAG_SECURE`）。
4. **密码框脱敏与画面遮黑**：在 XML 导出前剥离所有密码节点文本与提示词，并在编码或视觉轮廓检测前直接用纯黑矩形遮盖密码区与软键盘区。
5. **随时一键中止**：`ServerService` 常驻通知栏提供 **「立即停止」** 按钮，可一键同时终止 MCP 服务与正在运行的内置 AI 任务。
