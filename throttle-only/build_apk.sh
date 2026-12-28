#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-/opt/android-sdk}"
BUILD_TOOLS_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-35.0.0}"
BT="$SDK/build-tools/$BUILD_TOOLS_VERSION"
PLATFORM="$SDK/platforms/android-35/android.jar"

BUILD="$ROOT/build/apk"
KEYSTORE="${KEYSTORE_PATH:-$HOME/.kemet-keys/kemet-throttle.keystore}"
KEY_ALIAS="${KEY_ALIAS:-kemetthrottle}"
# AndroidManifest.xml is the single source of truth for package and version metadata.
# CI release checks validate this manifest-derived identity before packaging.
# CI regression trigger: hotspot device-scope and live TUN integration checks.
read -r MANIFEST_APP_ID EXPECTED_VERSION_NAME EXPECTED_VERSION_CODE < <(
  python3 - "$ROOT/AndroidManifest.xml" <<'PYMETA'
import sys
import xml.etree.ElementTree as ET

root = ET.parse(sys.argv[1]).getroot()
ns = "{http://schemas.android.com/apk/res/android}"
package = root.get("package", "")
version_name = root.get(ns + "versionName", "")
version_code = root.get(ns + "versionCode", "")
if not package or not version_name or not version_code.isdigit():
    raise SystemExit("ERROR: AndroidManifest.xml has incomplete package/version metadata.")
print(package, version_name, version_code)
PYMETA
)
REQUIRED_APP_ID="com.hamza.kemet.throttle"
APP_ID="${APP_ID:-$MANIFEST_APP_ID}"
EXPECTED_APP_ID="$MANIFEST_APP_ID"
if [ "$EXPECTED_APP_ID" != "$REQUIRED_APP_ID" ]; then
  echo "ERROR: Canonical manifest package must remain $REQUIRED_APP_ID." >&2
  exit 1
fi
OUT_APK="$ROOT/downloads/3araby-data-saver-v${EXPECTED_VERSION_NAME}.apk"

if [ "$APP_ID" != "$EXPECTED_APP_ID" ]; then
  echo "ERROR: Upgrade builds must keep legacy application ID $EXPECTED_APP_ID." >&2
  exit 1
fi
: "${KEYSTORE_PASSWORD:?Set KEYSTORE_PASSWORD in the build environment}"
KEY_PASSWORD="${KEY_PASSWORD:-$KEYSTORE_PASSWORD}"
export KEYSTORE_PASSWORD KEY_PASSWORD

if [ ! -f "$KEYSTORE" ]; then
  echo "ERROR: Signing keystore not found at KEYSTORE_PATH." >&2
  echo "Create or securely provision a release keystore; do not commit it to the repository." >&2
  exit 1
fi
if [ ! -x "$BT/aapt2" ] || [ ! -f "$PLATFORM" ]; then
  echo "ERROR: Android SDK/build-tools not found. Set ANDROID_SDK_ROOT and ANDROID_BUILD_TOOLS_VERSION." >&2
  exit 1
fi

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/res-compiled" "$ROOT/downloads"

echo "1) Compiling Android resources with aapt2..."
"$BT/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res-compiled/res.zip"
"$BT/aapt2" link \
  -o "$BUILD/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --rename-manifest-package "$APP_ID" \
  --java "$BUILD/gen" \
  --auto-add-overlay \
  "$BUILD/res-compiled/res.zip"

echo "2) Compiling pure-Java sources against Android 35..."
find "$ROOT/src" "$BUILD/gen" -name "*.java" -print0 | \
  xargs -0 javac -encoding UTF-8 -source 11 -target 11 -cp "$PLATFORM" -d "$BUILD/obj"

echo "2b) Running JVM regression tests..."
mkdir -p "$BUILD/test-obj"
javac -encoding UTF-8 -source 11 -target 11 \
  -cp "$PLATFORM:$BUILD/obj" \
  -d "$BUILD/test-obj" "$ROOT/test/ThrottleSelfTest.java"
java -cp "$BUILD/test-obj:$BUILD/obj:$PLATFORM" ThrottleSelfTest
bash "$ROOT/test/ReleaseStaticChecks.sh"

echo "3) Converting classes to DEX with d8..."
find "$BUILD/obj" -name "*.class" -print0 | \
  xargs -0 "$BT/d8" --release --min-api 24 --lib "$PLATFORM" --output "$BUILD/dex"

echo "4) Packaging classes.dex into APK..."
cp "$BUILD/dex/classes.dex" "$BUILD/classes.dex"
(cd "$BUILD" && zip -q -u unsigned.apk classes.dex)

echo "5) Aligning APK with zipalign..."
"$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "6) Signing APK with externally supplied release credentials..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASSWORD \
  --key-pass env:KEY_PASSWORD \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

echo "7) Verifying APK package identity and signature..."
BADGING="$("$BT/aapt" dump badging "$OUT_APK")"
printf '%s\\n' "$BADGING" | grep -Fq "package: name='$EXPECTED_APP_ID'" || { echo "ERROR: APK package ID mismatch." >&2; exit 1; }
printf '%s\\n' "$BADGING" | grep -Fq "versionCode='$EXPECTED_VERSION_CODE'" || { echo "ERROR: APK versionCode must be $EXPECTED_VERSION_CODE." >&2; exit 1; }
printf '%s\\n' "$BADGING" | grep -Fq "versionName='$EXPECTED_VERSION_NAME'" || { echo "ERROR: APK versionName must be $EXPECTED_VERSION_NAME." >&2; exit 1; }
SIGNATURE_INFO="$("$BT/apksigner" verify --verbose --print-certs "$OUT_APK")"
printf '%s\\n' "$SIGNATURE_INFO"
if [ -n "${EXPECTED_SIGNER_SHA256:-}" ]; then
  ACTUAL_SIGNER_SHA256="$(printf '%s\\n' "$SIGNATURE_INFO" | awk -F': ' '/certificate SHA-256 digest:/ {gsub(/:/, "", $2); print tolower($2); exit}')"
  EXPECTED_SIGNER_SHA256_NORMALIZED="$(printf '%s' "$EXPECTED_SIGNER_SHA256" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
  if [ -z "$ACTUAL_SIGNER_SHA256" ] || [ "$ACTUAL_SIGNER_SHA256" != "$EXPECTED_SIGNER_SHA256_NORMALIZED" ]; then
    echo "ERROR: Signing certificate does not match the installed legacy app. This APK cannot be used as an in-place update." >&2
    exit 1
  fi
elif [ "${REQUIRE_LEGACY_SIGNER:-false}" = "true" ]; then
  echo "ERROR: Legacy signing certificate fingerprint is required for an upgrade APK." >&2
  exit 1
fi
ls -lh "$OUT_APK"
