# Android Agent 模式（HTTPS 仅应用接入）

DroidBox Agent 是独立于离线 IME 的可选 Android 应用（`io.droidbox.agent`，最低 Android 11 / API 30，目标 API 35）。它通过**用户手动开启的无障碍服务**与 Core 建立出站 HTTPS 长轮询连接，**无需 ADB、无需设备端监听端口、不自动拉起、不开机自启**。可单独运行（`DROIDBOX_NO_ADB=1`），也可跨设备与 ADB/Redroid/USB 并存。

> [!WARNING]
> **安全与范围说明**：
> - 仅在**受信任局域网**启用 Agent 模式，切勿直接暴露到公网。
> - 配对不会自动授权控制；每次共享都需在手机端手动点击**开始远程会话**，通知栏常驻**立即停止**。
> - Agent 会将当前屏幕/界面内容发送到已配对 Core（Core 可能缓存或记录）；开启会话前请关闭隐私应用。
> - 在 Android 15 Redroid 实测中，经测试专用隧道验证了应用端 TLS 配对、会话、点按、停止与撤销流程，直接容器到宿主机桥接未通；实际局域网部署直接通过受信任局域网 HTTPS 通信，无需隧道。当前构建使用测试签名，切勿用于生产分发。

## 快速开始（最短路径：一键启动 + 网页扫码）

源码目录下**无需额外必填配置**（需 Docker Compose `>= 2.24.4`）：

```bash
# 1. 启动 Agent TLS Core + 操作员认证 Web（多网卡时指定 --ip <私有局域网IPv4>）
./droidbox up

# 2. 在本机交互终端查看当前 Web 密码（用户名 operator）
./droidbox login
```

1. **网页出码**：打开 `http://127.0.0.1:8080` 登录，点击 **添加设备** 展示一次性二维码（**120 秒过期**，可点击 **刷新二维码** 或 **复制链接**，关闭弹窗/离开页面自动作废；若同时启用 ADB 会另显示 **添加 ADB** 按钮）。
2. **手机配对**：打开已安装的 **DroidBox Agent**（构建见下方第 1 节），任选以下入口之一：
   - **扫码配对**：使用设备本地相机离线解码（ZXing Core 3.5.4，无需网络/Google 服务）；无相机或拒绝权限时自动回退到手动输入；
   - **粘贴配对链接**：直接读取剪贴板中的 `droidbox://pair?...` 或手动粘贴；
   - **深链拉起**：在受信任环境中点击 `droidbox://pair?url=...&pin=...&code=...` 链接。
3. **核对确认**：无论哪种入口都会弹出确认框，核对服务器地址与完整叶证书 SHA-256 指纹后点击 **确认配对**。配对后设备仍为**离线未共享**状态，网页自动提示配对成功。
4. **授权、开始与撤销**：在手机手动开启无障碍服务与会话通知 -> 点击 **开始远程会话**（确认共享弹窗；通知栏常驻 **立即停止**，随时可停且不会静默重连）。需要撤销时，可在网页设备行点击 **解除配对**（立即结束会话并失效凭据），或在手机端点击 **解除配对**。

> `./droidbox` 仅支持私有局域网 IPv4（自动发现单网卡或通过 `--ip` 指定），无 `compose.override.yaml` 且未配置 `ADB_ADDRESSES` / `DROIDBOX_NO_ADB` 时自动启用 `DROIDBOX_NO_ADB=1` 与 `DROIDBOX_MCP_GATEWAY=auto`，并在校验端口与私有 Unix 套接字配置后才启动。支持 `up`、`restart`、`stop`、`login` 与 `--dry-run`。

### 更换局域网 IP

启动及生成配对链接前会校验证书有效期、私钥和 SAN。IP 地址必须匹配证书的 IP SAN，主机名必须匹配 DNS SAN。地址不匹配时不会覆盖原证书或签发新二维码。优先恢复原地址，或使用证书已覆盖的稳定主机名。若设置过 `DROIDBOX_AGENT_ORIGIN` 和 `DROIDBOX_AGENT_BIND`，请同步核对环境变量及 `.env`。

如确定要更换自动生成的证书，在项目根目录执行以下操作。备份目录必须保密，若无法访问密钥请使用有权限的主机账户。请勿删除整个数据目录或 `devices.sqlite3`。

```bash
./droidbox stop
backup=$(mktemp -d ./data/core/tls-backup.XXXXXXXX) &&
  mv ./data/core/agent.crt ./data/core/agent.key "$backup/"
./droidbox up --ip <新局域网IPv4>
```

自定义证书请另行备份并配置覆盖新地址的证书与私钥，随后重启 Core。更换证书会改变指纹。请在 Web 解除旧配对，再从手机扫描新二维码，核对地址和指纹。MCP 令牌和其他配置不需要重置。若需回滚，停止服务，另行备份新证书与私钥，恢复原文件及原地址后再启动。

## 1. 构建与安装 Agent APK

在 Linux 主机仓库根目录运行（需 JDK 21、Bash、`curl`、`unzip`、`sha256sum`、`python3`；ARM64 另需原生 `aapt2` 位于 `/usr/lib/android-sdk/build-tools/debian/aapt2` 或通过 `AAPT2` 指定）：

```bash
bash agent/build.sh
```

- 构建脚本校验 `ime/toolchain.lock` 与 `agent/zxing.lock`（内置 Apache-2.0 许可的 ZXing Core 3.5.4 离线二维码解码）并运行 JVM 单测，产物为 `agent/build/droidbox-agent-test.apk`（`0.2.0`，`versionCode=2`，CI 的 `android-agent` 任务也会上传产物 `droidbox-agent-test`）。
- 本地测试密钥生成在 `${XDG_CACHE_HOME:-$HOME/.cache}/droidbox-ime/agent-test.p12`（公开测试口令），CI 使用临时密钥签名。不同签名密钥无法覆盖升级，换包前请先卸载手机上旧版 `io.droidbox.agent`。
- 将 APK 手动安装到目标 Android 手机（DroidBox 不会自动安装或自动授权）。

## 2. 服务端快速开始

Compose 模式需 Docker Compose **2.24.4 及以上**（支持 `compose.agent.yaml` 的 `ports: !override`）。

### 方式 A：纯 Agent 独立模式（不启动 ADB）

在 `.env` 中配置：

```dotenv
# 仅禁用当前 Core 实例的 ADB 守护与发现（不会停止其他主机或容器中仍在运行的 ADB 服务）
DROIDBOX_NO_ADB=1
DROIDBOX_AGENT_ORIGIN=https://<服务器局域网IP>:8000
DROIDBOX_AGENT_BIND=<服务器局域网IP>
# 宿主机访问 Docker 内 Core 的 HTTPS MCP 时设置 auto（单 IPv4 默认路由）或容器内观测到的网关 IP
DROIDBOX_MCP_GATEWAY=auto
```

启动 Core：

```bash
# 预构建镜像
docker compose -f compose.yaml -f compose.agent.yaml up -d

# 本地源码构建
docker compose -f compose.yaml -f compose.build.yaml -f compose.agent.yaml up --build -d
```

### 方式 B：与 ADB 并存

保持 `DROIDBOX_NO_ADB=0`（默认），将 `compose.agent.yaml` 与设备覆盖文件一起加载（显式 `-f` 需追加 `-f compose.override.yaml`）：

```bash
docker compose -f compose.yaml -f compose.agent.yaml -f compose.override.yaml up -d
```

- **跨设备并存与同设备切换限制**：ADB 与 Agent 模式可在**不同设备**间并存（ADB ID 为 32 位十六进制，Agent ID 为 `agent_<32位十六进制>`；**除 `device_list` 外，所有 MCP 调用必须显式传入 `device_id`**，且 Agent 不会自动回退到 ADB）。但在**同一台 Android 设备**上，活跃的 UIAutomator2 UI Automation（`com.github.uiautomator2.Console`）会抑制系统绑定 Agent 无障碍服务，即使系统设置中该开关仍显示已开启。
- **同一设备从 ADB 切到 Agent 的步骤**：
  1. 先停止该设备上待处理或进行中的 Agent 会话；
  2. 将该设备从旧的自动 ADB 任务/Core 断开并排除（如移出 `ADB_ADDRESSES`、停用设备或停止外部 ADB 服务），避免自动发现或探测重新拉起 UIAutomator2；注意 `DROIDBOX_NO_ADB=1` 仅作用于当前 Core，无法阻止其他位置运行的 ADB；
  3. 确保 UIAutomator2 的 UI Automation（`com.github.uiautomator2.Console`）已停止后再打开 DroidBox Agent（必要时正常重启设备）；
  4. 仅通过正常系统设置界面手动核对或重新开启无障碍与通知权限，**不要使用 shell 强行授权或随意杀进程**。

### 可选 Web 控制台

在上述启动命令的 `up` 前加入 `--profile web`。后续命令沿用相同的项目名和 `-f` 文件列表。以下示例使用预构建镜像。

```sh
docker compose -f compose.yaml -f compose.agent.yaml --profile web up -d
docker compose -f compose.yaml -f compose.agent.yaml --profile web exec web cat /tmp/droidbox-web-password
```

在本机访问 `http://127.0.0.1:8080`（可调整 `WEB_PORT`），用户名为 `operator`。密码仅供 Web 使用，每次 Web 进程启动时重新生成，请勿记录或分享。远程访问须通过可信 HTTPS 代理，保留 Authorization、Host 和 WebSocket 升级头，并设置 `WEB_ORIGIN`。关闭已启动的 Web 请执行同一组参数的 `stop web`。

Agent Compose 仅通过私有卷中的 Unix 套接字连接管理 API，Web 以只读方式挂载该卷。Core 不监听 TCP 9000。未启用 Web 时不发布 8080。原生 Agent 模式管理 API 仍在 `127.0.0.1:9000`。默认 ADB Compose 继续使用内部 `core:9000` 和 `core:5037`，不启用上述 Web 密码。

### 原生运行（不经 Docker）

```bash
DROIDBOX_DATA=/path/to/data \
DROIDBOX_NO_ADB=1 \
DROIDBOX_AGENT_ORIGIN=https://<服务器局域网IP>:8000 \
DROIDBOX_AGENT_LISTEN=<服务器局域网IP> \
uv run --directory backend --locked python app.py
```

## 3. TLS 证书、配对与 MCP 令牌

### TLS 证书

- **默认自签证书**：首次启动或执行 `pair` 时，Core 在数据目录生成 365 天有效期的 EC P-256 证书 `./data/core/agent.crt` 与私钥 `./data/core/agent.key`（权限 `0600`），SAN 同时包含 `DROIDBOX_AGENT_ORIGIN` 的主机名/IP、`127.0.0.1` 与 `localhost`。
- **自定义证书**：将匹配的 PEM 证书与私钥放入 Core 数据目录（容器内路径 `/data/...`），并在 `.env` 中同时设置 `DROIDBOX_TLS_CERT` 与 `DROIDBOX_TLS_KEY`。更换证书会改变叶证书指纹，已配对手机需重新配对。

### 手动 CLI 生成配对链接（无 Web 时）

若未启用 Web 控制台，可直接在主机生成一次性 120 秒配对链接：

```bash
# Docker 模式（原生模式在 backend/ 下用相同 DROIDBOX_DATA 与 DROIDBOX_AGENT_ORIGIN 运行）
docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli pair
```

1. 命令输出一条 **2 分钟内有效、单次使用**的 `droidbox://pair?url=...&pin=...&code=...` 链接。**切勿转发、截图或写入日志**。
2. 在手机 **DroidBox Agent** 中点击 **粘贴配对链接**（或通过受信任应用打开深链），通过可信渠道逐字核对 `https://...` 地址与完整 64 位叶证书 DER SHA-256 指纹，确认设备名称后点击 **确认配对**。配对后设备仍处于**已配对 · 未共享**（离线）状态。

### 签发 MCP Bearer 令牌并接入本地 MCP

启用 Agent 模式后，MCP 端点升级为 **HTTPS + Bearer 认证**，且与设备令牌完全隔离（不可互换）：

```bash
docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli mcp-token
```

本机 MCP 客户端连接 `https://127.0.0.1:${MCP_PORT:-8000}/mcp` 时需同时满足：
- 信任 Core 的叶证书（`./data/core/agent.crt` 或自定义 CA）；
- 请求头携带 `Authorization: Bearer <mcp-token>`；
- `Host` 为回环地址（`127.0.0.1`/`localhost`/`[::1]`），来源地址为本机回环或已配置的 `DROIDBOX_MCP_GATEWAY`（忽略代理转发头）；POST 请求体上限 `1 MiB`。

## 4. 权限、启动、停止与撤销

1. **手动授权**：在手机 Agent 首页点击**前往系统开启无障碍服务**与**开启会话通知**完成系统授权（按系统限制手动允许，应用绝不自动提权）。
2. **显式开始**：点击**开始远程会话** -> 核对共享范围弹窗 -> 点击**开始并返回上一屏**。状态栏会显示常驻通知并附带**立即停止**按钮。
3. **随时停止**：点击通知栏或应用内的**立即停止**可立即中断会话（离线同样生效）；锁屏、关闭无障碍或通知、断网或进程重启也会终止会话，**不会静默重连**，下次需再次手动开始。
4. **撤销配对**：
   - 网页端：在设备行点击 **解除配对** 并确认（立即停止在线会话并删除凭据）。
   - 手机端：停止会话后点击 **解除配对**（删除本机凭据并通知 Core）。
   - 主机 CLI（无 Web 或手机离线时）：
     ```bash
     docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli revoke "$AGENT_DEVICE_ID"
     ```

## 5. 功能对比：Agent 模式 vs 可选 ADB 模式

| 能力 | Agent（Android 14+） | Agent（Android 11–13） | 可选 ADB 模式 |
| --- | --- | --- | --- |
| 设备信息 / 屏幕尺寸 / 当前应用 | 支持（`info`） | 支持（`info`） | 支持 |
| 截屏 PNG（原生分辨率） | 支持（遵守安全窗口） | 支持（遵守安全窗口） | 支持 |
| 可启动应用列表与打开 | `list`/`info`/`current`/`open` | `list`/`info`/`current` | 全部 `app` 动作（含 `running`/`stop`/`restart`/`install` 及中文化目录） |
| UI 树、`find`、`wait_for`、`include_ui`、`annotate` | 支持（密码/敏感页整体拒传） | 不支持 | 支持 |
| 点击、滑动（无拖拽）、系统键（5 键） | `tap`/`swipe`（强绑定前台与几何）；`key` 仅 `home`/`back`/`recent`/`notifications`/`quick_settings` | 不支持 | 全部手势（含 `drag`）、任意键名/键码 |
| 文本输入（`input_text`） | `ACTION_SET_TEXT`（仅 `method="auto"`、`editor_action="none"`，返回 `accepted`） | 不支持 | 校验剪贴板粘贴 + 可选 DroidBox IME（含 `editor_action` 与回读验证） |
| 浏览器实时投屏 / 人工接管 / `Download` 文件传输 | 不支持 | 不支持 | 支持（Web scrcpy 投屏、租约接管、8 MiB 文件收发） |
| USB 真机 / Redroid 容器 / Web TCP 管理 | 不适用 | 不适用 | 支持 |

**为什么保留可选 ADB**：如果你需要浏览器实时投屏与接管、文件收发、拖拽、任意按键、强制停止/重启/白名单安装 APK、经回读验证的剪贴板/IME 输入或 Redroid 容器自动化，请使用 ADB 模式（或与 Agent 并存）。

## 6. 局域网安全部署与故障排查

| 现象 / 错误 | 常见原因 | 处理方式 |
| --- | --- | --- |
| `docker compose` 报错或拒绝 `ports: !override` | Docker Compose 版本低于 `2.24.4`，或未设置 `DROIDBOX_AGENT_ORIGIN` / `DROIDBOX_AGENT_BIND` | 升级 Compose ≥ `2.24.4`，并在 `.env` 中设置具体局域网 IP（勿填通配地址） |
| 手机配对提示链接无效、证书不匹配或拒绝连接 | 使用了 `http://`、链接超过 2 分钟或已被消费、证书 SAN 与 `DROIDBOX_AGENT_ORIGIN` 不一致、或更换证书后未重新配对 | 重新运行 `agent_cli pair` 生成新链接；确认手机与服务器在同一局域网且无重定向/代理改写 |
| 宿主机访问 `https://127.0.0.1:8000/mcp` 返回 `404` 或 `401` | Docker 桥接源 IP 未放行（未设 `DROIDBOX_MCP_GATEWAY`）、`Host` 非回环、或未携带最新 `mcp-token` | 在 `.env` 设置 `DROIDBOX_MCP_GATEWAY=auto`（或容器内实际观测到的网关 IP），用 `agent_cli mcp-token` 生成令牌并以 `Authorization: Bearer <token>` 请求 |
| `explicit device_id required` | Agent 模式下未传 `device_id` | 先调用 `device_list`，再对所有其他工具显式传入 `device_id` |
| `protected_screen`（`403`） | 手机处于锁屏、系统设置、权限/安装弹窗、密码框、重叠窗口或 Agent 自身界面 | 退出敏感/受保护页面后重试（客户端与服务端双重拦截，不可绕过） |
| `display_changed`（`409`） / `image_size_mismatch`（`422`） | 验证与派发间切换了前台应用、屏幕方向或分辨率 | 重新截屏或刷新状态后再执行动作 |
| `unsupported_agent_capability`（`422`） | 设备为 Android 11–13（仅支持查看）、未授权对应能力，或调用了仅限 ADB 的功能（如 `drag`、非 5 键、`input_text(method="ime"/"clipboard")`、`stop`/`install`、Web 投屏/文件） | 检查 `device_list` 中的 `capabilities` 字段或改用 ADB 设备 |
| 系统设置里无障碍已开启，但 Agent 仍提示「前往系统开启无障碍服务」或无法绑定 | 同一设备上仍有活跃的 UIAutomator2 UI Automation（`com.github.uiautomator2.Console`）抑制了无障碍服务绑定（即便当前 Core 设了 `DROIDBOX_NO_ADB=1`，其他主机/容器的 ADB 仍可能触发它） | 停止待处理 Agent 会话 -> 从所有自动 ADB 任务断开/排除该设备并确保 UI Automation 停止（必要时重启设备）-> 在系统设置 UI 中正常开启/切换无障碍服务；切勿使用 shell 授权或随意强杀进程 |
| `agent_offline` / `agent_disconnected_outcome_unknown`（`503`） | 手机端停止会话、锁屏、断网或超时超过 20 秒空闲上限 | 在手机端重新手动点击**开始远程会话**；收到 `outcome_unknown` 时先重新查屏，**切勿自动重试** |
