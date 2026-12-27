# Read-only Redroid soak

Use a dedicated local Core with one enabled, online Redroid and no USB devices.
Keep its target fixed during the run. Set `REDROID_ID` to the exact 32-character
ID from MCP `device_list`. Both ports below refer to IPv4 loopback. Adjust them
to match Core's MCP listener and the single Redroid alias registered in Core.

From the repository root, run the offline tests first.

```sh
uv run --directory backend --locked pytest -q test_redroid_soak.py
```

For an authorized one-hour live run, choose a new report path outside the checkout.

```sh
uv run --directory backend --locked python redroid_soak.py --run \
  --device-id "${REDROID_ID:?Set REDROID_ID from device_list}" \
  --mcp-port 18001 --redroid-port 15555 --seconds 3600 \
  --output "${TMPDIR:-/tmp}/droidbox-soak-$(date +%s).json"
```

Use 20 to 86400 seconds and `--rate` 1 to 2 (default 1.5 workload calls/s).
Three MCP sessions mix reads, bursts and invalid-ID recovery. The runner pins
the first positive transport ID and exact Redroid product. Before each read,
including each burst member, it checks the singleton ID, alias and transport.
Device-info reads verify the product directly. Other operations get an extra
product check and a second inventory check just before dispatch. A missing or
changed identity stops the run. A reconnect requires a new run.

MCP checks and workload calls are separate requests. Keep Core isolated because
a device could change after the final check. Identity checks add traffic beyond
the workload rate. The runner exits nonzero on unexpected errors.
The single private JSON report contains counts, elapsed time and p50/p95 for
successful reads, excluding preflight, identity checks and expected rejections.
Linux listener RSS, descriptors and child counts are optional. Screenshots, UI
content, identifiers, package names and raw errors stay out of the report.
