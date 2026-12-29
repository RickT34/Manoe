<div align="center">

<img src="docs/assets/hero-en.png" alt="Give Manoe an Android task or connect your agent via MCP" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.8.0-0EA5A4?style=flat-square)](app/README.md)
[![Android](https://img.shields.io/badge/Android-11_--_15-3DDC84?style=flat-square&logo=android&logoColor=white)](app/README.md)
[![Core](https://img.shields.io/badge/Core_Protocol-MCP_Streamable_HTTP-0EA5A4?style=flat-square)](docs/mcp-tools.md)
[![License](https://img.shields.io/badge/License-Apache--2.0-D9A441?style=flat-square)](LICENSE)

<p align="center">
  <a href="README.md">中文</a> · <strong>English</strong>
</p>

<p align="center">
  <strong>A complete agent phone-control engine and standard MCP server inside a single ~2.4 MB zero-dependency APK — no PC, no ADB, no Root, ready out of the box</strong><br/>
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

**Manoe** (`manoe`, inspired by French *manœuvre* × Latin *manus*) packs a **built-in streaming AI runner, on-device precision visual targeting, and an open MCP core** into a single **~2.4 MB pure-Kotlin Android APK** — no PC backend, no USB / ADB, no Root:

- **🤖 Standalone AI Runner + Live Screen Visualization**: Plug in any OpenAI-compatible model API and submit natural-language tasks right on your phone's home tab; live thinking summaries and on-screen actions are displayed in real time as it executes.
- **🔌 Lean Yet Powerful MCP Core**: Powered by 12 cohesive standard MCP tools and exposed over **Streamable HTTP MCP** by default — zero-hop `127.0.0.1` for on-device `dsh` / Termux, wireless LAN for Claude / Cursor / Codex on your computer, and secure remote control over the internet with Tailscale.
- **🎯 On-Device Hybrid Visual Targeting**: Combines accessibility trees (`T`), on-device edge-contour visual completion (`V`), 3×3 dense-screen partitioning (`R`), and more (see [Precision Page Targeting](#-precision-page-targeting)).
- **🛡️ Local Safety Guardrails**: Hardware-encrypted key storage, automatic password redaction and black-box masking, and 3 built-in device-local security policies (`strict` / `balanced` / `full-access`).

### Advantages Over Similar Projects

| Dimension | Typical Alternatives (e.g. mobile-mcp / DroidPod / Open-AutoGLM) | **Manoe's Advantages** |
| --- | --- | --- |
| **Footprint & Deployment** | Requires a PC + ADB / cloud relay, or bundles heavy runtimes (tens to ~200 MB) | **~2.4 MB zero-dependency pure-Kotlin single APK** — no PC, no ADB, no Root |
| **Usage Model** | Either MCP-server-only (no built-in AI) or a closed app (no open MCP interface) | **Two-in-one**: built-in streaming AI with live screen HUD, plus a native open MCP core |
| **Complex UI Targeting** | Pure UI trees go blind on canvas/games, or rely on specialized vision models guessing raw pixels | On-device hybrid **UI tree `T` + visual contours `V` + 3×3 tiles `R` + 0–1000 grid + `batch`** |
| **Daily-Driver Safety** | Built mostly for spare/test devices, or exposes broad system privileges via ADB | **Daily-driver friendly**: password masking, Keystore encryption, 3 device-local tamper-proof policies, no Shell |

---

## 📱 Interface Preview

<div align="center">
  <img src="docs/assets/app-screens.png" alt="Manoe task entry and history search, local MCP connection, and permission and security settings" width="100%">
</div>

<p align="center">
  <sub>Manoe v0.8.0 on Redroid 15. From left to right, <strong>Tasks</strong>, <strong>Connect</strong> and <strong>Settings</strong>. The key prefix is masked.</sub>
</p>

---

## 🚀 Quick Start

### Up and Running in 3 Steps

#### Step 1: Install the Manoe APK (Android 11–15)

- Download `manoe-v0.8.0.apk` from [Releases](../../releases) and install it on your phone;
- Or build from source in seconds (Linux / macOS / WSL, JDK 21 only):
  ```bash
  git clone https://github.com/RickT34/Manoe.git && cd Manoe
  bash app/build.sh
  # Output: app/build/manoe.apk
  ```

#### Step 2: Grant Permissions & Pick a Security Policy

1. On first launch, **Manoe** opens a 2-step onboarding wizard (also accessible anytime under **Settings**). Enable **Accessibility Service** and **Notifications** (on Android 13+ / Xiaomi, tap **Open App Info** → `⋮` → **Allow restricted settings** first; setting Battery Optimization to Unrestricted is recommended).
2. Under **Settings**, pick your security policy: `strict` (default for daily phones), `balanced` (recommended for everyday automation), or `full-access` (for controlled devices; requires confirmation).

#### Step 3: Run Tasks Directly or Connect External Agents

- **Run directly on the phone**: On the default **Tasks** tab → tap **Configure Model API** to enter your OpenAI-compatible endpoint/key/model → type your goal and tap **Run Task**. Manoe switches to the background and displays live thinking and action overlays on screen.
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
- **3-Tier Device-Local Policies (Never Modifiable via MCP)**:
  - **`strict` (default)**: Maximum protection for daily phones — blocks lock screens, system/permission/payment packages, notification shade, sensitive keywords, and overlays.
  - **`balanced` (recommended)**: Allows standard apps, launcher, notification shade reads, and `home`/`back` recovery while blocking lock screens and sensitive prompts.
  - **`full-access`**: Requires explicit on-device confirmation; skips package, keyword, and overlay blocks and allows screenshots on the Manoe main screen while **preserving lock-screen checks, password masking, and blocking MCP taps/inputs/UI-tree reads on Manoe's own UI and dialogs**.
- **Explicit Non-Goals**: No shell access, file I/O, APK install/uninstall, force-stop, or clipboard reads. Both the floating HUD and persistent notification provide one-tap **Stop** at any time.
- **Known Text Input Boundaries**: `input_text` uses Android Accessibility's `ACTION_SET_TEXT`, which works reliably across standard native text fields. Some **complex WebViews, custom Canvas/game inputs, or banking/custom security keyboards** may ignore `ACTION_SET_TEXT` (and password fields are intentionally blocked by security policy). In those cases, let the user type manually or interact via UI clicks.

---

## 🎯 Precision Page Targeting

Traditional phone automation often forces a trade-off: relying solely on the accessibility tree (going blind on canvas games and custom icons) or letting models guess raw pixel coordinates (missing targets easily). Manoe combines three targeting engines natively on the phone so agents see clearly before acting:

<div align="center">
  <img src="docs/assets/page-targeting-en.png" alt="Clock app with region R05 enlarged to identify the 5 key as T02 and the resulting 15-minute timer" width="100%">
  <br>
  <sub>Clock screenshots from Redroid 15. The overlays show regions Manoe identified from the screenshot and accessibility tree. Labels vary by screen.</sub>
</div>

- **Hybrid Control + Visual Annotation (`annotate=true`)**:
  - <kbd>T01</kbd>…<kbd>T05</kbd> **Teal boxes**: Accessibility controls verified by identity and geometry before tap dispatch.
  - <kbd>V01</kbd> **Gold boxes**: On-device edge-contour detection catches custom icons and canvas buttons missing from the UI tree, verified by local pixel checks.
  - <kbd>R01</kbd>…<kbd>R09</kbd> **Blue tiles**: Dense screens (>24 targets) partition into a 3×3 grid for `region="R05"` zoom.
- **Normalized Coordinate Grid (`grid=true` + `coord_space="norm1000"`)**: Millisecond-fast 0–1000 ruler without needing a UI tree, ideal for pure canvas games and single-round-trip `batch` sequences.
- **Drift Protection & Stability Wait (`wait_stable=true`)**: Verifies foreground and rotation before snapshot taps, waits for animations to settle, and uses adaptive lightweight JPEG compression by default (pass `quality="low"|"standard"|"high"|"original"` whenever higher detail is needed).

```text
# Tap the 5 key shown above using the zoomed snapshot ID
screen = screenshot(annotate=true)
zoom = screenshot(snapshot_id=screen.snapshot_id, region="R05", annotate=true)
click(snapshot_id=zoom.snapshot_id, target_id="T02")

# Pure Canvas / Game: overlay 0-1000 ruler + batch combo
screenshot(grid=true)      →  batch(steps=[{action:"tap", x:500, y:620, coord_space:"norm1000"}, ...], observe="screenshot", wait_stable=true)
```

---

## 🔧 Developer Docs

<details>
<summary>Expand: Repository layout, build & tests, technical docs</summary>

### Repository Layout

```text
Manoe/
├── app/                     # Pure-Kotlin standalone Android app (~2.4 MB APK, zero runtime deps)
│   ├── src/                 # MiniHarness, OverlayHud, McpHttpServer, McpEngine, UiEngine, Vision, AndroidRenderer, Bridge, Policy, Vault, UiKit, Dashboard
│   ├── test/                # Kotlin JVM + loopback HTTP + SSE MiniHarness integration tests
│   ├── build.sh             # Single-command test, compile, dex, and v3 sign (app/build/manoe.apk)
│   └── toolchain.lock       # SHA-256 pinned Kotlin 2.1.21 and Android Build Tools
├── tests/
│   └── test_mcp_interop.py  # Official MCP Python SDK Streamable HTTP interop test
├── docs/                    # Architecture, 12 MCP tools reference, troubleshooting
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

- [Android App Module Guide](app/README.md)
- [MCP Core & 12 Tools Reference](docs/mcp-tools.md)
- [On-Device Architecture & Security](docs/architecture.md)
- [Troubleshooting (incl. Tailscale Remote & Input Boundaries)](docs/troubleshooting.md)

</details>

---

## 📄 License & Acknowledgements

Licensed under the **[Apache License 2.0](LICENSE)** (Copyright 2026 RickT34).

The Manoe Android App ships with **zero third-party runtime libraries**, relying only on build-time toolchains and test SDKs:

- **Build Toolchain**: [Kotlin Compiler & Standard Library 2.1.21](https://kotlinlang.org/) (Apache-2.0), [Android SDK Platform 34 & Build Tools](https://developer.android.com/) (Apache-2.0)
- **Interop Testing**: [Model Context Protocol Python SDK](https://github.com/modelcontextprotocol/python-sdk) (MIT)
