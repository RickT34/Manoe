# 性能回归与 Redroid 持续压测（开发指南）

DroidBox 提供两套测试入口：完全离线的模拟回归/并发压测，以及面向隔离本地 Redroid 的只读 MCP 持续压测（Soak）。两套工具均不操作真实物理设备，也不执行写入或手势变更。

## 1. 离线回归与模拟压测

无需启动 Core、ADB 或任何 Android 设备，从仓库根目录直接执行：

```bash
# 完整离线测试（含压测与 soak 守卫测试）
uv run --directory backend --locked pytest -q

# 仅运行 Redroid soak 脚本的离线守卫与报告脱敏测试
uv run --directory backend --locked pytest -q test_redroid_soak.py

# 仅运行多设备并发与恢复回归（默认 20 轮，可通过环境变量调高至 1..10000）
DROIDBOX_STRESS_ROUNDS=200 uv run --directory backend --locked pytest -q test_stress.py
```

`backend/test_stress.py` 覆盖：12 台模拟设备并发队列串行化与 SQLite 查询边界、移除别名时迟到 `identity` 取消防复活，以及 ADB 发现中断后重绑新 `transport_id` 并回收旧 Worker。

## 2. Redroid 只读持续压测（`backend/redroid_soak.py`）

`redroid_soak.py` 必须显式传入 `--run` 才会发起网络请求，仅用于**受控的隔离测试环境**。

### 前置条件

1. 先通过离线守卫测试（`pytest -q test_redroid_soak.py`）。
2. 启动独立的本机回环 Core 与**唯一 1 台**已启用且在线的 Redroid（无 USB 设备、无其他别名），并在整次压测期间保持目标固定、不进入人工接管、无 `restore_pending`。
3. Core 的 MCP 端口（`--mcp-port`）与 Redroid 的回环 ADB 端口（`--redroid-port`）必须为两个不同的 IPv4 回环端口，且 Core 中该设备的唯一别名须为 `127.0.0.1:<redroid-port>`。
4. 从 `device_list` 获取精确 32 位十六进制 `id` 写入环境变量 `REDROID_ID`。
5. `--output` 必须为**仓库目录之外**、尚不存在的绝对路径（以 `O_CREAT | O_EXCL`、`0600` 权限创建）。

### 运行示例（短跑与长时）

```bash
# 短时验证（如 60 秒）
uv run --directory backend --locked python redroid_soak.py --run \
  --device-id "${REDROID_ID:?Set REDROID_ID from device_list}" \
  --mcp-port 18001 --redroid-port 15555 --seconds 60 \
  --output "${TMPDIR:-/tmp}/droidbox-soak-short-$(date +%s).json"

# 1 小时持续压测（--seconds 支持 20..86400，--rate 支持 1..2，默认 1.5 次业务读/秒，不含身份复核）
uv run --directory backend --locked python redroid_soak.py --run \
  --device-id "${REDROID_ID:?Set REDROID_ID from device_list}" \
  --mcp-port 18001 --redroid-port 15555 --seconds 3600 --rate 1.5 \
  --output "${TMPDIR:-/tmp}/droidbox-soak-$(date +%s).json"
```

### 安全守卫与只读约束

- **仅只读调用**：3 个 MCP Streamable HTTP 会话混合调用 `device_list`、`device_info`、`app(action="current")`、`wait_for(condition="foreground", timeout=0)`、`ui_tree(compact=True)` 与 `screenshot(include_ui=false|true)`，并周期性穿插 3 并发突发与无效 ID 拒绝恢复校验（`invalid-redroid-soak-id` -> 立即复核有效 `device_info`）。
- **Fail-Closed 逐次身份与传输绑定**：启动前验证 `serverInfo.name == "DroidBox"`，并锁定首个正整数 `transport_id` 与精确 `redroid*` `productName`。**每次读操作（含每个并发突发子任务）前**都会先复核单设备 `id`/`serial`/`aliases`、可用状态与 `transport_id`；`device_info` 读直接核对 `productName`，其余操作在派发前还会额外执行一次 `product`（`device_info`）与第二次 `gate`（`device_list`）复核。任一身份/产品/传输变化或缺失立即中止（如 `not_singleton`、`identity_or_availability`、`invalid_transport`、`transport_changed`、`not_redroid`、`product_changed`、`wrong_server`、`bad_rejection`）；目标重连后需重新发起压测。
- **非原子性与额外流量提示**：MCP 身份检查与业务读属于独立请求，最终检查后目标仍可能变更，因此必须保持 Core 与测试目标独占隔离；逐次身份校验也会产生高于 `--rate` 的额外 MCP 流量。
- **错误阈值与退出码**：单次调用超时 `10s`；`gate`/`product`/`info`/`invalid`/`recovery` 任一失败或累计非预期错误达到 `8` 次即终止（`call_failed`）；仅 `status == "ok"` 返回退出码 `0`，其余均返回 `1`。

### 指标解读与报告脱敏

生成的私有 JSON 报告仅包含汇总指标，**不包含**截图、UI 文本、设备 ID/序列号、应用包名或原始 SDK 报错：

- 总体：`status`、`elapsed_s`、`requested_s`、`rate`、`sessions`（固定 `3`）、`successes`、`expected_rejections`、`unexpected_errors`、`errors`、`timeouts`、`bursts`、`samples`。
- 延迟：`p50_ms` / `p95_ms` 与 `operations.<op>` 分项 `count`/`p50_ms`/`p95_ms`（总体统计成功业务读操作，排除预检、`gate`/`product` 身份复核与预期拒绝 `invalid`）。
- 进程资源（`process`，Linux 可选）：通过 `ss` 与 `/proc` 匹配监听该端口的 `python`/`uvicorn` 进程启动时间，记录 `rss_kib`、`fds`、`children` 的 `first`/`peak`/`last`；无法解析时为 `null`。

### 边界限制与取消保护

- **硬超时与优雅退出**：外层设定 `seconds + 45s` 硬超时；遇到取消（如 `Ctrl-C`）或会话异常时，通过 `AsyncExitStack` 关闭全部 3 个客户端，并仍将脱敏后的 `status`（如 `aborted`）与当前统计落盘后以非零码退出。
- **覆盖边界**：仅压测单台回环 Redroid 的只读 MCP 链路，不覆盖点击/滑动/输入等变更工具、IME 切换、文件传输、Web scrcpy 投屏或物理 USB 设备。
