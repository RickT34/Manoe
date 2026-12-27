import { randomInt } from "node:crypto";
import { AdbServerClient } from "@yume-chan/adb";
import { AdbServerNodeTcpConnector } from "@yume-chan/adb-server-node-tcp";
import { AdbScrcpyClient, AdbScrcpyOptions3_3_3 } from "@yume-chan/adb-scrcpy";

export async function openScreen({ serial, transport_id }, control, signal, jar) {
  if (!serial || typeof transport_id !== "string" || !/^[1-9]\d{0,19}$/.test(transport_id)) {
    throw new Error("Invalid transport");
  }
  const transportId = BigInt(transport_id);
  if (transportId >= 1n << 64n) throw new Error("Invalid transport");
  const spec = process.env.ADB_SERVER_SOCKET ?? "tcp:127.0.0.1:5037";
  const [, host, port] = /^tcp:([\w.-]+):(\d+)$/.exec(spec);
  // Include sockets opened during startup, before an Adb exists to close them.
  class SessionConnector extends AdbServerNodeTcpConnector {
    connect(options = {}) {
      signal.throwIfAborted();
      const combined = options.signal ? AbortSignal.any([options.signal, signal]) : signal;
      return super.connect({ ...options, signal: combined });
    }
  }
  const server = new AdbServerClient(new SessionConnector({ host, port: Number(port) }));
  const adb = await server.createAdb({ transportId });
  let client;
  async function close() {
    await Promise.allSettled([client?.close(), adb.close()]);
  }
  signal.addEventListener("abort", close, { once: true });
  try {
    signal.throwIfAborted();
    if (adb.serial !== serial || adb.transport.transportId !== transportId) {
      throw new Error("Transport changed");
    }
    const scid = randomInt(1, 0x80000000).toString(16).padStart(8, "0");
    const path = "/data/local/tmp/droidbox-" + scid + ".jar";
    const options = new AdbScrcpyOptions3_3_3({
      scid, control, audio: false, videoCodec: "h264", tunnelForward: true,
      powerOn: false, clipboardAutosync: false, maxSize: 1280, maxFps: 30, videoBitRate: 4000000,
    });
    await AdbScrcpyClient.pushServer(adb, new Blob([jar]).stream(), path);
    signal.throwIfAborted();
    client = await AdbScrcpyClient.start(adb, path, options);
    client.output.pipeTo(new WritableStream()).catch(() => {});
    client.exited.catch(close);
    const video = await client.videoStream;
    signal.throwIfAborted();
    if (control && !client.controller) throw new Error("Control unavailable");
    return { video, controller: client.controller };
  } catch (error) {
    signal.removeEventListener("abort", close);
    await close();
    throw error;
  }
}
