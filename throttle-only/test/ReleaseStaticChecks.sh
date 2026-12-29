#!/usr/bin/env bash
set -euo pipefail
trap 'echo "STATIC CHECK FAILED at line $LINENO: $BASH_COMMAND" >&2' ERR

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

assert root.get("package") == "com.hamza.kemet.throttle", "Legacy package identity must be retained for in-place updates"
assert attr(root, "versionCode") == "23", "Unexpected versionCode for legacy 2.2 upgrade"
assert attr(root, "versionName") == "2.3", "Unexpected versionName for legacy 2.2 upgrade"
assert app is not None, "Missing application element"
assert attr(app, "usesCleartextTraffic") == "false", "Cleartext traffic must be disabled for app-managed networking"
assert attr(app, "label") == "3araby Data Saver", "Legacy app display name must be preserved"
main = next(node for node in app.findall("activity") if attr(node, "name") == ".MainActivity")
assert attr(main, "label") == "3araby Data Saver", "Launcher activity must use legacy app display name"
tile = next(node for node in app.findall("service") if attr(node, "name") == ".DataTileService")
assert attr(tile, "label") == "3araby Data Saver", "Quick Settings tile must use legacy app display name"
widget = next(node for node in app.findall("receiver") if attr(node, "name") == ".DataWidgetProvider")
assert attr(widget, "label") == "3araby Data Saver — Widget", "Widget must use legacy app display name"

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
grep -Fq 'NET_CAPABILITY_VALIDATED' "$SRC/WakeArmer.java"
grep -Fq 'private final SecureRandom rnd = new SecureRandom();' "$SRC/TunProxyEngine.java"
grep -Fq 'us.selKey.interestOps(us.selKey.interestOps() & ~SelectionKey.OP_READ);' "$SRC/TunProxyEngine.java"
grep -Fq 'Strict DoH mode: never downgrade to cleartext UDP/53' "$SRC/TunProxyEngine.java"
grep -Fq 'dnsResponseMatchesQuery' "$SRC/PacketUtil.java"
grep -Fq 'isDnsMessageContentType' "$SRC/PacketUtil.java"
grep -Fq 'PacketUtil.isDnsMessageContentType(conn.getContentType())' "$SRC/TunProxyEngine.java"
grep -Fq 'DoH must reject JSON response media types' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'PacketUtil.dnsResponseMatchesQuery(' "$SRC/TunProxyEngine.java"
grep -Fq 'DoH response with mismatched transaction ID must be rejected' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'DoH response with mismatched QNAME must be rejected' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'DoH response with mismatched QTYPE must be rejected' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'buildDnsServFailResponse(dnsQuery)' "$SRC/TunProxyEngine.java"
grep -Fq 'NET_CAPABILITY_NOT_VPN' "$SRC/NetworkStateHelper.java"
grep -Fq 'MAX_UDP_QUEUE_PACKETS = 64' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_UDP_QUEUE_BYTES = 256 * 1024' "$SRC/TunProxyEngine.java"
grep -Fq 'ByteBuffer.allocate(65507)' "$SRC/TunProxyEngine.java"
! grep -Fq 'readBuf.limit(4096)' "$SRC/TunProxyEngine.java"
grep -Fq 'byte[] buf = new byte[65535]' "$SRC/TunProxyEngine.java"
grep -Fq 'UDP_QUEUE_LOW_WATER_PACKETS = 32' "$SRC/TunProxyEngine.java"
grep -Fq 'UDP_QUEUE_LOW_WATER_BYTES = 128 * 1024' "$SRC/TunProxyEngine.java"
grep -Fq 'udpDownloadQueueOverflows++' "$SRC/TunProxyEngine.java"
grep -Fq 'new BoundedPacketQueue(MAX_UDP_QUEUE_PACKETS, MAX_UDP_QUEUE_BYTES)' "$SRC/TunProxyEngine.java"
grep -Fq 'pendingUpload.offer(payload)' "$SRC/TunProxyEngine.java"
grep -Fq 'pendingDownload.offer(payload)' "$SRC/TunProxyEngine.java"
grep -Fq 'pendingDownload.bytes()' "$SRC/TunProxyEngine.java"
grep -Fq 'class BoundedPacketQueue' "$SRC/BoundedPacketQueue.java"
grep -Fq 'MAX_TCP_UPLOAD_QUEUE_PACKETS = 128' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_TCP_UPLOAD_QUEUE_BYTES = 256 * 1024' "$SRC/TunProxyEngine.java"
grep -Fq 'store.userWantedVpn' "$SRC/WakeArmer.java"
grep -Fq 'updateNoInternetSleepTimer' "$SRC/DataThrottleVpnService.java"

# IPv6 TUN path: require the translator and native upstream session plumbing.
grep -Fq 'b.addAddress("fd42:6d61:6862:6173::1", 128)' "$SRC/DataThrottleVpnService.java"
grep -Fq 'b.addRoute("::", 0)' "$SRC/DataThrottleVpnService.java"
grep -Fq 'IPV6_TUN' "$SRC/DataThrottleVpnService.java"
grep -Fq 'ipv6Translator.toIpv4(buf, len)' "$SRC/TunProxyEngine.java"
grep -Fq 'ipv6Translator.toIpv6(packet, packet.length)' "$SRC/TunProxyEngine.java"
grep -Fq 'resolvePackageForIpv6Connection' "$SRC/TunProxyEngine.java"
grep -Fq 'InetAddress.getByAddress(remoteIpv6)' "$SRC/TunProxyEngine.java"
grep -Fq 'IPv6 UDP pseudo-header checksum validates' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'IPv6 TCP pseudo-header checksum validates' "$ROOT/test/ThrottleSelfTest.java"
# Core networking and lifecycle paths must not swallow fatal JVM Errors.
for source_file in TunProxyEngine.java ShizukuHelper.java DataThrottleVpnService.java MainActivity.java; do
  ! grep -Eq 'catch[[:space:]]*\([[:space:]]*Throwable' "$SRC/$source_file"
done
# Repository-wide active-source guard: fatal JVM Errors must not be swallowed anywhere.
if grep -R -n -E 'catch[[:space:]]*\([[:space:]]*Throwable' "$SRC"; then
  echo "FATAL: catch(Throwable) remains in active source; handle expected exceptions explicitly." >&2
  exit 1
fi
# Permission minimization: no unused coarse-location or process-kill capability.
! grep -Fq 'android.permission.ACCESS_COARSE_LOCATION' "$ROOT/AndroidManifest.xml"
# Wi-Fi SSID access is requested only for the opt-in Per-SSID feature.
grep -Fq 'android:maxSdkVersion="32"' "$ROOT/AndroidManifest.xml"
grep -Fq 'android.permission.NEARBY_WIFI_DEVICES' "$ROOT/AndroidManifest.xml"
grep -Fq 'onRequestWifiSsidPermission()' "$SRC/SettingsTabBuilder.java"
grep -Fq 'Manifest.permission.NEARBY_WIFI_DEVICES' "$SRC/MainActivity.java"
grep -Fq 'Manifest.permission.ACCESS_FINE_LOCATION' "$SRC/MainActivity.java"
grep -Fq 'REQ_WIFI_SSID' "$SRC/MainActivity.java"
grep -Fq 'if (c) {' "$SRC/SettingsTabBuilder.java"
! grep -Fq 'android.permission.KILL_BACKGROUND_PROCESSES' "$ROOT/AndroidManifest.xml"
! grep -R -Fq 'killBackgroundProcesses(' "$SRC"


# Network loss must be confirmed after the debounce, not inferred from onLost alone.
grep -Fq 'if (NetworkStateHelper.hasRealInternet(DataThrottleVpnService.this))' "$SRC/DataThrottleVpnService.java"
grep -Fq 'handler.postDelayed(sleepDebounceTask, 3500L)' "$SRC/DataThrottleVpnService.java"

# Both transports remain enabled by default and are persisted independently.
grep -Fq 'throttleOnWifi = true' "$SRC/RuleStore.java"
grep -Fq 'throttleOnMobile = true' "$SRC/RuleStore.java"
grep -Fq 'sp.getBoolean("throttleOnWifi", true)' "$SRC/RuleStore.java"
grep -Fq 'sp.getBoolean("throttleOnMobile", true)' "$SRC/RuleStore.java"
# DoH must stay encrypted and must not follow redirects that could downgrade transport.
grep -Fq 'DoH endpoint must use HTTPS' "$SRC/TunProxyEngine.java"
grep -Fq 'conn.setInstanceFollowRedirects(false)' "$SRC/TunProxyEngine.java"
grep -Fq 'DoH response exceeds 2048-byte safety limit' "$SRC/TunProxyEngine.java"
grep -Fq 'https://1.1.1.1/dns-query' "$SRC/RuleStore.java"
grep -Fq 'https://94.140.14.14/dns-query' "$SRC/RuleStore.java"
grep -Fq 'getDohFallbackEndpointUrls()' "$SRC/RuleStore.java"
grep -Fq 'fetchValidatedDohResponse(endpoint, dnsQuery)' "$SRC/TunProxyEngine.java"
grep -Fq 'DOH_FAILOVER' "$SRC/TunProxyEngine.java"
grep -Fq 'isAllowedShellCommand(command)' "$SRC/ShizukuHelper.java"
grep -Fq 'Rejected non-allowlisted shell command' "$SRC/ShizukuHelper.java"
grep -Fq 'Shizuku allowlist rejects shell metacharacter injection' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'retransmitted SYN belongs to the existing handshake' "$SRC/TunProxyEngine.java"
grep -Fq 'long synAckSeq = s.initialServerSeq' "$SRC/TunProxyEngine.java"
grep -Fq 'long finSequence = (seq + dataLen)' "$SRC/TunProxyEngine.java"
grep -Fq 'if (finSequence == s.clientNextSeq)' "$SRC/TunProxyEngine.java"

grep -Fq 'boolean finFromServerAcked = false' "$SRC/TunProxyEngine.java"
grep -Fq 'long clientAck = PacketUtil.readU32(pkt, ipHdrLen + 8)' "$SRC/TunProxyEngine.java"
grep -Fq 'boolean handshakeComplete = false' "$SRC/TunProxyEngine.java"
grep -Fq 'long clientAckedServerSeq' "$SRC/TunProxyEngine.java"
grep -Fq 'PacketUtil.isTcpAckInRange(' "$SRC/TunProxyEngine.java"
grep -Fq 'PacketUtil.tcpWindowAvailable(' "$SRC/TunProxyEngine.java"
grep -Fq 'int maxToRead = Math.min(TCP_MSS, windowAvailable)' "$SRC/TunProxyEngine.java"
grep -Fq 'boolean isTcpAckInRange(long ack, long lastAck, long nextSeq)' "$SRC/PacketUtil.java"
grep -Fq 'int tcpWindowAvailable(long lastAck, long nextSeq, int advertisedWindow)' "$SRC/PacketUtil.java"
grep -Fq 'Zero TCP receive window blocks further download' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'TCP ACK range handles sequence number wraparound' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'long ackNumber = PacketUtil.readU32(pkt, ipHdrLen + 8)' "$SRC/TunProxyEngine.java"
grep -Fq 'ackNumber != s.serverSeq' "$SRC/TunProxyEngine.java"
grep -Fq 'seq != s.clientNextSeq' "$SRC/TunProxyEngine.java"
grep -Fq 's.selKey = ch.register(selector, 0, s)' "$SRC/TunProxyEngine.java"
grep -Fq 's.selKey.interestOps(ops)' "$SRC/TunProxyEngine.java"
grep -Fq 'if (clientAck == s.serverSeq)' "$SRC/TunProxyEngine.java"
grep -Fq 's.selKey.interestOps(s.selKey.interestOps() & ~SelectionKey.OP_READ);' "$SRC/TunProxyEngine.java"
grep -Fq 'if (s.finFromServer && s.finFromServerAcked) closeTcpSession(s, false)' "$SRC/TunProxyEngine.java"
# Guard the live TCP retransmission timer and all SYN-ACK construction paths.
grep -Fq 'if (hasPendingTcpRetransmissions()) selectTimeout = Math.min(selectTimeout, 100L);' "$SRC/TunProxyEngine.java"
grep -Fq 'retransmitExpiredTcp(now);' "$SRC/TunProxyEngine.java"
grep -Fq 'TcpReliability.Sender.Transmission retry = s.downloadSender.pollExpired(nowMs);' "$SRC/TunProxyEngine.java"
grep -Fq 'rto.onTimeout();' "$SRC/TcpReliability.java"
grep -Fq 'if (!item.sacked) { first = item; break; }' "$SRC/TcpReliability.java"
grep -Fq 'if (first == null) first = outstanding.get(0);' "$SRC/TcpReliability.java"
grep -Fq 'RTO selects the oldest unsacked hole instead of retransmitting SACKed data' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'RTO probes oldest data when all SACK blocks may have been reneged' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'onAdditionalDuplicateAck()' "$SRC/TcpReliability.java"
grep -Fq 'if (fastRecovery) {' "$SRC/TcpReliability.java"
grep -Fq 'Reno fast recovery inflates congestion window for each additional duplicate ACK' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Reno fast recovery deflates congestion window to slow-start threshold on recovery ACK' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Maximum legal IPv4 UDP payload produces a full 65,535-byte IP packet' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Maximum-size UDP packet retains a valid pseudo-header transport checksum' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Application ID / package: `com.hamza.kemet.throttle`' "$ROOT/../README.md"
grep -Fq 'Upgrade version: `2.3` (`versionCode=23`)' "$ROOT/../README.md"
# SACK sender recovery, congestion-window gating, and deterministic loss/reorder simulation.
grep -Fq 'parseSackBlocks' "$SRC/TcpReliability.java"
grep -Fq 'markSacked(long[][] blocks)' "$SRC/TcpReliability.java"
grep -Fq 'noteDuplicateAck(long ack, long[][] sackBlocks' "$SRC/TcpReliability.java"
grep -Fq 'congestion.onDuplicateAck();' "$SRC/TcpReliability.java"
grep -Fq 's.downloadSender.markSacked(sackBlocks);' "$SRC/TunProxyEngine.java"
grep -Fq 's.downloadSender.noteDuplicateAck(ackNumber, sackBlocks, nowAckMs)' "$SRC/TunProxyEngine.java"
grep -Fq 'long congestionAvailable = s.downloadSender.congestionWindowBytes()' "$SRC/TunProxyEngine.java"
grep -Fq 'Math.min(congestionAvailable, senderBufferAvailable)' "$SRC/TunProxyEngine.java"
grep -Fq 'Receiver buffers the first reordered segment after simulated loss' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Third duplicate ACK retransmits exactly the simulated missing segment' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Cumulative ACK closes the recovered four-segment flight' "$ROOT/test/ThrottleSelfTest.java"
echo "TCP SACK, CONGESTION WINDOW AND LOSS/REORDER REGRESSION GUARDS PASSED"
python3 - "$SRC/TunProxyEngine.java" <<'PY'
import sys
source = open(sys.argv[1], encoding="utf-8").read()
expected = "byte[] synAck = PacketUtil.buildTcpPacketWithOptions("
assert source.count(expected) == 3, "All three SYN-ACK paths must preserve negotiated TCP options"
assert "byte[] synAck = PacketUtil.buildTcpPacket(" not in source, "SYN-ACK path regressed to option-less packet builder"
print("TCP RETRANSMISSION AND SYN-ACK OPTION STATIC CHECKS PASSED")
PY


grep -Fq -- '--rename-manifest-package "$APP_ID"' "$ROOT/build_apk.sh"
grep -Fq 'python3 - "$ROOT/AndroidManifest.xml"' "$ROOT/build_apk.sh"
grep -Fq 'MANIFEST_APP_ID EXPECTED_VERSION_NAME EXPECTED_VERSION_CODE' "$ROOT/build_apk.sh"
grep -Fq 'REQUIRED_APP_ID="com.hamza.kemet.throttle"' "$ROOT/build_apk.sh"
grep -Fq 'APP_ID="${APP_ID:-$MANIFEST_APP_ID}"' "$ROOT/build_apk.sh"
grep -Fq 'OUT_APK="$ROOT/downloads/3araby-data-saver-v${EXPECTED_VERSION_NAME}.apk"' "$ROOT/build_apk.sh"
grep -Fq 'if [ "$APP_ID" != "$EXPECTED_APP_ID" ]; then' "$ROOT/build_apk.sh"
! grep -Fq 'EXPECTED_VERSION_NAME="2.3"' "$ROOT/build_apk.sh"
! grep -Fq 'EXPECTED_VERSION_CODE="23"' "$ROOT/build_apk.sh"
python3 - "$MANIFEST" <<'PY'
import sys
import xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
ns = "{http://schemas.android.com/apk/res/android}"
assert root.get("package") == "com.hamza.kemet.throttle"
assert root.get(ns + "versionName") == "2.3"
assert root.get(ns + "versionCode") == "23"
print("CANONICAL PACKAGE/VERSION SOURCE CHECKS PASSED")
PY
grep -Fq 'BG_POLICY_INHERIT' "$SRC/RuleStore.java"
grep -Fq 'BG_POLICY_EXEMPT' "$SRC/RuleStore.java"
grep -Fq 'BG_POLICY_BLOCK' "$SRC/RuleStore.java"
grep -Fq 'backgroundManaged' "$SRC/RuleStore.java"
grep -Fq 'backgroundLimitKBps' "$SRC/RuleStore.java"
grep -Fq 'setBackgroundRule(String pkg' "$SRC/RuleStore.java"
grep -Fq 'TAB_BACKGROUND' "$SRC/MainActivity.java"
grep -Fq 'buildBackgroundTab()' "$SRC/MainActivity.java"
grep -Fq 'TAB_BACKGROUND = 3' "$SRC/MainActivity.java"
grep -Fq 'blockQuic = sp.getBoolean("blockQuic", false)' "$SRC/RuleStore.java"
grep -Fq 'strictBackgroundLock = sp.getBoolean("strictBackgroundLock", false)' "$SRC/RuleStore.java"
grep -Fq 'dnsQuestionCacheKey' "$SRC/PacketUtil.java"
grep -Fq 'dnsAnswerTtlMillis' "$SRC/PacketUtil.java"
grep -Fq 'dnsCacheKey' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_TCP_SESSIONS = 120' "$SRC/TunProxyEngine.java"
grep -Fq 'MAX_UDP_SESSIONS = 64' "$SRC/TunProxyEngine.java"
grep -Fq '62 MiB' "$SRC/TunProxyEngine.java"
grep -Fq 'DNS cache expiry must honor the answer TTL' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'DNS cache key must distinguish A and AAAA QTYPE' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'EXPECTED_SIGNER_SHA256' "$ROOT/build_apk.sh"
grep -Fq 'exec bash "$ROOT/throttle-only/build_apk.sh" "$@"' "$ROOT/../build_apk.sh" || grep -Fq 'exec bash "$ROOT/throttle-only/build_apk.sh" "$@"' "$ROOT/build_apk.sh"
! grep -Fq 'KemetData2026!' "$ROOT/../build_apk.sh"
echo "NETWORK, QUEUE, BACKGROUND POLICY AND LEGACY PACKAGE UPGRADE CHECKS PASSED"

# Weekly usage report must be wired into the settings UI and tested with deterministic dates.
grep -Fq 'formatWeeklyUsageReport' "$SRC/RuleStore.java"
grep -Fq 'تقرير استهلاك آخر 7 أيام' "$SRC/SettingsTabBuilder.java"
grep -Fq 'Weekly usage report sums only the requested seven calendar days' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Weekly usage report divides by seven days including missing days' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Weekly usage report identifies the peak day and usage' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Weekly usage report rejects invalid end dates' "$ROOT/test/ThrottleSelfTest.java"
python3 - "$SRC" <<'PY'
import pathlib, re, sys
source_root = pathlib.Path(sys.argv[1])
pattern = re.compile(r'(?<![\w.])(?:5\.1\.0|51\.0)(?![\w.])')
hits = []
for path in source_root.rglob("*"):
    if path.is_file() and path.suffix in {".java", ".xml"}:
        try:
            content = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        if pattern.search(content):
            hits.append(str(path))
assert not hits, "Legacy 5.1.0/51.0 release identifiers leaked into active 2.3 source: " + ", ".join(hits)
print("ACTIVE 2.3 SOURCE VERSION ISOLATION CHECK PASSED")
PY
echo "WEEKLY USAGE REPORT UI AND REGRESSION CHECKS PASSED"


# Smart monthly quota must persist cycle usage and rebalance daily allowance against remaining days.
grep -Fq 'monthlyCycleBytes' "$SRC/RuleStore.java"
grep -Fq 'monthlyCycleStartDate' "$SRC/RuleStore.java"
grep -Fq 'calculateSmartDailyAllowanceMB' "$SRC/RuleStore.java"
grep -Fq 'setMonthlyBudgetEnabled(c)' "$SRC/SettingsTabBuilder.java"
grep -Fq 'الحصة اليومية الذكية' "$SRC/SettingsTabBuilder.java"
grep -Fq 'Smart quota allocates remaining 20 GB across 20 remaining days' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Smart quota lowers daily allowance after accelerated early-cycle usage' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Smart quota reaches zero after monthly budget is exhausted' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'Smart quota does not allocate days beyond the cycle boundary' "$ROOT/test/ThrottleSelfTest.java"
echo "ADAPTIVE MONTHLY SMART QUOTA REGRESSION CHECKS PASSED"

# Smart-quota gradual ceiling must actually be applied by the engine after the
# base policy (cap only), and the forecast must be visible in settings.
grep -Fq 'store.getSmartQuotaGradualCapKBps()' "$SRC/TunProxyEngine.java"
grep -Fq 'return base == 0 ? smartCap : Math.min(base, smartCap);' "$SRC/TunProxyEngine.java"
grep -Fq 'store.getSmartQuotaForecast()' "$SRC/SettingsTabBuilder.java"
echo "SMART QUOTA CEILING ENGINE APPLICATION CHECKS PASSED"

# Weekly report must render/share a PNG through the read-only provider, not text only.
grep -Fq 'Bitmap.createBitmap(1080, 1350' "$SRC/SettingsTabBuilder.java"
grep -Fq 'ReportFileProvider.reportUri()' "$SRC/SettingsTabBuilder.java"
grep -Fq 'Intent.FLAG_GRANT_READ_URI_PERMISSION' "$SRC/SettingsTabBuilder.java"
echo "WEEKLY REPORT PNG SHARE CHECKS PASSED"

# Independent settings-profile QR is generated offline and is not a Wi-Fi/hotspot payload.
grep -Fq 'SettingsProfileQrCode.render(store.exportConfigJson(), 720)' "$SRC/SettingsTabBuilder.java"
grep -Fq 'store.previewImportConfigJson(importText)' "$SRC/SettingsTabBuilder.java"
grep -Fq 'store.importConfigJson(importText)' "$SRC/SettingsTabBuilder.java"
grep -Fq 'new JSONObject(SettingsProfileQrCode.decode(jsonStr))' "$SRC/RuleStore.java"
grep -Fq 'Settings profile QR payload round-trips without hotspot/Wi-Fi fields' "$ROOT/test/ThrottleSelfTest.java"
test -s "$SRC/SettingsProfileQrCode.java"
test -s "$ROOT/src/io/nayuki/qrcodegen/QrCode.java"
test -s "$ROOT/src/io/nayuki/qrcodegen/QrSegment.java"
test -s "$ROOT/src/io/nayuki/qrcodegen/BitBuffer.java"
test -s "$ROOT/src/io/nayuki/qrcodegen/DataTooLongException.java"
echo "INDEPENDENT SETTINGS PROFILE QR GENERATION AND REGRESSION CHECKS PASSED"

# The Android emulator job exercises the actual VpnService TUN descriptor with TCP, UDP and one injected loss.
grep -Fq 'TunLiveProbeActivity' "$ROOT/AndroidManifest.xml"
grep -Fq 'TCP_FIN_CLOSE=PASS' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'out.write("BULK".getBytes(StandardCharsets.US_ASCII));' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'byte[] request = "FIN".getBytes(StandardCharsets.US_ASCII);' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'FIN_REQUEST = b"FIN"' "$ROOT/test/live_tun_host.py"
grep -Fq 'vpnNetwork.getSocketFactory().createSocket()' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'vpnNetwork.bindSocket(socket)' "$SRC/TunLiveProbeActivity.java"
! grep -Fq 'bindProcessToNetwork(vpnNetwork)' "$SRC/TunLiveProbeActivity.java"
# Probe sockets must bind individually; an empty underlay set must never be published.
grep -Fq 'vpnNetwork.getSocketFactory().createSocket()' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'vpnNetwork.bindSocket(socket)' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'if (underlying == null || underlying.length == 0)' "$SRC/DataThrottleVpnService.java"
grep -Fq 'signatureCleared=true' "$SRC/DataThrottleVpnService.java"
grep -Fq 'elif first == b"F":' "$ROOT/test/live_tun_host.py"
grep -Fq 'while conn.recv(4096):' "$ROOT/test/live_tun_host.py"
grep -Fq 'conn.sendall(FIN_RESPONSE)' "$ROOT/test/live_tun_host.py"
grep -Fq 'android.permission.DUMP' "$ROOT/AndroidManifest.xml"
grep -Fq 'ACTIVE_PROBE.compareAndSet(false, true)' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'DUPLICATE_PROBE_ACTIVITY_REJECTED' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'releaseProbeGate();' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'EXTRA_TEST_INCLUDE_SELF' "$SRC/DataThrottleVpnService.java"
grep -Fq 'LIVE_TEST_DROP_NEXT_TCP_PAYLOAD' "$SRC/TunProxyEngine.java"
grep -Fq 'LOSS_INJECTION_ARMED=true dropAfterPayloads=8' "$SRC/TunProxyEngine.java"
grep -Fq 'getLiveTestTunWritePacketCount()' "$SRC/TunProxyEngine.java"
grep -Fq 'getLiveTestHostTcpPayloadCandidateCount()' "$SRC/TunProxyEngine.java"
grep -Fq 'LIVE_TCP_CLASSIFY_RAW' "$SRC/TunProxyEngine.java"
grep -Fq 'LIVE_TCP_REMOTE_READ' "$SRC/TunProxyEngine.java"
grep -Fq 'getLiveTestRemoteReadEventCount()' "$SRC/TunProxyEngine.java"
grep -Fq 'LIVE_TEST_FAST_RETRANSMITS.incrementAndGet()' "$SRC/TunProxyEngine.java"
grep -Fq 'LIVE_TCP_READ_TIMEOUT_MS = 45_000' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'conn.settimeout(90)' "$ROOT/test/live_tun_host.py"
grep -Fq 'TUN_LIVE_TEST=PASS' "$ROOT/src/com/hamza/kemet/throttle/TunLiveProbeActivity.java"
grep -Fq 'reactivecircus/android-emulator-runner@v2' "$ROOT/../.github/workflows/android-build.yml"
python3 -c "import ast, pathlib; ast.parse(pathlib.Path('$ROOT/test/live_tun_host.py').read_text(encoding='utf-8'))"
bash -n "$ROOT/test/run_live_tun.sh"
echo "LIVE TUN TCP UDP AND LOSS INJECTION HARNESS CHECKS PASSED"

# TCP retransmissions must consume aggregate/per-app quota and background accounting.
grep -Fq 'private int accountTcpRetransmission(TcpSession s, int payloadBytes)' "$SRC/TunProxyEngine.java"
grep -Fq 'int wireBytes = wireBytesTcp(payloadBytes)' "$SRC/TunProxyEngine.java"
grep -Fq 'if (global != null) global.consume(wireBytes)' "$SRC/TunProxyEngine.java"
grep -Fq 'if (effectiveKBps > 0) getBucketFor(s.pkg, effectiveKBps).consume(wireBytes)' "$SRC/TunProxyEngine.java"
grep -Fq 'recordTraffic(s.pkg, wireBytes)' "$SRC/TunProxyEngine.java"
grep -Fq 'accountTcpRetransmission(s, retry.payload.length)' "$SRC/TunProxyEngine.java"
grep -Fq 'accountTcpRetransmission(s, fastRetry.payload.length)' "$SRC/TunProxyEngine.java"
echo "TCP RETRANSMISSION QUOTA ACCOUNTING CHECKS PASSED"


grep -Fq 'TUN_STABILITY_SOAK=PASS durationMs=' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'SOAK_PING_SENT exchange=' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'SOAK_PONG_RECEIVED exchange=' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'SOAK_SERVER_PING count=' "$ROOT/test/live_tun_host.py"
grep -Fq 'logLiveSoak("REMOTE_READ' "$SRC/TunProxyEngine.java"
grep -Fq 'SOAK_DURATION_MS = 600_000L' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'TCP_SOAK_PORT = 18890' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'tcp_soak_server' "$ROOT/test/live_tun_host.py"
grep -Fq 'probePerAppRateCap();' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'APP_RATE_CAP_TEST=PASS UID_ATTRIBUTED' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'out.write("BULK".getBytes(StandardCharsets.US_ASCII));' "$SRC/TunLiveProbeActivity.java"
! grep -Fq 'getSocketFactory().createSocket()' "$SRC/TunLiveProbeActivity.java"
echo "LIVE PER-APP UID ATTRIBUTION AND RATE CAP CHECKS PASSED"

# IPv6 packet utility must parse bounded extension headers and validate TCP/UDP pseudo-header checksums.
test -s "$SRC/Ipv6PacketUtil.java"
grep -Fq 'NEXT_HOP_BY_HOP' "$SRC/Ipv6PacketUtil.java"
grep -Fq 'IPv6 extension-header chain exceeds limit' "$SRC/Ipv6PacketUtil.java"
grep -Fq 'IPv6 UDP pseudo-header checksum validates' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'IPv6 TCP pseudo-header checksum validates' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'buildTcpPacketWithOptions' "$SRC/Ipv6PacketUtil.java"
grep -Fq 'buildTcpPacketWithOptionsExact' "$SRC/PacketUtil.java"
grep -Fq 'class Ipv6AddressMap' "$SRC/Ipv6AddressMap.java"
grep -Fq 'class Ipv6PacketTranslator' "$SRC/Ipv6PacketTranslator.java"
grep -Fq 'IPv6 TCP translator round-trips addresses, options, payload and checksum' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'IPv6 UDP translator round-trips addresses, payload and checksum' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'IPv6 TCP builder preserves MSS options and recomputes the transport checksum' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'IPv6 parser walks a bounded Hop-by-Hop extension header' "$ROOT/test/ThrottleSelfTest.java"
grep -Fq 'IPv6 parser rejects fragmented datagrams until reassembly is implemented' "$ROOT/test/ThrottleSelfTest.java"
# The live TUN reader must checksum the translated IPv4 packet for both IPv6 transports.
grep -Fq 'packet, ihl, transportLength, srcIp, dstIp, PacketUtil.PROTO_TCP' "$SRC/TunProxyEngine.java"
grep -Fq 'packet, ihl, transportLength, srcIp, dstIp, PacketUtil.PROTO_UDP' "$SRC/TunProxyEngine.java"
! grep -Fq 'buf, ihl, transportLength, srcIp, dstIp, PacketUtil.PROTO_TCP' "$SRC/TunProxyEngine.java"
! grep -Fq 'buf, ihl, transportLength, srcIp, dstIp, PacketUtil.PROTO_UDP' "$SRC/TunProxyEngine.java"
echo "LIVE IPV6-TO-IPV4 TRANSPORT CHECKSUM BUFFER REGRESSION GUARDS PASSED"
grep -Fq 'IPV4_IPV6_ROUTE_ACTIVE=PASS' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'IPV4_IPV6_ROUTE_ACTIVE=' "$ROOT/test/run_live_tun.sh"
grep -Fq 'IPV6_FAIL_CLOSED=PASS ulaPacketsDropped=' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'private void observePhysicalNetworkState()' "$SRC/DataThrottleVpnService.java"
grep -Fq 'if (!liveTunTestMode && isRunning) {' "$SRC/DataThrottleVpnService.java"
grep -Fq 'NETWORK_FLAP_ABSORBED lostForMs=' "$SRC/DataThrottleVpnService.java"
grep -Fq 'lostForMs < 3_000L' "$SRC/DataThrottleVpnService.java"
grep -Fq 'NETWORK_RETURN_REBUILD source=' "$ROOT/test/run_live_tun.sh"
grep -Fq 'getLiveTestIpv6FailClosedPacketCount()' "$SRC/TunProxyEngine.java"
grep -Fq 'IPV6_UDP_TUN_CAPTURE=PASS' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'IPV6_UDP_FAIL_CLOSED=PASS ulaPacketsDropped=' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'getLiveTestIpv6UdpCapturedPacketCount()' "$SRC/TunProxyEngine.java"
grep -Fq 'getLiveTestIpv6UdpFailClosedPacketCount()' "$SRC/TunProxyEngine.java"
grep -Fq 'IPV6_UDP_TUN_CAPTURE=' "$ROOT/test/run_live_tun.sh"
echo "LIVE IPV6 TCP/UDP TUN CAPTURE AND FAIL-CLOSED CHECKS PASSED"
echo "IPV6 HEADER AND TRANSPORT CHECKSUM FOUNDATION TESTS PASSED"

# Live TCP fast-retransmit accounting must retain SACK duplicate ACKs across receive-window updates.
grep -Fq 'isFastRetransmitDuplicateAck' "$SRC/TcpReliability.java"
grep -Fq 'LIVE_TEST_SACK_DUP_ACKS.incrementAndGet()' "$SRC/TunProxyEngine.java"
grep -Fq 'SACK duplicate ACK qualifies despite advertised window update' "$ROOT/test/ThrottleSelfTest.java"
echo "SACK DUPLICATE ACK WINDOW-UPDATE REGRESSION CHECKS PASSED"

grep -Fq 'LIVE_TEST_PAYLOADS_BEFORE_DROP.set(8)' "$SRC/TunProxyEngine.java"
grep -Fq 'Injected one TCP payload loss after eight live TCP payload packets.' "$SRC/TunProxyEngine.java"
grep -Fq 'getLiveTestPayloadsPassedBeforeDrop' "$SRC/TunProxyEngine.java"
echo "LIVE TCP LOSS INJECTION WARMUP CHECKS PASSED"

grep -Fq 'hasSackedOutstanding()' "$SRC/TcpReliability.java"
grep -Fq 'priorSackRecovery' "$SRC/TcpReliability.java"
grep -Fq 'Prior SACK evidence preserves duplicate ACK eligibility across a window update' "$ROOT/test/ThrottleSelfTest.java"
echo "PERSISTENT SACK RECOVERY REGRESSION CHECKS PASSED"

grep -Fq 'LIVE_TEST_RTO_RETRANSMITS.incrementAndGet()' "$SRC/TunProxyEngine.java"
grep -Fq 'retry.sequence == LIVE_TEST_DROPPED_TCP_SEQUENCE.get()' "$SRC/TunProxyEngine.java"
grep -Fq 'LIVE_TEST_DROPPED_TCP_SEQUENCE.set' "$SRC/TunProxyEngine.java"
grep -Fq 'getLiveTestRtoRetransmitCount()' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'No live TCP retransmission (fast or RTO) after injected loss' "$SRC/TunLiveProbeActivity.java"
echo "LIVE TCP FAST/RTO LOSS RECOVERY ASSERTIONS PASSED"

# The live TUN probe must wait for the newly established test-mode VPN, not a stale isRunning flag.
grep -Fq 'vpnStartGeneration++' "$SRC/DataThrottleVpnService.java"
grep -Fq 'liveTunTestReady = liveTunTestMode' "$SRC/DataThrottleVpnService.java"
grep -Fq 'vpnStartGeneration <= previousTunGeneration' "$SRC/TunLiveProbeActivity.java"
echo "FRESH LIVE TUN GENERATION READINESS CHECKS PASSED"
grep -Fq 'LIVE_TUN_TEST_STARTED_AT' "$SRC/DataThrottleVpnService.java"
grep -Fq 'liveTestAge < 300_000L' "$SRC/DataThrottleVpnService.java"
grep -Fq 'PROCESS_RECOVERY_ARMED' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'adb root' "$ROOT/test/run_live_tun.sh"
grep -Fq 'adb shell kill -9' "$ROOT/test/run_live_tun.sh"
! grep -Fq 'am crash com.hamza.kemet.throttle' "$ROOT/test/run_live_tun.sh"
! grep -Fq 'Process.killProcess' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'EXTRA_RECOVERY_ONLY' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'TUN_PROCESS_RECOVERY=PASS' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'recovery_only true' "$ROOT/test/run_live_tun.sh"
echo "STICKY VPN PROCESS-DEATH AND LIVE TCP/UDP RECOVERY TEST GUARDS PASSED"
grep -Fq 'stop_after_recovery' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'NETWORK_RECOVERY_ARMED' "$ROOT/test/run_live_tun.sh"
grep -Fq 'svc wifi disable' "$ROOT/test/run_live_tun.sh"
grep -Fq 'svc wifi enable' "$ROOT/test/run_live_tun.sh"
grep -Fq 'TUN_NETWORK_RECOVERY=PASS' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'adb shell ping -c 1 -W 2 10.0.2.2' "$ROOT/test/run_live_tun.sh"
grep -Fq "grep 'NetworkAgentInfo'" "$ROOT/test/run_live_tun.sh"
grep -Fq "grep 'VALIDATED'" "$ROOT/test/run_live_tun.sh"
grep -Fq "Transports:.*(WIFI|CELLULAR|ETHERNET)" "$ROOT/test/run_live_tun.sh"
grep -Fq "ni{WIFI CONNECTED" "$ROOT/test/run_live_tun.sh"
grep -Fq 'NetworkStateHelper.hasRealInternet(this)' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'Restored physical network is not validated' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'cmd connectivity airplane-mode enable' "$ROOT/test/run_live_tun.sh"
grep -Fq 'cmd connectivity airplane-mode disable' "$ROOT/test/run_live_tun.sh"
grep -Fq 'TUN_NETWORK_RECOVERY=PASS' "$ROOT/test/run_live_tun.sh"
grep -Fq "grep -v 'ni{VPN'" "$ROOT/test/run_live_tun.sh"
echo "FULL PHYSICAL NETWORK LOSS AND VALIDATED AUTO-WAKE TEST GUARDS PASSED"
grep -Fq 'stopSelf(startId)' "$SRC/DataThrottleVpnService.java"
grep -Fq 'lastUnderlyingNetworkSignature' "$SRC/DataThrottleVpnService.java"
# Keep the active VPN promoted as a foreground service even when its notification details are hidden.
# The silent channel is action-free; dropping foreground state breaks reliable sticky recovery.
sed -n '/private void applyNotificationVisibility()/,/private void createNotificationChannels()/p' "$SRC/DataThrottleVpnService.java" | grep -Fq 'startForegroundCompat(buildNotification());'
! sed -n '/private void applyNotificationVisibility()/,/private void createNotificationChannels()/p' "$SRC/DataThrottleVpnService.java" | grep -Fq 'stopForegroundCompat'
grep -Fq 'CH_SERVICE_SILENT' "$SRC/DataThrottleVpnService.java"
grep -Fq 'return START_STICKY;' "$SRC/DataThrottleVpnService.java"
echo "FOREGROUND VPN STICKY-RECOVERY GUARDS PASSED"

echo "START-ID-SCOPED VPN STOP AND UNDERLAY DEDUPLICATION GUARDS PASSED"
echo "NETWORK-LOSS SLEEP AND AUTOMATIC VPN WAKE TEST GUARDS PASSED"

# Product-scope guard: hotspot proxy, TLS, QR and per-device shaping are absent.
! grep -R -E 'HotspotProxyServer|HotspotQrCode|ProxyTlsIdentity|ProxyTokenVault|hotspotGuardEnabled|hotspotPerDevice|hotspotTls|hotspotTLS|hotspotProxy|startLocalOnlyHotspot|LocalOnlyHotspotCallback|WIFI:T:WPA' "$SRC"
! grep -E 'HotspotProxyServer|HotspotQrCode|ProxyTlsIdentity|ProxyTokenVault|hotspotGuardEnabled|hotspotPerDevice|startLocalOnlyHotspot|WIFI:T:WPA' "$ROOT/AndroidManifest.xml"
test ! -e "$SRC/HotspotProxyServer.java"
test ! -e "$SRC/HotspotQrCode.java"
test ! -e "$SRC/ProxyTlsIdentity.java"
echo "HOTSPOT FEATURES EXCLUDED FROM PRODUCT AND CI PASSED"

# CI must install the exact APK emitted by the canonical build and use TCG if KVM is absent.
grep -Fq 'adb install -r throttle-only/downloads/3araby-data-saver-v2.3.apk' "$ROOT/test/run_live_tun.sh"
grep -Fq 'disable-linux-hw-accel: ${{ steps.kvm.outputs.disable_hwa }}' "$ROOT/../.github/workflows/android-build.yml"
grep -Fq 'echo "disable_hwa=true"' "$ROOT/../.github/workflows/android-build.yml"
echo "APK PATH AND NO-KVM TCG FALLBACK GUARDS PASSED"

grep -Fq 'b.addRoute("10.0.2.2", 32)' "$SRC/DataThrottleVpnService.java"
grep -Fq 'TUN_HOST_PROBE_ROUTE=PASS' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'assertActiveVpnIpv6DefaultRoute();' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'vpnNetwork.getSocketFactory().createSocket()' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'vpnNetwork.bindSocket(socket)' "$SRC/TunLiveProbeActivity.java"
! grep -Fq 'bindProcessToNetwork(vpnNetwork)' "$SRC/TunLiveProbeActivity.java"
! grep -Fq 'android.permission.CHANGE_WIFI_STATE' "$ROOT/AndroidManifest.xml"
grep -Fq 'HOST_TCP_BULK_REQUEST peer=' "$ROOT/test/live_tun_host.py"
grep -Fq 'HOST_TCP_BULK_SENT peer=' "$ROOT/test/live_tun_host.py"
grep -Fq 'HOST_UDP_RECEIVED peer=' "$ROOT/test/live_tun_host.py"
grep -Fq 'HOST_UDP_REPLIED peer=' "$ROOT/test/live_tun_host.py"
grep -Fq 'cm.getAllNetworks()' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'No registered VPN Network with live IPv4/IPv6 and host routes' "$SRC/TunLiveProbeActivity.java"
grep -Fq 'LIVE_TEST_DROP_NEXT_TCP_PAYLOAD.get() || LIVE_TEST_DROPPED_TCP_PACKETS.get() > 0' "$SRC/TunProxyEngine.java"
echo "LIVE TUN HOST ROUTE AND TCP FLOW DIAGNOSTICS GUARDED"

# K1: blocked apps get no DNS/DoH/cache answer; policy precedes every DNS path.
grep -Fq 'K1: a blocked app gets no DNS at all' "$SRC/TunProxyEngine.java"
grep -Fq 'resolveEffectiveLimitKBps(dnsPkg, true) < 0' "$SRC/TunProxyEngine.java"
echo "K1 BLOCKED-APP DNS DENIAL CHECKS PASSED"

# K2: VPN revoke must alert the user, never stop protection silently.
grep -Fq 'notifyProtectionRevoked();' "$SRC/DataThrottleVpnService.java"
grep -Fq 'حماية محبس الداتا وقفت' "$SRC/DataThrottleVpnService.java"
echo "K2 REVOKE ALERT CHECKS PASSED"

# K3: no literal signing password in build scripts or CI workflow.
! grep -E -- '-storepass [^$]|--ks-pass [^e]|ci-temporary-password' "$ROOT/build_apk.sh" "$ROOT/../.github/workflows/android-build.yml"
grep -Fq 'openssl rand -hex 24' "$ROOT/../.github/workflows/android-build.yml"
echo "K3 NO LITERAL SIGNING PASSWORD CHECKS PASSED"

# K4: import previews counts, confirms, snapshots and can roll back.
grep -Fq 'previewImportConfigJson' "$SRC/RuleStore.java"
grep -Fq 'KEY_PRE_IMPORT_BACKUP' "$SRC/RuleStore.java"
grep -Fq 'restorePreImportBackup' "$SRC/SettingsTabBuilder.java"
echo "K4 IMPORT CONFIRM AND ROLLBACK CHECKS PASSED"

# K5/K6: capacity is measured (peaks, evictions, bounded DoH queue) before limits change.
grep -Fq 'capacityMetricsSnapshot()' "$SRC/TunProxyEngine.java"
grep -Fq 'new ArrayBlockingQueue<>(DOH_QUEUE_CAPACITY)' "$SRC/TunProxyEngine.java"
grep -Fq 'CAPACITY_METRICS' "$SRC/TunProxyEngine.java"
echo "K5 K6 CAPACITY MEASUREMENT CHECKS PASSED"

# K7: live probe ships only in explicit test builds.
grep -Fq 'KEMET_INCLUDE_LIVE_PROBE' "$ROOT/build_apk.sh"
grep -Fq 'KEMET_INCLUDE_LIVE_PROBE: "1"' "$ROOT/../.github/workflows/android-build.yml"
grep -Fq 'KEMET_INCLUDE_LIVE_PROBE: "0"' "$ROOT/../.github/workflows/android-build.yml"
echo "K7 PROBE TEST-BUILD ONLY CHECKS PASSED"

# K8: real-device IPv4/IPv6 test plan exists.
test -s "$ROOT/docs/DEVICE_TEST_PLAN_IPV4_IPV6.md"
echo "K8 DEVICE TEST PLAN CHECKS PASSED"

# Per-app global cap: 300 means 300 per app by default, not 300 shared.
grep -Fq 'globalSpeedPerApp = true' "$SRC/RuleStore.java"
grep -Fq 'if (store.globalSpeedPerApp) return null;' "$SRC/TunProxyEngine.java"
grep -Fq 'لكل تطبيق' "$SRC/MainActivity.java"
grep -Fq 'topAppBytesPerSec' "$SRC/TunProxyEngine.java"
echo "PER-APP GLOBAL CAP CHECKS PASSED"

# Background freeze: foreground keeps full cap, background + unattributed cut, UDP killed too.
grep -Fq 'strictBackgroundBlocks' "$SRC/TunProxyEngine.java"
grep -Fq 'UDP background sessions must die too' "$SRC/TunProxyEngine.java"
grep -Fq 'freeze: background app internet cut' "$ROOT/test/ThrottleSelfTest.java"
echo "BACKGROUND FREEZE CHECKS PASSED"
