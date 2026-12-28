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

1. **IPv6 is not implemented in the packet engine.** The active VPN installs an IPv4 default route only and deliberately does not install an IPv6 route. Android therefore keeps native IPv6 on the physical network: connectivity is preserved, but IPv6 bypasses this app and is not throttled, filtered, quota-accounted, or protected by its DNS policy. This is an explicit bypass boundary, not IPv6 protection; the UI must keep warning users. Do not claim IPv6 coverage until full packet processing and dual-stack leak tests pass.
2. **The userspace TCP implementation is not yet certified as a complete TCP stack.** The active engine contains SACK tracking, duplicate-ACK fast retransmit, RTO recovery, congestion/window handling, and bounded reassembly; current JVM tests simulate loss/reordering. Live TCP/UDP traffic through an Android VpnService TUN descriptor, real packet-loss injection, and device-level half-close/reset tests remain mandatory. Do not treat simulation as live TUN proof.
3. **Per-app attribution is limited by Android.** Reliable connection-owner UID lookup is available only on Android 10+; shared UIDs remain ambiguous. On Android 7–9 and shared-UID connections, per-app rules, per-app quotas, and background-app identification cannot be guaranteed.
4. **Hotspot interface detection needs device coverage.** The proxy now fails closed if it cannot identify an interface, but OEM interface names and LocalOnlyHotspot behavior must be verified on multiple Android devices and hotspot modes.
5. **Proxy credentials are not encrypted in transit.** HTTP Basic and SOCKS5 username/password authentication remain on a plaintext TCP listener. AES-GCM in Android Keystore protects the stored token only. There is no TLS listener plus paired certificate-pinning client yet. Use only a trusted hotspot/LAN; do not expose the proxy to an untrusted network.
6. **Release signing must use the original app signing key.** Never use the temporary CI key for customer releases. Keep the original keystore private and outside the repository. If its password was exposed, rotate the password while preserving the same keypair.
7. **CI build success is not runtime certification.** A green GitHub Actions run proves compilation, JVM regression checks, APK packaging, and CI signature verification only. Installation/upgrade with the original release key and real-device network exercise remain separate release gates.

## Required release validation

- GitHub Actions: successful compile, JVM regression tests, APK packaging, and signature verification.
- Install/upgrade test using the original release signing key and existing package ID com.hamza.kemet.throttle.
- Android 7, 8, 9, 10, 12, 13, 14, and current OEM builds where available.
- Mobile data, Wi-Fi, tethered hotspot, LocalOnlyHotspot, captive portals, IPv4-only, dual-stack, and IPv6-only network cases.
- Long-running TCP downloads/uploads, loss/reordering, multiple simultaneous connections, UDP/QUIC, DNS A/AAAA, DoH fallback, quota transitions, and screen-off/background transitions.
- Confirm no traffic bypasses the VPN and no unknown connection is charged to an unrelated package.
