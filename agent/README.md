# DroidBox Agent 0.4.1

A separate, opt-in Android client for [Agent v1](../backend/AGENT_PROTOCOL.md). Web uses `/ui/`, MCP uses `/mcp` and the Agent posts only to `/agent/v1/` on the same origin. The IME remains a separate offline APK.

## Quickstart

From the repository root (no extra mandatory `.env` setup; pass `--ip <LAN IPv4>` if the host has multiple private interfaces):

```sh
./droidbox up
./droidbox login
```

1. Open the launcher's dashboard URL ending in `/ui/`, sign in as `operator`, and click **添加设备** for a private single-use QR code. It expires in two minutes.
2. Open **DroidBox Agent** on the phone. Tap **扫码配对** or **粘贴配对链接**, verify the origin and review the connection mode below before confirming.
3. Pairing leaves the device offline. Manually enable Accessibility Service and session notifications, then tap **开始远程会话** (persistent **立即停止** notification; revoke anytime from Web or the app).

## Connection modes

- **Trusted LAN HTTP** exposes the pairing code, device token, screen data and commands to interception and alteration. Only use an isolated network you trust. Check the warning box and tap **允许 HTTP 配对**. Android permits cleartext at the manifest level because the operator selects the address at runtime. The Agent restricts HTTP to literal RFC 1918 IPv4 addresses over non-VPN Wi-Fi or Ethernet and to numeric IPv4 loopback. Loopback means the Android device itself. HTTP uses no DNS or proxy. A private IP alone cannot authenticate your server.
- **Proxy HTTPS** uses `DROIDBOX_PUBLIC_URL=https://desk.example.org` with no path. Terminate TLS at the operator's proxy, preserve the three paths and keep the upstream private. Android verifies the certificate chain and hostname.
- **Legacy pinned HTTPS** uses `DROIDBOX_AGENT_ORIGIN`. Verify the full SHA-256 fingerprint independently. The app requires the pinned leaf, its validity and hostname, including for self-signed certificates. Existing encrypted pinned records stay pinned.

New links use `droidbox://pair?url=…&code=…`. A `pin` field selects pinned HTTPS only. No redirects or protocol fallback are allowed. To change origins or trust modes, revoke and pair again. For Chinese setup, port migration (`DROIDBOX_PORT` > `MCP_PORT` > `WEB_PORT` > `8080`) and reverse-proxy Nginx examples, see [docs/agent-mode.md](../docs/agent-mode.md).

## Build

Camera2 supplies luminance frames to ZXing Core 3.5.4 on the device. The build verifies the Maven Central jar against `agent/zxing.lock` and includes its [Apache 2.0 license](assets/zxing-license.txt) in the APK. Scanning requires no Google service or network access. The JVM suite decodes synthetic pairing QR codes at four rotations, with inverted luminance and camera row padding.

From the repository root on Linux with a JDK 21, Bash, curl, unzip, sha256sum and Python 3, run `bash agent/build.sh`. The script uses the version and SHA-256 pins in `ime/toolchain.lock`. ARM64 needs native aapt2 at `/usr/lib/android-sdk/build-tools/debian/aapt2` or an explicit `AAPT2`. On x86-64 it uses the locked Google tool. The JVM tests exercise link validation, pin comparison, deadlines and replay, stale display and foreground checks, protected labels and text selection.

The artifact is `agent/build/droidbox-agent-test.apk`, package `io.droidbox.agent`, minimum API 30, target 35. A local test key is generated separately at `${XDG_CACHE_HOME:-$HOME/.cache}/droidbox-ime/agent-test.p12`. This is a test key with a public password. CI signs with an ephemeral key. Different signing keys cannot update one another's installations. Neither binaries nor key material belong in Git.

## Compatibility

Android 11 and later advertise all nine capabilities during a user-started session: `info`, `apps`, `screenshot`, `tree`, `tap`, `swipe`, `input`, `key` and `open`. The notification's Stop button ends access. Device policies and OEM accessibility behavior can further restrict capture and background launches.

Android 11–13 use display capture and cannot directly verify another window's secure flag. Android 14+ uses per-window capture. Both paths check the app interior for visible detail before sharing content or controlling the app. Blank or ambiguous frames can block access even on an ordinary page. The guard excludes the keyboard and system bars, rejects permission dialogs, sensitive fields and overlapping windows, and withholds password hierarchies entirely. Keep private apps closed. The selected Core can retain shared content, and no heuristic can identify every sensitive screen.

When foreground checks fail, `device_info` still reports device and display diagnostics with empty package and activity fields. The launchable app catalog remains available. From the focused Agent dashboard, an explicit `app(action="open")` can launch an eligible application without exposing the dashboard or enabling other controls there.

For `tap`, `swipe` and `input`, Core **must** attach this nested argument from the foreground and native geometry validated for the operation, alongside the ordinary operation fields. Preserve the original checked values through dispatch.

```json
{"expected":{"package":"test.example.field","width":720,"height":1280,"rotation":0}}
```

All four keys are mandatory with exact types. No default or substitution from the current screen is accepted. Missing or malformed values yield `invalid_args`. A change in foreground, window, display dimensions or rotation rejects dispatch. Screenshot buffers must match the native dimensions. Gestures and text edits report Android acceptance only. Stopping disallows subsequent commands but Android cannot retract an already accepted action.

## QA on a dedicated test system

1. Use a dedicated network and the [Core instructions](../backend/AGENT_PROTOCOL.md). Use a private data directory and `DROIDBOX_NO_ADB=1`. Keep the CLI and server configuration identical.
2. Test both Android 11–13 and Android 14+ on authorized devices. Install the signed APK and check both new link formats and legacy pinned HTTPS with fresh codes. Verify that HTTP confirmation starts disabled and that cancel sends no request. Avoid putting live codes in command lines, captures or logs.
3. Check that pairing alone leaves the device offline. Enable the accessibility service and session notification manually from the app. Honor OS restrictions. Tap **开始远程会话** and confirm. Verify the persistent notification names the server and offers **立即停止**. The previous screen returns. Open an ordinary disposable test app locally.
4. From an authenticated local MCP client on the same listener, check `device_list` and pass that explicit Agent ID to every call. Check native dimensions, foreground, tree bounds, PNG and app list. On a disposable field, test clear and insertion into a selection. Check one harmless tap, swipe, Back, launch and observe the resulting UI independently.
5. In a lab Core integration harness omit each expected field and vary package, width, height or rotation after the original observation. No action should reach Android. Exercise secure windows, password fields, permission dialogs and the lock screen with synthetic data. Check error-only replies. Rotate between observation and dispatch. Send a duplicate ID and an expired request. Confirm no replay.
6. Try a wrong pin, hostname mismatch, HTTP link and a redirect in the lab. Verify no credential reaches a different host. Test notification Stop during polling, notification loss, accessibility disable, lock, network loss and process restart. None may resume without another local Start. Unpair with **解除配对**. On a failed remote revoke, separately invalidate the displayed device ID via `python -m droidbox.agent_cli revoke DEVICE_ID`.

7. Check camera denial, missing hardware, backgrounding, rotation, dark and light QR images and a non-pairing QR. Check VIEW delivery both cold and warm. Cancel the confirmation and verify no request is made. While paired, a new link must leave the current pairing and session unchanged.

These Android and Core integration checks require a separate authorized live QA run.
