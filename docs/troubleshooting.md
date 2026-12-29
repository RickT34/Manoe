# 常见问题与排错

## 1. Android 13+ / 小米 MIUI / 澎湃 OS 无法开启无障碍服务（提示「受限设置」）

Android 对侧载 APK 默认限制开启无障碍服务，只需解除一次受限设置即可：
1. 在 Manoe 切到底部 **设置** 标签页（或新手引导页）→ 点 **打开应用详情**。
2. 点击应用详情页右上角 `⋮` → 选择 **允许受限设置**。
3. 返回无障碍设置，启用 **Manoe**。

## 2. 切到后台或息屏后，MCP 服务无响应或无法自动打开应用

1. 确认已开启 **前台通知** 权限，使 `ServerService` 以 `ForegroundService` 持续保活。
2. 在 **设置** → **权限与运行** 中将 **电池优化** 设为 **无限制**。
3. 小米 / 澎湃 OS 建议在应用详情中同步开启 **自启动** 与 **后台弹出界面**，确保后台调用 `app(action="open")` 可顺利拉起目标应用。

## 3. 电脑端 Agent 连不上 `http://<手机IP>:18080/mcp`

1. 确认手机与电脑处于同一局域网（Wi-Fi 未开启 AP 隔离）。
2. 确认 Manoe 顶部状态为 **● MCP :18080**，且 **设置** → **服务与网络** 中监听范围为 `0.0.0.0（本机 + 局域网）`。
3. 在电脑终端测试连通性：
   ```bash
   curl http://<手机IP>:18080/health
   ```
   正常应返回 `{"ok":true,"server":"manoe-standalone","version":"0.8.0","accessibility_ready":true,...}`。

## 4. 如何在不同网络 / 跨公网下安全远程接入？（Tailscale 指南）

为了保持 Manoe **~2.4 MB 零依赖**的轻量体积，我们不将 VPN 打进 APK，推荐使用官方 **Tailscale** 实现点对点加密远程访问：
1. 在手机和电脑/服务器上安装官方 [Tailscale](https://tailscale.com/) App 并登录同一账号。
2. 确认 Manoe **设置** 中监听范围为 `0.0.0.0`，并在 **连接** 页启动 MCP 服务。
3. 在手机 Tailscale 中查看设备的内网 IP（如 `100.88.12.34`），在电脑端 MCP 配置中直接填写：
   ```json
   {
     "url": "http://100.88.12.34:18080/mcp",
     "headers": {
       "Authorization": "Bearer <Manoe 内复制的 Token>"
     }
   }
   ```
4. 可先运行 `curl http://100.88.12.34:18080/health` 验证连通性；全程走 WireGuard 加密，无需路由器端口映射或暴露公网 IP。

## 5. `input_text` 在某些 WebView、游戏或金融 App 输入框无效

Manoe 的 `input_text` 基于 Android 原生无障碍 `ACTION_SET_TEXT` 实现，不依赖第三方输入法或 ADB：
- 在大多数原生 `EditText` 输入框中稳定可用（调用前请确保已点击输入框获得焦点）。
- 在部分**复杂 WebView 编辑器、纯画布游戏输入框或银行/支付自定义安全键盘**下，目标控件可能拒绝或忽略 `ACTION_SET_TEXT`（密码框也会被安全策略主动拦截返回 `sensitive_field`）。
- 遇到此类受限输入框时，请由用户手动完成输入，或通过界面点击候选词/快捷按钮绕过。

## 6. 遇到 `protected_screen` / `protected_package` / `screen_locked`

这是手机端安全策略的正常拦截：
- 若为 `screen_locked`，请先解锁手机屏幕；
- `balanced` 默认允许读取桌面和通知栏。大面积遮挡可能触发 `window_overlap`，内置 AI 可请求本机审查普通窗口。外部 MCP 用户需手动处理遮挡后重试。
- 注意 **Manoe 自身界面始终受保护**：`balanced` 禁止对 Manoe 界面任何读取或操作；`full-access` 仅放行主界面截屏，仍禁止点击或读取 Manoe 的设置与密钥弹窗。任务开始时请先调用 `key(key="home")` 或 `app(action="open", ...)` 离开 Manoe 页面。

## 7. 内置 AI 任务提示接口错误或无法看图

1. 检查首页 **任务** → **模型配置** 中的 Base URL 是否以 `http://` 或 `https://` 开头（例如 `https://api.openai.com/v1`，程序会自动补全 `/chat/completions`，并自动兼容支持或不支持 SSE 流式的服务）。
2. 若使用纯文本大模型（不支持 `image_url` 多模态消息），请取消勾选 **启用多模态视觉**，内置执行器将仅使用 `ui_tree(compact=true)` 与 `find` 完成操作。
