# Proxy credential transport security status

## Default: pinned TLS, no silent downgrade

The hotspot proxy starts its TLS 1.2+ listener first on port 8890, bound only to
the identified hotspot interface. The server key/certificate are held in Android
Keystore. The UI exposes the SHA-256 certificate fingerprint and can generate a
one-scan `mahbas://proxy-profile` QR containing host, port, mandatory pin,
username, and password. A compatible client must pin that fingerprint; accepting
any self-signed certificate is not the secure profile.

If TLS cannot start, the proxy fails closed by default. It does **not** silently
fall back to plaintext credentials.

## Explicit legacy compatibility

Port 8899 plaintext HTTP/SOCKS5 is closed by default. It opens only when the user
explicitly enables “legacy cleartext compatibility” in settings. That choice is
persisted and included in config export/import. HTTP Basic and SOCKS5
username/password on that port are not encrypted; WPA2/WPA3 protects only the
radio link. The UI warns against using it on an untrusted network.

## Remaining external boundary

Android's standard Wi-Fi proxy fields and many ordinary proxy clients cannot do
TLS certificate pinning. They will not work with the secure default unless they
support the profile above or the user explicitly enables legacy mode. A separate
companion client is not bundled in this APK. The in-app pinned client code and
live probe prove matching-pin acceptance and mismatched-pin rejection, but real
third-party client compatibility still needs device testing.
