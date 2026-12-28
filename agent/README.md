# DroidBox Agent 0.1.0

A separate, opt-in Android client for the HTTPS listener described in [Agent v1](../backend/AGENT_PROTOCOL.md). It uses a user-enabled accessibility service. The IME remains a separate offline APK. No Android shell, automatic service activation, boot receiver, Web port or inbound listener is required.

## Build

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
2. Install the signed APK manually on an authorized Android 14+ test device. From `backend/`, run `python -m droidbox.agent_cli pair`. Keep the two-minute one-use link private. Paste it into **配对链接**, enter a recognizable name, tap **核对服务器和证书**, and compare the origin and full DER SHA-256 via a trusted channel. Confirm only if both match. Do not store links, tokens, app content or screenshots in test logs.
3. Check that pairing alone leaves the device offline. Enable the accessibility service and session notification manually from the app. Honor OS restrictions. Tap **开始远程会话** and confirm. Verify the persistent notification names the server and offers **立即停止**. The previous screen returns. Open an ordinary disposable test app locally.
4. From an authenticated local MCP client on the same listener, check `device_list` and pass that explicit Agent ID to every call. Check native dimensions, foreground, tree bounds, PNG and app list. On a disposable field, test clear and insertion into a selection. Check one harmless tap, swipe, Back, launch and observe the resulting UI independently.
5. In a lab Core integration harness omit each expected field and vary package, width, height or rotation after the original observation. No action should reach Android. Exercise secure windows, password fields, permission dialogs and the lock screen with synthetic data. Check error-only replies. Rotate between observation and dispatch. Send a duplicate ID and an expired request. Confirm no replay.
6. Try a wrong pin, hostname mismatch, HTTP link and a redirect in the lab. Verify no credential reaches a different host. Test notification Stop during polling, notification loss, accessibility disable, lock, network loss and process restart. None may resume without another local Start. Unpair with **解除配对**. On a failed remote revoke, separately invalidate the displayed device ID via `python -m droidbox.agent_cli revoke DEVICE_ID`.

These Android and Core integration checks require a separate authorized live QA run.
