<div align="center">

<img src="docs/assets/hero-en.png" alt="Give Manoe an Android task or connect your agent via MCP" width="100%">

<br/>

[![Version](https://img.shields.io/badge/Android_App-v0.9.0-0EA5A4?style=flat-square)](app/README.md)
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
- **🛡️ Local Safety Guardrails**: Hardware-encrypted key storage, automatic password redaction and black-box masking, and two device-local security policies (`balanced` / `full-access`).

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

- Download `manoe-v0.9.0.apk` from [Releases](../../releases) and install it on your phone;
- Or build from source in seconds (Linux / macOS / WSL, JDK 21 only):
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
- **two-tier Device-Local Policies (Never Modifiable via MCP)**:
  - **`balanced` (default)**: Allows standard apps, launcher, notification shade reads, and `home`/`back` recovery while blocking lock screens and sensitive prompts. For eligible overlapping windows, you can allow one tool call, allow access for this run, or deny access. External MCP clients never inherit these decisions.
  - **`full-access`**: Requires explicit on-device confirmation; skips package, keyword, and overlay blocks and allows screenshots on the Manoe main screen while **preserving lock-screen checks, password masking, and blocking MCP taps/inputs/UI-tree reads on Manoe's own UI and dialogs**.
- **Explicit Non-Goals**: No shell access, file I/O, APK install/uninstall, force-stop, or clipboard reads. Both the floating HUD and persistent notification provide one-tap **Stop** at any time.
- **Known Text Input Boundaries**: `input_text` uses Android Accessibility's `ACTION_SET_TEXT`, which works reliably across standard native text fields. Some **complex WebViews, custom Canvas/game inputs, or banking/custom security keyboards** may ignore `ACTION_SET_TEXT` (and password fields are intentionally blocked by security policy). In those cases, let the user type manually or interact via UI clicks.

---

## 🎯 Precision Page Targeting

By default, `screenshot()` returns an image and a compact UI tree. An agent can tap a `target_id` from `ui.targets` or use native center coordinates in `batch`. Manoe tries visual annotation when the region has no actionable controls or only one or two small navigation buttons or unlabeled icons.

<div align="center">
  <img src="docs/assets/page-targeting-en.png" alt="Stopwatch screen, optional labels identifying Start as T06, and the running stopwatch" width="100%">
  <br>
  <sub>Redroid 15 stopwatch. The middle image redraws the app labels and omits system bar labels. Start is T06 in both views of this snapshot. IDs may change on a new capture.</sub>
</div>

- **Optional labels**. Pass an existing `snapshot_id` and `annotate=true` to draw controls (T) and visual candidates (V) on the saved frame. The two sets use independent IDs. Manoe checks T control identity and tolerates animations on V targets by default. Use `strict_snapshot=true` for extra pixel checks or `annotate=false` to suppress labels.
- **Explicit zoom**. Cropping requires a `region`. Specify a target ID, image coordinates or a tile such as `R05` for the center of the 3×3 grid.
- **Normalized Coordinate Grid (`grid=true` + `coord_space="norm1000"`)**: Millisecond-fast 0–1000 ruler without needing a UI tree, ideal for pure canvas games and single-round-trip `batch` sequences.
- **Drift Protection & Stability Wait (`wait_stable=true`)**: Verifies foreground and rotation before snapshot taps, waits for animations to settle, and uses adaptive lightweight JPEG compression by default (pass `quality="low"|"standard"|"high"|"original"` whenever higher detail is needed).

```text
# Tap Start using its ID from ui.targets in this snapshot
screen = screenshot()
click(snapshot_id=screen.snapshot_id, target_id="T06")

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
