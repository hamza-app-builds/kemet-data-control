#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="/opt/android-sdk"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"

BUILD="$ROOT/build/apk"
KEYDIR="/home/antigravity/.kemet-keys"
KEYSTORE="$KEYDIR/kemet-throttle.keystore"
OUT_APK="$ROOT/downloads/mahbas-eldata-v2.2.apk"

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/res-compiled" "$ROOT/downloads" "$KEYDIR"

echo "1) Compiling Android resources with aapt2..."
"$BT/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res-compiled/res.zip"
"$BT/aapt2" link \
  -o "$BUILD/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  --auto-add-overlay \
  "$BUILD/res-compiled/res.zip"

echo "2) Compiling pure-Java sources against Android 35..."
javac -encoding UTF-8 -source 11 -target 11 \
  -cp "$PLATFORM" \
  -d "$BUILD/obj" \
  $(find "$ROOT/src" "$BUILD/gen" -name "*.java")

echo "3) Converting classes to DEX with d8..."
"$BT/d8" --release --min-api 24 --lib "$PLATFORM" \
  --output "$BUILD/dex" \
  $(find "$BUILD/obj" -name "*.class")

echo "4) Packaging classes.dex into APK..."
cp "$BUILD/dex/classes.dex" "$BUILD/classes.dex"
(cd "$BUILD" && zip -q -u unsigned.apk classes.dex)

echo "5) Aligning APK with zipalign..."
"$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "6) Signing APK with standalone release keystore..."
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" \
    -alias kemetthrottle -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass KemetThrottle2026! -keypass KemetThrottle2026! \
    -dname "CN=Mahbas ElData, OU=Mobile, O=Kemet, L=Cairo, C=EG"
fi

"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias kemetthrottle \
  --ks-pass "pass:KemetThrottle2026!" \
  --key-pass "pass:KemetThrottle2026!" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

echo "7) Verifying APK signature..."
"$BT/apksigner" verify --print-certs "$OUT_APK"
ls -lh "$OUT_APK"
