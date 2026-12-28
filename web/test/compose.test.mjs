import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import test from "node:test";

const docker = spawnSync("docker", ["compose", "version"]).status === 0;
test("Agent management stays private across Compose profiles and overrides", { skip: !docker }, () => {
  for (const build of [false, true]) for (const web of [false, true]) {
    for (const agent of [false, true]) for (const example of ["", "redroid", "multi-redroid", "usb"]) {
      const args = ["compose", "--env-file", "/dev/null", "-f", "compose.yaml"];
      if (build) args.push("-f", "compose.build.yaml");
      if (agent) args.push("-f", "compose.agent.yaml");
      if (example) args.push("-f", "examples/compose." + example + ".yaml");
      if (web) args.push("--profile", "web");
      const { services } = JSON.parse(execFileSync("docker", [...args, "config", "--format", "json"], {
        cwd: new URL("../../", import.meta.url),
        env: { PATH: process.env.PATH, HOME: process.env.HOME, DROIDBOX_AGENT_BIND: "192.168.2.1",
          DROIDBOX_NO_ADB: example ? "0" : "1" },
      }));
      const ports = Object.values(services).flatMap(s => s.ports ?? []).map(
        p => [p.host_ip, p.published, p.target]);
      const expected = [[agent ? "192.168.2.1" : "127.0.0.1", "8080", 8000]];
      assert.deepEqual(ports.sort(), expected.sort());
      assert.equal(Boolean(services.web), web);
      for (const s of [services.core, ...(web ? [services.web] : [])]) {
        const mount = s.volumes?.find(v => v.target === "/run/droidbox");
        assert.equal(s.environment.CORE_API_SOCKET, agent ? "/run/droidbox/core.sock" : undefined);
        assert.equal(mount?.source, agent ? "web-api" : undefined);
        if (agent) assert.equal(Boolean(mount.read_only), s === services.web);
      }
      if (web) {
        assert.equal(services.web.environment.CORE_API_URL, "http://127.0.0.1:9000");
        assert.equal(services.web.environment.HOST, "127.0.0.1");
        assert.equal(services.web.network_mode, "service:core");
        assert.equal(services.web.ports, undefined);
      }
    }
  }
});

test("one shared published port follows canonical and legacy precedence", { skip: !docker }, () => {
  for (const [vars, value] of [
    [{}, "8080"], [{ WEB_PORT: "18081" }, "18081"],
    [{ MCP_PORT: "18000", WEB_PORT: "10080" }, "18000"],
    [{ DROIDBOX_PORT: "12345", MCP_PORT: "18000", WEB_PORT: "10080" }, "12345"],
  ]) {
    const { services } = JSON.parse(execFileSync("docker", [
      "compose", "--env-file", "/dev/null", "-f", "compose.yaml", "-f", "compose.agent.yaml",
      "--profile", "web", "config", "--format", "json",
    ], { cwd: new URL("../../", import.meta.url), env: { PATH: process.env.PATH, HOME: process.env.HOME, ...vars } }));
    assert.equal(services.core.ports[0].published, value);
    assert.equal(services.core.ports[0].host_ip, "127.0.0.1");
    assert.equal(services.web.environment.DROIDBOX_PORT, value);
  }
});
