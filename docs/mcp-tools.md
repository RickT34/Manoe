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
| `input_text` | `text`（最长 16384 字符）, `clear`（默认 `false`）, `device_id?` | `{"ok": true}` | 向当前焦点输入框写入文本，可选先清空；单次执行不自动回退重试 |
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
