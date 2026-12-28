# DroidBox Agent 0.2.0

A separate, opt-in Android client for the HTTPS listener described in [Agent v1](../backend/AGENT_PROTOCOL.md). It uses a user-enabled accessibility service. The IME remains a separate offline APK. No Android shell, automatic service activation, boot receiver, Web port or inbound listener is required.

## Quickstart

From the repository root (no extra mandatory `.env` setup; pass `--ip <LAN IPv4>` if the host has multiple private interfaces):

```sh
./droidbox up
./droidbox login
```

1. Open `http://127.0.0.1:8080`, log in as `operator`, and click **添加设备** to show a single-use QR code (expires in 120s; refreshable; cancelled on close).
2. On the phone, install and open **DroidBox Agent**, tap **扫码配对** (offline camera scan; falls back to **粘贴配对链接** if camera is unavailable/denied, and also handles `droidbox://pair?url=…&pin=…&code=…` VIEW links), verify the server origin and full SHA-256 fingerprint, then tap **确认配对**.
3. Pairing leaves the device offline. Manually enable Accessibility Service and session notifications, then tap **开始远程会话** (persistent **立即停止** notification; revoke anytime from Web or the app).

For manual Compose/native/CLI setup and ADB coexistence, see [docs/agent-mode.md](../docs/agent-mode.md).

## Build

Camera2 supplies luminance frames to ZXing Core 3.5.4 on the device. The build verifies the Maven Central jar against `agent/zxing.lock` and includes its [Apache 2.0 license](assets/zxing-license.txt) in the APK. Scanning requires no Google service or network access. The JVM suite decodes synthetic pairing QR codes at four rotations, with inverted luminance and camera row padding.

From the repository root on Linux with a JDK 21, Bash, curl, unzip, sha256sum and Python 3, run `bash agent/build.sh`. The script uses the version and SHA-256 pins in `ime/toolchain.lock`. ARM64 needs native aapt2 at `/usr/lib/android-sdk/build-tools/debian/aapt2` or an explicit `AAPT2`. On x86-64 it uses the locked Google tool. The JVM tests exercise link validation, pin comparison, deadlines and replay, stale display and foreground checks, protected labels and text selection.

The artifact is `agent/build/droidbox-agent-test.apk`, package `io.droidbox.agent`, minimum API 30, target 35. A local test key is generated separately at `${XDG_CACHE_HOME:-$HOME/.cache}/droidbox-ime/agent-test.p12`. This is a test key with a public password. CI signs with an ephemeral key. Different signing keys cannot update one another's installations. Neither binaries nor key material belong in Git.

## Compatibility

Android 14+ provides a per-window secure capture check. Interactive sessions require this check before sending a hierarchy or dispatching any control. Android 11–13 advertise only `info`, `apps` and `screenshot`, using Android's protected display capture. APKs, device policies and OEM accessibility behavior can further restrict Android capture and background launches. The screen guard conservatively rejects system settings, permission and security screens, password or sensitive nodes, ambiguous overlapping windows and the Agent UI. Password hierarchies are withheld entirely. Screen content is sent to the selected Core, which can retain it. Keep private apps closed. No heuristic can identify every custom sensitive UI.

For `tap`, `swipe` and `input`, Core **must** attach this nested argument from the foreground and native geometry validated for the operation, alongside the ordinary operation fields. Preserve the original checked values through dispatch.

```json
{"expected":{"package":"test.example.field","width":720,"height":1280,"rotation":0}}
```

All four keys are mandatory with exact types. No default or substitution from the current screen is accepted. Missing or malformed values yield `invalid_args`. A change in foreground, window, display dimensions or rotation rejects dispatch. Screenshot buffers must match the native dimensions. Gestures and text edits report Android acceptance only. Stopping disallows subsequent commands but Android cannot retract an already accepted action.

## QA on a dedicated test system

1. Use an isolated test network. Follow the [Core instructions](../backend/AGENT_PROTOCOL.md) to set an HTTPS origin matching the certificate SAN. For a new native test Core use a private data directory, `DROIDBOX_NO_ADB=1`, and set `DROIDBOX_AGENT_LISTEN` to the lab interface. Use the same data directory and origin for the CLI.
2. Install the signed APK manually on an authorized Android 14+ test device. Open **添加设备** on the trusted Web dashboard or run `python -m droidbox.agent_cli pair` from `backend/`. Keep the one-use QR and link private. Tap **扫码配对** to request camera access, or **粘贴配对链接** for manual pairing. A `droidbox://pair?url=…&pin=…&code=…` VIEW link opens the same review. Use only trusted handlers for custom schemes. Check the origin and full fingerprint independently before confirming. Avoid putting live codes in command lines, captures or logs.
3. Check that pairing alone leaves the device offline. Enable the accessibility service and session notification manually from the app. Honor OS restrictions. Tap **开始远程会话** and confirm. Verify the persistent notification names the server and offers **立即停止**. The previous screen returns. Open an ordinary disposable test app locally.
4. From an authenticated local MCP client on the same listener, check `device_list` and pass that explicit Agent ID to every call. Check native dimensions, foreground, tree bounds, PNG and app list. On a disposable field, test clear and insertion into a selection. Check one harmless tap, swipe, Back, launch and observe the resulting UI independently.
5. In a lab Core integration harness omit each expected field and vary package, width, height or rotation after the original observation. No action should reach Android. Exercise secure windows, password fields, permission dialogs and the lock screen with synthetic data. Check error-only replies. Rotate between observation and dispatch. Send a duplicate ID and an expired request. Confirm no replay.
6. Try a wrong pin, hostname mismatch, HTTP link and a redirect in the lab. Verify no credential reaches a different host. Test notification Stop during polling, notification loss, accessibility disable, lock, network loss and process restart. None may resume without another local Start. Unpair with **解除配对**. On a failed remote revoke, separately invalidate the displayed device ID via `python -m droidbox.agent_cli revoke DEVICE_ID`.

7. Check camera denial, missing hardware, backgrounding, rotation, dark and light QR images and a non-pairing QR. Check VIEW delivery both cold and warm. Cancel the confirmation and verify no request is made. While paired, a new link must leave the current pairing and session unchanged.

These Android and Core integration checks require a separate authorized live QA run.
