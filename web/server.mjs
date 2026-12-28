import { createServer } from "node:http";
import { readFile, writeFile } from "node:fs/promises";
import { randomBytes, timingSafeEqual } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { WebSocketServer } from "ws";
import { coreClient, proxy } from "./core.mjs";
import { streamSession } from "./session.mjs";
import { openScreen } from "./screen.mjs";
import { serverBytes } from "./artifact.mjs";

export function webOrigin(env = process.env) {
  if (!env.CORE_API_SOCKET && !env.CORE_API_TOKEN) return env.WEB_ORIGIN;
  const url = env.DROIDBOX_PUBLIC_URL || env.DROIDBOX_AGENT_ORIGIN ||
    "http://" + (env.DROIDBOX_AGENT_BIND || "127.0.0.1") + ":" + (env.DROIDBOX_PORT || "8080");
  return new URL(url).origin;
}

function trusted(req, configured, websocket = false) {
  const { host, origin, "sec-fetch-site": site } = req.headers;
  const expected = configured || "http://" + host;
  if (configured) {
    if (new URL(expected).host !== host) return false;
  } else if (!/^(localhost|127\.0\.0\.1|\[::1\])(:\d{1,5})?$/.test(host)) return false;
  if (site && site !== "same-origin") return false;
  if (origin !== undefined && origin !== expected) return false;
  if (websocket) return origin === expected;
  // Insecure LAN contexts omit Fetch Metadata. Cross-origin custom headers
  // would require a CORS preflight, which the dashboard never grants.
  return req.headers["x-droidbox"] === "1" &&
    (origin === expected || req.method === "GET");
}

const assets = new Map([
  ["/ui/", ["index.html", "text/html;charset=utf-8"]],
  ["/ui/app.js", ["app.js", "text/javascript"]],
  ["/ui/app.css", ["app.css", "text/css"]],
]);

export function dashboard(core, open, password, configured = webOrigin()) {
  const expected = password && Buffer.from("Basic " + Buffer.from("operator:" + password).toString("base64"));
  function authorized(req) {
    if (!expected) return true;
    const value = Buffer.from(req.headers.authorization ?? "");
    return value.length === expected.length && timingSafeEqual(value, expected);
  }
  const server = createServer(async (req, res) => {
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("Cross-Origin-Resource-Policy", "same-origin");
    res.setHeader("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'");
    try {
      const [path] = req.url.split("?");
      if (path === "/ui" && ["GET", "HEAD"].includes(req.method)) {
        return res.writeHead(308, { Location: "/ui/" + req.url.slice(3) }).end();
      }
      if (!path.startsWith("/ui/")) return res.writeHead(404).end();
      if (!authorized(req)) {
        return res.writeHead(401, { "WWW-Authenticate": 'Basic realm="DroidBox Web"' }).end();
      }
      const asset = assets.get(path);
      if (asset && req.method === "GET") {
        const data = await readFile(new URL("./dist/" + asset[0], import.meta.url));
        return res.writeHead(200, { "Content-Type": asset[1] }).end(data);
      }
      if (!trusted(req, configured)) return res.writeHead(403).end();
      await proxy(req, res, core, Boolean(expected));
    } catch {
      res.writeHead(502).end();
    }
  });
  const sockets = new WebSocketServer({ noServer: true, maxPayload: 512 });
  server.on("upgrade", (req, socket, head) => {
    const match = /^\/ui\/stream\/([a-f0-9]{32})\/(view|control)$/.exec(req.url);
    if (!match || !authorized(req) || !trusted(req, configured, true)) return socket.destroy();
    sockets.handleUpgrade(req, socket, head, ws => {
      streamSession(ws, match[1], match[2] === "control", core, open);
    });
  });
  return { server, sockets };
}

export async function start() {
  let jar;
  try {
    jar = await serverBytes();
  } catch {
    if (process.env.DROIDBOX_NO_ADB !== "1") {
      console.warn("scrcpy-server 3.3.3 missing or invalid. Run npm run build before streaming.");
    }
  }
  let password;
  const passwordFile = process.env.DROIDBOX_WEB_PASSWORD_FILE ||
    (process.platform === "win32" ? join(tmpdir(), "droidbox-web-password") : "/tmp/droidbox-web-password");
  if (process.env.CORE_API_SOCKET || process.env.CORE_API_TOKEN || process.env.DROIDBOX_WEB_AUTH === "1") {
    password = randomBytes(24).toString("base64url");
    await writeFile(passwordFile, password + "\n", { mode: 0o600 });
  }
  const { server, sockets } = dashboard(coreClient(), (binding, control, signal) => {
    if (!jar) throw new Error("missing-server");
    return openScreen(binding, control, signal, jar);
  }, password);
  const webPort = Number(process.env.DROIDBOX_WEB_PORT || 8080);
  server.listen(webPort, process.env.HOST ?? "127.0.0.1");
  function shutdown() {
    server.close();
    for (const ws of sockets.clients) ws.terminate();
  }
  process.once("SIGTERM", shutdown);
  process.once("SIGINT", shutdown);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await start();
