# MCP 工具参考

DroidBox Core 在共享端口的 `/mcp` 路径提供标准 **MCP Streamable HTTP** 服务端（`stateless_http=True`、`json_response=True`）：默认 ADB 模式为 `http://127.0.0.1:${DROIDBOX_PORT:-8080}/mcp`（未设 `DROIDBOX_PORT` 时依次回退 `MCP_PORT`、`WEB_PORT`、`8080`）；启用 Agent 模式后使用同一对外 Origin 的 `<origin>/mcp` 并要求 `Authorization: Bearer <mcp-token>`。

## 调用约定

- **设备选择（`device_id`）**：优先调用 `device_list` 获取稳定 `id`（ADB 为 32 位十六进制，Agent 为 `agent_<32位十六进制>`）。未启用 Agent 模式且恰好只有 1 台已启用 ADB 设备时可省略 `device_id`；**启用 Agent 模式后，除 `device_list` 外所有工具均必须显式传入 `device_id`**。
- **Agent 能力边界**：Agent（`0.5.0`，Android 11–15 / API 30+）开放受控 9 项能力（并在 `device_list.tool_capabilities` 细化声明），支持手机端本地 3 档安全策略（`strict`/`balanced`/`lab`）与脱困按键，不支持 ADB 专属功能（如 `app` 的 `running`/`stop`/`restart`/`install`、`swipe(drag=true)`、非 5 键按键、`input_text` 的 `ime`/`clipboard`/`editor_action`）；受保护前台自动脱敏 `device_info` 前台字段并返回 `protectedReason`/`protectedDetail`（Agent 首页仅允许 `app(action="open")`）；单次 Agent 截图超时为 `25s`（只读超时不会直接断开会话），详见 [Android Agent 模式](agent-mode.md)。
- **严格参数校验**：MCP 服务端拒绝未声明的多余参数（`additionalProperties: false`），必须使用 `tools/list` 中的精确参数名；布尔控制项（如 `compact`、`include_ui`、`strict_snapshot`、`drag`）与像素/毫秒整数均采用严格类型校验。
- **不自动重试不确定操作**：遇到超时、Worker 异常（`outcome unknown`）或 `observation_error`（此时 `action_completed: true`、`retry: false`）时，**不要自动重试原动作**，应先重新 `screenshot` 或 `ui_tree` 确认界面状态。
- **人工接管互斥**：设备在 Web 控制台处于人工接管状态时，所有针对该设备的 MCP 操作会被拒绝（`manual control`）。

## 默认工具列表（共 12 个）

默认暴露 12 个核心工具；在 `.env` 设置 `DROIDBOX_LEGACY_TOOLS=1` 时额外恢复 4 个旧版兼容工具名（总计 16 个）。

| 工具名 | 参数与校验 | 返回值 | 说明 |
| --- | --- | --- | --- |
| `device_list` | 无 | `list[dict]` | 列出所有已注册设备及状态，Agent 设备附带细粒度 `tool_capabilities` |
| `device_info` | `device_id?` | `dict` | 返回 `current_app`（`package`/`activity`）、原生像素 `width`/`height` 与 Android 设备信息 |
| `ui_tree` | `device_id?`, `compact`（默认 `false`） | `CallToolResult` | 默认在 `content[0].text` 返回已脱敏 XML（不再重复写入 `structuredContent`）；`compact=true` 在 `content[0].text`（非 ASCII 转义）与 `structuredContent` 完整返回应用、键盘、弹窗、焦点与最多 80 个含 `bounds`/`center`/`hint` 的目标数组 |
| `screenshot` | `device_id?`, `quality`（`"tiny"` \| `"low"` \| `"standard"` \| `"high"` \| `"original"`）, `annotate`, `grid`, `region?`, `snapshot_id?`, `include_ui` | `CallToolResult`（图片 + 元数据） | 截屏或基于父快照局部放大，可选 `grid=true`（纯图像 0–1000 坐标标尺）、控件标注（UI 树 1.5s 超时降级）与 `include_ui=true`（同步附带 `TextContent`） |
| `find` | **二选一**：`selector` \| `xpath`；`device_id?` | `list[dict]` | 返回最多 100 个**可见**匹配节点的紧凑摘要（`bounds`/`center` 为原生像素，密码内容已脱敏） |
| `wait_for` | `condition`（`"visible"` \| `"gone"` \| `"focused"` \| `"foreground"` \| `"leave"`）, `selector?`, `xpath?`, `package?`, `timeout`（`0..30` 秒，默认 `5`）, `device_id?` | `{"ok": true, "condition"}` | 只读轮询等待（每 `0.25s`）；`foreground`/`leave` 仅传 `package`，其余仅传 `selector` 或 `xpath` |
| `app` | `action`（`"list"` \| `"current"` \| `"running"` \| `"info"` \| `"open"` \| `"stop"` \| `"restart"` \| `"install"`）, `query?`, `name?`, `package?`, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 应用查询、本地化名称定位、启停重启与白名单本地 APK 安装 |
| `click` | **四选一**：`selector` \| `xpath` \| (`snapshot_id` + `target_id`) \| (`x`, `y`, 可选 `snapshot_id` 或 `coord_space="norm1000"`)；另有 `gesture`, `hold_ms`, `strict_snapshot`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable`, `device_id?` | `CallToolResult` | 单击/长按/双击；支持原生像素、快照像素与 `0–1000` 归一化坐标 |
| `swipe` | 4 坐标（支持 `coord_space="norm1000"` 或 `snapshot_id`/`strict_snapshot`）**或**方向（`direction`, 可选 `distance`/`scroll_to`/`max_swipes`）；另有 `duration`, `drag`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable`, `device_id?` | `CallToolResult` | 滑动、拖拽或按方向滚动直至 `scroll_to` 可见（不自动点击） |
| `input_text` | `text`, `clear`, `device_id?`, `method`, `editor_action`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 插入或替换焦点文本，可选经校验的显式 IME 编辑器动作 |
| `key` | `key`, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 按下 Android 按键或展开通知栏/快捷设置 |
| `batch` | `steps`（1–20 步 `tap`/`swipe`/`sleep`/`key`，支持 `coord_space="norm1000"`，总 `sleep` ≤ 15s）, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 单次往返串行执行多步动作并在末尾统一观察；遇错即停且不重放已完成步骤 |

### 兼容开关（`DROIDBOX_LEGACY_TOOLS=1`）

开启后额外注册 4 个旧版工具名（总计 15 个）：
- `open_app(package, device_id?, observe="none", quality="standard", wait_ms=500)` -> 改用 `app(action="open", package=...)`。
- `xpath_find(xpath, device_id?)` -> 改用 `find(xpath=...)`。
- `window_size(device_id?)` -> 改用 `device_info`。
- `xpath_click(xpath, device_id?, observe="none", quality="standard", wait_ms=500)` -> 改用 `click(xpath=...)`。

## 选择器（`Selector`）、`find` 与 `wait_for`

- `Selector` 为严格对象（禁止未知字段，字符串长度 `1..512`），至少需包含以下过滤条件之一：
  - `text`（精确匹配）、`text_contains`（子串匹配）、`description`（`content-desc` 精确匹配）、`description_contains`（`content-desc` 子串匹配）、`label`（同时精确匹配 `text`、`content-desc` 或 `hint`）、`label_contains`（同时子串匹配 `text`、`content-desc` 或 `hint`）、`resource_id`、`class_name`；
  - 可选 `index`（从 `0` 开始的严格整数 `0..65535`），用于存在多个匹配项时定位单个节点。
- `find` 与 `ui_tree(compact=true)` 返回的紧凑节点同时包含原生像素 `bounds: [left, top, right, bottom]` 与中心点 `center: [x, y]`。
- `find` 与 `click(selector/xpath)` 仅匹配**可见**节点（`visible-to-user != "false"` 且边界有效），且自动脱敏所有 `password="true"` 节点及其子节点的文本与提示字段。
- `click` 使用 `selector` 或 `xpath` 时要求恰好命中 **1 个**可见且未禁用的控件，否则拒绝（`expected one visible target; specify selector.index or indexed XPath` / `target disabled`）。
- `wait_for` 仅执行只读轮询（最长 `timeout=30s`，Worker 超时 `35s`）。`foreground`/`leave` 检查前台包名，`visible`/`gone`/`focused` 检查选择器或 XPath。界面层级为空或不可用时返回错误。`timeout=0` 只检查一次，正超时值包含读取耗时，逾期结果返回 `wait timeout`。

## 应用管理（`app`）与白名单安装防护

- **查询类动作**（不可传 `observe`/`include_ui`/`name`/`package`）：
  - `current`：返回 `{"package", "activity"}`（Agent 模式下同时包含 `foregroundProtected`，受保护时附带 `protectedReason` 与安全诊断字段 `protectedDetail`；不可传 `query`）。
  - `list` / `running`：可选 `query`（对包名与本地化应用名做大小写不敏感子串过滤），返回 `{"apps": [{"package", "labels"}], "total": N}`（最多返回 200 条）。本地化标签通过临时推送 `/app/droidbox-ime.apk` 并执行 `app_process ... io.droidbox.ime.AppCatalog` 获取（默认语言 + 简体中文，与是否安装 IME 无关，按用户缓存 `30s`）。
- **单应用目标动作**（必须传精确 `package` 或唯一本地化 `name` 之一，不可传 `query`）：
  - `info`：返回 `{"package", "version_code", "labels"}`。
  - `open` / `stop` / `restart`：分别启动（等待前台确认最多 10 秒）、强制停止或先停后启。停止前核对当前用户已安装的完整包名，停止后核对该用户的 `stopped=true`。无法确认时，重启操作不会继续启动。支持 `observe`/`include_ui`。
- **白名单本地 APK 安装（`action="install"`）**：
  - 仅接受 `package`（不可传 `name`/`query`），执行多项安全防护：
    1. 必须在 `.env` 中显式配置 `DROIDBOX_INSTALL_APKS=com.example.app=<64位小写sha256>`（每个包仅允许唯一条目）；
    2. 文件必须位于 `./data/apks/<package>.apk`（只读挂载到容器 `/opt/droidbox/apks:ro`），以 `O_NOFOLLOW` 拒绝符号链接，限常规文件且大小 `1 B..256 MiB`；
    3. 校验文件 SHA-256 与环境变量一致，并调用 `aapt dump badging` 校验 APK 内声明的 `package: name='<package>' `；
    4. 推送至临时路径并以 `pm install -R --user <user>` 安装（**拒绝覆盖已安装应用**），结束后清理临时文件并失效应用目录缓存。

## 视觉快照、`include_ui` 联合观察与坐标映射

### 画质预设、标注、局部放大与 `include_ui`

- **画质预设（`quality`）**：`"tiny"`（JPEG 50，长边 ≤ 512，高频游戏/严苛内联阈值）、`"low"`（JPEG 70，长边 ≤ 768）、`"standard"`（默认，JPEG 80，长边 ≤ 1280）、`"high"`（JPEG 90，长边 ≤ 1920）、`"original"`（无损 PNG 原始分辨率）。
- **Harness 预设（`DROIDBOX_HARNESS` / `./droidbox up --harness <preset>`）**：按宿主 MCP 客户端的内联图片阈值切换默认画质与压缩策略（单次调用显式传 `quality` 仍可随时覆盖）：
  - `standard`（默认）：默认 `quality="standard"`（1280px），适合宽松内联/高清文字识别；
  - `compact`：默认 `quality="low"`（768px）；
  - `hd`：默认 `quality="high"`（1920px）；
  - `agy`：针对 Antigravity CLI 严苛内联阈值（约 10–12 KB），默认 `quality="tiny"`、启用低频虚线标尺网格并自适应将单图体积压至 **≤ 9.5 KB**（同时支持 `DROIDBOX_MAX_IMAGE_BYTES` 微调字节上限），避免触发落盘多调一次 `read_file`。
- **洁净/标注模式（`annotate`）**：`false` 返回无叠加层的干净截图；`true` 叠加最多 24 个候选框并返回 `labels`（`T*` 控件、`V*` 视觉轮廓、`R*` 3×3 分区网格——**`R*` 仅用于 `region` 放大，不可点击**）。全屏标注避让顶部 4% 状态栏放置徽章，不偏移目标框。
- **局部放大（`region` + `snapshot_id`）**：传 `snapshot_id` 时裁剪父快照并继承过期时间，`region` 可为父标签或父图像像素 `[left, top, right, bottom]`（JPEG 预设下最多放大 `4x`）；未传 `snapshot_id` 时按新截屏原生像素裁剪。
- **联合 UI 摘要（`include_ui=true`）**：
  - 父快照中的密码遮罩会传递到所有后续裁剪，包括未开启 `include_ui` 的多层裁剪。
  - 可用于 `screenshot` 或任意支持 `observe` 的动作工具（动作工具开启 `include_ui=true` 时 `observe` 不可为 `"none"`）。
  - 在 `structuredContent.ui` 中返回当前 `package`、`activity`、`keyboard`、`dialog`、`focus` 以及落在该区域内的 `targets`（最多 80 个，**`bounds` 始终为原生像素**）。
  - **隐私与一致性保护**：自动脱敏密码文本，并在输出图像上用纯黑矩形遮挡所有 `password="true"` 节点区域（若密码框边界无效则直接失败拒绝 `cannot mask password`）；若检查期间前台切换，返回 `foreground changed during inspection`。

### 快照绑定操作、分层校验与失效规则

- **像素映射**：传 `snapshot_id` 时 `click(x, y)` / `swipe(x1..y2)` 使用快照返回图像像素并映射回原生中心；未传时直接校验原生像素；`target_id` 与 `strict_snapshot=true` 均要求 `snapshot_id`。
- **执行前按目标类型校验（默认 `strict_snapshot=false`）**：
  - 所有带 `snapshot_id` 的手势必查前台包名、屏幕方向（`displayRotation`、`currentPackageName`）、分辨率与 TTL（`120s`）。
  - **`T*` 目标**：重拉 UI 树校验目标控件签名与边界（失败返回 `control changed` / `cannot verify control`），不因无关区域动画像素变化误拒。
  - **`V*` 目标**：校验目标框局部像素（`target changed`）与触点周边 57×57 像素（`touch area changed`）。
  - **快照原始坐标**：默认**允许像素变化**。**动态页面陈旧风险**：在同一应用且未旋转屏幕的列表滚动、轮播或弹窗覆盖下，默认原始坐标不会拦截像素位移，可能误点偏移元素；动态界面优先用 `selector`/`T*`/`V*` 或开启 `strict_snapshot=true`。
- **严格校验（`strict_snapshot=true`）**：追加全屏像素比对（`screen changed`）与触点/滑动路径（起止点及 1/4、2/4、3/4 采样点周边 57×57）局部像素比对。
- **缓存与失效**：单设备 Worker 内存最多 4 张、总像素 ≤ `32,000,000`、TTL `120s`。任一进入执行的变更操作（`click`、`xpath_click`、`swipe`、`input_text`、`key`、`open_app`、`upload` 及 `app` 的 `open`/`stop`/`restart`/`install`）或 `_revision` 变化/Worker 退出即清空缓存；执行前 `InvalidView` 拒绝不清空其他有效快照。

### 手势与动作后观察（`observe` / `wait_ms`）

- **`click` 手势**：`gesture="tap"`（默认）、`"long"`（长按 `hold_ms` 毫秒，`500..5000`，默认 `800`）、`"double"`（间隔 `80ms` 双击，第二次失败返回 `second tap rejected`）。
- **`swipe` 方向、拖拽与滚动查找**：
  - 坐标模式与方向模式互斥；方向模式（`direction` 必填，不可传 `snapshot_id`）默认滑动屏幕轴长的 `3/5`，可指定原生像素 `distance`（须小于对应屏幕宽/高）。
  - `drag=true` 调用拖拽手势（不可与 `scroll_to` 同用）。
  - `scroll_to`（搭配 `direction`，`max_swipes` `1..8` 默认 `4`）每次滑动前先检查目标是否可见，找到即停（**不自动点击**）并返回 `{"ok": true, "found": true, "swipes": N, "target": {...}}`；界面结构不再变化或达上限返回 `found: false`；滚动期间应用或方向变化返回 `screen changed during scroll`。
- **`observe` / `wait_ms`**：动作完成且 IME/剪贴板恢复后，按 `wait_ms`（`0..5000`，默认 `500`）等待并采集 1 帧（ADB 超时 `10s + wait_ms`，最长 `15s`；Agent 超时 `25s + wait_ms`，最长 `30s`）。若只读观察截屏因短暂页面过渡失败（如 `not_ready`/`display_changed`），Core 会**在不重放原动作的前提下**做最多 1 次短退避重试；仍失败时返回 `action_completed: true`、`observation_error: "timeout" | "unavailable"`、`retry: false`（可附 `observation_detail`；原动作已完成，切勿重试）。

## `input_text`、显式编辑器动作与 IME v0.2.0 限制

- **输入模式（`method`）**：`"auto"`（目标在 `DROIDBOX_IME_TARGETS` 中走 IME，否则走剪贴板）、`"ime"`（未启用返回 `ime_disabled`）、`"clipboard"`（强制剪贴板）。
- **显式编辑器动作（`editor_action`）**：默认 `"none"`；可选 `"search"` / `"done"` / `"next"` / `"go"` / `"send"` / `"enter"`。
  - **严格前置条件**：必须使用已启用的 IME（不可为 `clipboard`）且 `text` 非空，否则直接拒绝 `editor_action_requires_ime_and_text`。
  - 编辑器声明 `IME_ACTION_SEARCH` 且未设置自定义 `actionId` 时，即使带有 `IME_FLAG_NO_ENTER_ACTION`，也允许显式 `search`。多行框的 `enter` 仍只追加换行，此例外不适用于 `send`。
  - IME 仅在**文本写入并回读验证与预期一致**且目标编辑器显式声明匹配该 `imeOptions` 动作时才触发（多行输入框的 `"enter"` 追加换行并返回 `status: "verified"`；其余动作返回 `status: "action_accepted"` 与 `editor_action`）。密码框、不可读输入框或编辑器未声明对应动作时拒绝返回 `unsupported`，不会静默改发回车键。
- **IME v0.2.0（`versionCode=2`）升级注意**：已将 `io.droidbox.ime` 升级至 `0.2.0`（`versionCode=2`），Core 强制校验 `versionCode:2` 与本次构建 APK 的 SHA-256；已安装旧版 `versionCode:1` 的设备需先卸载旧包或重置一次性 Redroid 数据目录。测试签名仅限测试环境。
- **剪贴板限制**：校验焦点编辑器、选区（`mCursorSelStart`/`mCursorSelEnd`）与剪贴板一致性，粘贴后比对完整预期文本；Core 在内存保留旧剪贴板并在内容仍匹配本次写入时尝试恢复，恢复失败置 `restore_pending`。

## 典型调用示例（已对照真实 Schema）

```json
// 1) 按本地化名称或包名查询并打开应用，500ms 后单帧观察并附带脱敏 UI 摘要
{"name": "app", "arguments": {"action": "list", "query": "设置"}}
{"name": "app", "arguments": {"action": "open", "name": "设置", "observe": "screenshot", "wait_ms": 500, "include_ui": true}}

// 2) 白名单安装已配置在 DROIDBOX_INSTALL_APKS 中的本地 APK
{"name": "app", "arguments": {"action": "install", "package": "com.example.demo"}}

// 3) 用选择器查找、等待、点击（支持 long/double）与滚动定位
{"name": "find", "arguments": {"selector": {"text_contains": "WLAN"}}}
{"name": "wait_for", "arguments": {"condition": "visible", "selector": {"text": "网络和互联网"}, "timeout": 10}}
{"name": "click", "arguments": {"selector": {"text": "网络和互联网", "index": 0}, "gesture": "tap", "observe": "annotated", "include_ui": true}}
{"name": "swipe", "arguments": {"direction": "up", "scroll_to": {"text": "关于手机"}, "max_swipes": 5}}

// 4) 快照局部放大与严格像素滑动
{"name": "screenshot", "arguments": {"snapshot_id": "<sid>", "region": "R05", "annotate": true, "quality": "high"}}
{"name": "swipe", "arguments": {"snapshot_id": "<sid>", "x1": 360, "y1": 900, "x2": 360, "y2": 300, "strict_snapshot": true, "observe": "screenshot", "wait_ms": 800}}

// 5) 在已启用 IME 的 Redroid 上输入并触发匹配编辑器的 search 动作
{"name": "input_text", "arguments": {"text": "DroidBox", "clear": true, "method": "ime", "editor_action": "search", "observe": "screenshot", "wait_ms": 600}}

// 6) 展开快捷设置面板
{"name": "key", "arguments": {"key": "quick_settings", "observe": "screenshot"}}
```

## `device_list` 返回字段

- 通用字段：`id`、`name`、`enabled`、`online`、`serial`、`transport_id`、`aliases`、`removable`、`busy`、`takeover`。
- ADB 设备附加：`adb`、`rpc`、`heartbeat`、`restore_pending`。
- Agent 设备附加：`driver: "agent"`，在线时包含 `model`、`sdk`、`width`、`height`、`capabilities`（仅声明当前已授权能力）。
