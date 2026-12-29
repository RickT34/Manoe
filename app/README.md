# Manoe Android App (`app/`)

Pure-Kotlin, zero-third-party-runtime-dependency Android app (`io.manoe.agent`, ~2.4 MB APK) for autonomous agent phone control (`minSdk 30` / Android 11+, `targetSdk 35`), built around an embedded 12-tool MCP core exposed over Streamable HTTP and paired with a built-in streaming OpenAI-compatible AI runner and live on-screen action HUD.

## Modules (`app/src/`)

| File | Responsibility |
| --- | --- |
| `MiniHarness.kt` | Built-in OpenAI Chat Completions tool-calling agent loop with SSE streaming (`stream=true` + JSON fallback), paragraph-opening `ThoughtSummarizer`, unlimited steps by default, multimodal vision forwarding, and instant cancellation |
| `OverlayHud.kt` | Zero-extra-permission `TYPE_ACCESSIBILITY_OVERLAY` two-layer live HUD: pass-through emerald edge glow, tap ripples, control highlight boxes, swipe trails, and top collapsible streaming thought/status card with one-tap Stop (auto-hides during screenshots) |
| `McpEngine.kt` | Embedded 12-tool MCP core (`initialize`, `tools/list`, `tools/call`), serialized execution lane, observation retry, `VisualEvent` emission, and `ApiKeyManager` (`mn_...` tokens) |
| `McpHttpServer.kt` | Pure JDK `ServerSocket` HTTP/1.1 Streamable HTTP server (`/mcp`, `/health`, Bearer auth, chunked & content-length bodies) |
| `UiEngine.kt` | XXE-safe XML hierarchy parser, password redaction, `compact` target summary, `Selector` (`label_contains`, etc.), `XPath`, and UI control signature hashing |
| `Vision.kt` | On-device visual targeting (`T` UI controls + `V` edge-contour detection + `R` 3×3 fallback), 4-slot LRU `SnapshotStore`, `wait_stable` pixel diff, and adaptive lightweight JPEG encoder |
| `AndroidRenderer.kt` | Android `Bitmap` + `Canvas` rendering for `T/V/R` overlays, 0–1000 normalized coordinate grid, and JPEG/PNG compression |
| `Bridge.kt` | Android `AccessibilityService` execution layer: direct in-memory `Bitmap` capture, password/IME masking, gestures, `ACTION_SET_TEXT`, system keys, app launch, and HUD capture isolation |
| `Policy.kt` | Device-local 3-tier security policies (`strict` / `balanced` / `full-access`), window overlap & sensitive-content guards (exempting only Manoe's own HUD), and self-protection of `io.manoe.agent` |
| `ServerService.kt` | Android `ForegroundService` (`specialUse`) keeping the local HTTP server alive in background with a one-tap Stop notification |
| `Vault.kt` | Android Keystore AES-256-GCM encrypted persistence (`manoe.mcp.keys.v1`) for MCP API keys and LLM credentials |
| `UiKit.kt` | Precision Dark Workbench design system (palette, cached native 24dp vector icon loader, ripple buttons, breathing status pills, terminal boxes) |
| `Agent.kt` & `Dashboard.kt` | Application lifecycle, LAN IP discovery, 2-step first-run onboarding wizard, and 3-tab Precision Dark Workbench (`任务` / `连接` / `设置`) |

## Build & Test

Requires JDK 21, `curl`, `unzip`, `python3`, and `aapt2` (auto-bundled on `x86_64`; on `arm64`, install `aapt2` or set `AAPT2=/path/to/aapt2`):

```bash
bash app/build.sh
```

Output: v3-signed APK at `app/build/manoe.apk`.
