#!/data/data/com.termux/files/usr/bin/bash
# 构建"终端"App：aapt2 链接 → javac → d8 → 塞进 APK → 签名。（同 ~/apkbridge 套路）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

ANDROID_JAR="$HOME/dhterm/libs/android.jar"
FRAMEWORK_RES="/system/framework/framework-res.apk"
KEYSTORE="$HOME/.dhterm/debug.keystore"
KEY_PASS="dhterm"
KEY_ALIAS="dhterm"
OUT="build"
DIST="term.apk"

for f in "$ANDROID_JAR" "$FRAMEWORK_RES" "$KEYSTORE"; do
    [ -f "$f" ] || { echo "缺 $f"; exit 1; }
done

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"
rm -f "$DIST"

echo "==> 1/5 链接清单"
# targetSdk 28：Android 10+ 才允许 targetSdk<29 的 App 在私有目录执行自带二进制
aapt2 link \
    -I "$FRAMEWORK_RES" \
    --manifest AndroidManifest.xml \
    -A assets \
    --version-code 6 --version-name 6.0 \
    --min-sdk-version 26 --target-sdk-version 28 \
    -o "$OUT/base.apk"

echo "==> 2/5 编译 Java"
find src -name '*.java' > "$OUT/sources.txt"
javac -source 8 -target 8 -Xlint:-options \
    -bootclasspath "$ANDROID_JAR" \
    -d "$OUT/classes" \
    @"$OUT/sources.txt"

echo "==> 3/5 转 dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
d8 --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" @"$OUT/classes.txt"

echo "==> 4/5 装进 APK"
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" <<'PY'
import shutil, sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + ".tmp"
with zipfile.ZipFile(apk) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex")
shutil.move(tmp, apk)
PY

echo "==> 5/5 签名"
apksigner sign \
    --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEY_PASS" --key-pass "pass:$KEY_PASS" \
    --min-sdk-version 26 \
    --out "$DIST" "$OUT/base.apk"

apksigner verify --print-certs "$DIST" | head -3
ls -l "$DIST"
