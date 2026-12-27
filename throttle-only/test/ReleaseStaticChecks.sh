#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MANIFEST="$ROOT/AndroidManifest.xml"
SRC="$ROOT/src/com/hamza/kemet/throttle"

python3 - "$MANIFEST" <<'PY'
import sys
import xml.etree.ElementTree as ET

manifest_path = sys.argv[1]
root = ET.parse(manifest_path).getroot()
ns = "{http://schemas.android.com/apk/res/android}"
app = root.find("application")

def attr(node, name):
    return node.get(ns + name)

assert root.get("package") == "com.hamza.kemet.throttle", "Package ID changed unexpectedly"
assert attr(root, "versionCode") == "30", "Unexpected versionCode"
assert attr(root, "versionName") == "3.0", "Unexpected versionName"
assert app is not None, "Missing application element"

components = {}
for tag in ("activity", "service", "receiver", "provider"):
    for node in app.findall(tag):
        name = attr(node, "name")
        if name:
            components[name] = (tag, node)

required = {
    ".MainActivity": ("activity", "true", None),
    ".DataThrottleVpnService": ("service", "false", "android.permission.BIND_VPN_SERVICE"),
    ".NetworkWakeJobService": ("service", "false", "android.permission.BIND_JOB_SERVICE"),
    ".NetworkWakeReceiver": ("receiver", "false", None),
    ".WidgetToggleReceiver": ("receiver", "false", None),
    ".DataWidgetProvider": ("receiver", "true", None),
    ".DataTileService": ("service", "true", "android.permission.BIND_QUICK_SETTINGS_TILE"),
    ".BootReceiver": ("receiver", "false", None),
}
for name, (expected_tag, exported, permission) in required.items():
    assert name in components, f"Missing Android component: {name}"
    tag, node = components[name]
    assert tag == expected_tag, f"{name} has unexpected component type {tag}"
    assert attr(node, "exported") == exported, f"{name} exported must be {exported}"
    if permission:
        assert node.get("android:permission") == permission or attr(node, "permission") == permission, (
            f"{name} missing required permission {permission}"
        )

for name, (tag, node) in components.items():
    assert attr(node, "exported") in ("true", "false"), (
        f"{name} must declare android:exported explicitly for target SDK 34"
    )

print("ANDROID MANIFEST STATIC CHECKS PASSED")
PY

grep -Fq 'NET_CAPABILITY_VALIDATED' "$SRC/NetworkStateHelper.java"
grep -Fq 'NET_CAPABILITY_NOT_VPN' "$SRC/NetworkStateHelper.java"
grep -Fq 'MAX_UDP_QUEUE_PACKETS = 64' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_UDP_QUEUE_BYTES = 256 * 1024' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_TCP_UPLOAD_QUEUE_PACKETS = 128' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_TCP_UPLOAD_QUEUE_BYTES = 256 * 1024' "$SRC/TunProxyEngine.java"
grep -Fq 'store.userWantedVpn' "$SRC/WakeArmer.java"
grep -Fq 'updateNoInternetSleepTimer' "$SRC/DataThrottleVpnService.java"

echo "NETWORK AND QUEUE SAFETY STATIC CHECKS PASSED"
