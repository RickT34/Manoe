# DroidBox IME 0.2.0

Run `bash ime/build.sh` from the repository root on Linux. CI needs JDK 21, Bash, curl, unzip, sha256sum and Python 3. The script verifies the downloads in `toolchain.lock`, runs JVM tests, compiles Kotlin, builds DEX, aligns the APK, signs it and verifies its signature. It uses SDK 34 resources for compatibility with Debian aapt2 and targets API 35 with API 26 minimum (`versionCode=2`). On x86-64 it extracts Google's aapt2. On ARM64 install a native aapt2 at `/usr/lib/android-sdk/build-tools/debian/aapt2` or set `AAPT2` to its path.

The artifact is `ime/build/droidbox-ime-test.apk` (bundled in `core` as `/app/droidbox-ime.apk`). It also contains `io.droidbox.ime.AppCatalog`, which Core can run via `app_process` on the ADB shell to read default and Simplified Chinese app labels without installing the IME. Downloads and the local test key live under `${XDG_CACHE_HOME:-$HOME/.cache}/droidbox-ime`. The test password is public. Never publish the key or use this signing configuration for production. Each fresh cache creates a distinct test key; upgrading from `versionCode=1` or a differently signed test build requires uninstalling the old `io.droidbox.ime` package first. CI should retain only the test APK as an artifact. No emulator, daemon or device is needed to build.

## Backend contract

The component is `io.droidbox.ime/.DroidBoxIme`. Android must enable and select it for the target user. It has no keyboard UI. Restore the user's previous IME after use. Only shell UID 2000 or root UID 0 with DUMP permission may call the provider.

Resolve the device through Core, serialize operations on its lane and pin every command to the same validated ADB transport ID. Abort on disconnect or transport change. Never fall back to a default device. Use a subprocess argument vector, numeric Android user and transport IDs, and the exact method and extra syntax below. No broadcasts, network listener or raw text arguments. Suppress command logging, exceptions containing argv and shell history. Base64 is reversible and may be visible in process arguments.

```sh
adb -t "$TRANSPORT_ID" shell content call --user "$USER_ID" --uri content://io.droidbox.ime --method ready
adb -t "$TRANSPORT_ID" shell content call --user "$USER_ID" --uri content://io.droidbox.ime --method insert \
  --extra request_id:s:"$REQUEST_ID" --extra focus:s:"$FOCUS" --extra payload:s:"$PAYLOAD"
```

`status` and `ready` take no extras. Expect a Bundle with `code=ready` and `focus` as 32 lowercase hex digits, or `code=not_ready`. Confirm the intended editor independently before acquiring the token. Keep the same token for that interaction. Every input start or restart and every 256 distinct mutation IDs rotates the token. Finish, unbind and destruction invalidate it. A focus change requires a fresh target check.

All mutations require string extras `focus` and `request_id` (a new random 32-digit lowercase hex value per operation). The IME consumes IDs once per token, including unsuccessful attempts. No payloads are retained in the replay cache.

- `insert` commits at the selection. `append` moves to the end. `replace` selects the entire field. Each requires `payload:s:VALUE`, canonical unpadded URL-safe Base64 of 1 to 8192 strict UTF-8 bytes, and optionally accepts `editor_action:s:<search|done|next|go|send|enter>`. Single-line fields reject CR and LF. Respect smaller transport command limits.
- `clear` selects all and commits empty text. `delete` requires `count:s:N` from 1 to 1024 in decimal and deletes that many preceding Unicode code points at a collapsed cursor. Whole-field edits and deletion require readable full text up to 16384 UTF-16 units. Password fields skip extraction.
- Standalone `search` and `enter` dispatch the advertised action when permitted (`enter` commits LF on multiline fields). When `editor_action` is attached to `insert`/`append`/`replace`, non-multiline actions (`search`, `done`, `go`, `next`, `send`, `enter`) run only after full-text readback verifies the expected change and `imeOptions` advertises that exact action without `IME_FLAG_NO_ENTER_ACTION` or custom `actionId`; multiline `enter` appends LF and verifies text. Password or unreadable fields reject attached `editor_action` with `unsupported`. No automatic submit follows a text edit without an explicit `editor_action`.

Parse the returned Bundle by key in either order. A process exit code alone cannot confirm delivery. No result contains editor text. The main-thread deadline is 2500 ms. Allow extra time for ADB and process startup.

- `verified` means a changed full-text snapshot matched the expected edit (including multiline `editor_action=enter`). `accepted` means the editor acknowledged dispatch without proof of a change. `action_accepted` means the edit verified and the explicit `editor_action` was dispatched. Standalone actions can only be `accepted`.
- `invalid`, `not_ready`, `stale_focus`, `duplicate` and `unsupported` reject the command. A duplicate says nothing about the original outcome.
- Treat `unknown`, malformed or missing replies, timeout, and transport failure as indeterminate. A selection or write may already have happened. Never automatically replay, switch targets or fall back to another input mechanism.

## Validation

The JVM tests cover protocol parsing, caller policy, editor behavior, focus changes, expiry and replay. Android integration still needs a controlled test of shell permission, IME selection, focus switching between applications, password fields, readback and custom editors. The framework and editor ultimately control delivery.
