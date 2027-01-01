<div align="center">

<img src="docs/assets/hero-en.png" alt="Give Manoe an Android task or connect your agent via MCP" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.9.5-0EA5A4?style=flat-square)](app/README.md)
[![Android](https://img.shields.io/badge/Android-11_--_17-3DDC84?style=flat-square&logo=android&logoColor=white)](app/README.md)
[![Core](https://img.shields.io/badge/Core_Protocol-MCP_Streamable_HTTP-0EA5A4?style=flat-square)](docs/mcp-tools.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-D9A441?style=flat-square)](LICENSE)

<p align="center">
  <a href="README.md">中文</a> · <strong>English</strong>
</p>

<p align="center">
  <strong>A complete agent phone-control engine and standard MCP server inside a single ~2.8 MB zero-dependency APK — no PC, no ADB, no Root, ready out of the box</strong><br/>
</p>

<p align="center">
  <a href="#-why-manoe">Why Manoe</a> ·
  <a href="#-interface-preview">Interface Preview</a> ·
  <a href="#-quick-start">Quick Start</a> ·
  <a href="#-ways-to-connect--remote-access">Connect &amp; Remote</a> ·
  <a href="#-privacy-security--input-boundaries">Security &amp; Limits</a> ·
  <a href="#-precision-page-targeting">Page Targeting</a> ·
  <a href="#-developer-docs">Developer Docs</a>
</p>

</div>

---

## 🌟 Why Manoe?

**Manoe** (`manoe`, inspired by French *manœuvre* × Latin *manus*) packs a **built-in streaming AI runner, on-device precision visual targeting, and an open MCP core** into a single **~2.8 MB pure-Kotlin Android APK** — no PC backend, no USB / ADB, no Root:

- **🤖 Standalone AI Runner + Live Screen Visualization**: Manage multiple OpenAI-compatible model presets with one-tap connectivity & model discovery, and run natural-language tasks directly from the home tab with real-time thinking overlays, automatic context compaction, searchable task continuation, and ZIP debug bundle export.
- **🔌 Lean Yet Powerful MCP Core**: Powered by `device`, `app`, `act`, `ask_user`, and `memory` — supporting multi-step gesture batches (tap/hold/double/drag/multi-finger), selectors, and timed waits — exposed over **Streamable HTTP MCP** by default: zero-hop `127.0.0.1` for on-device `dsh` / Termux, wireless LAN for Claude / Cursor / Codex on your computer, and secure remote control over the internet with Tailscale.
- **App memory**. The built-in agent and external MCP clients share notes stored on the phone. Use the Memory tab to search by app, edit or delete notes, and set expiration dates.
- **Visual targeting and automatic waits**. Manoe combines accessibility controls (`T`) with button fills and contours (`V`). It waits briefly for controls to settle after a batch and retries temporarily blank captures during app transitions. See [Precision Page Targeting](#-precision-page-targeting).
- **🛡️ Local Safety Guardrails**: Hardware-encrypted key storage, automatic password redaction and black-box masking, two device-local security policies (`balanced` / `full-access`), and per-run window overlap review.

### Advantages Over Similar Projects

| Dimension | Typical Alternatives (e.g. mobile-mcp / DroidPod / Open-AutoGLM) | **Manoe's Advantages** |
| --- | --- | --- |
| **Footprint & Deployment** | Requires a PC + ADB / cloud relay, or bundles heavy runtimes (tens to ~200 MB) | **~2.8 MB zero-dependency pure-Kotlin single APK** — no PC, no ADB, no Root |
| **Usage Model** | Either MCP-server-only (no built-in AI) or a closed app (no open MCP interface) | **Two-in-one**: built-in streaming AI with live screen HUD, plus a native open MCP core |
| **Complex UI Targeting** | Pure UI trees go blind on canvas/games, or rely on specialized vision models guessing raw pixels | On-device hybrid **UI tree `T` + visual contours `V` + 3×3 tiles `R` + pixel rulers + batched `act`** |
| **Daily-Driver Safety** | Built mostly for spare/test devices, or exposes broad system privileges via ADB | **Daily-driver friendly**: password masking, Keystore encryption, 2 device-local tamper-proof policies, no Shell |

---

## 📱 Interface Preview

<div align="center">
  <img src="docs/assets/app-screens.png" alt="Manoe task entry, per-app notes, MCP connection, and permission settings" width="100%">
</div>

<p align="center">
  <sub>Manoe v0.9.5 on Redroid 15 with sample data. From left to right, <strong>Tasks</strong>, <strong>Memory</strong>, <strong>Connect</strong> and <strong>Settings</strong>.</sub>
</p>

---

## 🚀 Quick Start

### Up and Running in 3 Steps

#### Step 1: Install the Manoe APK (Android 11–17)

- Download a published APK from [Releases](../../releases) and install it on your phone.
- Alternatively, build v0.9.5 from source on Linux, macOS or WSL with JDK 21, curl, unzip and Python 3.
  ```bash
  git clone https://github.com/RickT34/Manoe.git && cd Manoe
  bash app/build.sh
  # Output: app/build/manoe.apk
  ```

#### Step 2: Grant Permissions & Pick a Security Policy

1. On first launch, **Manoe** opens a 2-step onboarding wizard (also accessible anytime under **Settings**). Enable **Accessibility Service** and **Notifications** (on Android 13+ / Xiaomi, tap **Open App Info** → `⋮` → **Allow restricted settings** first; setting Battery Optimization to Unrestricted is recommended).
2. Under **Settings**, keep `balanced` for everyday use or confirm `full-access` on a controlled device.

#### Step 3: Run Tasks Directly or Connect External Agents

- **Run directly on the phone**: On the default **Tasks** tab → tap **Configure Model API** to enter your OpenAI-compatible endpoint/key/model → type your goal and tap **Run Task**. Manoe switches to the background and displays live thinking and action overlays on screen.

Use **Configure Model API → Protocol** to override the default. Switching providers selects the new provider's default. Upgrades preserve saved protocols. For older profiles without a protocol, Manoe checks for a trailing `/responses` or `/chat/completions` before applying the provider default.

- **OpenAI and Qwen (mainland China and international)** default to the Responses API with `previous_response_id`. Selecting Responses for a custom endpoint also enables continuation. Requests set `store: true`, so providers may retain conversations and screenshots. If a previous response expires, Manoe uses local history for the rest of the task.
- **DeepSeek, Kimi, OpenRouter and Ollama (0.13.3 or later)** default to stateless Responses with `store: false` and send the local context on each turn.
- **Gemini, SiliconFlow and custom endpoints** default to Chat Completions. Select this protocol if your model or gateway lacks Responses support. Model discovery checks only `/models` and cannot verify protocol or continuation support.
- **Connect via the open MCP core**: Open the **Connect** tab → tap **Start MCP Server** (listens on `0.0.0.0:18080` by default) → tap a key → **Copy Agent Config Prompt** and send it to your AI agent (or tap **Copy Token** to configure manually).

---

## 🌐 Ways to Connect & Remote Access

| Scenario | Endpoint | Notes |
| --- | --- | --- |
| **Built-In Autonomous AI Runner** | In-process MCP core | Configure any OpenAI-compatible API on the **Tasks** tab; vision or UI-tree-only, unlimited steps by default |
| **On-Device Agent (`dsh` / Termux)** | `http://127.0.0.1:18080/mcp` | Zero network hop, works offline, shares keys & local policies |
| **LAN Desktop Agent (Claude / Cursor / Codex)** | `http://<phone-lan-ip>:18080/mcp` | Wireless direct connection over the same Wi-Fi — no USB or ADB |
| **Remote Over Internet (via Tailscale)** | `http://<phone-tailscale-ip>:18080/mcp` | End-to-end encrypted WireGuard mesh without exposing public ports |

```json
{
  "url": "http://<phone-ip-tailscale-ip-or-127.0.0.1>:18080/mcp",
  "headers": {
    "Authorization": "Bearer <Token copied from App>"
  }
}
```

---

## 🛡️ Privacy, Security & Input Boundaries

Control and safety boundaries stay **100% on your device**:

- **No Cloud Relay**: The MCP server runs purely on loopback or your private network. The built-in AI runner talks directly only to the model API you configure.
- **Mandatory Bearer Auth + Keystore Encryption**: Every `/mcp` request requires a valid Bearer token (`mn_...`) with per-client key creation and revocation. API keys and LLM credentials are encrypted via Android Keystore AES-256-GCM; the app UI enables `FLAG_SECURE` by default, and sensitive dialogs always keep `FLAG_SECURE` enabled.
- **Two-Tier Device-Local Policies (Never Modifiable via MCP)**:
  - **`balanced` (default)**: Allows standard apps, launcher, notification shade reads, and `home`/`back` recovery while blocking lock screens and sensitive prompts. For eligible overlapping windows, you can allow one tool call, allow access for this run, or deny access. External MCP clients never inherit these decisions.
  - **`full-access`**: Requires explicit on-device confirmation; skips package, keyword, and overlay blocks and allows screenshots on the Manoe main screen while **preserving lock-screen checks, password masking, and blocking MCP taps/inputs/UI-tree reads on Manoe's own UI and dialogs**.
- **Explicit Non-Goals**: No shell access, file I/O, APK install/uninstall, force-stop, or clipboard reads. Both the floating HUD and persistent notification provide one-tap **Stop** at any time.
- **Known Text Input Boundaries**: `type` uses Android Accessibility's `ACTION_SET_TEXT`, which works reliably across standard native text fields. Some **complex WebViews, custom Canvas/game inputs, or banking/custom security keyboards** may ignore `ACTION_SET_TEXT` (and password fields are intentionally blocked by security policy). In those cases, let the user type manually or interact via UI clicks.

---

## 🎯 Precision Page Targeting

Call `act({"steps":[]})` to inspect the screen. In the example below, the 15-minute button moves into the old position of the 25-minute button. Check the latest labels, then call `act({"steps":[{"tap":"V01"}]})` to select 25 minutes. External clients must keep the `Mcp-Session-Id` returned at initialization.

<div align="center">
  <img src="docs/assets/page-targeting-en.png" alt="A timer dialog moves down. Manoe labels the 15, 25 and 45 minute buttons V03, V01 and V02." width="100%">
  <br>
  <sub>Timer test scene with labels rendered by Manoe v0.9.5 on Redroid 15. A <code>V</code> label marks a visual candidate. Some candidates, such as headings, may not be interactive.</sub>
</div>

- **Automatic waits**. Each `act` call accepts up to 20 steps. After a batch or an app launch, Manoe compares control positions across samples and checks long edges on visual surfaces. Background animations can keep playing. End with `{"wait":0}` to observe immediately or specify 0 to 60000 ms to override the automatic wait.
- **Target checks**. Crops of the same screenshot reuse matching IDs where possible. If Manoe detects a clear shift before a visual tap, it skips the action and returns `visual_target_changed`. Similar buttons can move into each other’s positions undetected. Locate the target again after a layout change.
- **Capture retries**. Manoe retries temporarily blank screenshots and transient capture failures up to three times during loading. It never repeats the launch or gesture. A locked screen, a protected page or an explicit capture denial stops the operation immediately.
- **Full-Screen Coordinates & Zoom**: Pixel coordinates always reference the latest full screenshot, even after zooming with `observe.region` (`T`/`V` ID, `R01`–`R09` tile, or pixel box), and edge rulers display full-screen pixel positions directly. All screenshots use `standard` with rulers enabled by default. Areas with at most two accessible controls get automatic T/V labels. Use `observe.annotate=true` to request labels anywhere, or disable both with `{"steps":[],"observe":{"annotate":false,"ruler":false}}`.
- **Tap Feedback & Manual Handoff**: Taps that produce no visible change mark the landing spot on the screenshot and can auto-zoom on repeated misses. When `ask_user` is returned, display the message and wait for the user before resuming. See the [Tool Reference](docs/mcp-tools.md).

## 🔧 Developer Docs

<details>
<summary>Expand: Repository layout, build & tests, technical docs</summary>

### Repository Layout

```text
Manoe/
├── app/                     # Pure-Kotlin standalone Android app (~2.8 MB APK, zero runtime deps)
│   ├── src/                 # MiniHarness, ToolSession, DeviceExecutor, McpHttpServer, UiEngine, Vision, AndroidRenderer, Bridge, Policy, WindowReview, DeviceProfile, OverlayHud, TaskHistory, DebugTrace, Vault, Dashboard
│   ├── test/                # Kotlin JVM + loopback HTTP + SSE MiniHarness integration tests
│   ├── build.sh             # Single-command test, compile, dex, and v3 sign (app/build/manoe.apk)
│   └── toolchain.lock       # SHA-256 pinned Kotlin 2.1.21 and Android Build Tools
├── tests/
│   └── test_mcp_interop.py  # Official MCP Python SDK Streamable HTTP interop test
├── docs/                    # Product spec, architecture, MCP tools reference, troubleshooting
└── AGENTS.md                # AI agent onboarding guide
```

### Build & Test

```bash
# 1. Run Kotlin JVM / HTTP / MiniHarness tests and build signed APK (app/build/manoe.apk)
bash app/build.sh

# 2. Run official MCP Python SDK Streamable HTTP interop test
python3 tests/test_mcp_interop.py
```

### Technical Guides

- [Product Features (Chinese)](docs/product-spec.md)
- [Android App Module Guide](app/README.md)
- [MCP Core & Tool Reference](docs/mcp-tools.md)
- [On-Device Architecture & Security](docs/architecture.md)
- [Troubleshooting (incl. Tailscale Remote & Input Boundaries)](docs/troubleshooting.md)

</details>

---

## 📄 License & Acknowledgements

Licensed under the **[Apache License 2.0](LICENSE)** (Copyright 2026 RickT34).

The Manoe Android App ships with **zero third-party runtime libraries**, relying only on build-time toolchains and test SDKs:

- **Build Toolchain**: [Kotlin Compiler & Standard Library 2.1.21](https://kotlinlang.org/) (Apache-2.0), [Android SDK Platform 34 & Build Tools](https://developer.android.com/) (Apache-2.0)
- **Interop Testing**: [Model Context Protocol Python SDK](https://github.com/modelcontextprotocol/python-sdk) (MIT)
