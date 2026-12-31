#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
cache="${XDG_CACHE_HOME:-$HOME/.cache}/manoe-toolchain"
mkdir -p "$cache" build
out=$(mktemp -d build/tmp.XXXXXXXX)
trap 'rm -rf "$out"' EXIT
cp=""
while read -r hash url; do
    name="${url##*/}"
    file="$cache/$name"
    if [[ ! -f "$file" ]]; then
        part=$(mktemp "$cache/download.XXXXXXXX")
        curl --fail --silent --show-error --location --retry 2 --max-time 180 "$url" -o "$part"
        echo "$hash  $part" | sha256sum --check --status
        mv "$part" "$file"
    fi
    echo "$hash  $file" | sha256sum --check --status || { echo "Checksum failed: $file" >&2; exit 1; }
    if [[ $file == *.jar ]]; then
        cp="$cp${cp:+:}$file"
    fi
done < toolchain.lock

stdlib="$cache/kotlin-stdlib-2.1.21.jar"
sdk=""
sources() { find "$@" -name '*.kt' -type f | LC_ALL=C sort; }
core=()
while IFS= read -r path; do core+=("$path"); done < <(sources src/core)
bash check-packages.sh "${core[@]}"
compile() {
    java -Xmx768m -cp "$cp" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -jvm-target 1.8 -classpath "$stdlib${sdk:-}" "$@"
}
case "${1:-all}" in
    probe)
        fixtures=()
        while IFS= read -r path; do fixtures+=("$path"); done < <(sources test/fixtures)
        compile "${core[@]}" "${fixtures[@]}" ../tests/SdkProbe.kt -d "${2:?probe output path required}"
        cp "$stdlib" "$(dirname "$2")/stdlib.jar"
        exit 0 ;;
    test|all)
        tests=()
        while IFS= read -r path; do tests+=("$path"); done < <(sources test)
        compile "${core[@]}" "${tests[@]}" -d "$out/tests.jar"
        java -cp "$out/tests.jar:$stdlib" io.manoe.agent.TestsKt
        if [[ ${1:-all} == test ]]; then exit 0; fi ;;
    *) echo "Usage: bash app/build.sh [all|test|probe OUTPUT]" >&2; exit 2 ;;
esac

tools="$cache/build-tools_r36_linux.zip"
unzip -qj "$cache/platform-34-ext7_r03.zip" '*/android.jar' -d "$out"
unzip -qj "$tools" '*/lib/d8.jar' '*/lib/apksigner.jar' -d "$out"
if [[ -z ${AAPT2:-} && $(uname -m) == x86_64 ]]; then
    unzip -qj "$tools" '*/aapt2' -d "$out"
    chmod +x "$out/aapt2"
    AAPT2="$out/aapt2"
fi
aapt="${AAPT2:-/usr/lib/android-sdk/build-tools/debian/aapt2}"
platform=()
while IFS= read -r path; do platform+=("$path"); done < <(sources src/android)
sdk=":$out/android.jar"
compile "${core[@]}" "${platform[@]}" -d "$out/app.jar"
java -Xmx768m -cp "$out/d8.jar" com.android.tools.r8.D8 --release --min-api 30 \
    --lib "$out/android.jar" --output "$out" "$out/app.jar" "$stdlib"
"$aapt" compile --dir res -o "$out/res.zip"
"$aapt" link --manifest AndroidManifest.xml -I "$out/android.jar" -o "$out/base.apk" "$out/res.zip"

# Stored entries need four-byte alignment on Android 11+. Avoid a native zipalign dependency.
python3 - "$out" <<'PY'
import pathlib, sys, zipfile
root = pathlib.Path(sys.argv[1])
with zipfile.ZipFile(root / "base.apk") as src, zipfile.ZipFile(root / "unsigned.apk", "w") as dst:
    for name in sorted(src.namelist() + ["classes.dex"]):
        entry = zipfile.ZipInfo(name)
        padding = -(dst.fp.tell() + 30 + len(name.encode())) % 4
        entry.extra = b"\xff\xff" + bytes([padding, 0]) + bytes(padding)
        dst.writestr(entry, (root / name).read_bytes() if name == "classes.dex" else src.read(name))
PY

key="$cache/manoe-release.p12"
if [[ ! -e "$key" ]]; then
    keytool -genkeypair -storetype PKCS12 -keystore "$key" -storepass android \
        -alias manoe-agent-test -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Manoe Standalone"
fi
apk=build/manoe.apk
java -jar "$out/apksigner.jar" sign --ks "$key" --ks-pass pass:android --v4-signing-enabled false \
    --out "$out/signed.apk" "$out/unsigned.apk"
java -jar "$out/apksigner.jar" verify --verbose "$out/signed.apk"
mv "$out/signed.apk" "$apk"
sha256sum "$apk"
