# 常见问题与排错

## 1. Android 13+ / 小米 MIUI / 澎湃 OS 无法开启无障碍服务（提示「受限设置」）

Android 对侧载 APK 默认限制开启无障碍服务，只需解除一次受限设置即可：
1. 在 DroidBox 切到 **权限与工具** 标签页 → 点 **打开应用详情**。
2. 点击应用详情页右上角 `⋮` → 选择 **允许受限设置**。
3. 返回无障碍设置，启用 **DroidBox**。

## 2. 切到后台或息屏后，MCP 服务无响应或无法自动打开应用

1. 确认已开启 **前台通知** 权限，使 `ServerService` 以 `ForegroundService` 持续保活。
2. 在 **权限与工具** 中将 **电池优化** 设为 **无限制**。
3. 小米 / 澎湃 OS 建议在应用详情中同步开启 **自启动** 与 **后台弹出界面**，确保后台调用 `app(action="open")` 可顺利拉起目标应用。

## 3. 电脑端 Agent 连不上 `http://<手机IP>:18080/mcp`

1. 确认手机与电脑处于同一局域网（Wi-Fi 未开启 AP 隔离）。
2. 确认 DroidBox 顶部状态为 **● 运行中**，且 **密钥与设置** 中监听范围为 `0.0.0.0`（而非仅本机 `127.0.0.1`）。
3. 在电脑终端测试连通性：
   ```bash
   curl http://<手机IP>:18080/health
   ```
   正常应返回 `{"ok":true,"server":"droidbox-standalone","version":"0.6.0","accessibility_ready":true,...}`。

## 4. 遇到 `protected_screen` / `protected_package` / `screen_locked`

这是手机端安全策略的正常拦截：
- 若为 `screen_locked`，请先解锁手机屏幕；
- 若需操作桌面、通知栏或系统设置，请先停止服务，在 **密钥与设置** 切换为 `balanced`（平衡模式）或 `full-access`（完全控制）；
- 注意 **DroidBox 自身界面始终受保护**，若任务开始时停留在 DroidBox 页面，请先调用 `key(key="home")` 或 `app(action="open", ...)` 离开设置页。

## 5. 内置 AI 任务提示接口错误或无法看图

1. 检查 **AI 任务** → **修改 API** 中的 Base URL 是否以 `http://` 或 `https://` 开头（例如 `https://api.openai.com/v1`，程序会自动补全 `/chat/completions`）。
2. 若使用纯文本大模型（不支持 `image_url` 多模态消息），请取消勾选 **启用多模态视觉**，内置执行器将仅使用 `ui_tree(compact=true)` 与 `find` 完成操作。
