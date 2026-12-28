import { useEffect, useRef, useState } from "react";
import { ChevronLeft, Circle, CircleAlert, Hand, RefreshCw, Square } from "lucide-react";
import { ScrcpyVideoCodecId } from "@yume-chan/scrcpy";
import { WebCodecsVideoDecoder, BitmapVideoFrameRenderer } from "@yume-chan/scrcpy-decoder-webcodecs";

const reasons = {
  missing: "缺少有效的 scrcpy-server 3.3.3，请运行 npm run build 后重启",
  offline: "设备不可用或已切换连接",
  busy: "接管失败，请确认设备状态和控制权",
  lease: "接管已失效，已停止输入",
  slow: "网络拥堵，投屏已中断",
  timeout: "连接超时",
};

export function Screen({ id, mode, close }) {
  const control = mode === "control";
  const canvas = useRef();
  const connection = useRef();
  const pointer = useRef();
  const [ready, setReady] = useState(false);
  const [error, setError] = useState("");
  const [attempt, retry] = useState(0);

  useEffect(() => {
    setError("");
    setReady(false);
    pointer.current = undefined;
    if (!window.isSecureContext || !WebCodecsVideoDecoder.isSupported) {
      setError(window.isSecureContext ? "当前浏览器不支持 WebCodecs 视频解码" :
        "局域网 HTTP 页面无法使用 WebCodecs 投屏，请通过 HTTPS 或本机回环地址访问。");
      return;
    }
    let decoder, ws, done = false;
    const timeout = setTimeout(() => end("等待画面超时"), 25000);
    function end(message) {
      if (done) return;
      done = true;
      clearTimeout(timeout);
      connection.current = null;
      if (control && ws?.readyState === WebSocket.OPEN) ws.send('{"type":"release"}');
      ws?.close();
      decoder?.dispose();
      if (message) {
        setReady(false);
        setError(message);
      }
    }
    const fail = () => end("视频解码失败，请检查浏览器的 H.264 支持");
    const leave = () => end("页面已离开，连接已关闭");
    try {
      const renderer = new BitmapVideoFrameRenderer(canvas.current);
      const draw = renderer.draw.bind(renderer);
      renderer.draw = async frame => {
        await draw(frame);
        if (!done) {
          clearTimeout(timeout);
          setReady(true);
        }
      };
      decoder = new WebCodecsVideoDecoder({ codec: ScrcpyVideoCodecId.H264, renderer });
      const writer = decoder.writable.getWriter();
      writer.closed.catch(fail);
      ws = new WebSocket("/ui/stream/" + id + "/" + mode);
      connection.current = ws;
      ws.binaryType = "arraybuffer";
      ws.onmessage = event => {
        if (done) return;
        const packet = new Uint8Array(event.data);
        writer.write({
          type: packet[0] === 0 ? "configuration" : "data",
          keyframe: packet[0] === 1, data: packet.subarray(1),
        }).catch(fail);
      };
      ws.onclose = event => end(reasons[event.reason] || "投屏连接已断开，请重试");
    } catch { fail(); }
    window.addEventListener("pagehide", leave);
    return () => {
      window.removeEventListener("pagehide", leave);
      end();
    };
  }, [id, mode, attempt]);

  function send(message) {
    const ws = connection.current;
    if (control && ready && ws?.readyState === WebSocket.OPEN) ws.send(JSON.stringify(message));
  }
  function touch(event, action) {
    if (!control || !ready) return;
    if (action === "down" && event.button === 0 && pointer.current === undefined) {
      event.currentTarget.setPointerCapture(event.pointerId);
      pointer.current = event.pointerId;
    }
    if (event.pointerId !== pointer.current) return;
    const rect = event.currentTarget.getBoundingClientRect();
    const clamp = n => Math.min(1, Math.max(0, n));
    send({ type: "touch", action, x: clamp((event.clientX - rect.left) / rect.width),
      y: clamp((event.clientY - rect.top) / rect.height) });
    if (action === "up") pointer.current = undefined;
  }
  return <>
    {error ? <p role="alert"><CircleAlert/><span>{error}</span><button onClick={() => retry(attempt + 1)}><RefreshCw/>重试</button></p>
      : !ready && <p className="muted">正在连接设备…</p>}
    <canvas hidden={!ready} ref={canvas} className={control ? "interactive" : ""}
      onPointerDown={e => touch(e, "down")} onPointerMove={e => touch(e, "move")}
      onPointerUp={e => touch(e, "up")} onPointerCancel={e => touch(e, "up")}
      onLostPointerCapture={e => touch(e, "up")}
      onContextMenu={e => e.preventDefault()}/>
    {control && <footer>
      <button disabled={!ready} title="返回" aria-label="返回" onClick={() => send({ type: "key", key: "back" })}><ChevronLeft/></button>
      <button disabled={!ready} title="主页" aria-label="主页" onClick={() => send({ type: "key", key: "home" })}><Circle/></button>
      <button disabled={!ready} title="最近任务" aria-label="最近任务" onClick={() => send({ type: "key", key: "recent" })}><Square/></button>
      <button className="primary" onClick={close}><Hand/>{error ? "关闭" : "释放控制"}</button>
    </footer>}
  </>;
}
