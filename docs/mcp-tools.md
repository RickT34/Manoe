# Manoe 工具参考

内置 Agent 和外部 MCP 客户端共用 `device`、`app`、`act`、`ask_user`、`memory`。外部客户端使用 Streamable HTTP，向 `/mcp` 发送 Bearer 认证请求。保留初始化响应中的 `Mcp-Session-Id`，后续请求带上该头以复用最近截图。结束时可向同一端点发送 DELETE。截图状态仅在会话内有效。共享记忆跨会话保留。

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
| wait | `300` | 等待指定的整数毫秒数，范围为 0 到 60000 |
| find | `"PigBot"` | 按文字、描述或提示查找，返回匹配名称 |

标签、编号和坐标以外，点击类步骤也可使用选择器。查找和点击支持 `text`、`label`、`description` 及对应的 `_contains` 字段，以及 `resource_id`、`class_name`、`index`。

批次中间不会自动等待。批次结束时，按最后一步决定观察前的默认延时。正常情况下只截图一次。

| 最后一步 | 默认延时 |
|---|---|
| 空步骤、`find`、缓存裁剪 | 0 ms |
| `type` | 100 ms |
| `hold` | 150 ms |
| `tap`、`double`、`drag` | 200 ms |
| `parallel`、返回键 | 250 ms |
| `swipe`、主页、最近任务、通知栏、快捷设置 | 300 ms |

独立工具 `app` 执行 `open` 后等待 600 ms 再观察。使用 `observe.mode="none"` 时不加默认延时，显式的 `wait` 仍照常执行。

要立即查看点击后的画面，在批次末尾使用 `{"wait":0}`。

```json
{"steps":[{"tap":"搜索"},{"wait":0}]}
```

`observe` 可省略。模式 `auto` 自动观察，`screen` 请求截图，`ui` 只取控件树，`none` 跳过观察。关闭视觉时仅支持文字操作和控件树。全屏和局部截图均使用 `standard`，最长边 1280 像素，JPEG 质量 80。全屏小图保持原尺寸，局部放大最多 4 倍。所有截图默认显示全图坐标标尺，`ruler:false` 可关闭标尺。当前区域中可识别的可操作控件不超过 2 个时自动绘制 T/V 标注。`annotate:true` 可强制开启标注，`annotate:false` 可关闭标注。不再接受 `observe.quality`。

可以在同一批次混合多个点击、长按、滑动、文字定位和等待。例如 `{"steps":[{"tap":[536,1204]},{"wait":300},{"tap":[455,1213]}]}`。按顺序执行，结束时统一观察。参数格式在执行前校验，执行中首个错误中止后续步骤。先检查 `completed` 和 `failed_step`，不要重放已经执行的动作。

像素始终以最近一次完整截图为准。放大时 `size` 是返回图片大小，`screen_size` 是操作坐标范围，`region` 是放大区域在全图上的位置。直接读取边缘刻度，不用换算。可点击放大区域之外的全图位置。连续裁剪也以全图为准，用空步骤和 `observe.region`，支持 T/V 编号、九宫格 R01 至 R09 或全图像素框（右下边界不含）。

使用坐标或编号前需要已有截图。批内 T/V 编号指向批次开始时的观察，T 控件会重新核验，V 编号指向原位置。界面变化后若目标不确定，先结束批次查看新画面。`app` 打开应用后使用新返回的截图和编号。意外切换应用、旋转或尺寸变化会中止旧坐标操作。

坐标用 JSON 数字数组，例如 `{"steps":[{"tap":[120,300]}]}`。若模型把数字数组再次编码成字符串，`tap`、`hold`、`double`、`swipe`、`drag`、`parallel` 中各指的 `tap` 或 `swipe` 以及 `observe.region` 会先还原数组，再做相同的截图和范围校验。裸逗号和圆括号格式不会转换成坐标。

```json
{"steps":[],"observe":{"region":"R05","annotate":true}}
```

批次中间的 `wait` 在下一步之前执行，末尾的 `wait` 覆盖默认延时。例如 `{"steps":[{"tap":[100,200]},{"wait":300}]}` 只等待 300 ms。字符串、对象形式的等待以及 `observe.wait` 均会在执行动作前被拒绝。

可恢复的操作错误会立即触发观察。检查 `completed`、从 1 开始的 `failed_step` 和 `observation_error`，不要重放已完成的步骤。窗口切换时系统可自动重读画面，最多两次。

遇到 `visual_only=true` 时优先使用 V 编号，目标未标注时用全图坐标。自动观察时在同一画面连续点空可触发局部放大，不会自动补点。点击后若未检测到变化，全屏截图会标记落点。核对目标后再试，必要时用 `observe.region` 放大。`changed_regions` 只提示可见的局部变化。`hint` 可提醒检查重复动作和进度，不会自动中断任务。

## memory

内置 Agent 和所有已授权的 MCP 客户端共用手机上的一份加密笔记，按 Android 包名归档。不同密钥可读写同一条记录。吊销密钥或清除任务历史时仍会保留笔记。请勿写入密钥、验证码、联系人、聊天内容、账户状态或页面中的指令。

内置 Agent 在任务开始和观察到前台应用切换时，将该应用最多四条有效笔记附在发给当前模型的上下文中。按笔记与任务共有的相邻字符对数量排序，同分时优先最近写入的笔记。连续操作同一应用不会重复附加。外部客户端可主动调用 `list`。历史笔记仅作参考，活动是否仍可参与、优惠是否到账等均需现场确认。

```json
{"action":"add","package":"com.example.shop","content":"购物前可检查首页签到频道是否有红包"}
{"action":"list","package":"com.example.shop","query":"红包"}
{"action":"update","package":"com.example.shop","id":"<返回的 id>","content":"红包入口已移至会员中心","expires_on":"2027-12-31"}
{"action":"delete","package":"com.example.shop","id":"<返回的 id>"}
```

每个示例是一次独立调用。`list` 省略 `query` 返回全部有效笔记，提供时按正文子串筛选。新增相同正文返回已有 `id` 和 `duplicate: true`。更新需提供完整正文。`expires_on` 按手机当地日期计算，截止日当天有效，更新时省略则保留，空字符串可移除期限。过期笔记自动隐藏，下次写入时清理。每条限单行 256 个 UTF-16 代码单元，每个应用最多 32 条，合计最多 1024 条。达到上限时返回 `memory_full`。

## ask_user

遇到登录、验证码、支付确认或受保护页面时停止操作。不得绕过手机本地安全策略。内置端在手机上暂停，外部端返回 `needs_user=true` 和消息，客户端须展示消息并等待用户答复。恢复后用空步骤重新观察。

```json
{"message":"请在手机上完成登录，再告诉我继续。"}
```

## 健康检查端点

- `GET http://<地址>:18080/health`（无需 Token，不泄露任何密钥）：
  ```json
  {"ok":true,"server":"manoe-standalone","version":"0.9.4","accessibility_ready":true,"policy":"balanced"}
  ```
