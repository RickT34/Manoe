# MCP 工具参考

DroidBox Core 在 `http://127.0.0.1:${MCP_PORT:-8000}/mcp` 提供标准 **MCP Streamable HTTP** 服务端（`stateless_http=True`、`json_response=True`）。

## 调用约定

- **设备选择（`device_id`）**：优先调用 `device_list` 获取 32 位十六进制稳定 `id`。**仅当当前恰好只有 1 台已启用设备时**可省略 `device_id`；否则必须显式传入 `device_id`，否则请求被拒绝。
- **不自动重试不确定操作**：当点击、滑动、输入等操作遇到超时或 Worker 异常（`worker timeout/failed, outcome unknown`）时，Core 会终止对应 Worker 而不重试；Agent 应先调用 `screenshot` 或 `ui_tree` 确认当前界面状态再决定下一步。
- **人工接管互斥**：设备在 Web 控制台处于人工接管状态时，所有针对该设备的 MCP 操作会被拒绝（`manual control`）。

## 工具列表（共 12 个）

| 工具名 | 参数与校验 | 返回值 | 说明 |
| --- | --- | --- | --- |
| `device_list` | 无 | `list[dict]` | 列出所有已注册设备及状态（见下方字段说明） |
| `device_info` | `device_id?` | `dict` | 读取 Android 设备与显示信息（`uiautomator2` `device.info`） |
| `window_size` | `device_id?` | `{"width", "height"}` | 读取屏幕像素宽高 |
| `ui_tree` | `device_id?` | `str` | 导出当前界面 UI 层级 XML |
| `screenshot` | `device_id?` | MCP `Image`（PNG） | 截取当前屏幕并返回原生 PNG 图片 |
| `xpath_find` | `xpath`（1–4096 字符）, `device_id?` | `list[dict]` | 返回最多 100 个匹配 UI 节点的属性字典 |
| `xpath_click` | `xpath`（1–4096 字符）, `device_id?` | `{"ok": true}` | 单次点击首个匹配节点的边界中心 |
| `click` | `x`, `y`（整数 `0..65535`）, `device_id?` | `{"ok": true}` | 点击指定像素坐标 |
| `swipe` | `x1`, `y1`, `x2`, `y2`（`0..65535`）, `duration`（`0 < d <= 10`，默认 `0.5`）, `device_id?` | `{"ok": true}` | 在指定时长（秒）内从 `(x1, y1)` 滑动到 `(x2, y2)` |
| `input_text` | `text`（最长 16384 字符；IME 模式限 1–8192 字节严格 UTF-8）, `clear`（默认 `false`）, `device_id?`, `method`（`"auto"` \| `"ime"` \| `"clipboard"`，默认 `"auto"`） | `CallToolResult`（见下方说明） | 向焦点输入框插入或清空替换文本；不自动重试也不自动切换输入方式 |
| `key` | `key`（键名 `^[a-z0-9_]{1,48}$` 如 `home`/`back`/`enter`，或整数键码 `0..65535`）, `device_id?` | `{"ok": true}` | 按下 Android 系统按键 |
| `open_app` | `package`（合法包名，最长 255 字符）, `device_id?` | `{"ok": true}` | 启动已安装应用并等待前台确认（最多 10 秒） |

### `device_list` 返回字段

每台设备包含：

- `id`：稳定逻辑设备 ID（32 位十六进制）。
- `name`：显示名称（默认取首个别名，可在 Web 中重命名）。
- `enabled`：是否允许被操作。
- `online`：当前是否有已验证的在线传输通道。
- `adb`：ADB 状态（如 `device`、`offline`、`unauthorized`）。
- `serial`：当前绑定的实时 ADB 传输标识（离线时为 `null`）。
- `aliases` / `removable`：关联的传输别名列表，以及可通过 Web 移除的 TCP 地址列表。
- `rpc` / `heartbeat`：最近一次 `probe`/`device_info` 的 RPC 状态（`unknown`、`ok`、`timeout`、`failed`）与 Unix 时间戳。
- `busy` / `takeover`：当前是否有进行中的操作，以及是否被人工接管。
- `transport_id`：当前已验证并绑定的实时 ADB 数字传输 ID（离线时为 `null`）。

### `input_text` 模式、返回结构与限制

- **输入模式（`method`）**：
  - `"auto"`（默认）：若设备当前传输目标在 `DROIDBOX_IME_TARGETS` 中则使用 DroidBox IME，否则使用剪贴板粘贴。
  - `"ime"`：强制使用 DroidBox IME；未加入 `DROIDBOX_IME_TARGETS` 时返回 `ime_disabled`。
  - `"clipboard"`：强制使用剪贴板粘贴。
- **结构化返回**：
  - 成功：`{"ok": true, "method": "ime" | "clipboard", "status": "verified" | "accepted"}`。`verified` 表示回读结果与预期一致；`accepted` 仅出现在 IME 通道，表示编辑器已接收但未获全文回读证明（如密码框或不可读编辑器）。
  - 失败（`isError: true`）：`{"ok": false, "code": "<静态错误码>", "retry": false}`，不返回敏感输入内容。
- **剪贴板模式限制**：
  - 非空输入前会读取旧剪贴板（不可读返回 `clipboard_unreadable`）、写入并校验（失败返回 `clipboard_write_failed`），粘贴后再回读焦点文本验证（密码框、自定义控件或文本原本已包含目标内容时可能因无法确认变化而返回 `unknown`）；
  - 结束时仅当剪贴板内容仍为本次写入文本才恢复旧值，恢复异常返回 `clipboard_restore_failed`。
- **IME 模式限制（v0.1 测试签名）**：
  - 仅支持 `1..8192` 字节严格 UTF-8（或 `text=""` 且 `clear=true`）；单行输入框拒绝 CR/LF；`clear=false` 且空文本返回 `invalid_length`；
  - 常见静态错误码：`ime_disabled`、`no_editor`、`stale_focus`、`not_ready`、`unsupported`、`invalid`、`duplicate`、`apk_missing`、`install_failed`、`incompatible_version`、`untrusted_apk`、`unknown_ime_state`、`enable_failed`、`preference_changed`、`selection_failed`、`provider_unavailable`、`device_changed`、`restore_pending`、`unknown`；
  - IME 仅临时启用与切换并在操作结束（或 Core 退出）时恢复原输入法；若恢复失败，该设备通道会进入 `restore_pending` 并阻塞后续操作直至原传输通道恢复成功；
  - 当前尚未完成真实 Android/Redroid 端到端实测，结果受系统框架与目标编辑器实现约束。
