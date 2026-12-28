# DroidBox Android App (`app/`)

Pure-Kotlin, zero-third-party-runtime-dependency Android app for autonomous agent phone control (`minSdk 30` / Android 11+, `targetSdk 35`), built around an embedded 12-tool MCP core exposed over Streamable HTTP and paired with a built-in OpenAI-compatible AI runner.

## Modules (`app/src/`)

| File | Responsibility |
| --- | --- |
| `MiniHarness.kt` | Built-in OpenAI Chat Completions tool-calling agent loop (unlimited steps by default, multimodal vision screenshot forwarding, history trimming, instant cancellation) |
| `McpEngine.kt` | Embedded 12-tool MCP core (`initialize`, `tools/list`, `tools/call`), serialized execution lane, observation retry, and `ApiKeyManager` |
| `McpHttpServer.kt` | Pure JDK `ServerSocket` HTTP/1.1 Streamable HTTP server (`/mcp`, `/health`, Bearer auth, chunked & content-length bodies) |
| `UiEngine.kt` | XXE-safe XML hierarchy parser, password redaction, `compact` target summary, `Selector` (`label_contains`, etc.), `XPath`, and UI control signature hashing |
| `Vision.kt` | On-device visual targeting (`T` UI controls + `V` edge-contour detection + `R` 3×3 fallback), 4-slot LRU `SnapshotStore`, `wait_stable` pixel diff, and adaptive lightweight JPEG encoder |
| `AndroidRenderer.kt` | Android `Bitmap` + `Canvas` rendering for `T/V/R` overlays, 0–1000 normalized coordinate grid, and JPEG/PNG compression |
| `Bridge.kt` | Android `AccessibilityService` execution layer: direct in-memory `Bitmap` capture, password/IME masking, gestures, `ACTION_SET_TEXT`, system keys, app launch |
| `Policy.kt` | Device-local 3-tier security policies (`strict` / `balanced` / `full-access`), window overlap & sensitive-content guards, self-protection of `io.droidbox.agent` |
| `ServerService.kt` | Android `ForegroundService` (`specialUse`) keeping the local HTTP server alive in background with a one-tap Stop notification |
| `Vault.kt` | Android Keystore AES-256-GCM encrypted persistence for MCP API keys and LLM API credentials |
| `Agent.kt` & `Dashboard.kt` | Application lifecycle, LAN IP discovery, and 4-tab card UI (`概览` / `AI 任务` / `密钥与设置` / `权限与工具`) |

## Build & Test

Requires JDK 21, `curl`, `unzip`, `python3`, and `aapt2` (auto-bundled on `x86_64`; on `arm64`, install `aapt2` or set `AAPT2=/path/to/aapt2`):

```bash
bash app/build.sh
```

Output: v3-signed APK at `app/build/droidbox.apk`.
