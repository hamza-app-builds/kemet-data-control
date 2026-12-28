# 3araby Data Saver 2.3 — Release Readiness

This branch is a hardening and validation branch. It is **not yet certified as production-ready**.

## Completed in this branch

- Removed the widget's exported custom toggle action and routed toggles through a non-exported receiver.
- Replaced the legacy PIN hash with versioned PBKDF2 hashes, random salts, legacy-hash migration, and escalating temporary lockouts.
- Removed signing credentials from the build script; release signing now requires an externally provisioned keystore and environment variables.
- Corrected large-read token-bucket pacing.
- Added bounded UDP queues and per-app/global upload and download pacing.
- Removed foreground-app fallback for unidentified TCP/UDP sockets. Shared UIDs are treated as unknown rather than attributed to an arbitrary package.
- Added a JVM regression-test step to the APK build script and a GitHub Actions workflow for build, tests, signature verification, and a short-lived CI-only test APK.

## Known release blockers / limitations

1. **Global IPv6 TCP/UDP is routed through the packet engine, with explicit boundaries.** The VPN routes `::/0` into TUN, validates extension headers/checksums, and forwards only supported global-unicast TCP/UDP through the same policy/quota state machines. ULA, link-local, multicast, ICMPv6, fragments, reserved/special-use ranges, and unsupported protocols fail closed inside TUN. CI verified the active `::/0` route and a real IPv6 TCP packet entering the translator; real-device dual-stack and IPv6-only carrier leak tests remain mandatory.
2. **The userspace TCP implementation is not yet certified as a complete TCP stack.** The active engine contains SACK tracking, duplicate-ACK fast retransmit, RTO recovery, congestion/window handling, and bounded reassembly; current JVM tests simulate loss/reordering. Live TCP/UDP traffic through an Android VpnService TUN descriptor, a 256 KiB TCP transfer, injected packet loss with retransmission, VPN process-death recovery, and physical-network loss/return recovery now pass on the CI Android emulator. OEM-specific and device-level half-close/reset testing remains a release gate.
3. **Per-app attribution is limited by Android.** Reliable connection-owner UID lookup is available only on Android 10+; shared UIDs remain ambiguous. On Android 7–9 and shared-UID connections, per-app rules, per-app quotas, and background-app identification cannot be guaranteed.
6. **Release signing must use the original app signing key.** Never use the temporary CI key for customer releases. Keep the original keystore private and outside the repository. If its password was exposed, rotate the password while preserving the same keypair.
7. **CI build success is not runtime certification.** A green GitHub Actions run proves compilation, JVM regression checks, APK packaging, and CI signature verification only. Installation/upgrade with the original release key and real-device network exercise remain separate release gates.

## Required release validation

- GitHub Actions: successful compile, JVM regression tests, APK packaging, and signature verification.
- Install/upgrade test using the original release signing key and existing package ID com.hamza.kemet.throttle.
- Android 7, 8, 9, 10, 12, 13, 14, and current OEM builds where available.
- Long-running TCP downloads/uploads, loss/reordering, multiple simultaneous connections, UDP/QUIC, DNS A/AAAA, DoH fallback, quota transitions, and screen-off/background transitions.
- Confirm no traffic bypasses the VPN and no unknown connection is charged to an unrelated package.


## Product scope decision

- Hotspot sharing/proxy functionality, hotspot TLS transport, QR-to-hotspot, and per-device hotspot caps are intentionally excluded from the product. They are not release or CI acceptance items.


## Exact CI evidence recorded on 2026-12-28

Commit `baf45cf7356b96d5455829ecb1e6770b9b93f7c5` completed GitHub Actions [run #444](https://github.com/hamza-app-builds/kemet-data-control/actions/runs/52319206842) successfully. The run log (not merely the job conclusion) contains these live-emulator results:

- `TUN_LIVE_TEST=PASS TCP_BYTES=262144 UDP_BYTES=17 DROPPED_TCP=1 FAST_RETRANSMITS=1 RTO_RETRANSMITS=0`.
- `APP_RATE_CAP_TEST=PASS UID_ATTRIBUTED` for 262,144 bytes at a configured 100 KB/s cap (measured 95.7 KB/s).
- `TUN_PROCESS_RECOVERY=PASS TCP_BYTES=262144 UDP_BYTES=17 GENERATION=1` after terminating the app process and allowing the sticky VPN service to recover.
- Physical transport outage/return triggered `NETWORK_RETURN_REBUILD`, followed by `TUN_NETWORK_RECOVERY=PASS TCP_BYTES=262144 UDP_BYTES=17 GENERATION=2`.
- `TUN_STABILITY_SOAK=PASS durationMs=601597 exchanges=60 generation=3` for a persistent TCP flow over ten minutes.
- IPv6 route/capture and ULA fail-closed results are detailed in [IPv6 support status](docs/IPV6_SUPPORT.md); the public IPv6 upstream was unavailable, so global IPv6 Internet reachability and physical-device leak tests are still open.

These results close the named emulator scenarios only; they do not certify a complete userspace TCP stack, OEM behavior, or physical-device release readiness. The run used a temporary CI-only signing key because the original upgrade signer was not provisioned; its APK artifact is not an installable in-place update. Hotspot/proxy/TLS/QR-to-hotspot/per-device shaping remain excluded product scope, and the static source/manifest guard is required to keep those paths absent.


## Additional IPv6 UDP acceptance work

The next live emulator acceptance sends a global-unicast IPv6 UDP datagram and a ULA IPv6 UDP datagram through the app's default VPN route. It requires the global datagram to be observed after translation in the real TUN reader and the ULA datagram to be observed as dropped before upstream socket creation. These assertions are deliberately distinct from remote IPv6 Internet reachability; a successful run cannot close the physical dual-stack/IPv6-only no-leak release gate.


## Foreground-service recovery invariant

A running VPN remains promoted as a foreground service for the lifetime of its active TUN. Disabling persistent notification details switches to the silent, action-free notification channel; it must not call `stopForeground()` while VPN traffic is active. Android's `START_STICKY` restart behavior is not reliable after the service is demoted to a background service. CI now guards this invariant and repeats the process-death recovery test.


## Loss-injection diagnostics

The live loss test now records whether the armed engine actually writes packets to TUN, sees IPv4/TCP packets, and classifies payloads for the dedicated host flow. A failed run retains these counters so a missing drop can be distinguished from a bypassed test socket or a host-flow classifier mismatch. The one-packet drop and retransmission assertions remain mandatory.


## Verified live acceptance run #446

On commit `d4b100ac711044fa9ba85861d28a37af295b33df`, GitHub Actions [run #446](https://github.com/hamza-app-builds/kemet-data-control/actions/runs/52323043366) completed successfully. The live emulator log proves:

- `TUN_LIVE_TEST=PASS TCP_BYTES=262144 UDP_BYTES=17 DROPPED_TCP=1 FAST_RETRANSMITS=0 RTO_RETRANSMITS=1`.
- `APP_RATE_CAP_TEST=PASS UID_ATTRIBUTED bytes=262144 limitKBps=100 measuredKBps=89.5`.
- IPv6 TCP/UDP capture and ULA TCP/UDP fail-closed checks passed; see [IPv6 support status](docs/IPV6_SUPPORT.md).
- `TUN_PROCESS_RECOVERY=PASS TCP_BYTES=262144 UDP_BYTES=17 GENERATION=1` after process death.
- `TUN_NETWORK_RECOVERY=PASS TCP_BYTES=262144 UDP_BYTES=17 GENERATION=2` after underlying network loss and return.
- `TUN_STABILITY_SOAK=PASS durationMs=601650 exchanges=60 generation=3`.

Run #447 on the later foreground-notification commit failed earlier in the loss-injection phase (`DROPPED_TCP=0`), before process/IPv6 recovery checks. The packet-path counters added in commit `1f895db` retain evidence needed to distinguish a missing TUN write from a host-flow classifier mismatch. No test was removed or relaxed. These emulator results still do not prove global IPv6 Internet reachability or physical-device no-leak behavior.


## Single-owner live-probe execution

Run #448 showed two concurrent live probe activity instances arming the same loss injection 11 ms apart, creating two simultaneous TCP flows and aborting one socket. `TunLiveProbeActivity` now uses a process-wide atomic single-owner gate for live, recovery, and soak activities. CI also requires exactly one `LOSS_INJECTION_ARMED` event per initial probe; duplicate activity launches are rejected rather than racing counters or sockets.


## TCP bulk-loss and FIN acceptance separation

The bulk TCP loss/retransmission endpoint now begins its 256 KiB response after receiving the exact probe request, rather than waiting for client EOF. A separate live TCP FIN endpoint (`18891`) waits for the client's FIN before returning `FIN_OK`; the Android probe requires the acknowledgement and server EOF. This keeps the bulk loss test deterministic without removing or bypassing half-close coverage.


## Live probe socket routing

The emulator's live probe now verifies the active VPN IPv4/IPv6 default routes and then uses the app's process-default TCP/UDP sockets. This matches the actual user traffic path when the app is explicitly included in the VPN allowlist, and avoids binding probe sockets to a cached `Network` socket factory. The active TUN packet counters and retransmission assertions remain the acceptance criteria.


The FIN acceptance now multiplexes on the already-verified host TCP port `18888`: `BULK` triggers the paced 256 KiB loss/retransmission response, while `FIN` triggers a reply only after the server observes client EOF. This removes the extra host port and keeps the FIN handshake as a separate mandatory assertion.


The per-app rate-cap probe now uses the same `BULK` fixture protocol and process-default VPN socket as the primary live TCP probe. UID attribution remains checked with `getConnectionOwnerUid`, and the 100 KiB/s measured envelope remains mandatory; no rate assertion was removed.


## TCP packet-path diagnostics refinement

The live probe now records the remote socket read endpoint/port and raw IPv4/TCP header fields for the first classified packets. This distinguishes an upstream socket that never receives host data from malformed packet parsing or a test-port mismatch. These diagnostics do not alter routing, retransmission, or acceptance thresholds.


## Persistent TCP soak diagnostics

The endurance probe now records client PING/PONG milestones, TUN upload writes and upstream reads for port `18890`, and host-side PING/PONG/EOF events. On failure CI includes the host fixture log alongside emulator logcat. This identifies whether a persistent-flow failure occurs before the client packet reaches the TUN, before it reaches the host, or on the response path. The 10-minute soak duration and exchange assertions are unchanged.


## Probe process-to-VPN binding

Route-table presence alone does not prove that the Android test process selects the VPN as its default network. Before each live socket probe, the test now binds the process to the active VPN `Network` and verifies `getBoundNetworkForProcess()` returns that exact network. VPN-engine upstream sockets remain protected by `VpnService.protect()`. The process binding is explicitly cleared when the test stops the VPN. This makes the live TUN acceptance prove the app socket path rather than only the route table.


## Run #461 failure evidence and per-socket VPN binding

Run #461 on `b8ce01d` failed during the 256 KiB live TCP transfer after 146,432 bytes. The engine reported 68 TUN writes and 68 IPv4/TCP packets but zero matching payload candidates and zero upstream remote-read events; the injected drop and retransmission were therefore not exercised. The next probe revision binds each individual TCP/UDP test socket to the discovered active VPN `Network` before connect/send, in addition to the process-level binding, and logs that binding. The host fixture now logs TCP accept, request, bytes sent, FIN, and errors so a rerun distinguishes direct-underlay delivery from TUN forwarding. No payload size, timeout, loss, retransmission, IPv6, or recovery assertion is reduced.


## Run #462: restore the proven VPN-network socket factory path

Run #462 compiled successfully but failed at the live UDP echo. The trace confirmed the probe process had been explicitly bound to VPN Network 102, yet the live TCP payload did not appear in the engine's dedicated 18888 payload classifier and UDP did not return. The previous fully green #446 implementation used `Network.getSocketFactory().createSocket()` for TCP and `Network.bindSocket(DatagramSocket)` for UDP, without process-wide `bindProcessToNetwork`. The next revision restores that exact network-scoped socket selection for TCP/FIN/per-app/soak, retains per-socket UDP binding, and removes process-wide binding so protected upstream sockets in the VPN service are not affected by process network affinity. Host-side TCP/UDP receive/reply logs are now emitted on failure for independent path verification. No traffic volume, timeout, retransmission, IPv6, or recovery assertion is relaxed.

## Wi-Fi permission minimization

Removed the unused `CHANGE_WIFI_STATE` permission; the opt-in Per-SSID feature retains only its read-side Wi-Fi and nearby-device permission path. The static release guard now rejects reintroduction of `CHANGE_WIFI_STATE`. An obsolete TokenBucket comment referring to hotspot throttling was also removed; no hotspot code or manifest component is present in active source.


## Run #463: update static routing expectation to the verified Android API path

The first #463 attempt stopped in the static guard before emulator execution because the guard still required process-default `new Socket()` routing and explicitly prohibited the VPN `Network` socket factory. This contradicted the known-green #446 implementation restored in `40f3eeb`. The static check now requires the VPN network socket factory for TCP and `Network.bindSocket` for UDP, and rejects process-wide network binding. This changes no runtime assertion or test threshold.
