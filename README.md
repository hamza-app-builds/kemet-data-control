# محبس الداتا — Kemet Data Control

## Canonical Android application identity

This repository builds one Android application identity for the upgrade line:

- Application ID / package: `com.hamza.kemet.throttle`
- Display name: `محبس الداتا`
- Upgrade version: `2.3` (`versionCode=23`)
- Canonical build source: `throttle-only/`
- Canonical build command: `bash ./build_apk.sh`

The root `build_apk.sh` is a compatibility entry point and delegates to
`throttle-only/build_apk.sh`. Do not build or publish a second application ID
from this repository for the 2.3 upgrade line.

## Source tree boundaries

- `throttle-only/src/` is the only active Android application source tree used
  by the release build and its regression checks.
- Root `src/com/hamza/kemet/datacontrol/` is retained as legacy 5.1.0 source
  for historical reference only. It is not compiled into the 2.3 APK and must
  not be treated as a second release target.
- Shared behavior must be deliberately ported and reviewed into
  `throttle-only/src/`; copying a legacy class does not establish feature parity.
- `throttle-only/AndroidManifest.xml` is the canonical manifest.

## Upgrade signing

An APK is an in-place update only when it is signed by the exact certificate
used by the installed legacy application. CI may create a temporary test-signed
APK for compile and regression verification, but that artifact is not an
installable upgrade. The release workflow requires the legacy keystore, alias,
password, and expected SHA-256 certificate fingerprint from protected GitHub
Actions secrets. Never commit keystores or passwords.

## Security boundaries

- The VPN routes IPv4 and all IPv6 (`::/0`) into TUN. Only validated global-unicast IPv6 TCP/UDP (`2000::/3`, excluding reserved/special-use ranges) is forwarded; non-global and unsupported traffic is dropped inside TUN. Fragmentation,
  ICMPv6, and local-address boundaries are documented in
  [IPv6 support status](throttle-only/docs/IPV6_SUPPORT.md).
- Hotspot proxy credentials use certificate-pinned TLS by default with no silent
  cleartext downgrade. Explicit legacy compatibility and client limits are
  documented in [proxy credential transport](throttle-only/docs/PROXY_CREDENTIAL_TRANSPORT.md).
- At-rest token encryption does not imply transport encryption.

## Development discipline

Work on the upgrade branch, preserve the application ID and signing identity,
and require the Android build, JVM regression tests, and static release checks
to pass for every change. CI success is not a substitute for real-device
validation of VPN routing, hotspot behavior, or update installation.
