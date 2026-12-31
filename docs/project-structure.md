# Manoe 项目结构

本文记录当前源码结构。另见[架构文档](architecture.md)与[产品清单](product-spec.md)。

项目保留单 APK、原生 Android View、现有 Kotlin 编译脚本和零第三方运行时依赖。先把能在 JVM 上独立测试的代码与 Android 实现分开，再按功能分包。内置 Agent 和外部 MCP 继续使用同一套工具定义和手机执行逻辑。

## 目标目录

两个源码目录一起编译进 APK。下面列出主要职责和代表文件。

```text
app/
├── AndroidManifest.xml
├── build.sh
├── toolchain.lock
├── res/
├── src/
│   ├── core/                       可独立编译和测试的 Kotlin/JVM 代码
│   │   ├── tools/                  ToolCatalog、ToolRuntime、MemoryTool
│   │   │   └── act/                StepParser、ToolSession、LoopDetector
│   │   ├── device/                 DeviceBackend、DeviceProfile、DeviceExecutor、VisualEvent
│   │   │   ├── policy/             SecurityPolicy、WindowProofs、WindowReviews、输入保护
│   │   │   └── vision/             UiEngine、Vision、SnapshotStore、ImageRenderer
│   │   ├── mcp/                    McpHttpServer、JsonRpcHandler、McpSession、ApiKeyManager
│   │   ├── runner/                 MiniHarness、TurnContext、ContextCompactor、人工接管
│   │   ├── llm/                    模型配置与发现、Chat、Responses、SSE、请求重试
│   │   ├── memory/                 应用笔记、过期和冲突规则、召回
│   │   ├── task/                   任务、轮次、步骤、历史存取与续接
│   │   ├── diagnostics/            事件记录、调试帧、统计与导出
│   │   ├── presentation/           可独立测试的 HUD 避让、权限与可用性计算
│   │   └── json/                   JsonCodec、JObj、JArr
│   └── android/                    Android 组件和具体实现
│       ├── Agent.kt                进程初始化和依赖组装
│       ├── Dashboard.kt            Activity 生命周期、导航、系统回调
│       ├── Bridge.kt               无障碍服务生命周期和事件入口
│       ├── ServerService.kt        前台服务
│       ├── QuickTile.kt            快捷开关
│       ├── Receivers.kt            Stop、PauseToggle、Boot
│       ├── runtime/                任务与服务控制、通知、窗口审查协调
│       ├── access/                 AndroidDeviceBackend、窗口读取、截屏、脱敏、手势
│       ├── hud/                    浮窗、卡片、轨迹、截图隐藏与触摸穿透
│       ├── storage/                Vault、Keystore、配置和文件读写
│       └── ui/
│           ├── task/               任务首页、历史列表、详情、步骤行
│           ├── memory/             应用记忆查看与编辑
│           ├── connect/            MCP 服务、端口、授权密钥、调用记录
│           ├── settings/           权限、安全策略、偏好
│           ├── models/             模型预设、模型列表、系统提示词
│           ├── onboarding/         首次启动引导
│           └── kit/                UiKit 和共享控件
└── test/                           Tests.kt、fixtures/ 和按 core 功能组织的测试
tests/
├── test_mcp_interop.py             官方 Python SDK 互操作
└── SdkProbe.kt                     从 Python 字符串移出的测试服务入口
```

以 `io.manoe.agent` 为包名前缀。核心包按 `core.tools`、`core.device` 等组织，Android 内部包用 `ui.task`、`access`、`runtime` 等。Manifest 注册的组件保留原完整类名，尤其是 `io.manoe.agent.Bridge` 和 `io.manoe.agent.QuickTile`，避免升级后系统找不到用户已启用的服务。

## 依赖和状态

下图箭头表示代码依赖。Android 在启动时创建对象并注入实现，继续用现有的构造函数、接口和回调。

```mermaid
flowchart LR
    UI[页面和 HUD] --> RT[Android 运行控制]
    RT --> R[runner]
    RT --> M[mcp]
    R --> L[llm]
    R --> T[tools]
    M --> T
    T --> D[device]
    A[Android 无障碍和渲染实现] --> D
    T --> N[memory]
    R -->|召回| N
    RT -->|查看与编辑| N
    RT --> H[task]
    R --> H
    RT --> E[diagnostics]
    E --> H
```

- **两个入口**　`mcp` 负责 HTTP、鉴权、会话和 JSON-RPC，`runner` 负责模型决策和任务暂停。两边从同一份 `ToolCatalog` 生成各自的工具格式。内置任务可以在 HTTP 服务关闭时运行。外部 `ask_user` 返回 `needs_user`，内置端等待手机用户答复，恢复前均使旧观察失效。
- **进程共享**　`Agent` 只组装一份 `DeviceExecutor` 和一份 `MemoryStore`。前者管理设备操作的串行执行和快照缓存预算，后者供所有已授权会话、任务和本地页面共享。设备调用逐次加锁，批次中的显式等待和人工审查在锁外进行。
- **会话独立**　每次内置运行和每个 MCP 会话各有一个 `ToolSession`，只持有自己的最近观察引用、循环检测和批次状态。保留 HTTP 会话与密钥的绑定。窗口审批记录和 Responses 续接 ID 只属于一次内置运行。任务历史可以跨运行续接，审批记录不随历史恢复。
- **本地安全**　`device/policy` 做规则判断，`android/access` 在实际读取和派发时复核服务状态、窗口、屏幕几何和敏感内容。继续在图像交给视觉算法前遮挡密码和输入法区域。仅本地设置可修改策略，保留停服、停任务、二次确认和自身界面保护。
- **数据方向**　`task` 定义步骤与轮次，`runner` 产生步骤，`diagnostics` 读取记录。存储由 Android 注入，保留现有文件格式、密钥别名和失败恢复逻辑。JSON 先留在协议与存储边界，优先给跨功能调用定义具体类型。

## 开发与检验

- 入口分为 [内置任务](../app/src/core/runner/MiniHarness.kt) 和 [外部会话](../app/src/core/mcp/McpSession.kt)。两边用 [ToolSession](../app/src/core/tools/act/ToolSession.kt) 管理批次和观察。[ToolRuntime](../app/src/core/tools/ToolRuntime.kt) 负责分发，同进程复用 [DeviceExecutor](../app/src/core/device/DeviceExecutor.kt)。
- 记忆页使用 [MemoryController](../app/src/android/runtime/MemoryController.kt)，工具请求通过 [MemoryTool](../app/src/core/tools/MemoryTool.kt) 转换参数。规则与召回在 [MemoryStore](../app/src/core/memory/MemoryStore.kt)。保存成功才更新版本。
- [TaskController](../app/src/android/runtime/TaskController.kt) 和 [ServerController](../app/src/android/runtime/ServerController.kt) 分别管理任务与服务。Agent 继续提供生命周期、配置和状态访问。部分页面和无障碍实现使用 Kotlin 扩展函数共享宿主状态，拆分后的文件仍与宿主一起编译。
- [构建脚本](../app/build.sh) 递归收集源文件，执行 [包依赖检查](../app/check-packages.sh)。执行 `bash app/build.sh test` 做 JVM 回归。执行 `bash app/build.sh` 完成 JVM 测试、APK 构建和签名验证。安装官方 Python MCP SDK 后执行 `python3 tests/test_mcp_interop.py` 验证[公开协议](mcp-tools.md)。
- Android 侧核对升级后无障碍授权、旋转后的旧坐标拦截、锁屏、密码遮挡、浮窗恢复、接管与停止。保留测试设备上的原配置。
