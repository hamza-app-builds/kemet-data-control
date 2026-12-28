# IPv6 support status

## Implemented path

The VPN installs a ULA TUN address (`fd6b:656d:6574::1/128`) and routes global
IPv6 (`2000::/3`) into the same TUN policy engine as IPv4. Link-local,
multicast, and ULA destinations remain on Android's native path.

For global IPv6 TCP/UDP:

- The base header and bounded extension-header chain are parsed.
- TCP/UDP pseudo-header checksums are validated.
- Each IPv6 endpoint receives a bounded synthetic IPv4 flow identity so the
  existing TCP reliability, UDP queue, quota, firewall, and throttling state
  machines apply unchanged.
- Remote `SocketChannel`/`DatagramChannel` connections use the real IPv6
  destination and are protected from the VPN before connecting.
- Replies are translated back to IPv6 before writing to TUN.
- Android 10+ connection-owner attribution uses the real IPv6 local/remote
  addresses; shared or unknown UIDs remain unattributed.
- AAAA answers are indexed for domain labelling, and AAAA queries are forwarded
  rather than answered with synthetic NODATA.

## Explicit boundaries

- Non-atomic IPv6 fragments are rejected; fragment reassembly is not implemented.
- ICMPv6 is not proxied. This includes echo and network-control messages.
- Extension headers are bounded to 8 headers / 256 bytes; malformed or larger
  chains fail closed.
- The synthetic address map is bounded to 8,192 endpoints per engine instance;
  new flows fail closed when it is full instead of growing without limit.
- A green emulator run proves the tested TUN path, not every OEM/dual-stack or
  IPv6-only carrier network. Real-device validation remains a release gate.

Do not describe this as unrestricted “full IPv6” until fragmentation, ICMPv6,
and broader real-device dual-stack tests are complete.
