# Manoe 项目结构提案

**状态**　设计稿，按当前工作区的实现整理。目录和类名表示建议的归属，现有实现见[架构文档](architecture.md)，功能范围见[产品清单](product-spec.md)。

建议保留单 APK、原生 Android View、现有 Kotlin 编译脚本和零第三方运行时依赖。先把能在 JVM 上独立测试的代码与 Android 实现分开，再按功能分包。内置 Agent 和外部 MCP 继续使用同一套工具定义和手机执行逻辑。

## 目标目录

两个源码目录一起编译进 APK。下面列出主要职责和代表文件，目录随代码迁移创建。

```text
app/
├── AndroidManifest.xml
├── build.sh
├── toolchain.lock
├── res/
├── src/
│   ├── core/                       可独立编译和测试的 Kotlin/JVM 代码
│   │   ├── tools/                  ToolCatalog、ToolSession、MemoryTool
│   │   │   └── act/                StepParser、BatchExecutor、Observation、LoopDetector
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
- **进程共享**　`Agent` 只组装一份 `DeviceExecutor` 和一份 `MemoryStore`。前者管理设备操作的串行执行和快照缓存预算，后者供所有已授权会话、任务和本地页面共享。保留每次设备调用的锁粒度，批次中的显式等待和人工审查在锁外进行。
- **会话独立**　每次内置运行和每个 MCP 会话各有一个 `ToolSession`，只持有自己的最近观察引用、循环检测和批次状态。保留 HTTP 会话与密钥的绑定。窗口审批记录和 Responses 续接 ID 只属于一次内置运行。任务历史可以跨运行续接，审批记录不随历史恢复。
- **本地安全**　`device/policy` 做规则判断，`android/access` 在实际读取和派发时复核服务状态、窗口、屏幕几何和敏感内容。继续在图像交给视觉算法前遮挡密码和输入法区域。仅本地设置可修改策略，保留停服、停任务、二次确认和自身界面保护。
- **数据方向**　`task` 定义步骤与轮次，`runner` 产生步骤，`diagnostics` 读取记录。存储由 Android 注入，保留现有文件格式、密钥别名和失败恢复逻辑。JSON 先留在协议与存储边界，优先给跨功能调用定义具体类型。

## 从现有代码迁移

表中链接指向本提案编写时的源码。每一行都可以先保留原入口委托给新实现，再迁移调用方。

| 现有位置 | 建议拆法 |
| --- | --- |
| [Dashboard.kt](../app/src/Dashboard.kt) 与 [MemoryPage.kt](../app/src/MemoryPage.kt) | 沿用独立页面的做法。提取任务详情、模型编辑、连接和设置。页面只接收所需状态和操作回调。把 `refreshUi` 中的全局字符串比较拆到各页，保留任务步骤增量渲染。 |
| [Agent.kt](../app/src/Agent.kt) | 提取 `TaskController` 管启动、暂停、续接和停止，`ServerController` 管监听、密钥和会话，前台通知协调逻辑同时观察两者。保留总停止、仅停止任务和等待手势结束的区别。 |
| [MiniHarness.kt](../app/src/MiniHarness.kt) 与 [ResponsesApi.kt](../app/src/ResponsesApi.kt) | 先移出模型配置、模型发现、HTTP 和 SSE。协议层只返回完整的工具调用。上下文压缩、人工接管和工具调用次序由 `runner` 管理。 |
| [McpEngine.kt](../app/src/McpEngine.kt) 与 [HarnessAct.kt](../app/src/HarnessAct.kt) | 拆出 `JsonRpcHandler` 和 `McpSession`，再让两个入口都用 `ToolSession`。将底层动作和预检交给 `DeviceExecutor`，消除引擎构造 `HarnessAct`、后者又回调引擎的双向依赖。 |
| [TaskHistory.kt](../app/src/TaskHistory.kt) 与 [DebugTrace.kt](../app/src/DebugTrace.kt) | 把 `HarnessStepEntry` 的共享字段放进 `task`，消除历史与执行器相互引用。把 `DebugTraceEnv` 和 `DebugTraceExporter` 归入 `diagnostics`。 |
| [Policy.kt](../app/src/Policy.kt) | 保留窗口与输入保护。服务配置和网络地址判断归 `mcp`，HUD 避让、权限状态和工具可用性归 `presentation`，无障碍事件常量在 Android 入口转换。 |
| [Bridge.kt](../app/src/Bridge.kt) 与 [OverlayHud.kt](../app/src/OverlayHud.kt) | 保留服务入口。分离窗口读取、节点检查、截屏遮挡、动作派发和应用目录。浮窗按窗口管理、卡片和轨迹绘制拆分，截图隐藏和手势穿透都须在失败后恢复。 |

## 第一项试点，应用记忆

现在记忆页通过 `agent.mcpEngine.memory.version` 判断是否刷新，内置任务通过 `engine.memory.recall` 召回笔记，[MemoryStore](../app/src/MemoryStore.kt) 同时处理工具 JSON、编辑冲突、召回和存储。可以用这项功能验证模块边界，无需改动手势和截屏。

1. 将唯一的 `MemoryStore` 提到 `Agent` 组装处，沿用 `Vault` 的读写回调。给记忆页传入查询、编辑和变更通知，保留异步读写、日期切换刷新和过期请求丢弃。
2. 让 `core/memory` 提供笔记类型和读写操作，统一处理到期、去重、限额、编辑冲突和召回排序。写入成功才更新缓存和版本。内置任务直接使用召回接口。
3. 由 `core/tools/MemoryTool` 把工具参数转成操作、把结果转回协议格式。记忆页处理业务错误，移除对 `McpToolError` 的依赖。记忆操作继续独立于无障碍服务和设备锁。

**验收示例**　用户在页面打开笔记，外部 MCP 修改同一条记录，页面再保存旧内容时提示刷新。内置任务下次召回能读到新值。模拟写盘失败，页面和两个调用入口都应看到原值。以后改召回排序只需修改 `core/memory` 和对应测试。

## 实施顺序

1. **先让构建支持分目录。** [build.sh](../app/build.sh) 的 JVM 编译和 [Python 互操作测试](../tests/test_mcp_interop.py) 目前分别列举源文件，APK 编译只匹配 `src/*.kt`。先让两者共用同一份核心源码清单，APK 和 JVM 测试递归收集相应目录。将现有 JVM 源码整体移到 `src/core`，其余放入 `src/android`，暂时保留原包名。随后以目录作为清单来源，移除逐文件列表。移动文件和改逻辑分开提交。
2. **建立独立的 JVM 检查。** `Policy.kt` 和 `StandaloneTests.kt` 仍引用 `AccessibilityEvent`。把事件分类移到 Android 入口，核心测试改用语义化事件，给映射补 Android 侧验证。此后核心与测试可去掉 `android.jar`。增加仅运行 JVM 测试的入口，默认构建继续跑全套。在同一次 Kotlin 编译中编入核心、测试所需的 fixtures 和探针，避免破坏 `internal` 可见性。将 [StandaloneTests.kt](../app/test/StandaloneTests.kt) 按行为拆分，保留 `Tests.kt` 汇总入口。
3. **迁移记忆，随后拆页面。** 从记忆试点开始，再迁出模型编辑和任务详情。按功能逐个改包名，保留已发布的组件名。确认任务进度刷新时不再查询非当前页的密钥、连接日志等数据。
4. **分离执行器和协议。** 先拆 `llm` 和 `runner`，再拆 `mcp`、`tools` 和 `device`。在 CI 中检查包依赖，禁止 `mcp` 与 `runner` 相互引用，禁止 `device`、`memory` 引用上层协议。单次编译中的 Kotlin `internal` 无法单独保证包边界。
5. **最后迁移 Android 运行控制。** 分批拆 `Agent`、`Bridge` 和 HUD。保留已有线程调度和取消顺序。用真机核对应用升级后无障碍授权、旋转后的旧坐标拦截、锁屏、密码遮挡、浮窗恢复、接管与停止。

每批迁移前后运行 `bash app/build.sh` 与 `python3 tests/test_mcp_interop.py`。以[工具参考](mcp-tools.md)为准，核对五个公开工具、跨会话记忆共享与截图隔离、批次失败位置、观察失败不重放动作、未完成的模型调用不触发设备动作。单独核对内置任务不启动 HTTP 监听，也能维持前台通知。
