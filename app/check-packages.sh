#!/usr/bin/env bash
# Enforce the logical module boundaries even though kotlinc builds one module.
set -euo pipefail
cd "$(dirname "$0")"
if [[ $# == 0 ]]; then
    files=()
    while IFS= read -r path; do files+=("$path"); done < <(find src/core -type f -name '*.kt')
    set -- "${files[@]}"
fi
awk '
    FNR == 1 {
        split(FILENAME, path, "/")
        module = path[3]
    }
    /^package / {
        name = FILENAME
        sub(/^src\//, "", name)
        sub(/\/[^/]+$/, "", name)
        gsub("/", ".", name)
        if ($2 != "io.manoe.agent." name) {
            print FILENAME ": package does not match source directory"
            bad = 1
        }
    }
    /^import / {
        split($2, parts, ".")
        if (parts[1] == "android" || parts[1] == "androidx" ||
            ($2 ~ /^io\.manoe\.agent\./ && parts[4] != "core") ||
            (module == "runner" && parts[5] == "mcp") ||
            (module == "mcp" && parts[5] == "runner") ||
            ((module == "device" || module == "memory" || module == "task") &&
                parts[4] == "core" && parts[5] != module && parts[5] != "json") ||
            (module == "tools" && parts[5] ~ /^(mcp|runner|llm)$/)) {
            print FILENAME ":" FNR ": unexpected dependency on " $2
            bad = 1
        }
    }
    END { exit bad }
' "$@"
