import { build, context } from "esbuild";
import { copyFile, mkdir } from "node:fs/promises";
import { serverBytes } from "./artifact.mjs";

const watch = process.argv.includes("--watch");
const options = {
  entryPoints: ["src/app.jsx"],
  bundle: true, jsx: "automatic", format: "esm", target: "es2022",
  minify: !watch, outdir: "dist",
};
await mkdir("dist", { recursive: true });
await copyFile("src/index.html", "dist/index.html");
if (watch) {
  const ctx = await context(options);
  await ctx.watch();
  const { start } = await import("./server.mjs");
  await start();
} else {
  await build(options);
  await serverBytes(true);
}
