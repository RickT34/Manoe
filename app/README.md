# Manoe Android App (`app/`)

Pure-Kotlin, zero-third-party-runtime-dependency Android app (`io.manoe.agent`, ~2.8 MB APK) for autonomous agent phone control (`minSdk 30` / Android 11+, `targetSdk 35`), built around an embedded Streamable HTTP MCP core (`device`, `app`, `act`, `ask_user`, `memory`) paired with a built-in streaming OpenAI-compatible AI runner and live on-screen action HUD.

## Source layout

The [project structure](../docs/project-structure.md) describes package boundaries and state ownership.

* `src/core` builds on the JVM without Android libraries. The built-in runner and the MCP server create separate tool sessions backed by the same device executor and memory store.
* `src/android` contains manifest components, runtime controllers, accessibility and rendering implementations, storage, HUD and feature pages.
* `test` contains the JVM entry point, fixtures and feature suites. The Python SDK check uses `../tests/SdkProbe.kt` and the same core source discovery as the APK.
* `bash app/check-packages.sh` checks core package boundaries. `bash app/build.sh test` runs the JVM tests without packaging the APK.

## Build & Test

Requires JDK 21, `curl`, `unzip`, `python3`, and `aapt2` (auto-bundled on `x86_64`; on `arm64`, install `aapt2` or set `AAPT2=/path/to/aapt2`):

```bash
bash app/build.sh
```

Output: v3-signed APK at `app/build/manoe.apk`.
