# 端侧架构与安全设计

**Manoe**（`manoe`，包名 `io.manoe.agent`）的核心定位是**运行在 Android 手机本地的 Agent 自主操控应用**（`minSdk 30` / Android 11+，`targetSdk 35`，~2.4 MB 单 APK），以 **MCP 作为统一操控内核**，向上同时服务内置流式 AI 执行器与外部 MCP 客户端，运行时零第三方库依赖。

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
  │                   McpEngine（MCP 执行内核）                  │
  │                   单通道串行执行 · 动作防重放 · 观察重试           │
  │                ┌────────────┼────────────┐                      │
  │                ▼            ▼            ▼                      │
  │            UiEngine      Vision      OverlayHud                 │
  │        (UiNode/Selector/ (Bitmap T/V/R  (无障碍浮层：思考摘要/  │
  │         脱敏/签名)       +点击反馈)     点击涟漪/滑动轨迹/停止) │
  │                └────────────┬────────────┘                      │
  │                             ▼                                   │
  │          DeviceBackend → AndroidDeviceBackend                   │
  │                 Bridge (AccessibilityService)                   │
  │                             +                                   │
  │            Policy (    balanced     / full-access)             │
  └─────────────────────────────────────────────────────────────────┘
```

## 适配新机型

`McpEngine` 通过 `DeviceBackend.kt` 中的接口访问手机。Android 进程内直接传递 `TargetScreen`、`DeviceInfoSnapshot` 和 `CapturedFrame`。MCP 请求和响应的 JSON 转换留在协议层。

- **设备配置**放在 `DeviceProfile.kt`。系统版本决定截屏模式，Android 11–13 走默认显示屏，Android 14+ 走窗口。厂商和品牌仅用于权限提示，未知品牌使用通用提示。新增差异时先确认 Android 版本和实际能力是否足以区分，再添加有实机依据的机型规则。
- **Android 调用**由 `AndroidDeviceBackend.kt` 绑定当前无障碍服务、截止时间和取消检查。`AndroidDevice.geometry` 每次读取默认显示屏的实际尺寸和旋转方向。旋转或折叠后需要重新观察，旧坐标在派发前由 `Bridge` 复核。当前仅支持默认显示屏。
- **窗口安全**由 `Bridge.kt` 和 `Policy.kt` 统一执行。截屏调度和画面校验使用同一个 `CaptureMode`。只有内部探测可以接受与窗口边界精确匹配的局部画面，输出图片仍需匹配整屏尺寸。厂商提示不改变权限、脱敏或窗口复核规则。

适配时在 `app/test/DeviceTests.kt` 添加设备样本，在 `WindowTests.kt` 覆盖截屏边界和重试条件。运行 `bash app/build.sh` 与 `python3 tests/test_mcp_interop.py` 后，再在目标手机上核对旋转前后的屏幕几何、截屏尺寸、键盘遮挡和旧坐标拦截。性能验证应分别记录截屏、图像处理和手势完成耗时，JVM 合成图像测试只能衡量算法本身。

## 为什么把 MCP 作为内核？

1. **内置与外部调用**。外部 MCP 客户端与内置 MiniHarness 共用 `act` 和人工接管工具 `ask_user`。HarnessAct 将每步操作交给 McpEngine，沿用窗口审查、快照校验和停止检查。
   - 例如 `{"steps":[{"open":"QQ"},{"tap":"PigBot"}]}`。每个步骤只含一个操作，支持 open、tap、hold、type、swipe、key、find、wait。每批最多 20 步，失败立即中止。`completed` 为已完成步骤数，`failed_step` 从 1 开始。观察失败时检查 `observation_error`，勿重放已执行动作。
   - 默认自动返回截图和可用控件，关闭视觉时只返回控件树。用 `{"steps":[]}` 重新观察。可选 `observe.mode` 为 auto、screen、ui、none，视觉模式支持 quality、annotate。用空步骤和 `observe.region` 裁剪上一次截图。截图坐标、T/V 编号只在最近的观察上有效，批内改变页面后应按文字定位或重新观察。
   - 默认视觉观察先等 200 ms，约每 200 ms 探测一次，预算为 1200 ms。连续两次未稳定时提示模型，第三次后自动等待改为 300 ms，每第十次自动观察重新探测。画面稳定或切换应用后重置。`stable=false` 不代表操作失败。`observe.wait` 可指定 `"stable"` 或 0 到 5000 毫秒，0 表示立即观察。纯控件树观察默认等待 200 ms。
2. **零中间转发，延迟更低**：截屏、密码遮黑、边缘轮廓检测、控件标注、JPEG 压缩全部在手机内存内直接基于 `Bitmap` 完成，省去 PNG 编码与跨网络来回传输开销。
3. **本机、局域网与 Tailscale 无缝切换**：手机上运行 `dsh` / Termux 时直连 `127.0.0.1:18080/mcp`，局域网电脑连 `http://<手机IP>:18080/mcp`，跨公网时搭配官方 Tailscale App 连 `http://<Tailscale-IP>:18080/mcp`，共用同一套密钥与本地策略，同时保持 APK 极轻无膨胀。

## 安全红线与隐私保障

1. **强制鉴权与硬件密钥库加密**：所有 `POST /mcp` 请求使用 SHA-256 常量时间比对校验 Bearer Token（`mn_...`）；API Key 与模型 API Key 均通过 Android Keystore AES-256-GCM（别名 `manoe.mcp.keys.v1`）加密落盘。
2. **两档策略仅手机本地可改**：`balanced` / `full-access` 仅可在手机端停止服务和 AI 任务后修改，`full-access` 需弹窗二次确认，MCP 协议永远不暴露修改策略的接口。
3. **自身界面永久受保护**：`io.manoe.agent` 始终受 `protected_package` 保护，任何 Agent 均无法点击、输入或读取 Manoe 的界面、设置与密钥弹窗（`balanced` 主界面默认启用 `FLAG_SECURE`，`full-access` 仅放行主界面截屏，所有密钥/模型配置弹窗始终强制 `FLAG_SECURE`）。
4. **HUD 隔离与零视觉污染**：`OverlayHud` 使用 `TYPE_ACCESSIBILITY_OVERLAY`（无需额外悬浮窗权限），`Policy.kt` 仅豁免 Manoe 自身 HUD 窗口而不放行任何第三方浮层；截屏时自动隔离/隐身 HUD，绝不污染 AI 视觉输入与 `wait_stable` 帧差。
5. **密码框脱敏与画面遮黑**：在 XML 导出前剥离所有密码节点文本与提示词，并在编码或视觉轮廓检测前直接用纯黑矩形遮盖密码区与软键盘区；HUD 输入事件仅提示字符数，绝不回显明文。
6. **随时一键中止**：屏幕悬浮卡片与 `ServerService` 常驻通知栏均提供 **「停止」** 按钮，可一键终止内置 AI 任务或 MCP 服务。
