#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
cache="${XDG_CACHE_HOME:-$HOME/.cache}/droidbox-ime"
mkdir -p "$cache" build
out=$(mktemp -d build/tmp.XXXXXXXX)
trap 'rm -rf "$out"' EXIT
cp=""
while read -r hash url; do
    file="$cache/${url##*/}"
    if [[ ! -f "$file" ]]; then
        part=$(mktemp "$cache/download.XXXXXXXX")
        curl --fail --silent --show-error --location --retry 2 --max-time 180 "$url" -o "$part"
        echo "$hash  $part" | sha256sum --check --status
        mv "$part" "$file"
    fi
    echo "$hash  $file" | sha256sum --check --status || { echo "Checksum failed: $file" >&2; exit 1; }
    if [[ $file == */core-*.jar ]]; then
        zxing="$file"
    elif [[ $file == *.jar ]]; then
        cp="$cp${cp:+:}$file"
    fi
done < <(cat ../ime/toolchain.lock zxing.lock)

tools="$cache/build-tools_r36_linux.zip"
unzip -qj "$cache/platform-34-ext7_r03.zip" '*/android.jar' -d "$out"
unzip -qj "$tools" '*/lib/d8.jar' '*/lib/apksigner.jar' -d "$out"
if [[ -z ${AAPT2:-} && $(uname -m) == x86_64 ]]; then
    unzip -qj "$tools" '*/aapt2' -d "$out"
    chmod +x "$out/aapt2"
    AAPT2="$out/aapt2"
fi
aapt="${AAPT2:-/usr/lib/android-sdk/build-tools/debian/aapt2}"
stdlib="$cache/kotlin-stdlib-2.1.21.jar"
compile() {
    java -Xmx768m -cp "$cp" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -jvm-target 1.8 -classpath "$stdlib:$out/android.jar:$zxing" "$@"
}
compile src/Policy.kt src/Qr.kt src/Preview.kt src/HttpPost.kt test/*.kt -d "$out/tests.jar"
java -cp "$out/tests.jar:$stdlib:$zxing" io.droidbox.agent.TestsKt
compile src/*.kt -d "$out/app.jar"
java -Xmx768m -cp "$out/d8.jar" com.android.tools.r8.D8 --release --min-api 30 \
    --lib "$out/android.jar" --output "$out" "$out/app.jar" "$stdlib" "$zxing"
"$aapt" compile --dir res -o "$out/res.zip"
"$aapt" link --manifest AndroidManifest.xml -A assets -I "$out/android.jar" -o "$out/base.apk" "$out/res.zip"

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

key="$cache/agent-test.p12"
if [[ ! -e "$key" ]]; then
    keytool -genkeypair -storetype PKCS12 -keystore "$key" -storepass android \
        -alias droidbox-agent-test -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DroidBox Agent Test"
fi
apk=build/droidbox-agent-test.apk
java -jar "$out/apksigner.jar" sign --ks "$key" --ks-pass pass:android --v4-signing-enabled false \
    --out "$out/signed.apk" "$out/unsigned.apk"
java -jar "$out/apksigner.jar" verify --verbose "$out/signed.apk"
mv "$out/signed.apk" "$apk"
sha256sum "$apk"
