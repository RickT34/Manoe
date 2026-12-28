# Android Agent 模式与单端口反向代理

DroidBox Agent 是独立于离线 IME 的可选 Android 应用（`io.droidbox.agent`，`0.5.0` / `versionCode=7`，最低 Android 11 / API 30，目标 API 35）。它通过**用户手动开启的无障碍服务**向 Core 发起出站长轮询，**无需 ADB、无需设备端监听端口**，并支持在手机端本地配置 3 档安全策略（`strict`/`balanced`/`lab`）以及后台保活、自动重连与开机自启开关（均仅限手机端修改，禁止 MCP 远程变更）。可独立运行（`DROIDBOX_NO_ADB=1`），也可跨设备与 ADB/Redroid/USB 并存。

单端口架构下，所有入口共用同一个对外地址与端口（默认 `8080`，优先级 `DROIDBOX_PORT` > `MCP_PORT` > `WEB_PORT` > `8080`）：

- Web 控制台：`/ui/`（`/ui` 308 跳转至 `/ui/`，全部静态资源、`/ui/api/` 与 `/ui/stream/` WebSocket 保留 `/ui/` 前缀；需 `operator` HTTP Basic 登录）
- MCP 端点：`/mcp`（Agent 模式下需独立 Bearer 令牌，除 `device_list` 外须显式传 `device_id`）
- Agent 端点：`/agent/v1/`（使用独立设备令牌）

> [!WARNING]
> **安全、明文与实测说明**：
> - **直连局域网 HTTP 会明文传输登录密码、MCP Bearer 令牌、配对码、设备令牌与画面**，仅限隔离的可信局域网使用；需要传输加密或远端 WebCodecs 投屏时，请设置 `DROIDBOX_PUBLIC_URL=https://...` 并在自有反向代理终结 TLS。
> - 配对不会自动授权控制；每次共享均需在手机手动点击 **开始远程会话**，通知栏常驻 **立即停止**；开启会话前请关闭隐私应用。
> - 在 Android 15 Redroid 实测中，经测试专用隧道验证了应用端 TLS 配对、会话、点按、停止与撤销流程，直接容器到宿主机桥接未通；实际局域网部署直接通过可信局域网 HTTP 或自有反代 HTTPS 通信，无需隧道。当前构建使用测试签名，切勿用于生产分发。

## 1. 最短路径：一键启动（可信局域网 HTTP）

源码目录下**无需额外必填配置**（需 Docker Compose `>= 2.24.4`）：

```bash
# 1. 启动单端口 Core + Web（多网卡时指定 --ip <私有局域网IPv4>）
./droidbox up

# 2. 在本机交互终端查看当前 Web 密码（用户名 operator，每次重启 Web 重新生成）
./droidbox login
```

1. **网页出码**：打开启动器输出的地址（如 `http://<局域网IP>:8080/ui/`）登录，点击 **添加设备** 展示 **120 秒单次有效二维码**（可点击 **刷新二维码** 或 **复制链接**，关闭弹窗/离开页面自动作废；并存 ADB 时另显示 **添加 ADB**）。
2. **手机一次性配对**：安装并打开 **DroidBox Agent 0.5.0**（构建见第 4 节），任选以下入口：
   - **扫码配对**：设备本地离线解码（Camera2 + ZXing Core 3.5.4，无需网络/Google 服务）；无相机或拒权时回退手动粘贴；
   - **粘贴配对链接** 或在可信环境中打开 `droidbox://pair?url=...&code=...` 深链。
3. **核对并确认**：
   - 局域网 HTTP：核对地址、勾选 **我信任此局域网，并接受明文传输风险** 后点击 **允许 HTTP 配对**（未勾选前按钮禁用）。
   - 反代 HTTPS：核对域名后点击 **确认配对**（Android 按系统 CA 与主机名校验证书）。
   - 旧版固定证书 HTTPS：核对完整 64 位 SHA-256 指纹后点击 **确认配对**。
4. **一次性授权与日常会话**：首次配对后设备仍为离线未共享，在手机手动开启一次 **无障碍服务** 与 **会话通知** 即可。日常每次使用只需点 **开始远程会话**（自动退回上一屏；即使停留在 Agent 首页，Core 也可直接通过 `app(action="open")` 打开普通应用再继续操作；通知栏常驻 **立即停止**，锁屏/断网/撤权均会中止且不静默重连）。撤销可在网页设备行或手机端点击 **解除配对**。

> `./droidbox` 支持 `up`、`restart`、`stop`、`login` 与 `--dry-run`。无 `compose.override.yaml` 且未配置 `ADB_ADDRESSES`/`DROIDBOX_NO_ADB` 时自动启用 `DROIDBOX_NO_ADB=1`；设置 `DROIDBOX_PUBLIC_URL` 时默认绑定 `127.0.0.1` 私有上游。

## 2. 反向代理终结 TLS（推荐 HTTPS 与远端 WebCodecs）

远端浏览器在非回环 HTTP 页面下会禁用 WebCodecs H.264（ADB 投屏不可用），且 HTTP 为明文。推荐在自有 Nginx 等反向代理终结 TLS：

### 服务端配置（`.env`）

```dotenv
DROIDBOX_PORT=8080
DROIDBOX_PUBLIC_URL=https://desk.example.org
# 使用 ./droidbox up 时未设 DROIDBOX_AGENT_BIND 会自动绑定 127.0.0.1；
# 手动 docker compose 时可显式写 DROIDBOX_AGENT_BIND=127.0.0.1
DROIDBOX_AGENT_BIND=127.0.0.1
# 确保不残留旧版内置 TLS 变量或不一致的 WEB_ORIGIN
```

随后运行 `./droidbox up`（或 `docker compose -f compose.yaml -f compose.agent.yaml --profile web up -d`）。

### Nginx 反向代理示例（保留 `/ui`、`/mcp`、`/agent/v1/` 前缀）

**关键要求**：切勿剥离 `/ui` 或 `/agent/v1/` 前缀；必须原样透传 `Host`（须与 `DROIDBOX_PUBLIC_URL` 精确一致）、`Origin`、`Authorization` 与查询参数；Core 忽略 `X-Forwarded-Host`/`X-Forwarded-Proto`。仅需控制台时可只转发 `/ui` 与 `/ui/`，手机与 MCP 接入需保留各自路径。

```nginx
map $http_upgrade $connection_upgrade {
    default upgrade;
    ''      close;
}

server {
    listen 443 ssl http2;
    server_name desk.example.org;

    ssl_certificate     /etc/nginx/certs/desk.example.org.crt;
    ssl_certificate_key /etc/nginx/certs/desk.example.org.key;

    # 1) Web 控制台：精确保留 /ui 与 /ui/ 前缀（含 /ui/app.js、/ui/app.css、/ui/api/）
    location = /ui {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $http_host;
        proxy_set_header Origin $http_origin;
        proxy_set_header Authorization $http_authorization;
    }

    location ^~ /ui/stream/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $http_host;
        proxy_set_header Origin $http_origin;
        proxy_set_header Authorization $http_authorization;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $connection_upgrade;
        proxy_read_timeout 3600s;
    }

    location ^~ /ui/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        client_max_body_size 9m; # 覆盖 8 MiB 文件上传
        proxy_set_header Host $http_host;
        proxy_set_header Origin $http_origin;
        proxy_set_header Authorization $http_authorization;
    }

    # 2) MCP Streamable HTTP：关闭缓冲，保留路径
    location = /mcp {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        client_max_body_size 2m; # Core 上限 1 MiB
        proxy_buffering off;
        proxy_set_header Connection "";
        proxy_set_header Host $http_host;
        proxy_set_header Origin $http_origin;
        proxy_set_header Authorization $http_authorization;
        proxy_read_timeout 300s;
    }

    # 3) Android Agent v1：保留 /agent/v1/ 前缀，允许 12 MiB Base64 截图结果
    location ^~ /agent/v1/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        client_max_body_size 13m;
        proxy_set_header Host $http_host;
        proxy_set_header Origin $http_origin;
        proxy_set_header Authorization $http_authorization;
        proxy_read_timeout 30s; # 长轮询最长 12s
    }
}
```

> 若只给默认 ADB 模式（未启用 `compose.agent.yaml`）套反向代理，则在 `.env` 中设置 `WEB_ORIGIN=https://desk.example.org`（不要在 Agent 模式留存不一致的 `WEB_ORIGIN`）。

## 3. 端口迁移、旧版固定证书与 Android 升级影响

### 双端口迁移（`MCP_PORT=18000`、`WEB_PORT=10080`）

- 实际优先级：**`DROIDBOX_PORT` > `MCP_PORT` > `WEB_PORT` > `8080`**。
- 若旧 `.env` 同时有 `MCP_PORT=18000` 与 `WEB_PORT=10080` 且未设 `DROIDBOX_PORT`，系统取 **`18000`** 作为唯一对外端口，`WEB_PORT=10080` 被忽略；若仅剩 `WEB_PORT=10080`，启动会被拒绝，因为 **`10080` 是浏览器禁用端口**。
- 迁移做法：改设 `DROIDBOX_PORT=18000`（或 `8080` 等允许端口），删除 `MCP_PORT` 与 `WEB_PORT`，把浏览器与 MCP 地址分别更新为 `<origin>/ui/` 与 `<origin>/mcp`。

### Android Agent 0.5.0（`versionCode=7`）、SDK 30–33 限制与配对影响

- **明文与信任限制**：`0.3.0+` 的清单允许明文仅用于运行时选择的局域网地址；应用代码将 HTTP 严格限制为非 VPN Wi-Fi/以太网上的字面 RFC 1918 私有 IPv4（以及数字回环 `127.0.0.1`，代表手机自身），不走 DNS/代理、禁止重定向与协议降级。
- **Android 11–13（SDK 30–33）功能与限制**：自 `0.4.0` 起在 Android 11–13 开放与 Android 14+ 相同的全部 9 项受控能力（`info`、`tree`、`screenshot`、`apps`、`tap`、`swipe`、`input`、`key`、`open`），不再仅限只读。Android 14+ 使用按窗口安全截屏，Android 11–13 缺少按窗口安全截屏与 `isAccessibilityDataSensitive` 标记而改用全屏保护截屏；两条路径均会校验应用内区像素细节（纯色或空白界面可能被拦截），并配合单窗口/浮层校验与完整敏感词/密码树扫描；会话期间请勿打开敏感页面。上述 SDK 30–33 守卫逻辑目前经 JVM 与后端单元测试覆盖，仍待真机端到端验证。
- **版本兼容性**：旧版 `0.1.0`/`0.2.0` Agent 拒绝 `http://` 与无 `pin` 的 `https://` 链接；`0.3.0`/`0.3.1` 在 Android 11–13 上仅广播只读能力；`0.4.0` 首次在 Android 11–13 开放全部 9 项受控能力；`0.4.1` 增加了完整响应后连接复用与读超时隔离；建议升级至当前 `0.5.0`（`versionCode=7`，新增本地 3 档安全策略、权限与可用工具面板、自动重连与自启保活、细分错误诊断、2-RPC 快路径以及 `input_text` 焦点与空选区修复）。已有加密保存的固定证书凭据会继续按固定模式运行。
- **切换 Origin 或信任模式**：必须先在网页或手机端解除配对，再使用新链接重新配对。测试签名密钥不同（本地构建 vs CI）时须先卸载旧 `io.droidbox.agent` 再安装。

### 旧版内置固定证书模式（`DROIDBOX_AGENT_ORIGIN`）

直连固定证书时，对外端口必须与地址中的端口一致（HTTPS 未写端口时为 443）。旧地址若为 `https://192.168.1.10:8000`，请明确设置 `DROIDBOX_PORT=8000`。启动器和原生 Core 在旧模式下保留原来的隐式 8000。直接使用 Compose 时仍默认发布 8080，端口冲突会在启动时被拒绝。反向代理使用 `DROIDBOX_PUBLIC_URL`，其外部 HTTPS 端口可以与上游端口不同。

- 仅用于保留已配对的旧固定证书设备；不可与 `DROIDBOX_PUBLIC_URL` 同时设置；使用 HTTP 或反代 HTTPS 时须将 `DROIDBOX_AGENT_ORIGIN`、`DROIDBOX_TLS_CERT`、`DROIDBOX_TLS_KEY` 全部留空。
- **迁出旧版固定模式**：Core 会在数据库 `agent_tls` 检查是否仍有旧固定设备，存在时阻止直接切到 HTTP/反代模式（`Existing pinned devices`）。请先撤销所有旧固定设备，再移除上述三项变量并重启重新配对。

## 4. 构建 Agent APK、MCP 令牌与手动/并存运行

### 构建与安装 APK

在 Linux 仓库根目录运行（需 JDK 21、Bash、`curl`、`unzip`、`sha256sum`、`python3`；ARM64 另需原生 `aapt2` 位于 `/usr/lib/android-sdk/build-tools/debian/aapt2` 或设 `AAPT2`）：

```bash
bash agent/build.sh
```

- 校验 `ime/toolchain.lock` 与 `agent/zxing.lock` 并运行 JVM 单测，产出 `agent/build/droidbox-agent-test.apk`（`0.5.0`，`versionCode=7`；CI `android-agent` 任务上传同名产物）。手动安装到手机即可。

### 签发 MCP Bearer 令牌与手动 CLI

```bash
# 临时测试 MCP（10 分钟，仅一个名额，重新签发只替换上一个测试令牌）
docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli mcp-test-token

# 签发/轮换 MCP 主令牌，同时撤销测试令牌
docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli mcp-token

# 无 Web 时手动生成一次性 120 秒配对链接 / 撤销设备
docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli pair
docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli revoke "$AGENT_DEVICE_ID"
```

- 两种令牌均有完整 MCP 操作权限，仅在私密终端签发，避免写入日志。测试令牌到期后新请求返回 `401`。
- MCP 客户端访问 `<公开Origin>/mcp`（例如 `http://<局域网IP>:8080/mcp` 或 `https://desk.example.org/mcp`），携带 `Authorization: Bearer <mcp-token>` 且保持 `Host` 与公开 Origin 一致，POST 体上限 `1 MiB`；无需再配置旧版 `DROIDBOX_MCP_GATEWAY`。

### 跨设备与 ADB 并存及同设备切换限制

手动启动（纯 Agent 或加 `-f compose.override.yaml` 并存 ADB；如需 Web 追加 `--profile web`）：

```bash
docker compose -f compose.yaml -f compose.agent.yaml --profile web up -d
# 查看 Web 登录密码（用户名 operator）
docker compose -f compose.yaml -f compose.agent.yaml --profile web exec web cat /tmp/droidbox-web-password
```

- **跨设备并存**：ADB（32 位十六进制 ID）与 Agent（`agent_<32位十六进制>`）可在**不同设备**间并存；Agent 模式下除 `device_list` 外所有 MCP 调用须显式传 `device_id`，且不自动回退 ADB。
- **同一设备互斥与切换步骤**：在**同一台 Android 设备**上，活跃的 UIAutomator2 UI Automation（`com.github.uiautomator2.Console`）会抑制系统绑定 Agent 无障碍服务（即便系统设置开关显示已开）。切换步骤：
  1. 停止该设备上待处理或进行中的 Agent 会话；
  2. 将该设备从旧的自动 ADB 任务/Core 断开并排除（移出 `ADB_ADDRESSES`、停用设备或停止外部 ADB 服务），避免自动探测重新拉起 UIAutomator2；注意 `DROIDBOX_NO_ADB=1` 仅作用于当前 Core，无法阻止其他主机/容器的 ADB；
  3. 确保 `com.github.uiautomator2.Console` 已停止后再打开 DroidBox Agent（必要时正常重启设备）；
  4. 仅通过正常系统设置界面手动开启/切换无障碍与通知权限，**不要使用 shell 授权或随意杀进程**。

## 5. 能力、安全元数据与受限动作对比

### 安全元数据 vs 受限动作

- **安全元数据（始终允许，脱敏返回）**：`device_list`、`device_info`（返回宽高、方向、型号、SDK、`screenOn`）与 `app(action="list"/"info")`（仅非受保护的可启动应用）。当前台处于锁屏、系统设置、权限/密码/敏感页面或 Agent 首页时，`device_info` 会将 `package` 与 `activity` 脱敏为空字符串（`foregroundProtected: true`），不泄露受保护界面名称。
- **受限动作（受保护前台拒绝）**：`screenshot`、`ui_tree`/`find`/`wait_for`、`click`、`swipe`、`input_text`、`key` 仅允许在解锁且非受保护的普通应用前台执行，否则返回 `protected_screen`（`403`）。仅当解锁且停留在 Agent 首页（`canOpenFromDashboard: true`）时，允许直接调用 `app(action="open")` 打开普通应用。

### Agent 模式（Android 11–15 / API 30+） vs 可选 ADB 模式

| 能力 | Agent（Android 11–15，`0.5.0`） | 可选 ADB 模式 |
| --- | --- | --- |
| 安全元数据（设备信息 / 屏幕尺寸 / 非受保护可启动应用） | 支持（`info`/`apps`；受保护前台自动脱敏 `package`/`activity`） | 支持 |
| 截屏 PNG（原生分辨率） | 支持（遵守安全窗口；单次截图预算 `25s`，`observe` 为 `25s + wait_ms`；两条截屏路径均检查应用内区像素细节，纯色/黑屏页可能被拒） | 支持（单次 `10s`，`observe` 为 `10s + wait_ms`） |
| 打开与管理应用 | `list`/`info`/`current`/`open`（Agent 首页可直接 `open` 普通应用） | 全部 `app` 动作（含 `running`/`stop`/`restart`/`install` 及中文化目录） |
| UI 树、`find`、`wait_for`、`include_ui`、`annotate` | 支持（密码/敏感页整体拒传；SDK 30–33 无法核验系统窗口保护标记） | 支持 |
| 点击、滑动（无拖拽）、系统键（5 键） | `tap`/`swipe`（强绑定前台与几何）；`key` 仅 `home`/`back`/`recent`/`notifications`/`quick_settings` | 全部手势（含 `drag`）、任意键名/键码 |
| 文本输入（`input_text`） | `ACTION_SET_TEXT`（仅 `method="auto"`、`editor_action="none"`，返回 `accepted`） | 校验剪贴板粘贴 + 可选 DroidBox IME（含 `editor_action` 与回读验证） |
| 浏览器实时投屏 / 人工接管 / `Download` 文件传输 | 不支持 | 支持（Web scrcpy 投屏、租约接管、8 MiB 文件收发） |
| USB 真机 / Redroid 容器 / Web TCP 管理 | 不适用 | 支持 |

## 6. 故障排查

| 现象 / 错误 | 常见原因 | 处理方式 |
| --- | --- | --- |
| `Invalid or browser-blocked port` | `DROIDBOX_PORT`（或回退的 `WEB_PORT=10080`）命中浏览器禁用端口 | 设置 `DROIDBOX_PORT=8080` 或 `18000` 等允许端口，删除旧 `WEB_PORT=10080` |
| `Remove stale WEB_ORIGIN` / `Choose DROIDBOX_PUBLIC_URL or legacy DROIDBOX_AGENT_ORIGIN` / `Existing pinned devices` | 混用了 `DROIDBOX_PUBLIC_URL` 与旧 `DROIDBOX_AGENT_ORIGIN`/`TLS` 变量、残留不一致的 `WEB_ORIGIN`，或未撤销旧固定设备就切换模式 | 按目标模式清理冲突变量；迁出旧版固定 TLS 前先撤销全部旧设备 |
| 反向代理后 `/ui/`、`/mcp` 或 `/agent/v1/` 返回 `404` / `403` / 投屏断开 | 代理剥离了 `/ui` 或 `/agent/v1/` 前缀、未透传与 `DROIDBOX_PUBLIC_URL` 一致的 `Host`/`Origin`/`Authorization`，或未给 `/ui/stream/` 转发 WebSocket Upgrade | 对照第 2 节 Nginx 示例保留完整路径与请求头，`/mcp` 关闭 `proxy_buffering` |
| 局域网 HTTP 打开 ADB 投屏失败 | 浏览器在非回环 HTTP 页面禁用 WebCodecs H.264 | 改在本机 `127.0.0.1` 访问，或通过反代 HTTPS（`DROIDBOX_PUBLIC_URL`）访问 |
| 手机扫码提示「无效的配对码」或拒绝连接 | 旧版 Agent（`0.1.0`/`0.2.0`）不识别新链接、链接超 120 秒/已消费、或非私有局域网 IPv4/开启了 VPN | 升级 Agent 至 `0.5.0`，刷新二维码；局域网 HTTP 须在同一非 VPN 私有局域网 |
| `explicit device_id required` / `protected_screen`（`403`） / `display_changed`（`409`） / `unsupported_agent_capability`（`422`） | 未显式传 `device_id`、处于锁屏/设置/权限/密码/Agent 界面（或命中安全保护/纯色空白页面）、验证与派发间切换应用或方向，或调用了 ADB 专属能力 | 显式传 `device_id`；退出受保护界面（停留在 Agent 首页可直接调用 `app(action="open")` 打开普通应用）；重截屏后再操作；核对 `capabilities` |
| 系统设置里无障碍已开启，但 Agent 仍提示未连接 | 同一设备上活跃的 UIAutomator2（`com.github.uiautomator2.Console`）抑制了无障碍绑定（可能由其他主机/容器的 ADB 拉起） | 按第 4 节同设备切换步骤停止 Agent、断开自动 ADB、待 UI Automation 停止后用系统设置 UI 重新开启；勿用 shell 授权或杀进程 |
| `agent_timeout`（`504`） | 只读请求（`info`/`tree`/`screenshot`/`apps`；截图预算 `25s`，`observe` 为 `25s + wait_ms`）超出调用方超时 | **只读超时不会直接断开当前会话**（Core 在同会话内一次确认 `200 {}` 并丢弃迟到结果，继续后续轮询）；可稍后重查或检查手机状态与网络，无需立即重开会话 |
| `agent_offline` / `agent_disconnected_outcome_unknown`（`503`） | 手机端停止会话、锁屏、断网、会话空闲超 20 秒，或**已下发变更操作**（`tap`/`swipe`/`input`/`key`/`open`）结果不确定时超时/断连（Core 主动关闭会话且不重放） | 在手机端重新手动点击 **开始远程会话**；收到 `outcome_unknown` 须先查屏，**切勿自动重试原变更** |
