# DroidBox Agent v1

The Agent is a separate APK from the offline IME. Pairing alone grants no device access. Confirm the origin and device name, and the fingerprint when present. Require explicit Start, a visible active notification with Stop, and local Unpair. Never auto-grant permissions. Stop on loss of consent, accessibility service or screen projection. Check locally before each action. Never act on lock screens, password fields, permission dialogs or security screens.

## Operators

`./droidbox up --ip 192.168.1.10` starts trusted-LAN HTTP with one published address. Use one unambiguous private IPv4 or specify it explicitly. Port precedence is `DROIDBOX_PORT`, `MCP_PORT`, `WEB_PORT`, then 8080. Port 10080 is blocked by browsers. The default ADB-only Compose stack stays on loopback. Add `-f compose.agent.yaml` after the base file for Agent mode and `--profile web` for the optional dashboard. For Agent only set `DROIDBOX_NO_ADB=1`.

- `/ui/` requires the Web operator login. Retrieve locally with `./droidbox login`. All assets, API and WebSocket paths use this prefix.
- `/mcp` in Agent mode requires a separate operator bearer. Run `docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli mcp-token` to rotate and print it privately. Use explicit device IDs.
- `/agent/v1/` uses device tokens. Use the same CLI with `pair` for a private two-minute link or `revoke DEVICE_ID` to invalidate a device. Do not log links or tokens.

**HTTP exposes passwords, bearer tokens, pairing links and screen contents to the network.** Use it only on a trusted isolated LAN. Remote browsers may disable WebCodecs on HTTP. For HTTPS set `DROIDBOX_PUBLIC_URL=https://desk.example.org` (origin only). The launcher defaults to a loopback upstream. Keep the upstream private and terminate TLS at the operator's reverse proxy. Preserve Host, Origin, Authorization, paths and queries. Enable WebSocket upgrades for `/ui/stream/` and unbuffered streaming for `/mcp`. A proxy may forward just `/ui/` unchanged for dashboard access. Phones and MCP clients also need their own paths. Forwarded host and proto headers carry no authority.

Explicit `DROIDBOX_AGENT_ORIGIN=https://...` selects legacy pinned TLS. Keep the previous origin, port and key to retain paired clients. Never combine it with `DROIDBOX_PUBLIC_URL`. To leave pinned mode revoke old devices first, remove the legacy origin and TLS settings, then pair again. Management stays private. Docker Agent mode uses a Unix socket. No gateway setting is required.

## Wire contract

Direct pinned HTTPS requires the advertised port to match the published port (443 if omitted in the URL). For old `:8000` origins set `DROIDBOX_PORT=8000` explicitly in Compose. The launcher and native pinned mode retain the implicit 8000, while manual Compose defaults to 8080 and rejects mismatches. Only external `DROIDBOX_PUBLIC_URL` may advertise a different HTTPS port.

New links: `droidbox://pair?url=<urlencoded origin>&code=<base64url>`. For HTTP require a trusted private LAN and explicit user confirmation. For HTTPS without a pin require standard CA and hostname verification. Legacy links remain `droidbox://pair?url=<urlencoded HTTPS origin>&pin=<64 lowercase hex SHA256 of leaf DER>&code=<base64url>`. Verify the pin, validity and hostname before sending anything. Reject invalid pins without fallback.

Never follow redirects or downgrade. Store tokens in private protected storage. POST JSON only under `/agent/v1/`, no query strings. Success is HTTP 200. All except pair require `Authorization: Bearer <device token>`.

- `pair` takes `{code,name}` and returns `{device_id,token}`. The code is single use.
- `session` takes `{model,sdk,width,height,capabilities:[strings]}` and returns `{session_id}`. Advertise only granted capabilities, including info. One active session per device.
- `poll` takes `{session_id}`. Wait up to 12 seconds for `{id,op,args,timeout_ms,poll_wait_ms}` or `{}`. Use a client timeout above 12 seconds and a single outstanding poll. Poll again after idle or a successful result. Session idle limit 20 seconds.
- `timeout_ms` is the remaining command budget at dispatch. `poll_wait_ms` is the nonnegative integer milliseconds spent in this poll up to that same monotonic clock reading, rounded down. Use zero if absent. Subtract the client round-trip time beyond this wait from the remaining budget, never extend it.
- `result` takes `{session_id,id,result}` or `{session_id,id,error,detail?}` and returns `{}`. Error is a short lowercase snake_case code; optional `detail` is a strictly bounded ASCII diagnostic token (e.g. window type or non-sensitive system package, never passwords or screen text). Reject unknown operations locally. Execute at most once before the relative deadline, never retry or requeue. Never persist jobs. On ambiguous delivery, failed result, stale session, timeout or network loss, discard outstanding work and stop.
- `stop` takes `{session_id}`, `revoke` takes `{}`. Both return `{}`. Stop locally first even if offline. Revoke deletes the credential. HTTP errors return `{error}`, including 401 invalid credential, 403 disabled, 409 stale/busy and 413 oversized content.

Core allows 25 seconds for an Agent screenshot plus any requested observation delay. For reads only, the device budget includes up to five extra seconds for reporting, capped at 45 seconds total. This does not extend the caller deadline. If the caller cancels or times out, Core drops undelivered work. Within the same live session it acknowledges a matching late read result once with HTTP 200 and `{}`, discards the payload and accepts the next poll. Unknown and duplicate IDs return 409. Losing a delivered mutation with an uncertain outcome closes the session without replay.

Bodies are limited to 4 KiB except results (12 MiB including Base64). Error codes understood by Core include `permission_denied`, `unsupported`, `protected_screen`, `screen_locked`, `no_focused_app_window`, `window_overlap`, `sensitive_title`, `sensitive_field`, `protected_package`, `secure_surface`, `window_mismatch`, `display_changed`, `no_focus`, `invalid_args`, `not_ready`, `timeout` and `unknown`. Unknown codes are collapsed. Never send stack traces or screen contents as errors.

## Local security policies (device-only)

The Android Agent supports three local security presets configured solely on the phone UI (never remotely via MCP): `strict` (default), `balanced` (allows launcher/non-fullscreen overlays, notification shade reading, password redaction/masking, and `home`/`back` escape), and `lab` (explicit local confirmation; skips package blacklist, sensitive-word blocking and overlap blocking while retaining lock-screen checks, password redaction and self-protection of `io.droidbox.agent`). `info` may report read-only `policy`, `protectedReason` and `protectedDetail`. When unlocked, `key("home")` is permitted to escape protected states across all presets; `key("back")` is additionally permitted under `balanced` and `lab`.

The Android Agent also supports local-only unattended settings (`keepOnLock`, `autoReconnect`, `autoStart`, enabled by default once the user explicitly starts a session): lock screens still reject all UI operations with `screen_locked` while keeping the session connected; network loss, server restart, or cancelled gestures discard the old session without replaying any command and open a fresh `/agent/v1/session` after backoff; explicit local Stop or HTTP 401 revocation permanently stops sharing and disables auto-start until the user manually starts again.

## Operations

Read arguments are empty. `info` returns `{width,height,rotation,package,activity,model,sdk,screenOn}` in native pixels with rotation 0–3. `tree` returns `{xml}` with hierarchy/node elements, Android bounds, package, class, resource-id, text, content-desc and standard boolean flags. Strip password values and sensitive descendants. `screenshot` returns `{png}` containing standard Base64 PNG without a data prefix. Respect secure surfaces. `apps` returns `{apps:[{package,name}]}` for launchable apps.

PNG dimensions must equal the native display dimensions from `info` before any masking, scaling or caching. Core rejects mismatches.

Mutations return `{"ok":true}` only on confirmed acceptance. `tap` takes `{x,y,duration_ms,expected}`, `swipe` takes `{x1,y1,x2,y2,duration_ms,expected}`, `input` takes `{text,clear,expected}` for ACTION_SET_TEXT on a focused non-sensitive editor (replace if clear, otherwise preserve text outside selection). Core binds `expected={package,width,height,rotation}` per operation. For XPath and selector clicks it checks hierarchy rotation and node packages, fetching fresh info when these are absent. Android must match all four fields again immediately before execution. `key` takes `{key}` for home, back, recent, notifications or quick_settings. `open` takes `{package}`. No shell, IME, clipboard, file transfer, install, stop-app, drag, scrcpy or permission operations. No automatic fallback to ADB.
