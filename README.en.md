<div align="center">

<img src="docs/assets/hero.svg" alt="DroidBox — Let your AI assistant control your Android phone" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.5.0-087763?style=flat-square)](agent/README.md)
[![Platforms](https://img.shields.io/badge/Host-Windows_%7C_macOS_%7C_Linux-334155?style=flat-square)](docs/deploy.md)
[![Android](https://img.shields.io/badge/Android-11_--_15-3DDC84?style=flat-square&logo=android&logoColor=white)](docs/agent-mode.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-2563EB?style=flat-square)](LICENSE)

<p align="center">
  <a href="README.md">中文</a> · <strong>English</strong>
</p>

<p align="center">
  <strong>Connect your Android phone to your AI assistant (Claude, Cursor, Antigravity, Codex, and more)</strong>
</p>

<p align="center">
  <a href="#-why-droidbox">Highlights</a> ·
  <a href="#-quick-start">Quick Start</a> ·
  <a href="#-interface-preview">Preview</a> ·
  <a href="#-privacy--security">Privacy &amp; Security</a> ·
  <a href="#-precision-page-targeting">Page Targeting</a> ·
  <a href="#-developer--advanced-docs">Developer Docs</a>
</p>

</div>

---

## 🌟 Why DroidBox?

Unlike traditional Android automation setups that require USB cables, fiddly ADB setups, and blind pixel guessing, DroidBox focuses on three things done right:

- **⚡ Zero-Friction Deployment & Standalone App QR Pairing**: Native one-command startup on Windows, macOS, and Linux without Docker—simply send this repository link to your AI assistant and it handles the whole setup. No USB cable or ADB required on your phone: install the standalone app, scan a QR code to connect in seconds, with background keep-alive and auto-reconnect (ADB / Redroid also supported).
- **🎯 Powerful Page Targeting**: Combines the accessibility tree, visual contour completion, and automatic dense-screen region splitting—so whether it's a standard app or a pure-Canvas mini-game, AI sees clearly before tapping and automatically verifies the screen to prevent misclicks (see [Precision Page Targeting](#-precision-page-targeting)).
- **🧰 Lean Yet Powerful Toolset**: Consolidates mobile control into **12 cohesive MCP tools**, with built-in single-turn `batch` sequences, animation stability waiting, and per-client image quality presets.

---

## 🚀 Quick Start

### Easiest Way: Let Your AI Assistant Deploy It

> [!TIP]
> Paste this repository URL directly into your AI assistant (Antigravity, Claude Code, Cursor, Codex, OpenCode, etc.) and say:
>
> **"Deploy DroidBox and connect my Android phone."**
>
> Your assistant will automatically read the built-in [`AGENTS.md`](AGENTS.md), inspect your host environment, start the service, mint an MCP API key, and walk you through pairing your phone step by step.

---

### Or Set Up Manually in 3 Steps

#### Step 1: Start the Server on Your Computer (Windows / macOS / Linux, No Docker Needed)

All you need is **Python 3.11+** (or [`uv`](https://docs.astral.sh/uv/)). If **Node.js 22+** is installed, the Web Console launches automatically as well:

```bash
# Linux / macOS
git clone https://github.com/RickT34/DroidBox.git && cd DroidBox
./droidbox up --mode native
```

```powershell
# Windows (PowerShell / CMD)
git clone https://github.com/RickT34/DroidBox.git; cd DroidBox
.\droidbox.cmd up --mode native
```

#### Step 2: Install the Android App & Scan to Pair

1. Download and install **DroidBox Agent 0.5.0** on your Android 11+ phone (`droidbox-agent-v0.5.0.apk` from [Releases](../../releases)).
2. Open the Web Console URL printed at startup (run `./droidbox login` in your terminal to view the `operator` password) and click **Add Device** to show a one-time QR code—or run `./droidbox pair` in the terminal to get a pairing link.
3. Open **DroidBox Agent** on your phone and scan the QR code to confirm pairing.

#### Step 3: Grant Permissions & Start Controlling

1. Follow the **Permissions Guide** card on the Agent home screen to enable **Accessibility Service** and **Notifications** (each item jumps directly to the right Android settings page).
2. Tap **Start Remote Session**.
3. Mint an MCP API key (`./droidbox mcp-key create --name my-ai`, or via the **MCP Keys** dialog in the Web Console) and paste it into your AI client. You're ready to go!

---

## ✨ What You Can Do

| Scenario | Examples |
| --- | --- |
| **Everyday Productivity** | Let AI search your notes, fill forms, compare prices across shopping apps, or organize tasks automatically |
| **Multi-Step Flows & Mini-Games** | Dispatch multi-step tap/swipe/wait sequences in a single turn via `batch` for smooth gameplay and wizards |
| **Unattended Operation** | Keep-alive across screen lock, exponential-backoff auto-reconnect, and auto-start on boot keep your phone ready |
| **Unified Multi-Device Management** | Manage multiple wireless Agent phones alongside USB/TCP ADB devices and Redroid containers from one dashboard |

---

## 📸 Interface Preview

<div align="center">
  <img src="docs/assets/ui-showcase.svg" alt="DroidBox Web Console and Android Agent 0.5.0 Preview" width="100%">
</div>

- **Web Console (`/ui/`)**: See online devices at a glance, generate single-use 120-second offline pairing QR codes, and create or revoke per-client MCP API keys.
- **Android Agent (`v0.5.0`)**: Completely wireless—displays active permissions, unlocked capabilities, and local-only privacy controls right on the phone.

---

## 🛡️ Privacy & Security

You always stay in control on your phone:

- **Local-Network Only**: Screenshots, UI data, and commands travel directly between your phone and your own computer—never through third-party cloud servers.
- **3-Tier Protection, Editable Only on Your Phone**:
  - **Strict Mode (Default)**: Ideal for daily-driver phones; blocks lock screens, sensitive system pages, and payment-related screens.
  - **Balanced Mode (Recommended)**: Allows launcher, notification shade, and Back navigation while still blocking lock screens and sensitive pages.
  - **Lab Mode**: Designed for dedicated test devices (requires explicit local confirmation dialog on the phone).
  - **AI can never remotely modify these security settings.**
- **Automatic Password Redaction**: Password fields are masked in the UI tree and blacked out in screenshots.
- **Instant Stop Anytime**: A persistent **Stop** button lives in the notification shade, and you can unpair immediately from either the phone or the Web Console.

---

## 🎯 Precision Page Targeting

**Turn any phone screen into structured, verifiable targets that AI can select by ID, match by label, or tap by normalized grid.** DroidBox provides three complementary targeting modes—handling all coordinate mapping and screen-freshness verification automatically:

- **Automatic Dense-Screen Splitting + Numbered IDs**: When a screen has more than 24 controls, DroidBox automatically divides it into a `R01–R09` 3×3 grid. Zooming into a region marks accessibility controls as `T##` and fills in non-native icons via visual contour detection as `V##`. Before tapping by ID, DroidBox verifies the screen hasn't shifted so sudden popups never cause misclicks.
- **Semantic Selectors**: Match and tap controls directly by text, accessibility description, or input hint (e.g., `label_contains="Install"`) without pulling giant XML dumps.
- **Pure-Canvas / Game `0–1000` Grid**: For games or Canvas views with no UI tree at all, overlay a millisecond-fast `0–1000` normalized ruler (`grid=True`) and tap directly by relative coordinates or chain moves with `batch`.

<div align="center">
  <img src="docs/assets/page-targeting.png" alt="DroidBox Page Targeting: Auto Region Splitting, T/V Numbered Labels, and 0-1000 Grid" width="100%">
</div>

```text
screenshot(annotate=True)                       → Capture snapshot S (auto-splits dense screens into R01–R09)
screenshot(snapshot_id=S, region_id="R05")      → Zoom in with T## controls + V## visual candidates
click(snapshot_id=S, target_id="T05")           → Verify frame integrity and tap by ID
click(x=500, y=820, coord_space="norm1000")     → Tap Canvas / game screens proportionally with grid=True
```

---

## 🔧 Developer & Advanced Docs

Expand the sections below for architecture details, the 12 MCP tools, Harness presets, Docker Compose / ADB / Redroid setups, and full documentation links:

<details>
<summary><strong>📐 Architecture &amp; Security Boundaries (Single Port · Native &amp; Docker)</strong></summary>

- **Single Exposed Port (default `8080`)**: `/ui/` (Web Console with `operator` HTTP Basic auth), `/mcp` (MCP Streamable HTTP with Bearer API Key auth), and `/agent/v1/` (Android Agent outbound long-poll with per-device token).
- **Private Internal Management Plane**: Native cross-platform mode isolates Core ↔ Web over `127.0.0.1` using a freshly generated 256-bit `CORE_API_TOKEN`; Docker Compose mode uses a private Unix domain socket (`CORE_API_SOCKET`).
- **HTTPS Reverse Proxy**: For encrypted remote access or remote WebCodecs streaming, set `DROIDBOX_PUBLIC_URL=https://...` behind Nginx/Caddy (see [Android Agent Mode](docs/agent-mode.md)).

</details>

<details>
<summary><strong>🧰 12 MCP Tools &amp; Client Image Presets (--harness)</strong></summary>

| Category | Tools | Capabilities |
| --- | --- | --- |
| **Device** | `device_list` · `device_info` | List online devices with fine-grained `tool_capabilities`; query display geometry, foreground app, and protection state |
| **Observe** | `screenshot` · `ui_tree` · `find` · `wait_for` | Annotated / gridded / stability-waited screenshots, compact UI tree with centers & hints, selector search, and condition waits |
| **Act** | `click` · `swipe` · `input_text` · `key` · `app` | Coordinate / selector / `target_id` / `norm1000` taps, swipes, focused text input, system keys, and app launching |
| **Sequence** | `batch` | Chain `tap` / `swipe` / `key` / `sleep` in one round-trip with a final unified observation and safe non-replaying abort |

Switch image sizing and inline byte budgets per AI harness with `--harness`:
- `standard` (default balanced) · `agy` (Antigravity adaptive ≤9.5 KB inline JPEG + subtle grid) · `compact` (lightweight `tiny`) · `hd` (1280px high resolution)

MCP client configuration example:

```json
{
  "url": "http://<YOUR_LAN_IP>:8080/mcp",
  "headers": {
    "Authorization": "Bearer <YOUR_MCP_API_KEY>"
  }
}
```

</details>

<details>
<summary><strong>🐳 CLI Commands, Docker Compose, ADB / Redroid &amp; APK Build</strong></summary>

```bash
./droidbox doctor [--json]                  # Inspect environment, LAN IPs & recommended mode
./droidbox up --mode native                 # Native startup (--ip / --port / --harness / --no-web / --adb)
./droidbox up --mode docker                 # Docker Compose startup (Compose >= 2.24.4)
./droidbox status / logs / restart / stop   # Runtime status, logs & lifecycle
./droidbox login / pair / mcp-key           # Web password, pairing link & MCP API keys
```

- **Build Android Agent APK locally**: Run `bash agent/build.sh` on Linux/WSL with JDK 21 (outputs `agent/build/droidbox-agent-test.apk`).
- **Docker / Redroid / USB / Network ADB**: See [Cross-Platform Deployment Guide](docs/deploy.md) and [Device & Storage Examples](docs/examples.md).

</details>

### 📚 Documentation Index

| Document | Description |
| --- | --- |
| **[AGENTS.md](AGENTS.md)** | 5-step deployment & phone onboarding runbook for AI agents |
| **[Cross-Platform Deployment Guide](docs/deploy.md)** | Windows / macOS / Linux native setup, firewall rules & CLI reference |
| **[Android Agent Mode](docs/agent-mode.md)** | Agent 0.5.0 capabilities, APK build, Nginx HTTPS proxy & troubleshooting |
| **[MCP Tools Reference](docs/mcp-tools.md)** | Full schemas, parameters, return formats & error codes for all 12 tools |
| **[Architecture & Timeouts](docs/architecture.md)** | Core / Web / Worker isolation, snapshot validation & timeout budgets |
| **[Device & Storage Examples](docs/examples.md)** | Redroid containers, Linux USB passthrough & TCP ADB |
| **[Troubleshooting](docs/troubleshooting.md)** | Pairing, OEM restricted settings (MIUI/HyperOS), permissions & common fixes |

---

## 📄 License & Acknowledgments

This project is open-sourced under the **[Apache License 2.0](LICENSE)** (Copyright © 2026 RickT34). You are free to use, modify, and distribute this code; please retain the original copyright notice and license text when redistributing.

### Upstream Components & Dependencies

DroidBox is built on top of the following open-source projects, each governed by its respective license:

- **Backend & MCP Server (`backend/`)**
  - [`mcp`](https://github.com/modelcontextprotocol/python-sdk) — MIT
  - [`starlette`](https://github.com/encode/starlette) / [`uvicorn`](https://github.com/encode/uvicorn) / [`httpx`](https://github.com/encode/httpx) / [`websockets`](https://github.com/python-websockets/websockets) / [`lxml`](https://github.com/lxml/lxml) — BSD-3-Clause
  - [`uiautomator2`](https://github.com/openatx/uiautomator2) / [`adbutils`](https://github.com/openatx/adbutils) — MIT
  - [`pillow`](https://github.com/python-pillow/Pillow) — MIT-CMU
  - [`cryptography`](https://github.com/pyca/cryptography) — Apache-2.0 / BSD-3-Clause
  - [`uv`](https://github.com/astral-sh/uv) — Apache-2.0 / MIT
- **Android Agent & Offline IME (`agent/`, `ime/`)**
  - [Android SDK / Platform Tools (`adb`, `aapt`)](https://developer.android.com/) — Apache-2.0
  - [Kotlin](https://github.com/JetBrains/kotlin) — Apache-2.0
  - [ZXing Core 3.5.4](https://github.com/zxing/zxing) (offline on-device QR decoding) — Apache-2.0
  - [Eclipse Temurin JDK 21](https://adoptium.net/) (build-time only) — GPL-2.0 with Classpath Exception
- **Web Console (`web/`)**
  - [React / React DOM](https://github.com/facebook/react) / [`esbuild`](https://github.com/evanw/esbuild) / [`ws`](https://github.com/websockets/ws) — MIT
  - [Tango ADB (`@yume-chan/adb*`, `@yume-chan/scrcpy*`)](https://github.com/yume-chan/ya-webadb) — MIT
  - [`lucide-react`](https://github.com/lucide-icons/lucide) / [`qrcode.react`](https://github.com/zpao/qrcode.react) — ISC
  - [`Genymobile/scrcpy`](https://github.com/Genymobile/scrcpy) (`scrcpy-server` v3.3.3) — Apache-2.0
- **Optional Container Examples (`examples/`)**
  - [`redroid/redroid`](https://github.com/remote-android/redroid-doc) — Apache-2.0
