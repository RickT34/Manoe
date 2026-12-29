# MCP 内核与 12 工具参考

**Manoe** 以 **MCP（Model Context Protocol）作为手机端操控内核与对外开放接口**。内置 AI 执行器通过进程内调用该内核完成自主操控；同时开启服务后，在 `/mcp` 路径提供标准 **Streamable HTTP**（无状态 JSON-RPC 2.0）供本机 Harness（`http://127.0.0.1:18080/mcp`）、局域网 Agent（`http://<手机IP>:18080/mcp`）或 Tailscale 远程客户端（`http://<Tailscale-IP>:18080/mcp`）直接接入，并强制校验 `Authorization: Bearer <API Key>`。

## 调用约定

- **设备标识（`device_id`）**：本机固定为 `"local"`，除 `device_list` 外所有工具的 `device_id` 均可省略。
- **严格参数校验**：所有工具均设置 `additionalProperties: false`，拒绝未声明的多余参数；像素、毫秒、布尔值采用严格类型校验。
- **安全与不重放原则**：遇到 `timeout`、`display_changed` 或 `observation_error`（此时 `action_completed: true`、`retry: false`）时，**不要自动重试原动作**，应先重新调用 `screenshot` 或 `ui_tree` 确认最新界面。
- **能力边界**：
  - 支持 Android 11–15（API 30+）无障碍核心能力，不支持也不开放 Shell、文件读写、APK 安装/卸载、强制停止应用（`app(stop/restart/running/install)` 返回 `unsupported_agent_capability`）、剪贴板读取以及 `input_text` 的 `ime`/`clipboard`/`editor_action`。
  - **文本输入边界**：`input_text` 基于无障碍 `ACTION_SET_TEXT`，在标准原生输入框中稳定工作；在部分**复杂 WebView、游戏自绘输入框或银行/自定义安全键盘**中可能不被目标控件响应（密码框亦被安全策略拦截），请引导用户手动完成输入或通过点击控件交互。

## 12 个核心 MCP 工具

| 工具名 | 参数与校验 | 返回值 | 说明 |
| --- | --- | --- | --- |
| `device_list` | 无 | `list[dict]` | 返回本机状态（`id="local"`, `driver="standalone"`, `online`, `security_policy`, `tool_capabilities`） |
| `device_info` | `device_id?` | `dict` | 返回 `current_app`（`package`/`activity`）、原生分辨率、`securityPolicy` 及受保护态原因 `protectedReason`/`protectedDetail` |
| `ui_tree` | `device_id?`, `compact`（默认 `false`） | `CallToolResult` | 默认返回已脱敏 XML；`compact=true` 返回应用、弹窗、焦点及最多 80 个含 `bounds`/`center`/`hint`/`flags` 的可见控件数组 |
| `screenshot` | `device_id?`, `quality?`（`"low"` \| `"tiny"` \| `"standard"` \| `"high"` \| `"original"`）, `annotate?`, `grid`, `region?`, `snapshot_id?`, `include_ui?` | `CallToolResult` | 截图与编号控件树，按需绘制标注。支持复用快照、手动裁剪和坐标网格 |
| `find` | **二选一**：`selector` \| `xpath`；`device_id?` | `list[dict]` | 返回最多 100 个可见匹配节点的紧凑摘要（含原生 `bounds` 与 `center`，密码已脱敏） |
| `wait_for` | `condition`, `selector?`, `xpath?`, `package?`, `region?`, `timeout`（0–30 秒，默认 5）, `device_id?` | `{"ok":true,"condition":"stable"}` | `foreground` / `leave` 传包名，`visible` / `gone` / `focused` 传选择器或 XPath，`changed` / `stable` 传可选区域并使用正超时。超时返回 `wait_timeout` |
| `app` | `action`（`"list"` \| `"current"` \| `"info"` \| `"open"`）, `query?`, `name?`, `package?`, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 查询前台应用（与 `device_info` 契约对齐）、筛选可启动应用列表或按包名/本地化应用名启动应用 |
| `click` | **四选一**：`selector` \| `xpath` \| (`snapshot_id` + `target_id`) \| (`x`, `y`, 可选 `snapshot_id` 或 `coord_space="norm1000"`)；另有 `gesture`（`tap`/`long`/`double`）, `hold_ms`, `strict_snapshot`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable`, `device_id?` | `CallToolResult` | 单击、长按或双击；支持控件选择器、标注标签、原生像素、快照像素与 0–1000 归一化坐标 |
| `swipe` | 4 坐标（支持 `coord_space="norm1000"` 或 `snapshot_id`/`strict_snapshot`）**或**方向（`direction`, 可选 `distance`/`scroll_to`/`max_swipes`）；另有 `duration`, `hold_ms`, `drag`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable`, `device_id?` | `CallToolResult` | 滑动、拖拽或按方向滚动直到 `scroll_to` 选择器出现（不自动点击） |
| `input_text` | `text`, `clear`（默认 `false`）, `device_id?`, `method`（默认 `"auto"`）, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 通过无障碍 `ACTION_SET_TEXT` 在当前焦点输入框插入或替换文本（密码框自动拦截） |
| `key` | `key`（`"home"` \| `"back"` \| `"recent"` \| `"notifications"` \| `"quick_settings"`）, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 触发系统导航键、展开通知栏或快捷设置；两档策略在解锁时均可用 `home` 和 `back` 脱困 |
| `batch` | `steps`（1–20 步）, `native_sequence?`, `device_id?`, `observe`, `observe_region?`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 在本地执行手势、重复动作、输入、按键和条件等待，末尾统一观察。遇错即停，不重放已完成的动作 |

## 选择器（`Selector`）

严格对象，至少提供以下过滤字段之一（字符串长度 `1..512`，可选整数 `index` 范围 `0..65535`）：
- `text` / `text_contains`
- `description` / `description_contains`（匹配 `content-desc`）
- `label` / `label_contains`（同时匹配 `text`、`content-desc` 与 `hint`）
- `resource_id` / `class_name`

## 视觉快照、标注与画质档位

- **画质档位（`quality`）**：
  - 截图和操作后的观察通常使用 `"low"`（长边 ≤ 768，JPEG 70）。当可见的 SurfaceView、TextureView 或 WebView 占屏至少一半，且整页无有效控件或只有少量小型导航或无标签控件时，自动使用 `"standard"`。显式指定的画质优先。选用 `"tiny"` 时，长边 ≤ 512，并根据 9500 字节预算继续降低画质或缩小尺寸。
  - 另可选 `"standard"`（长边 ≤ 1280，JPEG 80）、`"high"`（长边 ≤ 1920，JPEG 90）、`"original"`（原始分辨率无损 PNG）。显式传入 `grid=true` 可启用低干扰 0–1000 网格。
- **默认观察**。省略 `annotate` 时优先返回无标注截图和 `ui.targets`（最多 80 项）。可用 `click(snapshot_id=..., target_id="T01")` 点击有编号的控件。控件的 `center`（内置模型看到的 `@[x,y]`）是设备原生像素，可直接用于 `batch`，无需按图片尺寸换算。
- **卡片文本**。没有自身文字或描述的可点击卡片会合并最多四段可见、非密码的子控件文本，去重后用 ` | ` 分隔，总长最多 160 字符。
- **按需标注**。默认截图和局部放大都不绘制 T/V 框。上述大面积纯视觉页面及局部放大默认隐藏触点准星。`observe="annotated"` 可在操作后请求带标注的图像。`include_ui=false` 省略树。网格和显式 `annotate=false` 默认不附树，可用 `include_ui=true` 请求。
- **点击反馈**。有可比的前后帧且未达到全屏变化阈值时，额外检测分区变化。`regional_change=true` 时，`changed_regions` 最多列出四个变化区域，按变化量降序排列。坐标为返回图片的像素框，右下边界不包含在内，可直接传给 `screenshot(snapshot_id=..., region=...)`。若变化都在裁剪范围外，列表为空。动画也可能产生变化，`no_visual_change=true` 也可能漏掉细微更新，重复点击前应核对预期结果。
- **复用快照**。`screenshot(snapshot_id=..., annotate=true)` 复用旧画面与控件编号，不重新截屏。返回的派生快照有独立 ID，沿用原有效期。界面变化后应重新截图。内置执行器将控件信息转换为紧凑文本，外部客户端接收结构化 JSON。
- **标注模式**。强制标注时传入 `annotate=true`。`labels` 只列出画面实际绘制的框（最多 24 个），T 和 V 独立编号。
  - `T*`（精准青）：无障碍控件框；点击 `target_id="T05"` 前自动重核控件签名与边界。
  - `V*`（视觉金）来自端侧边缘轮廓检测。默认允许按钮高光等像素变化。快照操作仍校验前台包名、旋转、尺寸和有效期。需要额外比较全屏、目标框及触点像素时，传入 `strict_snapshot=true`。
  - 仅指定 `region` 时放大，可用 T/V 编号、快照像素框或九宫格编号 `R01` 到 `R09`。例如 `screenshot(snapshot_id=..., region="R05")` 放大中间区域。R 编号不可点击。
- **密集页面**。80 个目标中最多为纯文本保留 15 个位置，方便读取价格、错误和状态。控件编号沿用原快照。
- **同名控件**。`click(selector=...)` 优先选中唯一可交互且已启用的匹配项。仍有歧义时，错误中给出匹配总数和前四项的索引、类型、短文案及中心坐标，可在原选择器上指定从 0 开始的 `index`。
- **输入诊断**。`input_text` 失败时返回 `retry=false`。遇到 `no_focus (unknown_selection_use_clear)`，仅在确认可替换原内容时使用 `clear=true`。`set_text_rejected` 表示控件拒绝写入。
- **动作后观察（`observe` + `wait_stable`）**：
  - 支持 `observe="none" | "screenshot" | "annotated" | "grid"`。动作后观察默认等待 300 毫秒，`wait_ms` 可设为 `0..5000`。启动较慢的应用时可显式增大等待时间。`observe="none"` 不增加观察等待。
  - `screenshot` 使用默认观察策略，`annotated` 强制标注，`grid` 只绘制网格。
  - 开启 `wait_stable=true` 时，端侧对缩略图做快速像素差采样，画面稳定即提前返回（上限 3 秒）。
  - 若动作已执行但只读观察短暂失败，只对只读观察重试 1 次，绝不重放动作本身。

## 局部观察和密集操作

在支持 `observe` 的工具上设置 `observe_region=[left,top,right,bottom]`，只返回指定区域的图像。坐标为设备原生像素，右、下边界不包含在内。Android 仍会截取屏幕帧，手机在本地裁剪后编码。开启 `wait_stable=true` 时也只比较选区，背景动画不会干扰判断。

`swipe` 默认在 `duration`（秒）结束后用额外的 `hold_ms`（0–500 毫秒，默认 120）缓慢滑完最后一个像素再抬手，减少列表惯性。按方向、按坐标和 `scroll_to` 每次滑动均生效。需要快速甩动时用 `{"direction":"up","duration":0.2,"hold_ms":0}`。`drag=true` 默认不减速。部分应用会自行翻页或吸附，`distance` 指手指移动距离。

`wait_for` 的 `changed` 比较当前帧与首次采样，`stable` 比较相邻采样。两者都可以传 `region` 限定范围，省略时比较全屏。像素变化仅代表画面改变，具体操作结果仍需核对。

下面的 `batch` 在点按前保存基准帧，等待目标区域变化并稳定，然后只返回该区域。

```json
{
  "steps": [
    {"action":"tap","x":480,"y":745},
    {"action":"wait_change","region":[120,600,700,900],"timeout_ms":2500},
    {"action":"wait_stable","region":[120,600,700,900]}
  ],
  "observe":"screenshot",
  "observe_region":[120,600,700,900],
  "wait_ms":0
}
```

- `wait_change` 以上一动作或合并手势组开始前的画面为基准。放在首步时从当前画面开始等待。批内两种视觉等待的 `timeout_ms` 为 1–15000 毫秒，默认 3000。
- 批内 `swipe`、`repeat_swipe` 默认 `hold_ms=0`，保留连招节奏。连续滚动列表时可给步骤加 `"hold_ms":120`，每次滑动单独派发并在抬手前减速。`parallel` 不支持此参数。
- `repeat_tap` 和 `repeat_swipe` 沿用 `tap`、`swipe` 的坐标与时长，必须指定 `count`（1–20）。`interval_ms` 是动作结束后的额外等待，默认 0 毫秒。可加 `"until":{"label":"完成"}`，每次派发前检查，匹配后停止整批并返回 `stopped_early=true`。
- `parallel` 同时执行 2–5 条手指轨迹。每根手指独立指定 `tap` 或直线 `swipe`、坐标和 `duration_ms`。例如双指向外滑动：

```json
{
  "steps": [{
    "action":"parallel",
    "fingers":[
      {"action":"swipe","coord_space":"norm1000","x1":450,"y1":500,"x2":200,"y2":500,"duration_ms":350},
      {"action":"swipe","coord_space":"norm1000","x1":550,"y1":500,"x2":800,"y2":500,"duration_ms":350}
    ]
  }]
}
```

- `batch` 默认合并相邻的点击、滑动及无条件重复动作。每组按设备支持的轨迹数和 Manoe 的 10 秒手势时长上限拆分。组内相邻动作至少相隔 1 毫秒，以区分抬起和下一次按下。带 `until` 的重复动作逐次派发。窗口和权限在每组派发前校验，已提交的手势不能逐点撤回，暂停和停止在下一组前生效。可设置 `native_sequence=false` 逐次派发。
- 保留 `sleep`、`key`、`input_text`。重复展开后最多 100 次操作，显式休眠和重复间隔总计最多 15 秒。`completed` 统计已处理的顶层步骤，`touches` 统计已确认完成的触摸轨迹。失败时检查 `failed_step`（从 0 开始）及 `error`，不要直接重放整批。

## 健康检查端点

- `GET http://<地址>:18080/health`（无需 Token，不泄露任何密钥）：
  ```json
  {"ok":true,"server":"manoe-standalone","version":"0.9.0","accessibility_ready":true,"policy":"balanced"}
  ```
