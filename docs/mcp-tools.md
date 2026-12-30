# Manoe 工具参考

内置 Agent 和外部 MCP 客户端共用 `device`、`app`、`act`、`ask_user`。外部客户端使用 Streamable HTTP，向 `/mcp` 发送 Bearer 认证请求。保留初始化响应中的 `Mcp-Session-Id`，后续请求带上该头以复用最近截图和等待状态。结束时可向同一端点发送 DELETE。无会话请求只在单次调用内保留状态。

## device 和 app

`device({})` 返回设备型号、Android SDK、屏幕尺寸和方向、亮屏状态、安全策略及前台应用。受保护时返回原因，不能据此读取受保护的页面。

用户指定目标应用且尚未在前台时，优先调用 `app({"action":"open","name":"微信"})`。知道包名时可以用 `package` 代替 `name`。名称不明确时用 `app({"action":"list","query":"微信"})` 查找，省略 `query` 列出所有可启动应用。查询不消耗最近截图。

打开应用后自动观察，`opened` 表示前台已确认。`launch_unverified` 表示启动请求已发出但未确认目标，请检查实际画面。遇到系统授权、锁屏等拦截时交给用户处理。原先的 `act.steps[].open` 已移除。

## act

`steps` 必填，按顺序执行最多 20 个单键对象，然后自动观察。空数组仅观察。使用 `{"steps":[],"observe":{"mode":"none"}}` 可验证工具连通性，不读取页面。设备是否就绪另看健康检查。

| 操作 | 参数示例 | 行为 |
|---|---|---|
| tap / hold / double | `"发送"`、`"T02"`、`[100,200]` | 按文字、描述、提示、编号或截图像素点击、长按或双击 |
| drag | `[100,500,100,200]` | 长按后拖动 |
| parallel | `[{"swipe":[200,300,100,300]},{"swipe":[300,300,400,300]}]` | 同时派发 2 到 5 条坐标点击或滑动轨迹 |
| type | `"你好"` | 向当前焦点输入文字。部分自绘控件不支持，密码框交给用户 |
| swipe | `"up"` 或 `[100,500,100,200]` | 方向可选 up、down、left、right，坐标为截图像素 |
| key | `"back"` | home、back、recent、notifications、quick_settings |
| wait | `300` 或 `"stable"` | 等待 0 到 5000 毫秒或等待稳定 |
| find | `"PigBot"` | 按文字、描述或提示查找，返回匹配名称 |

标签、编号和坐标以外，点击类步骤也可使用选择器。查找、等待和点击支持 `text`、`label`、`description` 及对应的 `_contains` 字段，以及 `resource_id`、`class_name`、`index`。

条件等待支持 `visible`、`gone`、`focused`（文字或选择器），`foreground`、`leave`（包名）和 `changed`、`stable`（值为 true）。可指定 `timeout_ms`，默认 3000 ms。条件超时停止批次。以下示例等待目标出现后再点击。

```json
{"steps":[{"wait":{"visible":"PigBot","timeout_ms":2500}},{"tap":"PigBot"}]}
```

`observe` 可省略。模式 `auto` 自动观察，`screen` 请求截图，`ui` 只取控件树，`none` 跳过观察。关闭视觉时仅支持文字操作和控件树。原生应用默认 low，识别为纯视觉页面时自动使用 standard，可指定 tiny、low、standard、high、original。视觉页面默认绘制 T/V 框和全图标尺，放大图也默认显示标尺。`annotate:false` 与 `ruler:false` 分别关闭框和标尺。

可以在同一批次混合多个点击、长按、滑动、文字定位和等待。例如 `{"steps":[{"tap":[536,1204]},{"wait":300},{"tap":[455,1213]}]}`。按顺序执行，结束时统一观察。参数格式在执行前校验，执行中首个错误中止后续步骤。先检查 `completed` 和 `failed_step`，不要重放已经执行的动作。

像素始终以最近一次完整截图为准。放大时 `size` 是返回图片大小，`screen_size` 是操作坐标范围，`region` 是放大区域在全图上的位置。直接读取边缘刻度，不用换算。可点击放大区域之外的全图位置。连续裁剪也以全图为准，用空步骤和 `observe.region`，支持 T/V 编号、九宫格 R01 至 R09 或全图像素框（右下边界不含）。

使用坐标或编号前需要已有截图。批内 T/V 编号指向批次开始时的观察，T 控件会重新核验，V 编号指向原位置。界面变化后若目标不确定，先结束批次查看新画面。`app` 打开应用后使用新返回的截图和编号。意外切换应用、旋转或尺寸变化会中止旧坐标操作。

坐标用 JSON 数字数组，例如 `{"steps":[{"tap":[120,300]}]}`。若模型把数字数组再次编码成字符串，`tap`、`hold`、`double`、`swipe`、`drag`、`parallel` 中各指的 `tap` 或 `swipe` 以及 `observe.region` 会先还原数组，再做相同的截图和范围校验。裸逗号和圆括号格式不会转换成坐标。

```json
{"steps":[],"observe":{"region":"R05","quality":"high","annotate":true}}
```

通常省略等待，Manoe 自动选择观察时机。需要特定延时可传 `{"steps":[{"tap":[100,200]},{"wait":800}]}`。批次中间的 `wait` 在下一步之前执行，末尾的 `wait` 替代自动等待。`{"steps":[{"wait":0}]}` 可立即观察。`observe.wait` 已删除，使用它会在执行任何动作前返回参数错误。

即使 `stable=false`，动作仍可能已完成。检查 `completed`、从 1 开始的 `failed_step` 和 `observation_error`，不要重放已完成的步骤。窗口切换时系统可自动重读画面，最多两次。

遇到 `visual_only=true` 时优先使用 V 编号，目标未标注时用全图坐标。自动观察时在同一画面连续点空可触发局部放大，不会自动补点。点击后若未检测到变化，全屏截图会标记落点。核对目标后再试，必要时用 `observe.region` 放大。`changed_regions` 只提示可见的局部变化。`hint` 可提醒检查重复动作和进度，不会自动中断任务。

## ask_user

遇到登录、验证码、支付确认或受保护页面时停止操作。不得绕过手机本地安全策略。内置端在手机上暂停，外部端返回 `needs_user=true` 和消息，客户端须展示消息并等待用户答复。恢复后用空步骤重新观察。

```json
{"message":"请在手机上完成登录，再告诉我继续。"}
```

## 健康检查端点

- `GET http://<地址>:18080/health`（无需 Token，不泄露任何密钥）：
  ```json
  {"ok":true,"server":"manoe-standalone","version":"0.9.2","accessibility_ready":true,"policy":"balanced"}
  ```
