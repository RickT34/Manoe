import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { WebSocket } from "ws";
import { dashboard } from "../server.mjs";
import { route } from "../core.mjs";

const id = "a".repeat(32);
const device = "/api/devices/" + id;

test("only dashboard operations and valid file names match", () => {
  for (const [method, url] of [
    ["GET", "/api/devices"], ["PATCH", device], ["POST", device + "/reconnect"],
    ["POST", "/api/tcp"], ["DELETE", "/api/tcp"], ["GET", device + "/files"],
    ["PUT", device + "/files/test.txt"],
  ]) assert.equal(route(method, url), url.slice(4));
  for (const suffix of ["/takeover", "/renew", "/release", "/shell", "/files/%2f",
    "/files/%2e%2e", "/files/%252f", "/files/%", "/files/a?b", "/files/a/b"]) {
    for (const method of ["GET", "PUT", "POST"]) assert.equal(route(method, device + suffix), undefined);
  }
});

async function serve(t, core) {
  const { server } = dashboard(core, async () => { throw new Error("missing-server"); });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());
  return "http://127.0.0.1:" + server.address().port;
}

test("API rejects absent proof, foreign origins and unknown routes before Core", async t => {
  const origin = await serve(t, {});
  const headers = { "X-DroidBox": "1" };
  for (const extra of [{}, { origin: "null" }, { origin: "https://example.org" }]) {
    const response = await fetch(origin + "/api/tcp", { method: "POST", headers: { ...headers, ...extra } });
    assert.equal(response.status, 403);
  }
  const reply = await fetch(origin + "/api/adb", { headers: { ...headers, origin } });
  assert.equal(reply.status, 404);
});

test("file bytes and Unicode filenames survive both directions", async t => {
  const data = Buffer.from([0, 1, 255]);
  const file = device + "/files/" + encodeURIComponent("通知 (1).txt");
  const origin = await serve(t, { request: async (path, method, body) => {
    assert.equal(path, file.slice(4));
    if (method === "GET") return new Response(data);
    assert.deepEqual(data, body);
    return Response.json({ size: body.length });
  } });
  const headers = { "X-DroidBox": "1", origin };
  const result = await fetch(origin + file, { method: "PUT", body: data, headers });
  assert.deepEqual(await result.json(), { size: 3 });
  const reply = await fetch(origin + file, { headers });
  assert.equal(reply.headers.get("content-disposition"), "attachment");
  assert.deepEqual(Buffer.from(await reply.arrayBuffer()), data);
});

test("WebSocket checks origin and route, startup failure releases lease", async t => {
  const calls = [];
  const origin = await serve(t, {
    resolve: async () => ({ serial: "server", transport_id: "8" }),
    lease: async (_, action) => {
      calls.push(action);
      return { token: "secret", ttl: 30, serial: "server", transport_id: "8" };
    },
  });
  const url = origin.replace("http:", "ws:") + "/stream/" + id + "/control";
  for (const [target, source] of [[url, undefined], [url, "http://localhost"], [url + "?serial=foo", origin]]) {
    const ws = new WebSocket(target, { origin: source });
    await once(ws, "error");
  }
  assert.deepEqual(calls, []);
  const ws = new WebSocket(url, { origin });
  const [, reason] = await once(ws, "close");
  assert.equal(reason.toString(), "missing");
  assert.deepEqual(calls, ["takeover", "release"]);
});
