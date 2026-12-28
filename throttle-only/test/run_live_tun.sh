#!/usr/bin/env bash
set -euo pipefail
set -x

adb wait-for-device
timeout 300 bash -c 'until adb shell service check package | grep -q found; do sleep 2; done'
timeout 300 bash -c 'until adb shell service check activity | grep -q found; do sleep 2; done'
echo "=== Hosted runner IPv6 interfaces and routes ==="
ip -6 addr show || true
ip -6 route show || true
echo "=== Android emulator IPv6 interfaces and routes ==="
adb shell ip -6 addr show || true
adb shell ip -6 route show || true
adb install -r throttle-only/downloads/mahbas-eldata-v2.3.apk
adb shell appops set com.hamza.kemet.throttle ACTIVATE_VPN allow
adb logcat -c
adb shell am start -n com.hamza.kemet.throttle/.TunLiveProbeActivity
echo 'LIVE_TUN_ACTIVITY_STARTED; waiting for probe result'

for attempt in $(seq 1 60); do
  if adb logcat -d -s TUN_LIVE_TEST:I | grep -F 'TUN_LIVE_TEST=' >/dev/null; then
    break
  fi
  sleep 2
done

RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TUN_LIVE_TEST=' | tail -n 1 || true)"
if [ -z "$RESULT" ]; then
  echo "No TUN_LIVE_TEST result was emitted by the probe activity."
  adb devices -l || true
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  adb shell dumpsys connectivity || true
  exit 1
fi

TLS_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TLS_PIN_TEST=' | tail -n 1 || true)"
printf '%s\n' "$RESULT"
printf '%s\n' "$TLS_RESULT"
if ! echo "$TLS_RESULT" | grep -Fq 'TLS_PIN_TEST=PASS ACCEPT_MATCHING_PIN REJECT_MISMATCHED_PIN'; then
  echo "Pinned TLS acceptance/rejection probe failed."
  adb logcat -d -v threadtime -t 3000 || true
  exit 1
fi
if ! echo "$RESULT" | grep -Fq 'TUN_LIVE_TEST=PASS'; then
  echo "The live TUN probe reported failure; preserving diagnostic state."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  adb shell dumpsys connectivity || true
  exit 1
fi
