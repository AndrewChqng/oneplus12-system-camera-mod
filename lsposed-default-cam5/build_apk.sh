#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_JAR="${ANDROID_JAR:-/home/roboy/Android/Sdk/platforms/android-36/android.jar}"
XPOSED_JAR="${XPOSED_JAR:-/home/roboy/gh/BeRealDcimSaver/tools/xposed-stub.jar}"
ZIPALIGN="${ZIPALIGN:-/home/roboy/Android/Sdk/build-tools/36.0.0/zipalign}"

BUILD="$DIR/build"
CLASSES="$BUILD/classes"
RES_FLAT="$BUILD/res_flat"
DEX_OUT="$BUILD/dex"
UNSIGNED="$BUILD/unsigned.apk"
ALIGNED="$BUILD/aligned.apk"
OUT_APK="$DIR/op12-default-cam5-lsposed.apk"
KEYSTORE="$DIR/debug.keystore"

rm -rf "$BUILD"
mkdir -p "$CLASSES" "$RES_FLAT" "$DEX_OUT"

echo "[1/5] Compiling Java..."
javac --release 11 \
    -cp "$ANDROID_JAR:$XPOSED_JAR" \
    -d "$CLASSES" \
    "$DIR/src/com/andrewchqng/op12defaultcam5/"*.java

echo "[2/5] Converting to classes.dex via d8..."
mapfile -t CLASS_FILES < <(find "$CLASSES" -name '*.class' | sort)
d8 --release --min-api 28 \
    --lib "$ANDROID_JAR" \
    --classpath "$XPOSED_JAR" \
    --output "$DEX_OUT" \
    "${CLASS_FILES[@]}"

echo "[3/5] Compiling resources & linking APK with aapt2..."
aapt2 compile --dir "$DIR/res" -o "$RES_FLAT/res.zip"
aapt2 link \
    -I "$ANDROID_JAR" \
    --manifest "$DIR/AndroidManifest.xml" \
    -A "$DIR/assets" \
    -o "$UNSIGNED" \
    "$RES_FLAT/res.zip"

echo "[4/5] Injecting classes.dex & aligning..."
python3 - "$UNSIGNED" "$DEX_OUT/classes.dex" <<'EOF'
import sys, zipfile
apk_path, dex_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(dex_path, "classes.dex")
EOF

"$ZIPALIGN" -f -p 4 "$UNSIGNED" "$ALIGNED"

echo "[5/5] Signing APK..."
if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
        -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=OP12DefaultCam5,OU=Mod,O=AndrewChqng,C=US" >/dev/null 2>&1
fi

apksigner sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --ks-key-alias androiddebugkey \
    --v4-signing-enabled false \
    --out "$OUT_APK" \
    "$ALIGNED"

rm -rf "$BUILD"
echo "Built: $OUT_APK"
