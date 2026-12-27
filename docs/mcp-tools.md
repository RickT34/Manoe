# MCP 工具参考

DroidBox Core 在 `http://127.0.0.1:${MCP_PORT:-8000}/mcp` 提供标准 **MCP Streamable HTTP** 服务端（`stateless_http=True`、`json_response=True`）。

## 调用约定

- **设备选择（`device_id`）**：优先调用 `device_list` 获取 32 位十六进制稳定 `id`。**仅当当前恰好只有 1 台已启用设备时**可省略 `device_id`；否则必须显式传入 `device_id`。
- **不自动重试不确定操作**：遇到超时、Worker 异常（`outcome unknown`）或 `observation_error`（此时 `action_completed: true`、`retry: false`）时，**不要自动重试原动作**，应先重新 `screenshot` 或 `ui_tree` 确认界面状态。
- **人工接管互斥**：设备在 Web 控制台处于人工接管状态时，所有针对该设备的 MCP 操作会被拒绝（`manual control`）。

## 默认工具列表（共 10 个）

`device_info` 已内置原生像素 `width`/`height`，`click` 已合并 XPath、视觉目标与坐标点击，默认工具数由 12 个精简为 10 个。设置 `DROIDBOX_LEGACY_TOOLS=1` 可恢复旧版兼容工具名 `window_size` 与 `xpath_click`。

| 工具名 | 参数与校验 | 返回值 | 说明 |
| --- | --- | --- | --- |
| `device_list` | 无 | `list[dict]` | 列出所有已注册设备及状态（见下方字段说明） |
| `device_info` | `device_id?` | `dict` | 读取 Android 设备信息，并包含原生像素 `width` 与 `height` |
| `ui_tree` | `device_id?` | `str` | 导出当前界面 UI 层级 XML |
| `screenshot` | `device_id?`, `quality`（默认 `"standard"`）, `annotate`（默认 `false`）, `region?`, `snapshot_id?` | `CallToolResult`（图片 + 元数据） | 截屏或基于父快照局部放大，可选视觉/控件标注 |
| `xpath_find` | `xpath`（1–4096 字符）, `device_id?` | `list[dict]` | 返回最多 100 个匹配 UI 节点的属性字典 |
| `click` | **三选一**：`xpath` \| (`snapshot_id` + `target_id`) \| (`x`, `y`, 可选 `snapshot_id`)；另支持 `device_id?`, `observe`, `quality`, `wait_ms` | `CallToolResult` | 单次点击；传 `snapshot_id` 时使用快照图像像素或标注目标 |
| `swipe` | `x1`, `y1`, `x2`, `y2`（整数 `0..65535`）, `duration`（`0 < d <= 10`，默认 `0.5`）, `device_id?`, `snapshot_id?`, `observe`, `quality`, `wait_ms` | `CallToolResult` | 滑动；传 `snapshot_id` 时按快照像素映射并校验路径 |
| `input_text` | `text`（最长 16384 字符；IME 限 1–8192 字节严格 UTF-8）, `clear`（默认 `false`）, `device_id?`, `method`（`"auto"` \| `"ime"` \| `"clipboard"`）, `observe`, `quality`, `wait_ms` | `CallToolResult` | 插入或替换焦点文本；不自动重试也不自动切换方式 |
| `key` | `key`（`^[a-z0-9_]{1,48}$` 如 `home`/`back`/`enter`，或整数键码 `0..65535`）, `device_id?`, `observe`, `quality`, `wait_ms` | `CallToolResult` | 按下 Android 系统按键 |
| `open_app` | `package`（合法包名，最长 255 字符）, `device_id?`, `observe`, `quality`, `wait_ms` | `CallToolResult` | 启动应用并等待前台确认（最多 10 秒） |

### 兼容开关（`DROIDBOX_LEGACY_TOOLS=1`）

开启后额外注册 2 个旧版工具名（总计 12 个）：
- `window_size(device_id?)` -> `{"width", "height"}`（推荐改用 `device_info`）。
- `xpath_click(xpath, device_id?, observe="none", quality="standard", wait_ms=500)` -> `CallToolResult`（推荐改用 `click(xpath=...)`）。

## 视觉快照、`screenshot` 与坐标映射

### 画质预设、标注与局部放大

- **画质预设（`quality`）**：
  - `"low"`：JPEG（质量 70，长边 ≤ `768`）
  - `"standard"`（默认）：JPEG（质量 80，长边 ≤ `1280`）
  - `"high"`：JPEG（质量 90，长边 ≤ `1920`）
  - `"original"`：无损 PNG（原始分辨率）
- **洁净/标注模式（`annotate`）**：
  - `annotate=false`（默认）：返回无叠加层的干净截图。
  - `annotate=true`：叠加最多 24 个候选框并返回 `labels`（标签到返回图像像素框的映射）：
    - `T01..`：来自 UI 树的可点击/勾选/长按控件（`click` 可直接传 `target_id`）；
    - `V01..`：视觉轮廓候选框（`click` 可直接传 `target_id`）；
    - `R01..`：无候选或超过 24 个时的 3×3 分区网格，**仅用于 `region` 局部放大，不可作为 `target_id` 点击**。
- **局部放大（`region` + `snapshot_id`）**：
  - 传入 `snapshot_id` 时直接裁剪父快照并继承其过期时间；`region` 可为父快照中的标签字符串（如 `"R05"`、`"T03"`）或半开区间 `[left, top, right, bottom]`（父快照返回图像像素）；未传 `snapshot_id` 时 `[left, top, right, bottom]` 按新截屏原生像素解释。裁剪后在 JPEG 预设下最多放大 `4x`。
- **结构化元数据（`structuredContent`）**：包含 `snapshot_id`（24 位十六进制）、`size`（返回图 `[宽, 高]`）、`source`（对应的原生像素框 `[l, t, r, b]`），以及可选的 `labels` 与 `settled`。

### 快照绑定操作与失效规则

- **像素映射**：
  - 传 `snapshot_id` 时，`click(x, y)` 与 `swipe(x1, y1, x2, y2)` 中的坐标均按**该快照返回图像像素**解释，Worker 自动映射回原生屏幕像素中心；`click(snapshot_id, target_id)` 直接点击该标签原生框中心。
  - 未传 `snapshot_id` 时，`x, y` 直接按原生像素校验并执行；`target_id` 必须搭配 `snapshot_id`。
- **执行前防漂移校验**：使用 `snapshot_id` 执行 `click`/`swipe` 前，Worker 会重新截屏校验：
  - 若屏幕旋转、前台包名或全局画面发生变化（`screen changed`），或目标框/触点周边 57×57 区域变化（`target changed` / `touch area changed`），或快照已过期/分辨率变化（`expired snapshot or display changed`），操作会在下发前被拒绝，**不触发点击/滑动**。`swipe` 会同时校验起止点及路径上 1/4、2/4、3/4 三处采样点。
- **缓存与失效**：快照仅存于单设备 Worker 内存（不跨设备/跨传输共享），单 Worker 最多保留 4 张且总像素上限 `32,000,000`，单张 TTL `120s`。以下情况会立即清空缓存：
  - 任意进入执行的变更操作（`click`、`xpath_click`、`swipe`、`input_text`、`key`、`open_app`、`upload`）；
  - 传输/连接 revision 变化或 Worker 回收退出。
  - 仅执行前 `InvalidView` 拒绝不会清空其他有效快照。

## 动作后等待与观察（`observe` / `wait_ms`）

`click`、`swipe`、`input_text`、`key`、`open_app`（及旧版 `xpath_click`）均支持在动作执行与 IME/剪贴板恢复完成后顺带采图：

- `observe`：`"none"`（默认，不截屏） \| `"screenshot"`（干净截图） \| `"annotated"`（带标注截图）。
- `quality`：同 `screenshot` 画质预设（默认 `"standard"`）。
- `wait_ms`：动作后基础等待毫秒数（严格整数 `0..2000`，默认 `500`）。等待后再以最多 5 次 × `120ms`（总稳定窗口 `1.6s`）采样，返回 `settled: true | false` 与新 `snapshot_id`。
- **观察失败语义**：若观察超时（`13s`）或失败，返回 `action_completed: true`、`observation_error: "timeout" | "unavailable"`、`settled: false`、`retry: false`（若恢复未完成附带 `restore_pending: true`），**原动作已完成，切勿重试**。

## 典型调用示例

```json
// 1) 获取标注截图
{"name": "screenshot", "arguments": {"quality": "standard", "annotate": true}}

// 2) 若目标密集返回 R01..R09，按区域放大后再标注
{"name": "screenshot", "arguments": {"snapshot_id": "<sid>", "region": "R05", "annotate": true, "quality": "high"}}

// 3) 基于快照点击标注目标并在 500ms 后返回稳定截图
{"name": "click", "arguments": {"snapshot_id": "<zoom_sid>", "target_id": "T02", "observe": "screenshot", "wait_ms": 500}}

// 4) 基于快照坐标滑动并返回标注图
{"name": "swipe", "arguments": {"snapshot_id": "<sid>", "x1": 360, "y1": 900, "x2": 360, "y2": 300, "observe": "annotated"}}
```

## `device_list` 返回字段

- `id`、`name`、`enabled`、`online`、`adb`、`serial`、`transport_id`（已验证的实时 ADB 数字传输 ID，离线时为 `null`）、`aliases`、`removable`、`rpc`、`heartbeat`、`busy`、`takeover`。

## `input_text` 模式、返回结构与限制

- **输入模式（`method`）**：`"auto"`（目标在 `DROIDBOX_IME_TARGETS` 中走 IME，否则走剪贴板）、`"ime"`（未启用返回 `ime_disabled`）、`"clipboard"`（强制剪贴板）。
- **返回结构**：成功为 `{"ok": true, "method": "ime" | "clipboard", "status": "verified" | "accepted"}`（携带 `observe` 时合并快照元数据并返回图片）；失败（`isError: true`）为 `{"ok": false, "code": "<静态错误码>", "retry": false}`。
- **剪贴板限制**：插入前会校验选区（`mCursorSelStart`/`mCursorSelEnd`）、编辑器身份与当前剪贴板（`ambiguous_editor`、`unknown_selection`、`clipboard_changed`、`clipboard_unreadable`、`clipboard_write_failed`），粘贴后比对完整预期文本；Core 内存保留旧剪贴板，仅在内容仍等于本次写入时尝试恢复，恢复失败置 `restore_pending`。
- **IME 限制（v0.1 测试签名）**：限 `1..8192` 字节严格 UTF-8（或空文本配 `clear=true`）；单行框拒 CR/LF；已于 Android 15 Redroid 多行测试框验证，测试签名仅限测试环境；若恢复失败阻断为 `restore_pending`，切换连接后可在手动恢复设备输入法后通过管理口 `POST /devices/{id}/recover-ime` 核验解阻。
