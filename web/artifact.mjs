import { createHash } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";

const file = new URL("./scrcpy-server", import.meta.url);
const hash = "7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0";
const url = "https://github.com/Genymobile/scrcpy/releases/download/v3.3.3/scrcpy-server-v3.3.3";

export async function serverBytes(download = false) {
  let bytes;
  try {
    bytes = await readFile(file);
  } catch (error) {
    if (!download || error.code !== "ENOENT") throw error;
    const response = await fetch(url, { signal: AbortSignal.timeout(60000) });
    if (!response.ok) throw new Error(`scrcpy-server download failed: HTTP ${response.status}`);
    bytes = Buffer.from(await response.arrayBuffer());
    verify(bytes);
    await writeFile(file, bytes);
  }
  verify(bytes);
  return bytes;
}

function verify(bytes) {
  if (createHash("sha256").update(bytes).digest("hex") !== hash) {
    throw new Error("Invalid scrcpy-server 3.3.3 SHA-256. Remove web/scrcpy-server and run npm run build.");
  }
}
