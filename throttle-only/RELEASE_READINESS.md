# محبس الداتا 2.3 — Release Readiness

This branch is a hardening and validation branch. It is **not yet certified as production-ready**.

## Completed in this branch

- Removed the widget's exported custom toggle action and routed toggles through a non-exported receiver.
- Replaced the legacy PIN hash with versioned PBKDF2 hashes, random salts, legacy-hash migration, and escalating temporary lockouts.
- Removed signing credentials from the build script; release signing now requires an externally provisioned keystore and environment variables.
- Corrected large-read token-bucket pacing.
- Added bounded UDP queues and per-app/global upload and download pacing.
- Added mandatory HTTP Basic / SOCKS5 username-password authentication to the hotspot proxy.
- Limited proxy worker concurrency and added per-installation random proxy credentials.
- Bound the hotspot proxy only to a confidently identified hotspot IPv4 interface. It refuses to start if no candidate can be identified; it no longer binds to 0.0.0.0 or guesses 192.168.43.1.
- Removed foreground-app fallback for unidentified TCP/UDP sockets. Shared UIDs are treated as unknown rather than attributed to an arbitrary package.
- Added a JVM regression-test step to the APK build script and a GitHub Actions workflow for build, tests, signature verification, and a short-lived CI-only test APK.

## Known release blockers / limitations

1. **Global IPv6 TCP/UDP is routed through the packet engine, with explicit boundaries.** The VPN routes `::/0` into TUN, validates extension headers/checksums, and forwards only supported global-unicast TCP/UDP through the same policy/quota state machines. ULA, link-local, multicast, ICMPv6, fragments, reserved/special-use ranges, and unsupported protocols fail closed inside TUN. CI verified the active `::/0` route and a real IPv6 TCP packet entering the translator; real-device dual-stack and IPv6-only carrier leak tests remain mandatory.
2. **The userspace TCP implementation is not yet certified as a complete TCP stack.** The active engine contains SACK tracking, duplicate-ACK fast retransmit, RTO recovery, congestion/window handling, and bounded reassembly; current JVM tests simulate loss/reordering. Live TCP/UDP traffic through an Android VpnService TUN descriptor, a 256 KiB TCP transfer, injected packet loss with retransmission, VPN process-death recovery, and physical-network loss/return recovery now pass on the CI Android emulator. OEM-specific and device-level half-close/reset testing remains a release gate.
3. **Per-app attribution is limited by Android.** Reliable connection-owner UID lookup is available only on Android 10+; shared UIDs remain ambiguous. On Android 7–9 and shared-UID connections, per-app rules, per-app quotas, and background-app identification cannot be guaranteed.
4. **Hotspot interface detection needs device coverage.** The proxy now fails closed if it cannot identify an interface, but OEM interface names and LocalOnlyHotspot behavior must be verified on multiple Android devices and hotspot modes.
5. **Proxy credentials use pinned TLS by default.** Port 8890 requires a client that pins the AndroidKeyStore certificate fingerprint; the UI can generate a QR profile. Plaintext port 8899 is closed unless the user explicitly enables legacy compatibility, and TLS failure never silently downgrades. The CI emulator now exercises the production HotspotProxyServer TLS listener with a pinned client, verifies rejection of a wrong pin and wrong credentials, and verifies correct credentials reach the proxy handler. Physical hotspot client interoperability remains external validation.
6. **Release signing must use the original app signing key.** Never use the temporary CI key for customer releases. Keep the original keystore private and outside the repository. If its password was exposed, rotate the password while preserving the same keypair.
7. **CI build success is not runtime certification.** A green GitHub Actions run proves compilation, JVM regression checks, APK packaging, and CI signature verification only. Installation/upgrade with the original release key and real-device network exercise remain separate release gates.

## Required release validation

- GitHub Actions: successful compile, JVM regression tests, APK packaging, and signature verification.
- Install/upgrade test using the original release signing key and existing package ID com.hamza.kemet.throttle.
- Android 7, 8, 9, 10, 12, 13, 14, and current OEM builds where available.
- Mobile data, Wi-Fi, tethered hotspot, LocalOnlyHotspot, captive portals, IPv4-only, dual-stack, and IPv6-only network cases.
- Long-running TCP downloads/uploads, loss/reordering, multiple simultaneous connections, UDP/QUIC, DNS A/AAAA, DoH fallback, quota transitions, and screen-off/background transitions.
- Confirm no traffic bypasses the VPN and no unknown connection is charged to an unrelated package.
