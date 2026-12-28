# Proxy credential transport security status

## Current behavior (not end-to-end encrypted)

The hotspot proxy binds to the discovered hotspot IPv4 interface rather than all interfaces. It currently accepts:

- HTTP proxy authentication using `Proxy-Authorization: Basic`.
- SOCKS5 username/password authentication (RFC 1929).

Base64 in HTTP Basic is an encoding, not encryption. SOCKS5 username/password authentication also sends the credential fields in the proxy TCP stream without transport encryption. The AndroidKeyStore AES-GCM vault protects the stored token on the phone only; it does not encrypt the network hop from the client to this proxy. WPA2/WPA3 protects the Wi-Fi radio link but is not a substitute for end-to-end TLS between proxy client and server.

## Why TLS is not enabled by silently wrapping the existing listener

A TLS server socket would make the current HTTP/SOCKS5 client streams unreadable to passive observers, but clients must also trust the server certificate. The common Android system Wi-Fi proxy setting and many ordinary proxy clients expect a plaintext HTTP proxy and cannot validate or pin an app-generated local certificate. Turning TLS on without a compatible client and a trust-distribution flow would break existing clients; accepting any self-signed certificate would invite active man-in-the-middle attacks.

## Required secure design

1. Add an explicit TLS listener using TLS 1.2 or later and a server key held in Android Keystore.
2. Export a public certificate/fingerprint through a deliberate pairing flow; never export the private key.
3. Provide a companion client or verified proxy-client profile that pins the certificate fingerprint.
4. Disable Basic/SOCKS5 credentials on the plaintext listener once paired TLS mode is enabled; never silently downgrade.
5. Add integration tests for valid pin, wrong pin, expired/rotated certificate, downgrade attempts, HTTP Basic, SOCKS5 auth, and credential absence from logs.
6. Keep the listener bound only to the hotspot interface and retain per-client auth throttling.

## Current release gate

**OPEN — credentials are not protected by end-to-end transport encryption yet.** The existing plaintext proxy protocol is retained for compatibility; this file is a precise security boundary and implementation plan, not a claim that the issue is fixed. Do not describe the proxy credential path as TLS-encrypted until the server and a certificate-pinning client have both shipped and passed integration tests.
