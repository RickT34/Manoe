import { createServer } from "node:http";

const api = process.env.CORE_API_URL ?? "http://core:9000";

createServer(async (req, res) => {
  if (req.url !== "/") return res.writeHead(404).end();
  let count;
  try {
    const response = await fetch(new URL("/device_list", api), {
      signal: AbortSignal.timeout(3000),
    });
    if (response.ok) {
      const devices = await response.json();
      if (Array.isArray(devices)) count = devices.length;
    }
  } catch {
    // Core may still be starting.
  }
  const online = count !== undefined;
  res.writeHead(online ? 200 : 503, { "Content-Type": "text/html; charset=utf-8" });
  res.end(`<!doctype html>
    <html lang="en"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>DroidBox | Devices</title>
    <style>
      body { margin: 3rem auto; padding: 0 5%; max-width: 54rem; font: 16px system-ui; color: #182723 }
      header { display: flex; align-items: center; justify-content: space-between; border-bottom: 1px solid #ccd7d3 }
      h1 { font-size: 1.25rem } h2 { margin-top: 2rem }
      span { font-size: .875rem; color: ${online ? "#116b4a" : "#a63b21"} }
    </style>
    <header><h1>DroidBox</h1><span>Core ${online ? "online" : "unavailable"}</span></header>
    <main><h2>Devices</h2><p>${online ? count === 0 ? "No devices listed." : count : "Device list unavailable."}</p></main>
    </html>`);
}).listen(8080, "0.0.0.0");
