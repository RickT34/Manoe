# 内部架构与超时

## 整体架构

```text
                                   ┌───────────────────────────────────────────┐
Browser ──/ui/ (HTTP/WS)──────────►│ core 容器（单一对外端口 DROIDBOX_PORT:8000）│
Agent (MCP) ──/mcp────────────────►│  router.py: /ui/ ──► web (127.0.0.1:8080) │
Phone Agent ──/agent/v1/──────────►│  Core (SQLite + Lane FIFO + AgentHub)     │
                                   │    ├─► 独立子进程 Worker (每 ADB 设备 1 个)│
                                   │    └─► 内部管理(127.0.0.1:9000 / core.sock)│
                                   │  共享 adb server (127.0.0.1:5037) ──► 设备 │
                                   └───────────────────────────────────────────┘
```

### Core（`backend/`）

- **单端口前缀路由（`router.py`、`public.py`、`app.py`）**：对外仅发布一个端口（容器 `:8000`，宿主机按 `DROIDBOX_PORT` > `MCP_PORT` > `WEB_PORT` > `8080` 解析并拒绝浏览器禁用端口如 `10080`）。`router.py` 直接处理 `/mcp` 与 `/agent/v1/`，并将 `/ui`（308 跳转 `/ui/`）与 `/ui/*`（静态资源、`/ui/api/`、`/ui/stream/` WebSocket）按精确 `Host` 校验转发到同命名空间的 `web`（`127.0.0.1:8080`）；Web 代理读超时 `45s`、上传上限 `8 MiB`。
- **单共享 ADB 服务**：`start.sh` 在 `DROIDBOX_NO_ADB!=1` 时启动 `adb -a -P 5037 nodaemon server`，供 Core 发现、Worker 执行与 Web 投屏共同复用（`web` 通过 `network_mode: service:core` 走 `127.0.0.1:5037`），避免多 ADB 服务互相抢占设备。
- **内部管理接口**：默认 ADB 模式监听 `127.0.0.1:9000`；Agent Compose 模式通过 `web-api` 私有卷的 Unix 套接字 `/run/droidbox/core.sock` 通信，不监听 TCP 9000。
- **设备标识与持久化（`registry.py`、`adb.py`）**：
  - `Core.monitor()` 每 2 秒轮询 `adb devices -l` 并读取 `getprop`。
  - 真实物理设备若具备有效硬件序列号（`ro.boot.serialno` / `ro.serialno`），USB 与 TCP 通道会合并到同一个稳定 `device_id`，并在重新验证通过前保持离线保护，防止错误绑定。
  - 模拟器与 Redroid（`ro.kernel.qemu=1` 或机型包含 `redroid`/`generic`/`ranchu`/`goldfish`/`emulator`）不合并硬件号，按规范化后的传输地址（如 `redroid:5555`）绑定。
- **传输 ID 绑定（`adb.py`、`core.py`、`worker.py`）**：
  - Core 为每台在线设备提取并校验 `adb devices -l` 中的数字 `transport_id`，所有 `adb` 子进程、Worker（`PinnedDevice`）与 Web 投屏均显式绑定到该 `transport_id`（禁止按 `serial` 静默重连或回退默认设备）；传输变更会立即使旧通道失效。
- **每设备 FIFO、一次性 Worker、UI/应用目录与快照缓存（`execution.py`、`worker.py`、`snapshots.py`、`vision.py`、`ui.py`、`apps.py`）**：
  - 每个逻辑设备对应一个 `Lane`，串行排队（FIFO）并独占一个隔离 Python 子进程（通过 `socketpair` 通信）。
  - Worker 内封装 `SingleCallDevice`，关闭 `uiautomator2` 断线自动重试同一 RPC 的行为，避免点击或输入被重复执行。
  - **脱敏 UI 树与选择器（`ui.py`）**：使用 `lxml`（禁用 DTD 与网络实体解析）解析 UI 树，自动清除所有 `password="true"` 节点及子节点文本/描述/提示；支撑 `ui_tree(compact=true)`、`find`、`wait_for`、`scroll_to`、`click(selector/xpath)` 与 `include_ui`（同时用纯黑矩形遮挡图像中的密码框，边界异常则拒绝返回）。
  - **应用目录与本地 APK 审批安装（`apps.py`）**：每个 Worker 维护按 Android 用户隔离、TTL `30s` 的应用目录缓存，通过临时推送 `/app/droidbox-ime.apk` 并调用 `app_process ... io.droidbox.ime.AppCatalog` 读取默认与简体中文标签（无需安装 IME）；`app(action="install")` 仅接受 `DROIDBOX_INSTALL_APKS` 中声明精确 SHA-256 且位于 `/opt/droidbox/apks/<package>.apk` 的常规文件（`O_NOFOLLOW`、≤ 256 MiB、`aapt dump badging` 校验包名、`pm install -R` 拒绝覆盖）。
  - **快照缓存（`snapshots.py`、`vision.py`）**：每个 Worker 维护独立的内存快照缓存 `Snapshots`（最多 4 张、总像素 ≤ 32M、单帧 ≤ 16MP、TTL `120s`，绝不跨设备或跨传输共享）：`screenshot` 支持 `low/standard/high/original` 画质、`T/V/R` 目标标注、父快照 `region` 裁剪与 `include_ui`；基于 `snapshot_id` 的 `click`/`swipe` 执行前按目标类型校验（默认必查包名/方向/分辨率/过期，`T*` 查控件签名与边界，`V*` 查局部像素，原始坐标允许像素变化；显式传 `strict_snapshot=true` 追加全屏与触点/路径像素校验）；任一变更操作入执行（含 `app` 的 `open`/`stop`/`restart`/`install`）或 `_revision` 变化/Worker 退出即清空缓存。
  - **动作后延迟观察**：`observe`（`"screenshot"` / `"annotated"`，可选 `include_ui=true`）在原动作完成且 IME/剪贴板恢复后，按 `wait_ms`（`0..2000ms`）单次固定等待后采集 1 帧截图（总预算：ADB 为 `10s + wait_ms`，Agent 为 `25s + wait_ms`；不做自动稳态轮询，无 `settled` 字段）；观察失败仅返回 `action_completed: true` 与 `observation_error`，绝不回滚或重试动作。
  - ADB 设备出现任意超时、取消或非预期异常时会立即 `kill` 并回收 Worker，向调用方返回 `504`/`502`（`outcome unknown`）。
- **可选 DroidBox IME v0.2.0 生命周期与打包（`ime/`、`backend/droidbox/ime.py`、`backend/Dockerfile`）**：
  - **构建与打包**：`compose.build.yaml` 与 `.github/workflows/ci.yaml` 以仓库根目录为上下文构建 `backend/Dockerfile`（由 `backend/Dockerfile.dockerignore` 过滤，运行阶段安装 `adb` 与 `aapt`）；`keyboard` 构建阶段运行 `ime/build.sh`（校验 `ime/toolchain.lock`、执行 JVM 单测 `ime/test/Tests.kt`、编译 DEX、4 字节对齐），在 `tmpfs` 中生成一次性 RSA-2048 测试密钥签名（不写入镜像），产出 `/app/droidbox-ime.apk`（包名 `io.droidbox.ime`，组件 `.DroidBoxIme`，`versionCode=2`，无键盘 UI，同时内含 `AppCatalog` 辅助类；Provider 仅允许具备 `DUMP` 权限的 shell/root 调用）。
  - **受控切换、编辑器动作与恢复**：仅当目标精确命中 `DROIDBOX_IME_TARGETS` 时，Lane 在入队后按当前 `transport_id` 校验焦点编辑器、`install -R`（拒绝覆盖）并核对设备端 APK SHA-256 与 `versionCode:2`，临时切换为 DroidBox IME 并执行单次 `content call`（支持在写入验证通过后附带显式 `editor_action`），最后在 `finally`（及 `Core.close()`）通过原 `transport_id` 切回并停用；若恢复未完成则置 `restore_pending` 阻断后续请求。若传输已更换，需在设备上手动恢复原输入法后由管理员调用内部管理口 `POST /devices/{id}/recover-ime`（传当前 `transport_id`）只读核验解阻。测试签名仅限测试环境。

- **可选 Android Agent 传输（`agent/`、`backend/droidbox/agent*.py`、`droidbox`）**：
  - 启用 `DROIDBOX_AGENT_MODE=1`（`compose.agent.yaml` / `./droidbox up`）后，同一端口支持三种信任模式：可信局域网直连 HTTP（默认）、自有反向代理终结 TLS（`DROIDBOX_PUBLIC_URL=https://...`，`./droidbox up` 默认绑定 `127.0.0.1` 私有上游），以及旧版内置固定证书 HTTPS（`DROIDBOX_AGENT_ORIGIN=https://...`，并发上限 `96`）。Core 校验 `Host` 与公开 Origin 一致，同时提供 `/agent/v1/{pair,session,poll,result,stop,revoke}` 与需 `Authorization: Bearer <mcp-token>` 的 `/mcp`。
  - 一次性配对链接（有效期 `120s`、单次消费，新格式 `droidbox://pair?url=...&code=...`，仅旧版固定 TLS 带 `pin`）可通过受私有管理口保护的 Web 二维码接口（`/pairing*`、支持刷新与取消）或本地 CLI（`python -m droidbox.agent_cli`）签发，MCP 令牌仅通过 CLI 签发；数据库仅存 SHA-256 摘要，并记录 `agent_tls` 迁移守卫与 `agent_history`（最近在线时间与上次会话能力）。
  - 每个在线 Agent 会话（单设备单会话，全局最多 `32` 个并发会话）对应一个 `AgentSession`/`AgentDriver`，复用既有 UI 树/快照引擎；对 `tap`/`swipe`/`input` 强绑定 `expected={package,width,height,rotation}` 并在 Android 端与 Core 端双重拦截受保护页面，无自动回退至 ADB。Agent 截图预算为 `25s`（`observe` 为 `25s + wait_ms`）；只读请求（`info`/`tree`/`screenshot`/`apps`）超时时返回 `agent_timeout`（`504`）而不中断会话，设备端含最多 `+5s` 上报宽限（总上限 `45s`，不延长调用方超时），同会话内迟到结果一次确认 `200 {}` 并丢弃负载；已下发变更结果不确定时则关闭会话且不重放（`agent_disconnected_outcome_unknown`，`503`）。Agent `0.5.0`（`versionCode=7`）在完整响应后允许复用非终止 HTTP 连接并隔离单次请求取消，同时支持手机端本地 3 档安全策略、自动重连/自启保活与内嵌 `info` 的 2-RPC 快速点击路径。详细接入与 Nginx 代理示例见 [Android Agent 模式](agent-mode.md)。

### Web（`web/`，可选）

- **共享网络、前缀与操作员认证（`server.mjs`、`core.mjs`、`devices.mjs`）**：`compose.yaml` 中 `web` 使用 `network_mode: service:core` 并监听 `127.0.0.1:8080`（默认 `DROIDBOX_WEB_AUTH=1`，每次启动生成 `operator` 随机密码写入 `/tmp/droidbox-web-password`），全部页面/资源/API/WS 挂在 `/ui/` 前缀下，校验 `Host`、`Origin`、`Sec-Fetch-Site` 与 `X-DroidBox: 1`；仅对 ADB 设备开放投屏、接管、文件与重连控制，Agent 模式下额外开放二维码配对与网页解除配对。
- **独立投屏与租约接管（`session.mjs`、`screen.mjs`）**：
  - WebSocket `/stream/{id}/view` 以 `control=false` 直连共享 ADB 推送 `scrcpy-server` v3.3.3（H.264、最高 1280px、30fps、4Mbps、无音频、无剪贴板同步），不申请租约且丢弃任何输入消息。
  - WebSocket `/stream/{id}/control` 先向 Core 申请接管租约（清空并阻塞等待中的 MCP/文件任务），在 10 秒心跳与每次注入触控/按键前校验并续期；关闭弹窗或连接断开时主动释放，若释放请求失败则最晚在 30 秒 TTL 到期后自动失效。

## 超时、退避与限额

| 环节 | 数值 | 来源位置 |
| --- | --- | --- |
| 共享 ADB 启动等待 | 最多 `10s`（50 × 0.2s） | `backend/start.sh` |
| 单次 `adb` CLI 子进程超时 | `4s`（`adb install` 为 `15s`） | `backend/droidbox/adb.py` |
| IME Provider 主线程 / Worker shell / 恢复超时 | Provider `2.5s`，Worker shell `5s`，恢复 `8s`（`ready` 轮询 6 次 × `0.15s`） | `ime/README.md`, `backend/droidbox/ime.py`, `execution.py` |
| 设备发现扫描周期 | `2s` | `backend/droidbox/core.py` |
| TCP 目标断线重连退避 | `2s` 起步，指数退避至 `60s` | `backend/droidbox/core.py` |
| 设备排队与旧 Worker 回收预算 | `5s`，队列上限 `32` | `backend/droidbox/execution.py` |
| `screenshot` / `ui_tree` / `probe` 超时 | ADB `screenshot`、`ui_tree`、`probe` 与 Agent `ui_tree` 为 `10s`；Agent `screenshot` 为 `25s` | `backend/droidbox/execution.py` |
| 动作后观察（`observe`）超时与等待 | ADB 为 `10s + wait_ms`（最长 `12s`），Agent 为 `25s + wait_ms`（最长 `27s`）；`wait_ms` 为 `0..2000ms`（默认 `500ms`）单次固定等待后采 1 帧，无自动稳态轮询 | `backend/droidbox/execution.py`, `snapshots.py`, `mcp.py` |
| Worker 快照缓存限额 | TTL `120s`，上限 `4` 张，总像素 ≤ `32,000,000`，单帧 ≤ `16,777,216`（16MP），标注上限 `24` | `backend/droidbox/snapshots.py`, `vision.py` |
| `find` / `xpath_find` / `xpath_click` 超时 | `15s` | `backend/droidbox/execution.py` |
| `wait_for` 超时与轮询间隔 | Worker 上限 `35s`；参数 `timeout` `0..30s`（默认 `5s`），每 `0.25s` 轮询 | `backend/droidbox/execution.py`, `mcp.py`, `ui.py` |
| `app` 操作超时与目录/APK 限额 | Worker 上限 `45s`（shell `15s`，`aapt` `8s`，目录缓存 `30s`，APK 上限 `256 MiB`） | `backend/droidbox/execution.py`, `apps.py` |
| 其余 Worker 操作默认超时 | `30s`（`app open/restart` 与 `open_app` 前台等待 `10s`，单次 JSON-RPC 默认 `10s`，键盘状态读取 `3s`） | `backend/droidbox/execution.py`, `worker.py`, `apps.py`, `ui.py` |
| 空闲设备 RPC 探测周期 | `30s`（失败指数退避 `2s` → `64s`） | `backend/droidbox/execution.py` |
| 人工接管租约 TTL | `30s` | `backend/droidbox/execution.py` |
| 优雅停机超时 | `5s` | `backend/app.py` |
| Web → Core API 代理超时 | 常规 `8s`，`/files` 为 `40s` | `web/core.mjs` |
| 投屏首帧启动超时 | 服务端 `20s`，浏览器 `25s` | `web/session.mjs`, `web/src/screen.jsx` |
| 投屏心跳与租约续期间隔 | `10s`（WS 单帧上限 `512 B`，输入队列 `32`，积压 `4 MiB` 断开） | `web/server.mjs`, `web/session.mjs` |
| 文件收发与消息限额 | 单文件 `8 MiB`，JSON 请求体 `4096 B`，Worker 响应上限 `32 MiB` | `backend/droidbox/worker.py`, `http.py`, `execution.py`, `web/core.mjs` |
| Agent 长轮询 / 空闲 / 只读宽限 / 配对 / 报文限额 | 轮询 `12s`，会话空闲 `20s`，只读上报宽限 `+5s`（设备端总预算上限 `45s`，不延长调用方超时；只读超时不断线，已下发变更不确定则断线），配对链接 `120s`，并发会话上限 `32`，HTTP 读体 `8s`；控制体 `4 KiB`，结果体 `12 MiB`，MCP POST `1 MiB` | `backend/droidbox/agent.py`, `agent_cli.py`, `agent_http.py`, `execution.py` |
