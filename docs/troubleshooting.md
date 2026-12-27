# 故障排查

## Redroid 无法启动或一直离线

- **现象**：`redroid` 容器反复重启，或 `device_list` 中 `redroid:5555` 长期为 `offline`。
- **排查**：
  1. 确认宿主机为 Linux 且已加载 Binder 内核模块（检查 `/dev/binder*` 或 `binderfs`）。
  2. 确认使用 `-f compose.build.yaml` 时也显式传入了 `-f compose.override.yaml`（指定 `-f` 时 Compose 不会自动合并默认覆盖文件）。
  3. 查看容器日志：`docker compose logs core redroid`。

## 设备显示 `unauthorized`（等待设备授权）

- **原因**：Android 尚未信任当前 Core 容器的 ADB 公钥，或 `./data/adb` 目录被清空/权限不可写。
- **处理**：在真机屏幕上勾选“始终允许”并确认 USB/无线调试授权；随后确保 `./data/adb` 持久化保留，避免重启后重新生成密钥。

## USB 设备在容器内看不到

- **排查**：
  1. 确认宿主机未运行占用 USB 接口的本机 `adb` 守护进程（可运行 `adb kill-server`）。
  2. 确认已合并 `examples/compose.usb.yaml`（含 `/dev/bus/usb` 挂载与 `c 189:* rwm` 设备规则）。

## MCP 调用报错

| 错误信息 / 状态 | 原因 | 处理方式 |
| --- | --- | --- |
| `specify device_id unless exactly one device is enabled` | 当前启用了 0 台或 ≥2 台设备，但未传 `device_id` | 先调用 `device_list` 获取目标 `id` 并显式传入 |
| `manual control`（HTTP `423`） | 设备正在 Web 控制台被人工接管 | 等待操作者关闭接管窗口或点击「释放控制」（异常断开后最多 30 秒自动释放） |
| `queue full` / `queue timeout`（HTTP `429`） | 单设备并发请求过多（队列上限 32）或等待超过 5 秒 | 串行发送针对同一设备的请求，稍后重试 |
| `device disabled` / `device offline`（`409` / `503`） | 设备被停用或已掉线 | 在 Web 启用设备、尝试「重新连接」或检查 ADB 链路 |
| `worker timeout/failed, outcome unknown`（`504` / `502`） | 操作超时或 Worker 崩溃，实际效果未知 | **不要盲目重试**；先调用 `screenshot` 或 `ui_tree` 确认界面状态 |
| `ime_disabled` | 调用 `input_text(method="ime")` 但目标不在 `DROIDBOX_IME_TARGETS` | 仅在一次性 Redroid 场景于 `.env` 配置精确目标（如 `DROIDBOX_IME_TARGETS=redroid:5555`），或改用 `method="clipboard"` |
| `untrusted_apk` / `incompatible_version` | 设备上已有不同测试签名或非 `versionCode:1` 的 `io.droidbox.ime`（常见于重建/升级 `core` 镜像后） | 卸载设备上旧的 `io.droidbox.ime`（或重置一次性 Redroid `./data/redroid`）后重试 |
| `restore_pending`（HTTP `503`） | 上一次 IME 临时切换或剪贴板恢复未完成（如设备中途断连） | 待原传输通道恢复后自动重试；若传输已更换且确认设备已手动恢复原键盘与启用列表，可通过内部管理口 `POST /devices/{id}/recover-ime` 传入当前 `{"transport_id":"数字编号"}` 核验解阻 |
| `clipboard_unreadable` / `clipboard_changed` / `clipboard_write_failed` / `clipboard_restore_failed` / `ambiguous_editor` / `unknown_selection` / `no_editor` / `stale_focus` | 焦点或选区不明确、剪贴板受限或操作期间发生变化 | 先点击目标输入框确认焦点清晰；密码框或自定义控件可能无法回读验证，检查截图后再决定，切勿盲目重试 |
| `unknown or expired snapshot` / `screen changed` / `screen changed during capture` / `control changed` / `cannot verify control` / `target changed` / `touch area changed` / `expired snapshot or display changed` | `snapshot_id` 过期（120s）、被先前变更动作清空、采图时切换应用/方向，或 `T*` 控件/`V*` 局部像素/`strict_snapshot` 校验不通过 | 重新调用 `screenshot` 获取新 `snapshot_id` 后再操作（原点击/滑动尚未下发）；若动态页面使用原始坐标未拦截漂移，改用 `T*`/`V*` 目标或开启 `strict_snapshot=true` |
| `unknown or ambiguous target` / `choose exactly one complete click mode` / `strict_snapshot requires snapshot_id` / `Unknown argument` | 对 `R*` 分区标签直接点击、混用定位参数、未传 `snapshot_id` 却设 `strict_snapshot=true`，或传入了未声明参数 | `R*` 仅用于 `screenshot(region=...)` 放大；`click` 仅允许一种定位方式；严格按 `tools/list` 传参 |
| `observation_error`（且 `action_completed: true`） | 动作已执行成功，但随后的 `observe` 截图超时或不可用 | **不要重试原动作**；单独调用 `screenshot` 确认当前界面 |
| 找不到 `window_size` 或 `xpath_click` 工具 | 默认精简为 10 个核心工具（已合并至 `device_info` 与 `click`） | 优先迁移到 `device_info` / `click(xpath=...)`；如需过渡兼容，在 `.env` 设置 `DROIDBOX_LEGACY_TOOLS=1` 后重启 `core` |

## Web 控制台与投屏问题

- **访问返回 `403`**：Web 默认仅允许 `localhost` / `127.0.0.1` / `[::1]` 访问。通过反向代理访问时，必须设置环境变量 `WEB_ORIGIN` 为精确的外部 Origin（如 `https://droidbox.example.com`，无末尾 `/`），且代理需透传 `Host` 与 WebSocket 升级头。
- **提示缺少 WebCodecs 或视频解码失败**：浏览器需支持 WebCodecs H.264，且页面必须在回环地址（`127.0.0.1`/`localhost`）或 **HTTPS** 环境下打开（纯 HTTP 局域网 IP 下浏览器会禁用 WebCodecs）。
- **提示缺少有效的 `scrcpy-server` 3.3.3**：源码开发或离线构建时未生成或校验失败。联网执行 `cd web && npm run build`，或手动下载官方 `scrcpy-server-v3.3.3` 并校验 SHA-256（`7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0`）后放入 `web/scrcpy-server` 再重启。
- **打开「文件」失败或无法上传**：
  - 设备处于人工接管状态时，Core 会拒绝文件操作；
  - 仅支持 `/storage/emulated/0/Download` 目录，单文件上限 `8 MiB`，同名文件不会覆盖，且文件名需符合允许字符规则。
