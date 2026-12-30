# Manoe 工具参考

内置 Agent 和外部 MCP 客户端共用 `act`、`ask_user`。旧工具名已移除。外部客户端使用 Streamable HTTP，向 `/mcp` 发送 Bearer 认证请求。保留初始化响应中的 `Mcp-Session-Id`，后续请求带上该头以复用最近截图和等待状态。结束时可向同一端点发送 DELETE。无会话请求只在单次调用内保留状态。

## act

`steps` 必填，按顺序执行最多 20 个单键对象，然后自动观察。空数组仅观察。使用 `{"steps":[],"observe":{"mode":"none"}}` 可验证工具连通性，不读取页面。设备是否就绪另看健康检查。

| 操作 | 参数示例 | 行为 |
|---|---|---|
| open | `"QQ"` | 应用名称或包名 |
| tap / hold | `"发送"`、`"T02"`、`[100,200]` | 按文字、描述、提示、编号或截图像素点击或长按 |
| type | `"你好"` | 向当前焦点输入文字。部分自绘控件不支持，密码框交给用户 |
| swipe | `"up"` 或 `[100,500,100,200]` | 方向可选 up、down、left、right，坐标为截图像素 |
| key | `"back"` | home、back、recent、notifications、quick_settings |
| wait | `300` 或 `"stable"` | 等待 0 到 5000 毫秒或等待稳定 |
| find | `"PigBot"` | 按文字、描述或提示查找，返回匹配名称 |

例如打开应用后进入会话：

```json
{"steps":[{"open":"QQ"},{"tap":"PigBot"}]}
```

`observe` 可省略。模式 `auto` 自动观察，`screen` 请求截图，`ui` 只取控件树，`none` 跳过观察。关闭视觉时仅支持文字操作和控件树。原生应用默认 low，识别为纯视觉页面时自动使用 standard，可指定 tiny、low、standard、high、original。标注默认关闭，`annotate:true` 绘制 T/V 框。

截图坐标和编号只用于最后一次观察。操作后先重新观察再使用新编号。裁剪用空步骤和 `region`，支持 T/V 编号、九宫格 R01 至 R09 或图片像素框（右下边界不含）。

```json
{"steps":[],"observe":{"region":"R05","quality":"high","annotate":true}}
```

`observe.wait` 可指定毫秒数或 `"stable"`。省略时对持续动画自动缩短等待。即使 `stable=false`，动作仍可能已完成。检查 `completed`、从 1 开始的 `failed_step` 和 `observation_error`，不要重放已完成的步骤。点击后可用 `changed_regions` 辅助定位变化，重复点击前核对预期结果。

## ask_user

遇到登录、验证码、支付确认或受保护页面时停止操作。不得绕过手机本地安全策略。内置端在手机上暂停，外部端返回 `needs_user=true` 和消息，客户端须展示消息并等待用户答复。恢复后用空步骤重新观察。

```json
{"message":"请在手机上完成登录，再告诉我继续。"}
```

## 健康检查端点

- `GET http://<地址>:18080/health`（无需 Token，不泄露任何密钥）：
  ```json
  {"ok":true,"server":"manoe-standalone","version":"0.9.1","accessibility_ready":true,"policy":"balanced"}
  ```
