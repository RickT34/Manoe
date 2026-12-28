#!/bin/bash
set -eu
if [[ -n "${DROIDBOX_AGENT_ORIGIN:-}" ]]; then
    python -c 'import os; from droidbox.public import origin; origin(os.environ)'
fi
if [[ "${DROIDBOX_NO_ADB:-0}" == 1 ]]; then
    exec python app.py
fi
trap 'exit 0' TERM INT
trap 'kill $(jobs -pr) 2>/dev/null || true; wait' EXIT

adb -P 5037 nodaemon server >/dev/null 2>&1 &
for attempt in {1..50}; do
    if (exec 3<>/dev/tcp/127.0.0.1/5037) 2>/dev/null; then
        break
    fi
    if (( attempt == 50 )); then
        echo "ADB failed to start" >&2
        exit 1
    fi
    sleep 0.2
done

mkdir -p /data
python app.py &
wait -n
