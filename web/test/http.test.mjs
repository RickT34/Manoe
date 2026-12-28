import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { createServer } from "node:http";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { WebSocket } from "ws";
import { dashboard } from "../server.mjs";
import { coreClient, route } from "../core.mjs";
import { supports } from "../devices.mjs";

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

async function serve(t, core, password) {
  const { server } = dashboard(core, async () => { throw new Error("missing-server"); }, password);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());
  return "http://127.0.0.1:" + server.address().port;
}

test("Agent Web authenticates before HTTP or WS and only proxies over the socket", async t => {
  const dir = await mkdtemp(join(tmpdir(), "droidbox-web-"));
  const socket = join(dir, "test.sock");
  const rows = [{ id: "agent_" + id, driver: "agent", online: true }];
  let hits = 0;
  const local = createServer((req, res) => {
    hits++;
    assert.equal(req.url, "/devices");
    assert.equal(req.headers.authorization, undefined);
    res.end(JSON.stringify(rows));
  });
  local.listen(socket);
  await once(local, "listening");
  t.after(async () => {
    local.close();
    await rm(dir, { recursive: true });
  });
  const origin = await serve(t, coreClient("http://invalid.invalid", socket), "test-only");
  const headers = { origin, "X-DroidBox": "1" };
  for (const authorization of ["", "Basic invalid"]) {
    const reply = await fetch(origin + "/api/devices", { headers: { ...headers, authorization } });
    assert.equal(reply.status, 401);
  }
  const ws = new WebSocket(origin.replace("http:", "ws:") + "/stream/" + id + "/view", { origin });
  await once(ws, "error");
  assert.equal(hits, 0);
  headers.authorization = "Basic " + Buffer.from("operator:test-only").toString("base64");
  assert.deepEqual(await (await fetch(origin + "/api/devices", { headers })).json(), rows);
  assert.equal(hits, 1);
});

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

test("pairing requires operator credentials, same origin and private socket", async t => {
  const hits = [];
  const core = { privateSocket: true, request: async (path, method) => {
    hits.push([path, method]);
    return Response.json({ status: "pending" });
  } };
  const origin = await serve(t, core, "local-test");
  const auth = "Basic " + Buffer.from("operator:local-test").toString("base64");
  const headers = { "X-DroidBox": "1", origin, authorization: auth };
  const target = origin + "/api/pairing";
  for (const [extra, code] of [
    [{ authorization: "" }, 401], [{ authorization: "Basic wrong" }, 401],
    [{ "X-DroidBox": "" }, 403], [{ origin: "https://example.org" }, 403],
    [{ "Sec-Fetch-Site": "cross-site" }, 403],
  ]) {
    assert.equal((await fetch(target, { method: "POST", headers: { ...headers, ...extra } })).status, code);
  }
  for (const [password, privateSocket] of [[undefined, true], ["local-test", false]]) {
    const url = await serve(t, { ...core, privateSocket }, password);
    const h = { ...headers, origin: url };
    assert.equal((await fetch(url + "/api/pairing", { method: "POST", headers: h })).status, 404);
  }
  for (const suffix of ["/bad", "?code=bad", "/devices/" + id, "/" + id + "/revoke"]) {
    assert.equal((await fetch(target + suffix, { method: "POST", headers })).status, 404);
  }
  assert.deepEqual(hits, []);
  for (const [method, suffix] of [["GET", "/options"], ["POST", ""], ["GET", "/" + id],
    ["POST", "/" + id + "/refresh"], ["DELETE", "/" + id], ["DELETE", "/devices/agent_" + id]]) {
    const reply = await fetch(target + suffix, { method, headers });
    assert.equal(reply.status, 200);
    assert.equal(reply.headers.get("cache-control"), "no-store");
    assert.deepEqual(hits.at(-1), ["/pairing" + suffix, method]);
  }
});

test("file bytes and Unicode filenames survive both directions", async t => {
  const data = Buffer.from([0, 1, 255]);
  const file = device + "/files/" + encodeURIComponent("通知 (1).txt");
  const origin = await serve(t, { request: async (path, method, body) => {
    if (path === "/devices") return Response.json([{ id, online: true, enabled: true }]);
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

test("Agent rows only expose management edits, never ADB routes or pairing tokens", async t => {
  const agent = "/api/devices/agent_" + id;
  assert.equal(route("PATCH", agent), agent.slice(4));
  for (const path of [agent + "/files", agent + "/files/a", agent + "/reconnect",
    agent + "/takeover", agent + "/revoke", agent + "?code=x", "/api/agent/v1/pair"]) {
    for (const method of ["GET", "POST", "PUT", "PATCH", "DELETE"]) assert.equal(route(method, path), undefined);
  }
  const origin = await serve(t, {});
  for (const mode of ["view", "control"]) {
    const ws = new WebSocket(origin.replace("http:", "ws:") + "/stream/agent_" + id + "/" + mode, { origin });
    await once(ws, "error");
  }
});

test("current driver and capabilities gate files, reconnect, stream and takeover", async t => {
  const row = { id, driver: "agent", online: true, enabled: true, serial: "fake", transport_id: "1" };
  assert.equal(supports(row, "stream"), false);
  const calls = [];
  const origin = await serve(t, { request: async path => {
    calls.push(path);
    return Response.json([row]);
  } });
  const headers = { "X-DroidBox": "1", origin };
  for (const [method, suffix] of [["GET", "/files"], ["GET", "/files/a"], ["PUT", "/files/a"], ["POST", "/reconnect"]]) {
    const reply = await fetch(origin + device + suffix, { method, headers });
    assert.equal(reply.status, 404);
  }
  assert.deepEqual(calls, Array(4).fill("/devices"));
  t.mock.method(globalThis, "fetch", async () => Response.json([row]));
  const core = coreClient(origin);
  await assert.rejects(core.resolve(id), /Unavailable/);
  row.driver = "adb";
  row.capabilities = ["stream"];
  assert.equal((await core.resolve(id)).serial, row.serial);
  await assert.rejects(core.resolve(id, true), /Unavailable/);
  row.enabled = false;
  await assert.rejects(core.resolve(id), /Unavailable/);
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
