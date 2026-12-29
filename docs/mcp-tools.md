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
| `screenshot` | `device_id?`, `quality`（默认 `"tiny"`，可选 `"low"` \| `"standard"` \| `"high"` \| `"original"`）, `annotate`, `grid`, `region?`, `snapshot_id?`, `include_ui` | `CallToolResult` | 截屏或基于父快照裁剪放大；支持 `annotate=true`（T/V/R 标注）、`grid=true`（0–1000 归一化标尺）与 `include_ui=true` |
| `find` | **二选一**：`selector` \| `xpath`；`device_id?` | `list[dict]` | 返回最多 100 个可见匹配节点的紧凑摘要（含原生 `bounds` 与 `center`，密码已脱敏） |
| `wait_for` | `condition`（`"visible"` \| `"gone"` \| `"focused"` \| `"foreground"` \| `"leave"`）, `selector?`, `xpath?`, `package?`, `timeout`（`0..30` 秒，默认 `5`）, `device_id?` | `{"ok": true, "condition"}` | 只读轮询等待（每 250ms）；`foreground`/`leave` 仅传 `package`，其余仅传 `selector` 或 `xpath`，超时返回 `wait_timeout` |
| `app` | `action`（`"list"` \| `"current"` \| `"info"` \| `"open"`）, `query?`, `name?`, `package?`, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 查询前台应用（与 `device_info` 契约对齐）、筛选可启动应用列表或按包名/本地化应用名启动应用 |
| `click` | **四选一**：`selector` \| `xpath` \| (`snapshot_id` + `target_id`) \| (`x`, `y`, 可选 `snapshot_id` 或 `coord_space="norm1000"`)；另有 `gesture`（`tap`/`long`/`double`）, `hold_ms`, `strict_snapshot`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable`, `device_id?` | `CallToolResult` | 单击、长按或双击；支持控件选择器、标注标签、原生像素、快照像素与 0–1000 归一化坐标 |
| `swipe` | 4 坐标（支持 `coord_space="norm1000"` 或 `snapshot_id`/`strict_snapshot`）**或**方向（`direction`, 可选 `distance`/`scroll_to`/`max_swipes`）；另有 `duration`, `drag`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable`, `device_id?` | `CallToolResult` | 滑动、拖拽或按方向滚动直到 `scroll_to` 选择器出现（不自动点击） |
| `input_text` | `text`, `clear`（默认 `false`）, `device_id?`, `method`（默认 `"auto"`）, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 通过无障碍 `ACTION_SET_TEXT` 在当前焦点输入框插入或替换文本（密码框自动拦截） |
| `key` | `key`（`"home"` \| `"back"` \| `"recent"` \| `"notifications"` \| `"quick_settings"`）, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 触发系统导航键、展开通知栏或快捷设置；解锁态放行 `home` 脱困，`balanced`/`full-access` 同时放行 `back` 脱困 |
| `batch` | `steps`（1–20 步 `tap`/`swipe`/`sleep`/`key`，支持 `coord_space="norm1000"`，总 `sleep` ≤ 15s）, `device_id?`, `observe`, `quality`, `wait_ms`, `include_ui`, `wait_stable` | `CallToolResult` | 单回合串行执行多步动作并在末尾统一观察；遇错即停并报告已完成步数，绝不重放已完成动作 |

## 选择器（`Selector`）

严格对象，至少提供以下过滤字段之一（字符串长度 `1..512`，可选整数 `index` 范围 `0..65535`）：
- `text` / `text_contains`
- `description` / `description_contains`（匹配 `content-desc`）
- `label` / `label_contains`（同时匹配 `text`、`content-desc` 与 `hint`）
- `resource_id` / `class_name`

## 视觉快照、标注与画质档位

- **画质档位（`quality`）**：
  - `"tiny"`（默认）：长边 ≤ 512、自适应压图至 ≤ 9.5 KB，并启用低干扰 0–1000 网格，兼顾极速传输与各类客户端内联上限。
  - `"low"`（长边 ≤ 768，JPEG 70）、`"standard"`（长边 ≤ 1280，JPEG 80）、`"high"`（长边 ≤ 1920，JPEG 90）、`"original"`（原始分辨率无损 PNG）。
- **标注模式（`annotate=true`）**：
  - `T*`（精准青）：无障碍控件框；点击 `target_id="T05"` 前自动重核控件签名与边界。
  - `V*`（视觉金）：端侧边缘轮廓检测补全框；点击前自动校验局部像素变化。
  - `R*`（分区蓝）：元素超过 24 个时自动退化为 3×3 分区，仅供 `screenshot(snapshot_id=..., region="R05")` 局部放大，不可直接点击。
- **动作后观察（`observe` + `wait_stable`）**：
  - 支持 `observe="none" | "screenshot" | "annotated" | "grid"`，`wait_ms` 范围 `0..5000`（默认 `500`）。
  - 开启 `wait_stable=true` 时，端侧对缩略图做快速像素差采样，画面稳定即提前返回（上限 3 秒）。
  - 若动作已执行但只读观察短暂失败，只对只读观察重试 1 次，绝不重放动作本身。

## 健康检查端点

- `GET http://<地址>:18080/health`（无需 Token，不泄露任何密钥）：
  ```json
  {"ok":true,"server":"manoe-standalone","version":"0.7.0","accessibility_ready":true,"policy":"balanced"}
  ```
