# IPv6 support status and non-breaking fallback

## Current implementation boundary

The active `throttle-only` VPN engine parses IPv4 packets only. Its packet reader rejects any packet whose IP version is not 4, and the TCP/UDP checksum builders and socket-address conversion paths are IPv4-specific. It does not implement IPv6 extension-header traversal, IPv6 fragmentation/reassembly, ICMPv6 neighbor discovery / packet-too-big handling, IPv6 pseudo-header checksums, or IPv6 TCP/UDP socket mapping. Merely accepting IPv6 packets in the reader would therefore not constitute IPv6 support and could corrupt or black-hole traffic.

## Connectivity-preserving fallback

The VPN installs only the IPv4 default route. It deliberately does not install an IPv6 default route or a synthetic IPv6 TUN address. Android therefore retains its native IPv6 route on the physical network. AAAA DNS requests are forwarded to the configured DNS resolver rather than being answered with synthetic NODATA, so dual-stack clients can obtain IPv6 destinations.

This fallback preserves native IPv6 connectivity, but it is not IPv6 traffic control: IPv6 traffic bypasses this app's VPN engine and is not subject to its per-app speed limits, firewall rules, quota accounting, DNS policy, or hotspot relay policy. The app must describe this limitation accurately and must not claim complete IPv6 filtering.

## Requirements before claiming full IPv6

A complete implementation requires, at minimum:

- IPv6 base-header and extension-header parsing with strict length and loop bounds.
- Fragment handling and bounded reassembly, including overlap policy.
- TCP and UDP checksum verification over IPv6 pseudo-headers.
- ICMPv6 support needed for Path MTU Discovery and essential network control.
- IPv6 socket protection, routing, address formatting, DNS AAAA handling, and session identity.
- End-to-end packet-engine tests for extension headers, fragments, malformed packets, TCP retransmission, UDP maximum datagrams, and dual-stack connectivity on real Android devices.

Until those pieces and device tests exist, native IPv6 bypass is the safer non-breaking fallback than claiming unsupported interception or returning fake DNS NODATA.
