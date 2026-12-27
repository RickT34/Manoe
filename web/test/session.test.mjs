import test from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { setImmediate as tick } from "node:timers/promises";
import { streamSession } from "../session.mjs";

const touch = { type: "touch", action: "down", x: 0.5, y: 1 };
const home = { type: "key", key: "home" };
const lease = { token: "private", ttl: 30, serial: "resolved" };

async function connect(t, control = true, reply = () => lease) {
  const calls = [], input = [], output = [];
  const ws = Object.assign(new EventEmitter(), {
    readyState: 1, send: packet => output.push(packet),
    close(code, reason) { this.readyState = 3; this.reason = reason; this.emit("close"); },
    message: value => ws.emit("message", Buffer.from(JSON.stringify(value)), false),
  });
  const core = {
    resolve: async () => "resolved",
    async lease(id, action, token) {
      calls.push([action, token]);
      return reply(action, calls.length);
    },
  };
  const opened = [];
  const open = async (serial, writable, signal) => {
    opened.push({ serial, writable, signal });
    const stream = new ReadableStream({ start(source) {
      source.enqueue({ type: "configuration", data: Uint8Array.of(4, 2) });
    } });
    return {
      video: { stream, width: 101, height: 100 },
      controller: { injectTouch: event => input.push(event), injectKeyCode: event => input.push(event) },
    };
  };
  const done = streamSession(ws, "a".repeat(32), control, core, open);
  t.after(() => ws.close());
  await tick();
  return { ws, done, calls, input, output, opened };
}

test("view opens without control or lease and rejects injected input", async t => {
  const { ws, calls, input, output, opened, done } = await connect(t, false);
  assert.equal(opened[0].writable, false);
  assert.deepEqual([...output[0]], [0, 4, 2]);
  ws.message(touch);
  await done;
  assert.deepEqual(input, []);
  assert.deepEqual(calls, []);
  assert.ok(opened[0].signal.aborted);
});

test("only server-sized touch and paired navigation reach controller, disconnect releases once", async t => {
  const { ws, calls, input, opened, done } = await connect(t);
  assert.equal(opened[0].serial, lease.serial);
  ws.message(touch);
  ws.message({ ...touch, action: "up" });
  ws.message(home);
  await tick();
  assert.equal(input[0].pointerX, 50);
  assert.equal(input[0].pointerY, 99);
  assert.deepEqual(input.map(i => i.action), [0, 1, 0, 1]);
  assert.equal(input[2].keyCode, 3);
  ws.close();
  ws.message(home);
  await done;
  assert.equal(input.length, 4);
  assert.deepEqual(calls.map(c => c[0]), ["takeover", "renew", "renew", "renew", "renew", "release"]);
  assert.ok(calls.slice(1).every(c => c[1] === lease.token));
});

test("failed renewal drops queued inputs and closes stream", async t => {
  const { ws, done, input, calls } = await connect(t, true, (_, n) => {
    if (n === 3) throw new Error("lost");
    return lease;
  });
  ws.message(home);
  ws.message(touch);
  await done;
  assert.equal(ws.reason, "lease");
  assert.deepEqual(input, []);
  assert.equal(calls.at(-1)[0], "release");
});

test("release wins over an in-flight renew", async t => {
  let resolve;
  const pending = new Promise(r => { resolve = r; });
  const { ws, done, input, calls } = await connect(t, true, (_, n) => n === 3 ? pending : lease);
  ws.message(home);
  ws.message({ type: "release" });
  resolve(lease);
  await done;
  assert.deepEqual(input, []);
  assert.equal(calls.at(-1)[0], "release");
});

test("late takeover after disconnect is released without opening scrcpy", async t => {
  let resolve;
  const pending = new Promise(r => { resolve = r; });
  const { ws, done, calls, opened } = await connect(t, true, () => pending);
  ws.close();
  resolve(lease);
  await done;
  assert.deepEqual(opened, []);
  assert.deepEqual(calls.at(-1), ["release", lease.token]);
});

test("changed transport at takeover prevents startup", async t => {
  const { done, opened, calls } = await connect(t, true, () => ({ ...lease, serial: "other" }));
  await done;
  assert.deepEqual(opened, []);
  assert.equal(calls.at(-1)[0], "release");
});

test("short lease expires locally without input", async t => {
  const { ws, done, input } = await connect(t, true, () => ({ ...lease, ttl: 0.05 }));
  await done;
  ws.message(touch);
  assert.equal(ws.reason, "lease");
  assert.deepEqual(input, []);
});
