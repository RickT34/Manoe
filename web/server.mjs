import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
import { pathToFileURL } from "node:url";
import { WebSocketServer } from "ws";
import { coreClient, proxy } from "./core.mjs";
import { streamSession } from "./session.mjs";
import { openScreen } from "./screen.mjs";
import { serverBytes } from "./artifact.mjs";

function trusted(req, websocket = false) {
  const { host, origin, "sec-fetch-site": site } = req.headers;
  const expected = process.env.WEB_ORIGIN || "http://" + host;
  if (process.env.WEB_ORIGIN) {
    if (new URL(expected).host !== host) return false;
  } else if (!/^(localhost|127\.0\.0\.1|\[::1\])(:\d{1,5})?$/.test(host)) return false;
  if (site && site !== "same-origin") return false;
  if (origin !== undefined && origin !== expected) return false;
  if (websocket) return origin === expected;
  // Same-origin GET requests normally omit Origin.
  return req.headers["x-droidbox"] === "1" &&
    (origin === expected || (req.method === "GET" && site === "same-origin"));
}

const assets = new Map([
  ["/", ["index.html", "text/html;charset=utf-8"]],
  ["/app.js", ["app.js", "text/javascript"]],
  ["/app.css", ["app.css", "text/css"]],
]);

export function dashboard(core, open) {
  const server = createServer(async (req, res) => {
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("Cross-Origin-Resource-Policy", "same-origin");
    res.setHeader("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'");
    try {
      const asset = assets.get(req.url);
      if (asset && req.method === "GET") {
        const data = await readFile(new URL("./dist/" + asset[0], import.meta.url));
        return res.writeHead(200, { "Content-Type": asset[1] }).end(data);
      }
      if (!trusted(req)) return res.writeHead(403).end();
      await proxy(req, res, core);
    } catch {
      res.writeHead(502).end();
    }
  });
  const sockets = new WebSocketServer({ noServer: true, maxPayload: 512 });
  server.on("upgrade", (req, socket, head) => {
    const match = /^\/stream\/([a-f0-9]{32})\/(view|control)$/.exec(req.url);
    if (!match || !trusted(req, true)) return socket.destroy();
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
    console.warn("scrcpy-server 3.3.3 missing or invalid. Run npm run build before streaming.");
  }
  const { server, sockets } = dashboard(coreClient(), (binding, control, signal) => {
    if (!jar) throw new Error("missing-server");
    return openScreen(binding, control, signal, jar);
  });
  server.listen(8080, process.env.HOST ?? "127.0.0.1");
  function shutdown() {
    server.close();
    for (const ws of sockets.clients) ws.terminate();
  }
  process.once("SIGTERM", shutdown);
  process.once("SIGINT", shutdown);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await start();
