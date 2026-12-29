#!/usr/bin/env bash
set -euo pipefail
set -x

# Surface ONE summary annotation on failure. GitHub caps error annotations
# at 10 per step and keeps the first ones, so many small annotations lose
# the tail that identifies the failing stage; a single multiline summary
# (stage + last probe lines + host tail) always survives.
CURRENT_STAGE="init"
emit_probe_annotations() {
  local rc=$?
  if [ "$rc" -ne 0 ]; then
    local summary="run_live_tun.sh failed rc=$rc stage=$CURRENT_STAGE"
    local probe_lines host_lines
    probe_lines="$(adb logcat -d -s TUN_LIVE_TEST:I 2>/dev/null | grep -E 'TUN_|PROCESS|NETWORK|VPN_|SOAK|RECOVERY|FAIL|ARMED|READY|PASS|FLAP' | grep -vE '^[0-9-]+ [0-9:.]+ +[0-9]+ +[0-9]+ E ' | tail -n 25 || true)"
    host_lines=""
    if [ -n "${RUNNER_TEMP:-}" ] && [ -f "$RUNNER_TEMP/live-tun-host.log" ]; then
      host_lines="$(tail -n 8 "$RUNNER_TEMP/live-tun-host.log" || true)"
    fi
    summary="${summary}%0A--- probe tail ---%0A${probe_lines}%0A--- host tail ---%0A${host_lines}"
    summary="${summary//%/%25}"
    summary="${summary//%250A/%0A}"
    summary="${summary//$'\n'/%0A}"
    echo "::error::${summary}"
  fi
  return "$rc"
}
trap emit_probe_annotations EXIT

wait_for_adb_online() {
  for attempt in $(seq 1 180); do
    local state boot
    state="$(adb get-state 2>/dev/null || true)"
    if [ "$state" = "device" ]; then
      boot="$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
      if [ "$boot" = "1" ]; then return 0; fi
    fi
    sleep 2
  done
  echo "Timed out waiting for an online, fully booted Android emulator."
  adb devices -l || true
  return 1
}
CURRENT_STAGE="script_start"; echo "::notice::STAGE script_start $(date -u +%H:%M:%S)"
wait_for_adb_online
CURRENT_STAGE="adb_online"; echo "::notice::STAGE adb_online $(date -u +%H:%M:%S)"
ROOT_OUTPUT=""
for attempt in $(seq 1 60); do
  if [ "$(adb get-state 2>/dev/null || true)" = "device" ]; then
    ROOT_OUTPUT="$(adb root 2>&1 || true)"
    if echo "$ROOT_OUTPUT" | grep -Eiq 'restarting adbd as root|already running as root'; then break; fi
  fi
  sleep 2
done
echo "$ROOT_OUTPUT"
if ! echo "$ROOT_OUTPUT" | grep -Eiq 'restarting adbd as root|already running as root'; then
  echo "The emulator must allow adb root for a real process-death test."
  adb devices -l || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
wait_for_adb_online
timeout 300 bash -c 'until adb shell service check package | grep -q found; do sleep 2; done'
timeout 300 bash -c 'until adb shell service check activity | grep -q found; do sleep 2; done'
# Do not start the live TUN probe until the emulator can reach the host-side TCP endpoint.
adb shell svc wifi enable || true
timeout 180 bash -c 'until adb shell ping -c 1 -W 2 10.0.2.2 >/dev/null 2>&1; do sleep 2; done'
echo "=== Hosted runner IPv6 interfaces and routes ==="
ip -6 addr show || true
ip -6 route show || true
echo "=== Android emulator IPv6 interfaces and routes ==="
adb shell ip -6 addr show || true
adb shell ip -6 route show || true
CURRENT_STAGE="installing"; echo "::notice::STAGE installing $(date -u +%H:%M:%S)"
adb install -r throttle-only/downloads/3araby-data-saver-v2.3.apk
CURRENT_STAGE="installed"; echo "::notice::STAGE installed $(date -u +%H:%M:%S)"
adb shell appops set com.hamza.kemet.throttle ACTIVATE_VPN allow
adb logcat -c
adb shell am start -n com.hamza.kemet.throttle/.TunLiveProbeActivity
CURRENT_STAGE="activity_started"; echo "::notice::STAGE activity_started $(date -u +%H:%M:%S)"

for attempt in $(seq 1 60); do
  if adb logcat -d -s TUN_LIVE_TEST:I | grep -F 'TUN_LIVE_TEST=' >/dev/null; then
    break
  fi
  sleep 2
done

RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TUN_LIVE_TEST=' | tail -n 1 || true)"
CURRENT_STAGE="wait_done"; echo "::notice::STAGE wait_done $(date -u +%H:%M:%S) result=[${RESULT}]"
TCP_FIN_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TCP_FIN_CLOSE=' | tail -n 1 || true)"
LOSS_ARM_COUNT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep -c 'LOSS_INJECTION_ARMED=true' || true)"
CURRENT_STAGE="loss_arm_count"; echo "::notice::STAGE loss_arm_count=$LOSS_ARM_COUNT $(date -u +%H:%M:%S)"
if [ "$LOSS_ARM_COUNT" -ne 1 ]; then
  echo "Expected exactly one live TUN loss-injection arm event; observed $LOSS_ARM_COUNT."
  adb logcat -d -v threadtime -t 3000 || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if [ -z "$RESULT" ]; then
  echo "No TUN_LIVE_TEST result was emitted by the probe activity."
  adb devices -l || true
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  adb shell dumpsys connectivity || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi

APP_RATE_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'APP_RATE_CAP_TEST=' | tail -n 1 || true)"
IPV4_IPV6_ROUTE_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'IPV4_IPV6_ROUTE_ACTIVE=' | tail -n 1 || true)"
IPV6_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'IPV6_TUN_CAPTURE=' | tail -n 1 || true)"
IPV6_FAIL_CLOSED_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'IPV6_FAIL_CLOSED=' | tail -n 1 || true)"
IPV6_UDP_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'IPV6_UDP_TUN_CAPTURE=' | tail -n 1 || true)"
IPV6_UDP_FAIL_CLOSED_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'IPV6_UDP_FAIL_CLOSED=' | tail -n 1 || true)"
V6_ROUTES="$(adb shell ip -6 route show table all | tr -d '\r' || true)"
printf '%s\n' "$RESULT"
printf '%s\n' "$TCP_FIN_RESULT"
printf '%s\n' "$APP_RATE_RESULT"
printf '%s\n' "$IPV4_IPV6_ROUTE_RESULT"
printf '%s\n' "$IPV6_RESULT"
printf '%s\n' "$IPV6_FAIL_CLOSED_RESULT"
printf '%s\n' "$IPV6_UDP_RESULT"
printf '%s\n' "$IPV6_UDP_FAIL_CLOSED_RESULT"
printf 'IPv6 kernel routes (diagnostic): %s\n' "$V6_ROUTES"
if ! echo "$TCP_FIN_RESULT" | grep -Fq 'TCP_FIN_CLOSE=PASS'; then
  echo "The live TCP peer did not observe the client's FIN and complete the half-close handshake."
  adb logcat -d -v threadtime -t 3000 || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$IPV4_IPV6_ROUTE_RESULT" | grep -Fq 'IPV4_IPV6_ROUTE_ACTIVE=PASS'; then
  echo "Both IPv4 and IPv6 default routes were not confirmed on the active VPN TUN."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys connectivity || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$IPV6_RESULT" | grep -Fq 'IPV6_TUN_CAPTURE=PASS'; then
  echo "Global IPv6 TCP was not observed entering the TUN translator."
  echo "=== Probe diagnostics ==="
  adb logcat -d -s TUN_LIVE_TEST:I || true
  adb shell dumpsys vpn || true
  adb shell dumpsys connectivity || true
  adb shell ip -6 route show table all || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$IPV6_FAIL_CLOSED_RESULT" | grep -Fq 'IPV6_FAIL_CLOSED=PASS ulaPacketsDropped='; then
  echo "Non-global IPv6 traffic was not observed and rejected inside the live TUN."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$IPV6_UDP_RESULT" | grep -Fq 'IPV6_UDP_TUN_CAPTURE=PASS'; then
  echo "Global IPv6 UDP datagram was not observed entering the live TUN translator."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$IPV6_UDP_FAIL_CLOSED_RESULT" | grep -Fq 'IPV6_UDP_FAIL_CLOSED=PASS ulaPacketsDropped='; then
  echo "Non-global IPv6 UDP traffic was not observed and rejected inside the live TUN."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$APP_RATE_RESULT" | grep -Fq 'APP_RATE_CAP_TEST=PASS UID_ATTRIBUTED'; then
  echo "Per-app UID attribution and live TCP speed-cap probe failed."
  adb logcat -d -v threadtime -t 3000 || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$RESULT" | grep -Fq 'TUN_LIVE_TEST=PASS'; then
  echo "The live TUN probe reported failure; preserving diagnostic state."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  adb shell dumpsys connectivity || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi

# Wait until the app reports that the initial live probe passed and the sticky service is still running.
for attempt in $(seq 1 30); do
  LIVE_LOG="$(adb logcat -d -s TUN_LIVE_TEST:I)"
  if echo "$LIVE_LOG" | grep -Fq 'PROCESS_RECOVERY_ARMED'; then break; fi
  sleep 2
done
LIVE_LOG="$(adb logcat -d -s TUN_LIVE_TEST:I)"
ARM_LINE="$(echo "$LIVE_LOG" | grep -n 'PROCESS_RECOVERY_ARMED' | tail -n 1 | cut -d: -f1 || true)"
if [ -z "$ARM_LINE" ]; then
  echo "The live probe did not reach the deliberate app-process death checkpoint."
  adb logcat -d -v threadtime -t 3000 || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
CURRENT_STAGE="process_kill"; echo "::notice::STAGE process_kill $(date -u +%H:%M:%S)"
# Kill the actual app/service process as root; Android must restart its START_STICKY VPN service.
APP_PIDS="$(adb shell pidof com.hamza.kemet.throttle | tr -d '\r')"
if [ -z "$APP_PIDS" ]; then
  echo "Cannot find the VPN app process for the process-death test."
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
adb shell kill -9 $APP_PIDS

# A fresh VPN_TUN_READY must appear after the external process crash.
for attempt in $(seq 1 60); do
  LIVE_LOG="$(adb logcat -d -s TUN_LIVE_TEST:I)"
  ARM_LINE="$(echo "$LIVE_LOG" | grep -n 'PROCESS_RECOVERY_ARMED' | tail -n 1 | cut -d: -f1 || true)"
  if [ -n "$ARM_LINE" ]; then
    AFTER_ARM="$(echo "$LIVE_LOG" | tail -n +"$((ARM_LINE + 1))")"
    if echo "$AFTER_ARM" | grep -Fq 'VPN_TUN_READY'; then break; fi
  fi
  sleep 2
done
LIVE_LOG="$(adb logcat -d -s TUN_LIVE_TEST:I)"
ARM_LINE="$(echo "$LIVE_LOG" | grep -n 'PROCESS_RECOVERY_ARMED' | tail -n 1 | cut -d: -f1 || true)"
AFTER_ARM=""
if [ -n "$ARM_LINE" ]; then
  AFTER_ARM="$(echo "$LIVE_LOG" | tail -n +"$((ARM_LINE + 1))")"
fi
if ! echo "$AFTER_ARM" | grep -Fq 'VPN_TUN_READY'; then
  echo "Android did not restart the sticky VPN service with a fresh TUN after process death."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys activity services com.hamza.kemet.throttle || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi

CURRENT_STAGE="recovery_probe"; echo "::notice::STAGE recovery_probe $(date -u +%H:%M:%S)"
adb shell am start -n com.hamza.kemet.throttle/.TunLiveProbeActivity --ez recovery_only true
for attempt in $(seq 1 30); do
  RECOVERY_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TUN_PROCESS_RECOVERY=' | tail -n 1 || true)"
  if [ -n "$RECOVERY_RESULT" ]; then break; fi
  sleep 2
done
echo "$RECOVERY_RESULT"
if ! echo "$RECOVERY_RESULT" | grep -Fq 'TUN_PROCESS_RECOVERY=PASS'; then
  echo "Live TCP/UDP did not recover after Android restarted the VPN process."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi

CURRENT_STAGE="network_loss"; echo "::notice::STAGE network_loss $(date -u +%H:%M:%S)"
# Exercise the real connectivity-loss sleep and auto-wake path with Wi-Fi and mobile data both off.
adb shell log -p i -t TUN_LIVE_TEST NETWORK_RECOVERY_ARMED
# Force loss of every physical transport; disabling Wi-Fi alone leaves emulator cellular active.
adb shell cmd connectivity airplane-mode enable || true
adb shell settings put global airplane_mode_on 1
adb shell am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null || true
adb shell svc wifi disable || true
adb shell svc data disable || true
sleep 6
REAL_NETWORKS="$(adb shell dumpsys connectivity | grep 'NetworkAgentInfo' | grep -E 'Transports:.*(WIFI|CELLULAR|ETHERNET)' | grep -v 'ni{VPN' | grep 'VALIDATED' || true)"
if [ -n "$REAL_NETWORKS" ]; then
  echo "Physical validated network remained active during the forced outage:"
  echo "$REAL_NETWORKS"
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
adb shell cmd connectivity airplane-mode disable || true
adb shell settings put global airplane_mode_on 0
adb shell am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false >/dev/null || true
adb shell svc wifi enable || true
adb shell svc data enable || true
# Wait for a validated non-VPN physical network before expecting the auto-wake receiver to run.
for attempt in $(seq 1 60); do
  RESTORED_WIFI="$(adb shell dumpsys connectivity | grep 'NetworkAgentInfo' | grep 'ni{WIFI CONNECTED' | grep 'VALIDATED' || true)"
  if [ -n "$RESTORED_WIFI" ]; then break; fi
  sleep 2
done
if [ -z "$RESTORED_WIFI" ]; then
  echo "No validated Wi-Fi network returned after airplane mode was disabled."
  adb shell dumpsys connectivity || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
for attempt in $(seq 1 60); do
  NETWORK_LOG="$(adb logcat -d -s TUN_LIVE_TEST:I)"
  ARM_LINE="$(echo "$NETWORK_LOG" | grep -n 'NETWORK_RECOVERY_ARMED' | tail -n 1 | cut -d: -f1 || true)"
  if [ -n "$ARM_LINE" ]; then
    AFTER_NETWORK_LOSS="$(echo "$NETWORK_LOG" | tail -n +"$((ARM_LINE + 1))")"
    if echo "$AFTER_NETWORK_LOSS" | grep -Fq 'VPN_TUN_READY'; then break; fi
  fi
  sleep 2
done
NETWORK_LOG="$(adb logcat -d -s TUN_LIVE_TEST:I)"
ARM_LINE="$(echo "$NETWORK_LOG" | grep -n 'NETWORK_RECOVERY_ARMED' | tail -n 1 | cut -d: -f1 || true)"
AFTER_NETWORK_LOSS=""
if [ -n "$ARM_LINE" ]; then
  AFTER_NETWORK_LOSS="$(echo "$NETWORK_LOG" | tail -n +"$((ARM_LINE + 1))")"
fi
if ! echo "$AFTER_NETWORK_LOSS" | grep -Fq 'VPN_TUN_READY'; then
  echo "VPN did not automatically re-establish the TUN after Wi-Fi/data loss and restoration."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys connectivity || true
  adb shell dumpsys jobscheduler || true
  adb shell svc data enable || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
if ! echo "$AFTER_NETWORK_LOSS" | grep -Fq 'NETWORK_RETURN_REBUILD source='; then
  echo "The VPN TUN became ready without the validated physical-network return rebuild callback."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys connectivity || true
  adb shell svc data enable || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi

CURRENT_STAGE="network_recovery_probe"; echo "::notice::STAGE network_recovery_probe $(date -u +%H:%M:%S)"
adb shell am start -n com.hamza.kemet.throttle/.TunLiveProbeActivity --ez recovery_only true --ez stop_after_recovery true
for attempt in $(seq 1 30); do
  NETWORK_RECOVERY_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TUN_NETWORK_RECOVERY=' | tail -n 1 || true)"
  if [ -n "$NETWORK_RECOVERY_RESULT" ]; then break; fi
  sleep 2
done
echo "$NETWORK_RECOVERY_RESULT"
if ! echo "$NETWORK_RECOVERY_RESULT" | grep -Fq 'TUN_NETWORK_RECOVERY=PASS'; then
  echo "Live TCP/UDP did not recover after network loss and automatic VPN wake."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  adb shell svc data enable || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi

CURRENT_STAGE="soak_start"; echo "::notice::STAGE soak_start $(date -u +%H:%M:%S)"
# Keep one TCP connection open through the actual TUN for a ten-minute endurance soak.
adb shell am start -n com.hamza.kemet.throttle/.TunLiveProbeActivity --ez soak_only true
for attempt in $(seq 1 390); do
  SOAK_RESULT="$(adb logcat -d -s TUN_LIVE_TEST:I | grep 'TUN_STABILITY_SOAK=' | tail -n 1 || true)"
  if [ -n "$SOAK_RESULT" ]; then break; fi
  sleep 2
done
echo "$SOAK_RESULT"
if ! echo "$SOAK_RESULT" | grep -Fq 'TUN_STABILITY_SOAK=PASS durationMs='; then
  echo "Persistent TCP session did not survive the ten-minute VPN/TUN stability soak."
  adb logcat -d -v threadtime -t 3000 || true
  adb shell dumpsys vpn || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  adb shell svc data enable || true
  cat "$RUNNER_TEMP/live-tun-host.log" || true
  exit 1
fi
adb shell svc data enable || true
