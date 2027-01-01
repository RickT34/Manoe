# 端侧架构与安全设计

**Manoe**（`manoe`，包名 `io.manoe.agent`）的核心定位是**运行在 Android 手机本地的 Agent 自主操控应用**（`minSdk 30` / Android 11+，`targetSdk 35`，~2.8 MB 单 APK），以 **MCP 作为统一操控内核**，向上同时服务内置流式 AI 执行器与外部 MCP 客户端，运行时零第三方库依赖。

## 整体架构

```text
  ┌─────────────────────────────────────────────────────────────────┐
  │                        Manoe Android App                        │
  │                                                                 │
  │  内置流式 AI (MiniHarness)        外部 Agent (dsh/电脑/Tailscale)│
  │  SSE 流式思考 · 不限步数           127.0.0.1 / LAN · Bearer Auth│
  │             │                                   │               │
  │             │ 进程内调用                         ▼               │
  │             │                       McpHttpServer (ServerSocket)│
  │             │                       ForegroundService 保活       │
  │             └───────────────┬───────────────────┘               │
  │                             ▼                                   │
  │           ToolSession + DeviceExecutor（MCP 执行内核）                 │
  │       device / app / act / ask_user / memory · 观察重试         │
  │                ┌────────────┼────────────┐                      │
  │                ▼            ▼            ▼                      │
  │            UiEngine      Vision      OverlayHud                 │
  │        (UiNode/Selector/ (Bitmap T/V/R  (无障碍浮层：思考摘要/  │
  │         脱敏/签名)       +标尺/点空反馈) 点击涟漪/手势轨迹/停止) │
  │                └────────────┬────────────┘                      │
  │                             ▼                                   │
  │          DeviceBackend → AndroidDeviceBackend                   │
  │                 Bridge (AccessibilityService)                   │
  │                             +                                   │
  │         Policy (balanced / full-access) + WindowReview          │
  └─────────────────────────────────────────────────────────────────┘
```

## 适配新机型

`DeviceExecutor` 通过 `DeviceBackend.kt` 中的接口访问手机。Android 进程内直接传递 `TargetScreen`、`DeviceInfoSnapshot` 和 `CapturedFrame`。MCP 请求和响应的 JSON 转换留在协议层。

- **设备配置**放在 `DeviceProfile.kt`。系统版本决定截屏模式，Android 11–13 走默认显示屏，Android 14+ 走窗口。厂商和品牌仅用于权限提示，未知品牌使用通用提示。新增差异时先确认 Android 版本和实际能力是否足以区分，再添加有实机依据的机型规则。
- **Android 调用**由 `AndroidDeviceBackend.kt` 绑定当前无障碍服务、截止时间和取消检查。`AndroidDevice.geometry` 每次读取默认显示屏的实际尺寸和旋转方向。旋转或折叠后需要重新观察，旧坐标在派发前由 `Bridge` 复核。当前仅支持默认显示屏。
- **窗口安全**由 `Bridge.kt` 和 `Policy.kt` 统一执行。截屏调度和画面校验使用同一个 `CaptureMode`。只有内部探测可以接受与窗口边界精确匹配的局部画面，输出图片仍需匹配整屏尺寸。厂商提示不改变权限、脱敏或窗口复核规则。

适配时在 `app/test/DeviceTests.kt` 添加设备样本，在 `WindowTests.kt` 覆盖截屏边界和重试条件。运行 `bash app/build.sh` 与 `python3 tests/test_mcp_interop.py` 后，再在目标手机上核对旋转前后的屏幕几何、截屏尺寸、键盘遮挡和旧坐标拦截。性能验证应分别记录截屏、图像处理和手势完成耗时，JVM 合成图像测试只能衡量算法本身。

## 为什么把 MCP 作为内核？

1. **内置与外部调用**。外部 MCP 客户端与内置 MiniHarness 共用 `device`、`app`、`act`、`memory` 和人工接管工具 `ask_user`。ToolSession 将每步操作经 ToolRuntime 交给 DeviceExecutor，沿用窗口审查、快照校验和停止检查。
   - 先用 `app({"action":"open","name":"QQ"})` 打开应用，确认前台后调用 `act({"steps":[{"tap":"PigBot"}]})`。步骤支持 tap、hold、double、drag、parallel、type、swipe、key、find、wait。每批最多 20 步，失败立即中止。`completed` 为已完成步骤数，`failed_step` 从 1 开始。观察失败时检查 `observation_error`，勿重放已执行动作。
   - 默认自动返回截图和可用控件，关闭视觉时只返回控件树。用 `{"steps":[]}` 重新观察。可选 `observe.mode` 为 auto、screen、ui、none，视觉模式统一使用 standard（最长边 1280 像素，JPEG 质量 80），默认显示标尺。全屏或裁剪区域内可操作控件不超过 2 个时自动标注。annotate 和 ruler 可单独覆盖默认行为。批次内可连续执行手势，使用批次起始时的全图坐标，每次派发前校验前台及屏幕几何。裁剪返回的刻度、控件中心和标注框使用全图坐标。刻度只绘制在返回的位图上。
   - `act` 和 `app.open` 默认用 ObservationWait 比较相邻采样的控件边界，缺少控件时由 TargetStability 比较图像结构。采样间释放执行锁，只有最终帧参与标注、编码和快照发布。调试事件 `execution.stability_samples` 与 `execution.settled` 记录采样次数和判定，`capture_ms` 指最终帧采集耗时。末尾的整数 `wait`（0 到 60000 毫秒）覆盖默认检测。空步骤、查找、裁剪和可恢复错误立即观察。详见[工具参考](mcp-tools.md)。短暂窗口切换时仅重试观察，权限拦截立即返回。
   - Vision 将填色按钮与边缘轮廓合并为候选框。VisualIds 在同一原图的裁剪间按重合度分配编号。点击 V 目标或纯视觉坐标前在手机内存中对比目标边界，明显移位时拒绝派发并重新观察。
   - 每个会话最多保留 16 条动作特征。按触点距离和遮罩后画面的差异哈希识别连续点空、重复操作和往返序列，提醒后冷却三次操作。内置 Agent 仅在检测到循环或连续失败时随下一次推理复核目标，不定期插入提醒。
   - 调试包保留最近 250 条界面记录，调用统计优先使用完整事件，来源见 `summary.stats_source`。每次 `tool_call.execution` 记录观察策略、显式等待、自动延时、重试及观察耗时，汇总见 `execution_totals` 和 `observation_strategies`。`observation_ms` 包括读取和渲染，`capture_ms` 是成功观察时读取原始帧的耗时。这些字段有重叠，不应相加。进度检查见 `checkpoint` 事件。
2. **零中间转发，延迟更低**：截屏、密码遮黑、边缘轮廓检测、控件标注、JPEG 压缩全部在手机内存内直接基于 `Bitmap` 完成，省去 PNG 编码与跨网络来回传输开销。
3. **本机、局域网与 Tailscale 无缝切换**：手机上运行 `dsh` / Termux 时直连 `127.0.0.1:18080/mcp`，局域网电脑连 `http://<手机IP>:18080/mcp`，跨公网时搭配官方 Tailscale App 连 `http://<Tailscale-IP>:18080/mcp`，共用同一套密钥与本地策略，同时保持 APK 极轻无膨胀。

## 内置 Agent 的模型协议

加载模型预设时，协议选择依次依据已保存的协议、地址后缀和提供商默认值。OpenAI 和通义千问两个地域默认使用可续接的 Responses API。DeepSeek、Kimi、OpenRouter 和 Ollama 默认使用无状态 Responses，每轮发送本地上下文与 `store: false`。Gemini、硅基流动和自定义地址默认使用 Chat Completions。自定义地址选择 Responses 后会尝试续接。

开启续接时，每次运行独立维护 `previous_response_id` 和本地消息位置。首轮发送当前上下文，后续请求重发系统指令和工具定义，输入部分只追加工具结果、截图和用户补充。Responses 流式请求以 `response.completed` 确认完整输出，读完剩余数据后才复用连接。未结束的工具调用不会触发手机操作。

本地历史压缩后重新发送压缩后的上下文。若服务端报告上一响应不存在，当前请求使用本地历史重试一次。该次任务的后续请求继续使用 Responses API，设置 `store: false`，不再发送续接 ID，即使重试返回了新 ID 或历史再次压缩。已完成的操作只作为历史记录。新任务重新尝试续接。摘要请求独立使用 `store: false`。Chat Completions 模式每轮提交本地消息列表。协议选择只影响内置 Agent。

## 安全红线与隐私保障

1. **强制鉴权与硬件密钥库加密**：所有 `POST /mcp` 请求使用 SHA-256 常量时间比对校验 Bearer Token（`mn_...`）；API Key 与模型 API Key 均通过 Android Keystore AES-256-GCM（别名 `manoe.mcp.keys.v1`）加密落盘。
2. **两档策略仅手机本地可改**：`balanced` / `full-access` 仅可在手机端停止服务和 AI 任务后修改，`full-access` 需弹窗二次确认，MCP 协议永远不暴露修改策略的接口。
3. **自身界面永久受保护**：`io.manoe.agent` 始终受 `protected_package` 保护，任何 Agent 均无法点击、输入或读取 Manoe 的界面、设置与密钥弹窗（`balanced` 主界面默认启用 `FLAG_SECURE`，`full-access` 仅放行主界面截屏，所有密钥/模型配置弹窗始终强制 `FLAG_SECURE`）。
4. **HUD 隔离**：`OverlayHud` 使用 `TYPE_ACCESSIBILITY_OVERLAY`（无需额外悬浮窗权限），`Policy.kt` 仅豁免 Manoe 自身 HUD 窗口。Android 11 至 13 在全屏截图前临时隐藏 HUD，Android 14 及以上直接截取目标窗口。
5. **密码框脱敏与画面遮黑**：在 XML 导出前剥离所有密码节点文本与提示词，并在编码或视觉轮廓检测前直接用纯黑矩形遮盖密码区与软键盘区；HUD 输入事件仅提示字符数，绝不回显明文。
6. **随时一键中止**：屏幕悬浮卡片与 `ServerService` 常驻通知栏均提供 **「停止」** 按钮，可一键终止内置 AI 任务或 MCP 服务。
