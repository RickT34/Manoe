<div align="center">

<img src="docs/assets/hero.svg" alt="DroidBox — Autonomous Android Agent Control with an Open MCP Core" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.6.0-087763?style=flat-square)](app/README.md)
[![Android](https://img.shields.io/badge/Android-11_--_15-3DDC84?style=flat-square&logo=android&logoColor=white)](app/README.md)
[![Core](https://img.shields.io/badge/Core_Protocol-MCP_Streamable_HTTP-0EA5E9?style=flat-square)](docs/mcp-tools.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-2563EB?style=flat-square)](LICENSE)

<p align="center">
  <a href="README.md">中文</a> · <strong>English</strong>
</p>

<p align="center">
  <strong>Autonomous AI agent control right on your Android phone — standalone APK out of the box, powered by an open MCP core</strong><br/>
</p>

<p align="center">
  <a href="#-highlights">Highlights</a> ·
  <a href="#-quick-start">Quick Start</a> ·
  <a href="#-two-ways-to-use-it">Ways to Use</a> ·
  <a href="#-privacy--security">Privacy &amp; Security</a> ·
  <a href="#-precision-page-targeting">Page Targeting</a> ·
  <a href="#-developer-docs">Developer Docs</a>
</p>

</div>

---

## 🌟 Highlights

DroidBox packages an **autonomous Android control engine, on-device visual targeting, and a standard MCP server** into a single **~2.3 MB pure-Kotlin APK** (zero third-party runtime dependencies, zero PC backend, zero USB / ADB):

- **🤖 Autonomous On-Device Agent**: Built-in lightweight AI runner — plug in any OpenAI-compatible model API (OpenAI / DeepSeek / Qwen / OpenRouter / Ollama, etc.), type a task directly on your phone (unlimited steps by default), and DroidBox steps into the background to see, plan, and act autonomously.
- **🔌 MCP as the Core & Open Interface**: Powered internally by 12 cohesive MCP tools and exposed over standard **Streamable HTTP** — connect on-device harnesses (`dsh` / Termux over `127.0.0.1` with zero network hop) or desktop agents (Claude / Cursor / Codex, etc.) over LAN.
- **🎯 Precision On-Device Targeting & Local Safety**: Combines accessibility trees, visual contour detection, 3×3 dense-screen partitioning, and 0–1000 normalized grids right on the device (see [Precision Page Targeting](#-precision-page-targeting)). Keys are encrypted with Android Keystore, and 3 local security policies (`strict` / `balanced` / `full-access`) can only be changed on the phone.

---

## 🚀 Quick Start

### Up and Running in 3 Steps

#### Step 1: Install the DroidBox APK (Android 11–15)

- Download `droidbox-v0.6.0.apk` from [Releases](../../releases) and install it on your phone;
- Or build from source in seconds (Linux / macOS / WSL, JDK 21 only):
  ```bash
  git clone https://github.com/RickT34/DroidBox.git && cd DroidBox
  bash app/build.sh
  # Output: app/build/droidbox.apk
  ```

#### Step 2: Grant Permissions & Pick a Security Policy

1. Open **DroidBox** → **Permissions & Tools** tab → enable **Accessibility Service** and **Notifications** (on Android 13+ / Xiaomi, tap **Open App Info** → `⋮` → **Allow restricted settings** first; setting Battery Optimization to Unrestricted is recommended).
2. In **Keys & Settings**, pick your security policy: `strict` (default for daily phones), `balanced` (recommended for everyday automation), or `full-access` (requires confirmation).

#### Step 3: Run Tasks Directly or Connect External Agents

- **Run directly on the phone**: Open the **AI Tasks** tab → tap **Configure API** to enter your OpenAI-compatible endpoint/key/model → type your goal and tap **Run AI Task**.
- **Connect via the open MCP core**: Tap **Start MCP Server** (listens on `0.0.0.0:18080` by default), go to **Keys & Settings**, tap a key → **Copy Agent Config Prompt** and send it to your AI agent (or tap **Copy Token** to configure manually).

---

## 🧭 Two Ways to Use It

| Mode | Best For | How It Works |
| --- | --- | --- |
| **Built-In Autonomous AI Runner** | Fully standalone phone control with no laptop or external harness | Enter any OpenAI-compatible API in the **AI Tasks** tab; supports multimodal vision or UI-tree-only mode with unlimited steps by default |
| **Open MCP Core (Loopback / LAN)** | Connecting on-device `dsh` / Termux or desktop agents (Claude / Cursor / Codex) | Start the MCP server and connect via `http://127.0.0.1:18080/mcp` (on-device) or `http://<phone-ip>:18080/mcp` (LAN) with `Bearer Token` |

```json
{
  "url": "http://<phone-lan-ip-or-127.0.0.1>:18080/mcp",
  "headers": {
    "Authorization": "Bearer <Token copied from App>"
  }
}
```

> [!TIP]
> Tap any key in **Keys & Settings** → **Copy Agent Config Prompt** and paste it to your AI agent to let it self-configure and verify connectivity with `device_list` (or share this repo with your agent to follow [`AGENTS.md`](AGENTS.md)).

---

## 🛡️ Privacy & Security

Control and safety boundaries stay **100% on your device**:

- **No Cloud Relay**: The MCP server runs purely on loopback or your private LAN. The built-in AI runner talks directly only to the model API you configure.
- **Mandatory Bearer Auth + Keystore Encryption**: Every `/mcp` request requires a valid Bearer token with per-client key creation and revocation. API keys and LLM credentials are encrypted via Android Keystore AES-256-GCM, and the app UI enables `FLAG_SECURE`.
- **3-Tier Device-Local Policies (Never Modifiable via MCP)**:
  - **`strict` (default)**: Maximum protection for daily phones — blocks lock screens, system/permission/payment packages, notification shade, sensitive keywords, and overlays.
  - **`balanced` (recommended)**: Allows standard apps, launcher, notification shade reads, and `home`/`back` recovery while blocking lock screens and sensitive prompts.
  - **`full-access`**: Requires explicit on-device confirmation; skips package, keyword, and overlay blocks while **preserving lock-screen checks, password masking, and self-protection of the DroidBox UI**.
- **Explicit Non-Goals**: No shell access, file I/O, APK install/uninstall, force-stop, or clipboard reads. A persistent notification provides one-tap **Stop** at any time.

---

## 🎯 Precision Page Targeting

DroidBox combines three targeting engines natively on the phone so agents see clearly before acting:

<div align="center">
  <img src="docs/assets/page-targeting.png" alt="DroidBox Precision Page Targeting: T01-T05 accessibility controls + V01 visual contour fallback + 0-1000 normalized grid" width="100%">
</div>

- **Hybrid Control + Visual Annotation (`annotate=true`)**:
  - <kbd>T01</kbd>…<kbd>T05</kbd> **Teal boxes**: Accessibility controls verified by identity and geometry before tap dispatch.
  - <kbd>V01</kbd> **Gold boxes**: On-device edge-contour detection catches custom icons and canvas buttons missing from the UI tree, verified by local pixel checks.
  - <kbd>R01</kbd>…<kbd>R09</kbd> **Blue tiles**: Dense screens (>24 targets) partition into a 3×3 grid for `region="R05"` zoom.
- **Normalized Coordinate Grid (`grid=true` + `coord_space="norm1000"`)**: Millisecond-fast 0–1000 ruler without needing a UI tree, ideal for pure canvas games and single-round-trip `batch` sequences.
- **Drift Protection & Stability Wait (`wait_stable=true`)**: Verifies foreground and rotation before snapshot taps, waits for animations to settle, and uses adaptive lightweight JPEG compression by default (pass `quality="low"|"standard"|"high"|"original"` whenever higher detail is needed).

```text
# Standard UI: tap directly by verified label
screenshot(annotate=true)  →  click(snapshot_id="...", target_id="T05")

# Pure Canvas / Game: overlay 0-1000 ruler + batch combo
screenshot(grid=true)      →  batch(steps=[{action:"tap", x:500, y:620, coord_space:"norm1000"}, ...], observe="screenshot", wait_stable=true)
```

---

## 🔧 Developer Docs

<details>
<summary>Expand: Repository layout, build & tests, technical docs</summary>

### Repository Layout

```text
DroidBox/
├── app/                     # Pure-Kotlin standalone Android app (~2.3 MB APK, zero runtime deps)
│   ├── src/                 # MiniHarness, McpHttpServer, McpEngine, UiEngine, Vision, AndroidRenderer, Bridge, Policy, Vault, Dashboard
│   ├── test/                # Kotlin JVM + loopback HTTP + MiniHarness integration tests
│   ├── build.sh             # Single-command test, compile, dex, and v3 sign
│   └── toolchain.lock       # SHA-256 pinned Kotlin 2.1.21 and Android Build Tools
├── tests/
│   └── test_mcp_interop.py  # Official MCP Python SDK Streamable HTTP interop test
├── docs/                    # Architecture, 12 MCP tools reference, troubleshooting
└── AGENTS.md                # AI agent onboarding guide
```

### Build & Test

```bash
# 1. Run Kotlin JVM / HTTP / MiniHarness tests and build signed APK (app/build/droidbox.apk)
bash app/build.sh

# 2. Run official MCP Python SDK Streamable HTTP interop test
python3 tests/test_mcp_interop.py
```

### Technical Guides

- [Android App Module Guide](app/README.md)
- [MCP Core & 12 Tools Reference](docs/mcp-tools.md)
- [On-Device Architecture & Security](docs/architecture.md)
- [Troubleshooting](docs/troubleshooting.md)

</details>

---

## 📄 License & Acknowledgements

Licensed under the **[Apache License 2.0](LICENSE)** (Copyright 2026 RickT34).

The DroidBox Android App ships with **zero third-party runtime libraries**, relying only on build-time toolchains and test SDKs:

- **Build Toolchain**: [Kotlin Compiler & Standard Library 2.1.21](https://kotlinlang.org/) (Apache-2.0), [Android SDK Platform 34 & Build Tools](https://developer.android.com/) (Apache-2.0)
- **Interop Testing**: [Model Context Protocol Python SDK](https://github.com/modelcontextprotocol/python-sdk) (MIT)
