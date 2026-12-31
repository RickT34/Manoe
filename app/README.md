# Manoe Android App (`app/`)

Pure-Kotlin, zero-third-party-runtime-dependency Android app (`io.manoe.agent`, ~2.8 MB APK) for autonomous agent phone control (`minSdk 30` / Android 11+, `targetSdk 35`), built around an embedded Streamable HTTP MCP core (`device`, `app`, `act`, `ask_user`, `memory`) paired with a built-in streaming OpenAI-compatible AI runner and live on-screen action HUD.

## Modules (`app/src/`)

| File | Responsibility |
| --- | --- |
| `MiniHarness.kt` | Built-in OpenAI Chat Completions tool-calling agent loop with SSE streaming (`stream=true` + JSON fallback), paragraph-opening `ThoughtSummarizer`, token-based `ContextCompactor`, multi-preset model configs, multimodal vision forwarding, and instant cancellation |
| `HarnessAct.kt` | Unified `device`, `app`, `act`, `ask_user`, and `memory` tool schema, argument validation, batched step execution (`tap`/`hold`/`double`/`drag`/`parallel`/`swipe`/`type`/`key`/`find`/`wait`), adaptive observation timing, transient retries, and `LoopDetector` |
| `McpEngine.kt` | Embedded Streamable HTTP MCP core (`Mcp-Session-Id` lifecycle), serialized execution lane, `VisualEvent` emission, `ApiKeyManager` (`mn_...` tokens with cached hashes and async persistence), and gesture/wait primitives |
| `McpHttpServer.kt` | Pure JDK `ServerSocket` HTTP/1.1 Streamable HTTP server (`/mcp`, `/health`, Bearer auth, session management, chunked & content-length bodies) |
| `UiEngine.kt` | Direct in-process `UiNode` hierarchy model & XML parser, password redaction, `compact` target summary, `Selector` (`text`/`label`/`description`, `*_contains`, `resource_id`, `class_name`, `index`), and UI control signature hashing |
| `Vision.kt` | On-device visual targeting (`T` UI controls + `V` edge-contour detection + `R` 3×3 fallback), 12M-pixel `SnapshotStore` with `batchBaseline`, `wait_stable` & `changed_regions` pixel diff, and 3×3 neighborhood dHash signatures |
| `AndroidRenderer.kt` | Android single-Bitmap `Canvas` rendering for `T/V` overlays, full-screen edge pixel rulers (`ruler`), tap-miss feedback crosshairs, and adaptive JPEG/PNG compression |
| `DeviceBackend.kt` & `AndroidDeviceBackend.kt` | Platform abstraction (`DeviceBackend`) and Android binding passing in-memory `TargetScreen`, `DeviceInfoSnapshot`, and `CapturedFrame` with deadline/cancellation propagation |
| `DeviceProfile.kt` | Android SDK capture-mode selection (default display on Android 11–13, window capture on Android 14+) and OEM permission guidance hints |
| `Bridge.kt` | Android `AccessibilityService` execution layer: direct in-memory `Bitmap` capture, password/IME masking, single/multi-stroke gestures, `ACTION_SET_TEXT`, system keys, app launch/listing, and HUD capture isolation |
| `Policy.kt` & `WindowReview.kt` | Device-local two-tier security policies (`balanced` / `full-access`), window overlap & sensitive-content guards (exempting only Manoe's own HUD), per-run window review prompts, and self-protection of `io.manoe.agent` |
| `OverlayHud.kt` | Zero-extra-permission `TYPE_ACCESSIBILITY_OVERLAY` two-layer live HUD: pass-through emerald edge glow, tap/double-tap ripples, control highlight boxes, swipe/drag/multi-finger trails, and top collapsible streaming thought/status card with Pause/Resume & one-tap Stop (auto-hides during screenshots) |
| `TaskHistory.kt` & `DebugTrace.kt` | Persistent task history with search & continuation, raw event recording, async debug frame capture, and ZIP debug bundle export |
| `ServerService.kt` & `QuickTile.kt` | Android `ForegroundService` (`specialUse`) keeping the local HTTP server and AI tasks alive with a one-tap Stop notification, plus Quick Settings tile toggle |
| `Vault.kt` & `JsonCodec.kt` | Android Keystore AES-256-GCM encrypted persistence (`manoe.mcp.keys.v1`) for MCP API keys and LLM presets, plus zero-dependency JSON parser/encoder |
| `UiKit.kt` | Precision Dark Workbench design system (palette, cached native 24dp vector icon loader, ripple buttons, breathing status pills, terminal boxes) |
| `Agent.kt` & `Dashboard.kt` | Application lifecycle, LAN IP discovery, 2-step first-run onboarding wizard, multi-preset model configuration dialog, and 3-tab Precision Dark Workbench (`任务` / `连接` / `设置`) |

## Build & Test

Requires JDK 21, `curl`, `unzip`, `python3`, and `aapt2` (auto-bundled on `x86_64`; on `arm64`, install `aapt2` or set `AAPT2=/path/to/aapt2`):

```bash
bash app/build.sh
```

Output: v3-signed APK at `app/build/manoe.apk`.
