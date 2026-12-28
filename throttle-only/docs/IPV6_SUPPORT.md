# IPv6 support status

## Implemented path

The VPN installs the TUN address (`fd42:6d61:6862:6173::1/128`) and routes **all IPv6 (`::/0`)** into the same TUN policy engine as IPv4. This deliberately captures global, ULA, link-local, and multicast destinations; only validated global-unicast TCP/UDP is forwarded. ULA, link-local, multicast, ICMPv6, fragments, reserved/special-use prefixes, and unsupported protocols are dropped inside TUN (fail closed), never sent over Android's physical route.

For accepted global-unicast IPv6 TCP/UDP:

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
- A green emulator run proves the app's `::/0` VPN route and an IPv6 TCP packet entering the translator. The hosted CI runner has no globally routed IPv6 upstream, so it cannot prove remote IPv6 Internet reachability; real-device dual-stack and IPv6-only carrier tests remain a release gate.

Do not describe this as unrestricted “full IPv6” until fragmentation, ICMPv6,
and broader real-device dual-stack tests are complete.


## Verified CI evidence (2026-12-28)

On commit `baf45cf7356b96d5455829ecb1e6770b9b93f7c5`, GitHub Actions run [#444](https://github.com/hamza-app-builds/kemet-data-control/actions/runs/52319206842) completed successfully. Its live Android emulator log recorded:

- `IPV6_ROUTE_ACTIVE=PASS` on `tun0` with `::/0` installed.
- `IPV6_TUN_CAPTURE=PASS translatedPackets=1`, proving a global IPv6 TCP packet entered the translator.
- The attempted public IPv6 connection reported `EXPECTED_UPSTREAM_UNAVAILABLE`; therefore this run does **not** prove successful remote IPv6 transport or a physical-device IPv6 leak test.
- `IPV6_FAIL_CLOSED=PASS ulaPacketsDropped=3`, proving the tested ULA packets were rejected inside TUN without creating an upstream socket.

This is emulator capture/fail-closed evidence only. Real global IPv6 TCP/UDP reachability and no-leak verification on a dual-stack and IPv6-only physical network remain open release gates.


The successful run #444 (commit `baf45cf`) confirms TCP-only IPv6 checks: one global IPv6 TCP packet entered the translator, and three ULA TCP packets were dropped inside TUN. It did not exercise live IPv6 UDP. A subsequent emulator run must pass the explicit `IPV6_UDP_TUN_CAPTURE` and `IPV6_UDP_FAIL_CLOSED` assertions added to the probe before IPv6 UDP TUN capture/fail-closed behavior can be marked verified. Neither TCP nor UDP capture alone proves a successful public IPv6 upstream session or a no-leak test on a physical dual-stack/IPv6-only network.


## Verified live IPv6 TCP and UDP evidence (2026-12-28)

GitHub Actions [run #446](https://github.com/hamza-app-builds/kemet-data-control/actions/runs/52323043366) passed on commit `d4b100ac711044fa9ba85861d28a37af295b33df`. The live Android emulator log recorded `IPV6_TUN_CAPTURE=PASS translatedPackets=1`, `IPV6_UDP_TUN_CAPTURE=PASS translatedPackets=1`, `IPV6_FAIL_CLOSED=PASS ulaPacketsDropped=3`, and `IPV6_UDP_FAIL_CLOSED=PASS ulaPacketsDropped=1 upstreamSocketCreated=false`. This proves live TCP/UDP packet capture and tested ULA fail-closed behavior in the emulator's `::/0` TUN route. The public IPv6 upstream remains unavailable in this CI environment, so successful global IPv6 Internet reachability and physical dual-stack/IPv6-only no-leak verification remain open release gates.
