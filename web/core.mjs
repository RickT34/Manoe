import { request as httpRequest } from "node:http";
import { Readable } from "node:stream";
import { supports } from "./devices.mjs";

export const fileLimit = 8 << 20;

export function coreClient(base = process.env.CORE_API_URL ?? "http://127.0.0.1:9000",
                           socketPath = process.env.CORE_API_SOCKET,
                           token = process.env.CORE_API_TOKEN) {
  function request(path, method, body, timeout = 8000) {
    const headers = { "Content-Type": method === "PUT" ? "application/octet-stream" : "application/json" };
    if (!socketPath && token) headers["X-DroidBox-Internal-Token"] = token;
    const options = { method, signal: AbortSignal.timeout(timeout), headers };
    if (!socketPath) return fetch(new URL(path, base), { ...options, body, redirect: "error" });
    return new Promise((resolve, reject) => {
      const req = httpRequest({ ...options, socketPath, path }, reply => {
        resolve(new Response(Readable.toWeb(reply), { status: reply.statusCode }));
      });
      req.on("error", reject);
      req.end(body);
    });
  }

  async function json(path, method, data) {
    const result = await request(path, method, JSON.stringify(data));
    if (!result.ok) {
      await result.body?.cancel();
      throw new Error("Core rejected request");
    }
    return result.json();
  }

  return {
    privateSocket: Boolean(socketPath || token),
    request,
    async resolve(id, control = false) {
      const devices = await json("/devices", "GET");
      const device = devices.find(row => row.id === id);
      if (!supports(device, "stream") || (control && !supports(device, "takeover")) ||
          !device.enabled || !device.online || !device.serial || !device.transport_id) {
        throw new Error("Unavailable");
      }
      return { serial: device.serial, transport_id: device.transport_id };
    },
    lease: (id, action, token) => json("/devices/" + id + "/" + action, "POST", { token }),
  };
}

// Only these method/path pairs may cross the public HTTP boundary.
export function route(method, url, operator = false) {
  if (!url.startsWith("/ui/api/")) return;
  url = url.slice(3);
  if (operator && (
    (url === "/api/pairing/options" && method === "GET") ||
    (url === "/api/pairing" && method === "POST") ||
    (/^\/api\/pairing\/[a-f0-9]{32}$/.test(url) && ["GET", "DELETE"].includes(method)) ||
    (/^\/api\/pairing\/[a-f0-9]{32}\/refresh$/.test(url) && method === "POST") ||
    (/^\/api\/pairing\/devices\/agent_[a-f0-9]{32}$/.test(url) && method === "DELETE") ||
    (url === "/api/mcp-keys" && ["GET", "POST"].includes(method)) ||
    (/^\/api\/mcp-keys\/mcp_[a-f0-9]{32}$/.test(url) && method === "DELETE")
  )) return url.slice(4);
  if (url === "/api/devices" && method === "GET") return "/devices";
  if (url === "/api/tcp" && ["POST", "DELETE"].includes(method)) return "/tcp";
  if (method === "PATCH" && /^\/api\/devices\/agent_[a-f0-9]{32}$/.test(url)) return url.slice(4);
  const match = /^\/api(\/devices\/[a-f0-9]{32})(\/reconnect|\/files)?(?:\/([^/?#]+))?$/.exec(url);
  if (!match) return;
  const [, device, action, name] = match;
  if (name) {
    if (action !== "/files" || !["GET", "PUT"].includes(method)) return;
    let decoded;
    try { decoded = decodeURIComponent(name); } catch { return; }
    if (!/^[\p{L}\p{N}_-][\p{L}\p{N}_ .()-]{0,127}$/u.test(decoded) || /[ .]$/.test(decoded)) return;
    return device + action + "/" + encodeURIComponent(decoded);
  }
  if (!action && method === "PATCH") return device;
  if (action === "/reconnect" && method === "POST") return device + action;
  if (action === "/files" && method === "GET") return device + action;
}

export async function proxy(req, res, core, authenticated = false) {
  const path = route(req.method, req.url, authenticated && core.privateSocket === true);
  if (!path) return res.writeHead(404).end();
  const limit = req.method === "PUT" ? fileLimit : 4096;
  let length = 0;
  const chunks = [];
  for await (const chunk of req) {
    length += chunk.length;
    if (length > limit) return res.writeHead(413).end();
    chunks.push(chunk);
  }
  const body = req.method === "GET" ? undefined : Buffer.concat(chunks);
  const target = /^\/devices\/([a-f0-9]{32})\/(files|reconnect)/.exec(path);
  if (target) {
    const list = await core.request("/devices", "GET");
    if (!list.ok) {
      await list.body?.cancel();
      return res.writeHead(502).end();
    }
    const row = (await list.json()).find(d => d.id === target[1]);
    if (!supports(row, target[2])) return res.writeHead(404).end();
    if (target[2] === "files" && (!row.enabled || !row.online)) return res.writeHead(503).end();
  }
  const reply = await core.request(path, req.method, body, path.includes("/files") ? 40000 : 8000);
  const download = reply.ok && req.method === "GET" && path.includes("/files/");
  const bytes = Buffer.from(await reply.arrayBuffer());
  if (download) res.setHeader("Content-Disposition", "attachment");
  res.writeHead(reply.status, {
    "Content-Type": download ? "application/octet-stream" : "application/json",
  }).end(bytes);
}
