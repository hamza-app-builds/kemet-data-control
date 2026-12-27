# 3araby V3.0 — Release Readiness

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

1. **IPv6 is not implemented in the packet engine.** The VPN keeps the IPv6 default route to avoid leaking IPv6 traffic outside the VPN. The current IPv4-only engine therefore fails closed for IPv6; IPv6-only destinations and apps that require IPv6 may not work. Do not remove the IPv6 VPN route unless complete IPv6 processing and leak tests are implemented.
2. **The userspace TCP implementation is not yet a complete TCP stack.** It still requires systematic tests for retransmission, out-of-order delivery, duplicate segments, congestion/window behavior, half-close, resets, and packet loss. Do not certify it based only on the current JVM self-test.
3. **Per-app attribution is limited by Android.** Reliable connection-owner UID lookup is available only on Android 10+; shared UIDs remain ambiguous. On Android 7–9 and shared-UID connections, per-app rules, per-app quotas, and background-app identification cannot be guaranteed.
4. **Hotspot interface detection needs device coverage.** The proxy now fails closed if it cannot identify an interface, but OEM interface names and LocalOnlyHotspot behavior must be verified on multiple Android devices and hotspot modes.
5. **Proxy credentials are not encrypted in transit.** HTTP Basic and SOCKS5 username/password authentication do not provide transport encryption. Use only a trusted hotspot/LAN; do not expose the proxy to an untrusted network.
6. **Release signing must use the original app signing key.** Never use the temporary CI key for customer releases. Keep the original keystore private and outside the repository. If its password was exposed, rotate the password while preserving the same keypair.
7. **No successful build or runtime test is claimed until the GitHub Actions run completes and the APK is installed and exercised on real devices.**

## Required release validation

- GitHub Actions: successful compile, JVM regression tests, APK packaging, and signature verification.
- Install/upgrade test using the original release signing key and existing package ID com.hamza.kemet.throttle.
- Android 7, 8, 9, 10, 12, 13, 14, and current OEM builds where available.
- Mobile data, Wi-Fi, tethered hotspot, LocalOnlyHotspot, captive portals, IPv4-only, dual-stack, and IPv6-only network cases.
- Long-running TCP downloads/uploads, loss/reordering, multiple simultaneous connections, UDP/QUIC, DNS A/AAAA, DoH fallback, quota transitions, and screen-off/background transitions.
- Confirm no traffic bypasses the VPN and no unknown connection is charged to an unrelated package.
