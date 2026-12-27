# 设备与存储示例

所有设备覆盖示例位于 `examples/`。使用预构建镜像时，复制为仓库根目录的 `compose.override.yaml` 即可被 `docker compose` 自动合并；使用 `compose.build.yaml`（显式 `-f`）时，需手动追加 `-f compose.override.yaml`。

## 1. 单台 Redroid（Linux + Binder）

适用环境：支持 `binder` 内核模块的 Linux 宿主机（如已加载 `binder_linux`）。

```bash
cp examples/compose.redroid.yaml compose.override.yaml
# 预构建镜像
docker compose --profile web up -d
# 或本地构建
docker compose -f compose.yaml -f compose.build.yaml -f compose.override.yaml --profile web up --build -d
```

配置要点（`examples/compose.redroid.yaml`）：
- 使用 `redroid/redroid:15.0.0-latest` 与 `privileged: true`。
- 通过 `ADB_ADDRESSES: redroid:5555` 自动连接，Android 用户数据持久化在 `./data/redroid`。
- **可选启用 DroidBox IME（仅推荐一次性单台 Redroid）**：默认关闭；如需在单台 Redroid 中试用 IME 文本输入，在 `.env` 中显式设置：
  ```dotenv
  DROIDBOX_IME_TARGETS=redroid:5555
  ```
  未设置时 `input_text(method="auto")` 保持使用剪贴板粘贴。`io.droidbox.ime` 为 v0.2.0（`versionCode=2`）测试签名包（每次构建镜像密钥不同），请勿将其用于生产或个人真机，升级 `core` 镜像（尤其是从 `versionCode:1` 升级）前/后若遇版本或签名变更请卸载旧包或清理 `./data/redroid`。

## 2. 多台 Redroid

```bash
cp examples/compose.multi-redroid.yaml compose.override.yaml
docker compose --profile web up -d
```

配置要点（`examples/compose.multi-redroid.yaml`）：
- 启动 `redroid-1` 与 `redroid-2`，数据分别持久化到 `./data/redroid-1` 与 `./data/redroid-2`。
- `core` 设置 `ADB_ADDRESSES: redroid-1:5555,redroid-2:5555`。
- 多台设备均处于启用状态时，调用 MCP 工具必须显式传入 `device_id`。

## 3. Linux USB 真机直通与热插拔

```bash
cp examples/compose.usb.yaml compose.override.yaml
docker compose --profile web up -d
```

配置要点（`examples/compose.usb.yaml`）：
- 仅适用于 Linux 宿主机；挂载 `/dev/bus/usb:/dev/bus/usb` 并授予 `device_cgroup_rules: ["c 189:* rwm"]` 以支持热插拔。
- 首次连接真机时，手机屏幕会弹出 USB 调试授权提示，确认后密钥保存在 `./data/adb`，重启容器无需重新授权。
- 若宿主机本身运行着 `adb server`，可能与容器抢占 USB 接口，建议先在宿主机执行 `adb kill-server`。

## 4. 远程 TCP ADB 设备

适用于局域网内已开启网络 ADB（如 `adb tcpip 5555`）的真机或独立运行的 Android 容器/模拟器：

- **静态配置**：不使用设备覆盖文件，直接在 `.env` 中写入 `ADB_ADDRESSES=192.0.2.10:5555,192.0.2.11:5555`（格式须为合法 `host:port`），然后启动 `core`。Core 会自动以 2s–60s 退避重连。
- **动态管理**：在 Web 控制台点击「添加设备」添加 `host:port`（`POST /api/tcp`），也可随时在设备行点击删除按钮移除。注意：通过 `ADB_ADDRESSES` 环境变量注入的地址不可在 Web 中删除，需修改 `.env` 后重启 `core`。

## 5. 存储目录与数据管理

| 宿主机路径 | 容器挂载点 | 用途 | 备份/重置说明 |
| --- | --- | --- | --- |
| `./data/core` | `core:/data` | `devices.sqlite3`（设备 ID、名称、启停、别名） | 备份前建议先 `docker compose stop core` |
| `./data/adb` | `core:/root/.android` | ADB 密钥对（`adbkey` / `adbkey.pub`） | **务必保留**；删除后物理机/TCP 设备需重新点击授权 |
| `./data/apks` | `core:/opt/droidbox/apks:ro` | 可选，管理员预置的本地待装 APK（`<package>.apk`） | 只读挂载，须与 `.env` 中 `DROIDBOX_INSTALL_APKS=package=<sha256>` 一致才可由 `app(action="install")` 安装 |
| `./data/redroid*` | `redroid*:/data` | Redroid 系统与应用数据 | 删除并重建容器可恢复出厂状态 |

若需允许 MCP `app(action="install")` 安装某个本地 APK（仅限尚未安装的目标包）：

```bash
mkdir -p data/apks
cp /path/to/demo.apk data/apks/com.example.demo.apk
sha256sum data/apks/com.example.demo.apk
# 将输出的小写 64 位摘要写入 .env：
# DROIDBOX_INSTALL_APKS=com.example.demo=<64位小写sha256>
```

- 仓库 `.gitignore` 已忽略 `/data/`、`.env` 与 `/compose.override.y*ml`，避免将本机密钥和用户数据误提交到 Git。
- Web 文件传输仅读写 Android 设备的 `/storage/emulated/0/Download` 目录，单文件不超过 `8 MiB`，不允许覆盖同名文件，文件名仅允许字母、数字、中文、空格与 `_ . ( ) -`（且不能以空格或 `.` 结尾）。
