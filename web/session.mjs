import { WebSocket } from "ws";

const keys = new Map([["back", 4], ["home", 3], ["recent", 187]]);
const actions = new Map([["down", 0], ["up", 1], ["move", 2]]);

function parseInput(bytes) {
  const message = JSON.parse(bytes.toString());
  if (message.type === "release") return message;
  if (message.type === "key" && keys.has(message.key)) return message;
  if (message.type === "touch" && actions.has(message.action) &&
      [message.x, message.y].every(n => Number.isFinite(n) && n >= 0 && n <= 1)) return message;
  throw new Error("Invalid input");
}

export async function streamSession(ws, id, control, core, open) {
  const abort = new AbortController();
  const { signal } = abort;
  let lease, deadline, expiry, binding, screen, renewal, pressed = false;
  const matches = next => next.serial === binding.serial && next.transport_id === binding.transport_id;
  let alive = true;
  const active = () => !signal.aborted && ws.readyState === WebSocket.OPEN;
  const valid = () => active() && lease && performance.now() < deadline;
  const startup = setTimeout(() => stop("timeout"), 20000);
  const heartbeat = setInterval(async () => {
    if (!alive) return stop("timeout");
    alive = false;
    ws.ping();
    try {
      if (lease) await renew();
      else if (binding && !matches(await core.resolve(id))) stop("offline");
    } catch {
      stop(control ? "lease" : "offline");
    }
  }, 10000);

  function stop(reason) {
    if (signal.aborted) return;
    clearInterval(heartbeat);
    clearTimeout(startup);
    clearTimeout(expiry);
    abort.abort();
    if (ws.readyState === WebSocket.OPEN) ws.close(4000, reason);
    if (lease) release(lease);
  }

  function release(current) {
    core.lease(id, "release", current.token).catch(() => {}); // Core TTL also bounds failed releases.
  }

  function extend(next, start) {
    if (!matches(next) || !next.token || next.token !== lease.token ||
        !Number.isFinite(next.ttl) || next.ttl <= 0) throw new Error("Lease changed");
    deadline = start + next.ttl * 1000;
    if (!valid()) throw new Error("Expired");
    clearTimeout(expiry);
    expiry = setTimeout(() => stop("lease"), deadline - performance.now());
  }

  async function renew() {
    if (!valid()) throw new Error("Inactive");
    if (!renewal) {
      const start = performance.now();
      renewal = core.lease(id, "renew", lease.token).then(next => {
        if (!valid()) throw new Error("Expired");
        extend(next, start);
      }).finally(() => { renewal = undefined; });
    }
    await renewal;
  }

  async function inject(message) {
    await renew();
    if (!valid()) return;
    const { controller, video } = screen;
    if (message.type === "key") {
      const keyCode = keys.get(message.key);
      for (const action of [0, 1]) {
        if (!valid()) return;
        await controller.injectKeyCode({ action, keyCode, repeat: 0, metaState: 0 });
      }
      return;
    }
    if ((message.action === "down") === pressed || !video.width || !video.height) return;
    pressed = message.action !== "up";
    await controller.injectTouch({
      action: actions.get(message.action), pointerId: 0n,
      pointerX: Math.round(message.x * (video.width - 1)),
      pointerY: Math.round(message.y * (video.height - 1)),
      videoWidth: video.width, videoHeight: video.height,
      pressure: pressed ? 1 : 0, buttons: 0, actionButton: 0,
    });
  }

  const queue = [];
  async function drain() {
    try {
      while (queue.length && active()) {
        await inject(queue[0]);
        queue.shift();
      }
    } catch { stop("lease"); }
  }

  ws.on("pong", () => { alive = true; });
  ws.on("close", () => stop("closed"));
  ws.on("error", () => stop("closed"));
  ws.on("message", (bytes, binary) => {
    if (!control || binary) return stop("invalid");
    try {
      const message = parseInput(bytes);
      if (message.type === "release") return stop("released");
      if (!valid() || !screen || queue.length >= 32) return stop("invalid");
      if (queue.length > 1 && message.action === "move" && queue.at(-1).action === "move") queue.pop();
      queue.push(message);
      if (queue.length === 1) void drain();
    } catch { stop("invalid"); }
  });

  let failure = "offline";
  try {
    binding = await core.resolve(id, control);
    if (!active()) return;
    if (control) {
      failure = "busy";
      const start = performance.now();
      lease = await core.lease(id, "takeover");
      if (signal.aborted) return release(lease);
      extend(lease, start);
    }
    failure = "stream";
    screen = await open(binding, control, signal);
    if (!active()) return;
    if (control) await renew();
    else if (!matches(await core.resolve(id))) return stop("offline");
    if (!active()) return;
    await screen.video.stream.pipeTo(new WritableStream({
      write(packet) {
        if (!active() || (control && !valid())) return stop("lease");
        if (ws.bufferedAmount > 4 << 20) return stop("slow");
        clearTimeout(startup);
        const flag = packet.type === "configuration" ? 0 : packet.keyframe ? 1 : 2;
        ws.send(Buffer.concat([Buffer.from([flag]), packet.data]));
      },
    }), { signal });
    stop("ended");
  } catch (error) {
    stop(error.message === "missing-server" ? "missing" : failure);
  }
}
