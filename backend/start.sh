#!/bin/bash
set -eu
trap 'exit 0' TERM INT
trap 'kill $(jobs -pr) 2>/dev/null || true; wait' EXIT

adb -a -P 5037 nodaemon server &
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

# Redroid may boot after core or restart while core is running.
if [[ -n "${ADB_ADDRESSES:-}" ]]; then
    (
        while true; do
            for address in ${ADB_ADDRESSES//,/ }; do
                timeout 10 adb connect "$address" || true
            done
            sleep 15
        done
    ) &
fi

uvicorn app:management --host 0.0.0.0 --port 9000 &
uvicorn app:transport --host 0.0.0.0 --port 8000 &
wait -n
