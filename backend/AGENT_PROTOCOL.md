# DroidBox Agent v1

The Android **Agent** is a separate APK from the offline IME. Only the Agent needs network access. Pairing grants no automatic device access. Show the origin, certificate fingerprint and proposed device name for confirmation. Require an explicit Start each time, persistent visible active notification with Stop, and a local Unpair action. Never auto-grant permissions. Stop on loss of consent, accessibility service or screen projection. No silent reconnect, input on lock screens, password fields, permission dialogs or security screens. Recheck these conditions locally immediately before every action. A server-side foreground check cannot replace this.

## Operators

Agent mode is off by default. Set `DROIDBOX_AGENT_ORIGIN=https://<trusted-host>:8000` (the externally reachable HTTPS origin, no path), optionally `DROIDBOX_NO_ADB=1`. In Compose use `-f compose.yaml -f compose.agent.yaml` with `DROIDBOX_AGENT_BIND` set to the server's LAN IP. This replaces the existing port mapping. Limit access to the trusted network. Native Core binds loopback unless a bind address is explicitly configured. The management port is never published.

Run `docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli pair` to print one private two-minute link. For native Core use the same Python module with the same data directory and origin. Paste the link locally. Never send it to a third party or log it. Use `mcp-token` instead of `pair` to rotate and print the independent MCP bearer secret, and `revoke DEVICE_ID` to invalidate a device. Secrets are printed only by these explicit CLI operations.

Default TLS files are generated in the private Core data directory. To supply a matching PEM certificate and private key set `DROIDBOX_TLS_CERT` and `DROIDBOX_TLS_KEY` to readable paths there. A certificate change requires confirming a new pin. In Agent mode MCP requires HTTPS, an authorized local client and `Authorization: Bearer <MCP secret>`. The MCP and Agent credentials are never interchangeable. Use explicit device IDs for all tool calls except device_list.

MCP accepts loopback peers by default. For host access through Docker, set `DROIDBOX_MCP_GATEWAY` to the exact source IP observed inside Core, or `auto` for a single Linux IPv4 default gateway. Missing or ambiguous routes grant no extra access. Compose publishes a separate loopback binding alongside the specific LAN IP. Use `https://127.0.0.1:8000/mcp` with the trusted certificate and operator bearer. The socket peer, loopback Host, TLS and operator credential are all checked. Forwarded headers grant no access. Only enable this on trusted hosts where the gateway identifies host traffic.

Agent Compose uses a private Unix socket instead of TCP 9000. Only Core and the optional [Web profile](../web/README.md) mount the socket volume. Native Agent management stays on loopback. Use Compose 2.24.4 or newer for the port override. In native mode set `DROIDBOX_AGENT_LISTEN` for LAN access. The default data directory is `/data`, configurable via `DROIDBOX_DATA`. Run `python app.py` from backend for native mode. For Agent only, set `DROIDBOX_NO_ADB=1` to suppress all discovery.

## Wire contract

`droidbox://pair?url=<urlencoded HTTPS origin>&pin=<64 lowercase hex SHA256 of leaf certificate DER>&code=<base64url>`

Validate the exact origin, pin the leaf DER **before sending anything**, including the pairing code, and never follow redirects or downgrade. Support the pinned self-signed leaf, check validity and hostname. Keep the token in Android private protected storage. Use JSON POST only under `/agent/v1/`, no query strings. All successes return HTTP 200. Authenticate all except pair with `Authorization: Bearer <device token>`.

- `pair` takes `{code,name}` and returns `{device_id,token}`. The code is single use.
- `session` takes `{model,sdk,width,height,capabilities:[strings]}` and returns `{session_id}`. Advertise only granted capabilities, including info. One active session per device.
- `poll` takes `{session_id}`. Wait up to 12 seconds for `{id,op,args,timeout_ms,poll_wait_ms}` or `{}`. Use a client timeout above 12 seconds and a single outstanding poll. Poll again after idle or a successful result. Session idle limit 20 seconds.
- `timeout_ms` is the remaining command budget at dispatch. `poll_wait_ms` is the nonnegative integer milliseconds spent in this poll up to that same monotonic clock reading, rounded down. Use zero if absent. Subtract the client round-trip time beyond this wait from the remaining budget, never extend it.
- `result` takes `{session_id,id,result}` or `{session_id,id,error}` and returns `{}`. Error is a short lowercase snake_case code without details. Reject unknown operations locally. Execute at most once before the relative deadline, never retry or requeue. Never persist jobs. On ambiguous delivery, failed result, stale session, timeout or network loss, discard outstanding work and stop.
- `stop` takes `{session_id}`, `revoke` takes `{}`. Both return `{}`. Stop locally first even if offline. Revoke deletes the credential. HTTP errors return `{error}`, including 401 invalid credential, 403 disabled, 409 stale/busy and 413 oversized content.

Bodies are limited to 4 KiB except results (12 MiB including Base64). Error codes understood by Core include `permission_denied`, `unsupported`, `protected_screen`, `no_focus`, `invalid_args`, `not_ready`, `timeout` and `unknown`. Unknown codes are collapsed. Never send stack traces or screen contents as errors.

## Operations

Read arguments are empty. `info` returns `{width,height,rotation,package,activity,model,sdk,screenOn}` in native pixels with rotation 0–3. `tree` returns `{xml}` with hierarchy/node elements, Android bounds, package, class, resource-id, text, content-desc and standard boolean flags. Strip password values and sensitive descendants. `screenshot` returns `{png}` containing standard Base64 PNG without a data prefix. Respect secure surfaces. `apps` returns `{apps:[{package,name}]}` for launchable apps.

PNG dimensions must equal the native display dimensions from `info` before any masking, scaling or caching. Core rejects mismatches.

Mutations return `{"ok":true}` only on confirmed acceptance. `tap` takes `{x,y,duration_ms,expected}`, `swipe` takes `{x1,y1,x2,y2,duration_ms,expected}`, `input` takes `{text,clear,expected}` for ACTION_SET_TEXT on a focused non-sensitive editor (replace if clear, otherwise preserve text outside selection). Core binds `expected={package,width,height,rotation}` before validation and rechecks it immediately before dispatch. Android must match all four fields again before execution. `key` takes `{key}` for home, back, recent, notifications or quick_settings. `open` takes `{package}`. No shell, IME, clipboard, file transfer, install, stop-app, drag, scrcpy or permission operations. No automatic fallback to ADB.
