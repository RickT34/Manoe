# DroidBox Web

Use Node 22.15+ in `web/`.

```sh
npm ci
npm test
npm run build
npm start
```

Open http://127.0.0.1:8080. For frontend development use `npm run dev` instead of `npm start`. It watches the JS and CSS bundle. Refresh the browser after changes and restart for HTML or Node changes.

The build writes `dist/` and fetches the official scrcpy-server v3.3.3 into `web/scrcpy-server` if absent. The build and startup verify SHA-256. For offline builds, put the verified release file there first. Development works without the file, with an error when opening the screen. Restart after installing it.

Local defaults are `HOST=127.0.0.1`, `CORE_API_URL=http://127.0.0.1:9000`, and `ADB_SERVER_SOCKET=tcp:127.0.0.1:5037`. Use the same ADB server as Core. Compose keeps both internal endpoints private and runs this image with `http://core:9000` and `tcp:core:5037`. Standalone development needs separately reachable local endpoints.

The default ADB dashboard has no user authentication. Keep it private. Agent Compose uses a private socket instead of TCP management and requires HTTP Basic authentication for the dashboard, API and WebSockets. Use the same Compose files as the running project. For example:

```sh
docker compose -f compose.yaml -f compose.agent.yaml --profile web up -d
docker compose -f compose.yaml -f compose.agent.yaml --profile web exec web cat /tmp/droidbox-web-password
```

Sign in locally as `operator`. Web generates a new private password on each start. Keep it separate from Agent and MCP credentials. Only loopback browser origins are accepted by default. Behind a trusted HTTPS reverse proxy, set `WEB_ORIGIN` to the exact public origin without a trailing slash, preserve Host, Authorization and WebSocket upgrades. Require proxy authentication for the default ADB dashboard. Screen decoding needs WebCodecs H.264 on loopback or HTTPS.

Viewing uses a separate scrcpy session with control disabled. Takeover owns a Core lease per socket. Core blocks file operations while leased. Close the dialog to release. If release cannot reach Core, the lease expires after 30 seconds. Tests use mock endpoints and controllers only.
