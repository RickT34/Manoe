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

## Web 控制台与投屏问题

- **访问返回 `403`**：Web 默认仅允许 `localhost` / `127.0.0.1` / `[::1]` 访问。通过反向代理访问时，必须设置环境变量 `WEB_ORIGIN` 为精确的外部 Origin（如 `https://droidbox.example.com`，无末尾 `/`），且代理需透传 `Host` 与 WebSocket 升级头。
- **提示缺少 WebCodecs 或视频解码失败**：浏览器需支持 WebCodecs H.264，且页面必须在回环地址（`127.0.0.1`/`localhost`）或 **HTTPS** 环境下打开（纯 HTTP 局域网 IP 下浏览器会禁用 WebCodecs）。
- **提示缺少有效的 `scrcpy-server` 3.3.3**：源码开发或离线构建时未生成或校验失败。联网执行 `cd web && npm run build`，或手动下载官方 `scrcpy-server-v3.3.3` 并校验 SHA-256（`7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0`）后放入 `web/scrcpy-server` 再重启。
- **打开「文件」失败或无法上传**：
  - 设备处于人工接管状态时，Core 会拒绝文件操作；
  - 仅支持 `/storage/emulated/0/Download` 目录，单文件上限 `8 MiB`，同名文件不会覆盖，且文件名需符合允许字符规则。
