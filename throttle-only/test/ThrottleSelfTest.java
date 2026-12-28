import com.hamza.kemet.throttle.AdBlockList;
import com.hamza.kemet.throttle.BoundedPacketQueue;
import com.hamza.kemet.throttle.HotspotProxyServer;
import com.hamza.kemet.throttle.ShizukuHelper;
import com.hamza.kemet.throttle.PacketUtil;
import com.hamza.kemet.throttle.Ipv6PacketUtil;
import com.hamza.kemet.throttle.Ipv6AddressMap;
import com.hamza.kemet.throttle.Ipv6PacketTranslator;
import com.hamza.kemet.throttle.TunProxyEngine;
import com.hamza.kemet.throttle.PinHasher;
import com.hamza.kemet.throttle.TokenBucket;
import com.hamza.kemet.throttle.RuleStore;
import com.hamza.kemet.throttle.SettingsTabBuilder;
import io.nayuki.qrcodegen.QrCode;
import com.hamza.kemet.throttle.TcpReliability;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.Set;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

/**
 * Pure-JVM unit tests for محبس الداتا v2.0 core engine classes.
 */
public final class ThrottleSelfTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static String legacyPinHash(String pin) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(("mahbas_pin_v2:" + pin).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) hex.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        return hex.toString();
    }

    private static byte[] dnsQuery(int qtype) {
        byte[] q = new byte[] {
            0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x07, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 0x03, 'c', 'o', 'm', 0x00,
            (byte) ((qtype >>> 8) & 0xFF), (byte) (qtype & 0xFF), 0x00, 0x01
        };
        return q;
    }

    private static byte[] dnsAResponse(byte[] query, long ttl) {
        byte[] response = new byte[query.length + 16];
        System.arraycopy(query, 0, response, 0, query.length);
        response[2] = (byte) 0x81; response[3] = (byte) 0x80;
        response[6] = 0; response[7] = 1;
        int p = query.length;
        response[p++] = (byte) 0xC0; response[p++] = 0x0C;
        response[p++] = 0; response[p++] = 1; // TYPE A
        response[p++] = 0; response[p++] = 1; // CLASS IN
        response[p++] = (byte) ((ttl >>> 24) & 0xFF);
        response[p++] = (byte) ((ttl >>> 16) & 0xFF);
        response[p++] = (byte) ((ttl >>> 8) & 0xFF);
        response[p++] = (byte) (ttl & 0xFF);
        response[p++] = 0; response[p++] = 4;
        response[p++] = 1; response[p++] = 2; response[p++] = 3; response[p] = 4;
        return response;
    }

    public static void main(String[] args) throws Exception {
        byte[] ipv6Source = InetAddress.getByName("2606:4700:4700::1001").getAddress();
        byte[] ipv6Destination = InetAddress.getByName("2606:4700:4700::1002").getAddress();
        byte[] ipv6UdpPayload = "ipv6-udp-check".getBytes(StandardCharsets.US_ASCII);
        byte[] ipv6Udp = Ipv6PacketUtil.buildUdpPacket(
                ipv6Source, 53000, ipv6Destination, 53, ipv6UdpPayload);
        Ipv6PacketUtil.ParsedPacket parsedIpv6Udp = Ipv6PacketUtil.parse(ipv6Udp, ipv6Udp.length);
        check(parsedIpv6Udp.nextHeader == Ipv6PacketUtil.NEXT_UDP,
                "IPv6 parser identifies UDP after the base header");
        check(Ipv6PacketUtil.isValidTransportChecksum(ipv6Udp, parsedIpv6Udp),
                "IPv6 UDP pseudo-header checksum validates");
        byte[] malformedIpv6UdpLength = ipv6Udp.clone();
        Ipv6PacketUtil.writeU16(malformedIpv6UdpLength, 44, 8);
        check(!Ipv6PacketUtil.isValidTransportChecksum(malformedIpv6UdpLength,
                        Ipv6PacketUtil.parse(malformedIpv6UdpLength, malformedIpv6UdpLength.length)),
                "IPv6 UDP validator rejects a length that does not cover the IPv6 payload");
        byte[] corruptedIpv6Udp = ipv6Udp.clone();
        corruptedIpv6Udp[corruptedIpv6Udp.length - 1] ^= 0x01;
        check(!Ipv6PacketUtil.isValidTransportChecksum(corruptedIpv6Udp,
                        Ipv6PacketUtil.parse(corruptedIpv6Udp, corruptedIpv6Udp.length)),
                "IPv6 UDP checksum rejects corrupted payload");

        byte[] ipv6TcpPayload = "ipv6-tcp-check".getBytes(StandardCharsets.US_ASCII);
        byte[] ipv6Tcp = Ipv6PacketUtil.buildTcpPacket(
                ipv6Source, 41000, ipv6Destination, 443, 100L, 0L, 0x18, 32768, ipv6TcpPayload);
        Ipv6PacketUtil.ParsedPacket parsedIpv6Tcp = Ipv6PacketUtil.parse(ipv6Tcp, ipv6Tcp.length);
        check(parsedIpv6Tcp.nextHeader == Ipv6PacketUtil.NEXT_TCP,
                "IPv6 parser identifies TCP after the base header");
        check(Ipv6PacketUtil.isValidTransportChecksum(ipv6Tcp, parsedIpv6Tcp),
                "IPv6 TCP pseudo-header checksum validates");
        byte[] ipv6TcpOptions = new byte[] { 2, 4, 0x05, (byte) 0xB4 };
        byte[] ipv6TcpWithOptions = Ipv6PacketUtil.buildTcpPacketWithOptions(
                ipv6Source, 41000, ipv6Destination, 443, 100L, 0L, 0x02, 32768,
                ipv6TcpOptions, new byte[0]);
        Ipv6PacketUtil.ParsedPacket parsedIpv6TcpOptions = Ipv6PacketUtil.parse(
                ipv6TcpWithOptions, ipv6TcpWithOptions.length);
        check(((ipv6TcpWithOptions[parsedIpv6TcpOptions.transportOffset + 12] >>> 4) & 0x0F) == 6
                        && parsedIpv6TcpOptions.transportOffset == 40
                        && Ipv6PacketUtil.isValidTransportChecksum(ipv6TcpWithOptions, parsedIpv6TcpOptions),
                "IPv6 TCP builder preserves MSS options and recomputes the transport checksum");
        boolean rejectedUnalignedIpv6TcpOptions = false;
        try {
            Ipv6PacketUtil.buildTcpPacketWithOptions(ipv6Source, 41000, ipv6Destination, 443,
                    100L, 0L, 0x02, 32768, new byte[] { 1, 1, 1 }, new byte[0]);
        } catch (IllegalArgumentException expected) { rejectedUnalignedIpv6TcpOptions = true; }
        check(rejectedUnalignedIpv6TcpOptions,
                "IPv6 TCP builder rejects unaligned option lengths");
        byte[] corruptedIpv6Tcp = ipv6Tcp.clone();
        corruptedIpv6Tcp[corruptedIpv6Tcp.length - 1] ^= 0x01;
        check(!Ipv6PacketUtil.isValidTransportChecksum(corruptedIpv6Tcp,
                        Ipv6PacketUtil.parse(corruptedIpv6Tcp, corruptedIpv6Tcp.length)),
                "IPv6 TCP checksum rejects corrupted payload");

        Ipv6AddressMap ipv6AddressMap = new Ipv6AddressMap();
        Ipv6PacketTranslator ipv6Translator = new Ipv6PacketTranslator(ipv6AddressMap);
        byte[] tunAddress = InetAddress.getByName("fd42:6d61:6862:6173::1").getAddress();
        byte[] ulaAddress = InetAddress.getByName("fd42:6d61:6862:6173::2").getAddress();
        byte[] documentationAddress = InetAddress.getByName("2001:db8::2").getAddress();
        byte[] protocolAssignmentAddress = InetAddress.getByName("2001:2::1").getAddress();
        byte[] sixToFourAddress = InetAddress.getByName("2002::1").getAddress();
        byte[] documentation3fffAddress = InetAddress.getByName("3fff::1").getAddress();
        byte[] linkLocalAddress = InetAddress.getByName("fe80::2").getAddress();
        byte[] multicastAddress = InetAddress.getByName("ff02::1").getAddress();
        check(Ipv6PacketUtil.isGlobalUnicast(ipv6Source)
                        && Ipv6PacketUtil.isTunAddress(tunAddress)
                        && !Ipv6PacketUtil.isTunAddress(ulaAddress)
                        && !Ipv6PacketUtil.isGlobalUnicast(documentationAddress)
                        && !Ipv6PacketUtil.isGlobalUnicast(protocolAssignmentAddress)
                        && !Ipv6PacketUtil.isGlobalUnicast(sixToFourAddress)
                        && !Ipv6PacketUtil.isGlobalUnicast(documentation3fffAddress)
                        && !Ipv6PacketUtil.isGlobalUnicast(linkLocalAddress)
                        && !Ipv6PacketUtil.isGlobalUnicast(multicastAddress),
                "IPv6 guard recognizes the exact TUN ULA source and rejects other non-global addresses");
        byte[] tunToGlobalTcp = Ipv6PacketUtil.buildTcpPacket(
                tunAddress, 41000, ipv6Destination, 443, 1L, 0L, 0x18, 32768, ipv6TcpPayload);
        byte[] ulaSourceTcp = Ipv6PacketUtil.buildTcpPacket(
                ulaAddress, 41000, ipv6Destination, 443, 1L, 0L, 0x18, 32768, ipv6TcpPayload);
        byte[] ulaDestinationTcp = Ipv6PacketUtil.buildTcpPacket(
                tunAddress, 41000, ulaAddress, 443, 1L, 0L, 0x18, 32768, ipv6TcpPayload);
        byte[] linkLocalTcp = Ipv6PacketUtil.buildTcpPacket(
                tunAddress, 41000, linkLocalAddress, 443, 1L, 0L, 0x18, 32768, ipv6TcpPayload);
        byte[] multicastTcp = Ipv6PacketUtil.buildTcpPacket(
                tunAddress, 41000, multicastAddress, 443, 1L, 0L, 0x18, 32768, ipv6TcpPayload);
        byte[] tunSynthetic = ipv6Translator.toIpv4(tunToGlobalTcp, tunToGlobalTcp.length);
        check(tunSynthetic != null
                        && ipv6Translator.toIpv4(ulaSourceTcp, ulaSourceTcp.length) == null
                        && ipv6Translator.toIpv4(ulaDestinationTcp, ulaDestinationTcp.length) == null
                        && ipv6Translator.toIpv4(linkLocalTcp, linkLocalTcp.length) == null
                        && ipv6Translator.toIpv4(multicastTcp, multicastTcp.length) == null,
                "IPv6 TUN ULA source reaches global-unicast policy; other ULA/link-local/multicast flows fail closed");
        int mappedTun = (int) PacketUtil.readU32(tunSynthetic, 12);
        int mappedRemote = (int) PacketUtil.readU32(tunSynthetic, 16);
        byte[] tunReplyPayload = new byte[] { 9 };
        byte[] tunReply = PacketUtil.buildTcpPacket(mappedRemote, 443, mappedTun, 41000,
                2L, 2L, 0x18, 32768, tunReplyPayload, 0, tunReplyPayload.length);
        byte[] tunReply6 = ipv6Translator.toIpv6(tunReply, tunReply.length);
        Ipv6PacketUtil.ParsedPacket tunReplyParsed = Ipv6PacketUtil.parse(tunReply6, tunReply6.length);
        check(tunReplyParsed != null
                        && Arrays.equals(tunReplyParsed.source, ipv6Destination)
                        && Arrays.equals(tunReplyParsed.destination, tunAddress),
                "IPv6 return translation restores the global peer to the exact TUN ULA destination");
        byte[] translatedTcpSource = new byte[] { 2, 4, 0x05, (byte) 0xB4 };
        byte[] translatedTcpPayload = "IPv6-to-IPv4-to-IPv6".getBytes(StandardCharsets.US_ASCII);
        byte[] translatableIpv6Tcp = Ipv6PacketUtil.buildTcpPacketWithOptions(
                ipv6Source, 41000, ipv6Destination, 443, 0x10203040L, 0x50607080L,
                0x18, 32768, translatedTcpSource, translatedTcpPayload);
        byte[] syntheticIpv4Tcp = ipv6Translator.toIpv4(translatableIpv6Tcp, translatableIpv6Tcp.length);
        check(syntheticIpv4Tcp != null
                        && PacketUtil.isValidIpv4HeaderChecksum(syntheticIpv4Tcp, 20)
                        && PacketUtil.isValidTransportChecksum(syntheticIpv4Tcp, 20,
                                PacketUtil.readU16(syntheticIpv4Tcp, 2) - 20,
                                (int) PacketUtil.readU32(syntheticIpv4Tcp, 12),
                                (int) PacketUtil.readU32(syntheticIpv4Tcp, 16), 6),
                "IPv6 TCP translator builds a checksum-valid synthetic IPv4 segment");
        byte[] roundTripIpv6Tcp = ipv6Translator.toIpv6(syntheticIpv4Tcp, syntheticIpv4Tcp.length);
        Ipv6PacketUtil.ParsedPacket roundTripTcpParsed = Ipv6PacketUtil.parse(
                roundTripIpv6Tcp, roundTripIpv6Tcp.length);
        check(roundTripTcpParsed != null
                        && Arrays.equals(roundTripTcpParsed.source, ipv6Source)
                        && Arrays.equals(roundTripTcpParsed.destination, ipv6Destination)
                        && Ipv6PacketUtil.isValidTransportChecksum(roundTripIpv6Tcp, roundTripTcpParsed)
                        && Arrays.equals(Arrays.copyOfRange(roundTripIpv6Tcp,
                                roundTripTcpParsed.transportOffset + 24, roundTripIpv6Tcp.length),
                                translatedTcpPayload),
                "IPv6 TCP translator round-trips addresses, options, payload and checksum");

        byte[] syntheticIpv4Udp = ipv6Translator.toIpv4(ipv6Udp, ipv6Udp.length);
        check(syntheticIpv4Udp != null
                        && PacketUtil.isValidIpv4HeaderChecksum(syntheticIpv4Udp, 20)
                        && PacketUtil.isValidTransportChecksum(syntheticIpv4Udp, 20,
                                PacketUtil.readU16(syntheticIpv4Udp, 2) - 20,
                                (int) PacketUtil.readU32(syntheticIpv4Udp, 12),
                                (int) PacketUtil.readU32(syntheticIpv4Udp, 16), 17),
                "IPv6 UDP translator builds a checksum-valid synthetic IPv4 datagram");
        byte[] roundTripIpv6Udp = ipv6Translator.toIpv6(syntheticIpv4Udp, syntheticIpv4Udp.length);
        Ipv6PacketUtil.ParsedPacket roundTripUdpParsed = Ipv6PacketUtil.parse(
                roundTripIpv6Udp, roundTripIpv6Udp.length);
        check(roundTripUdpParsed != null
                        && Arrays.equals(roundTripUdpParsed.source, ipv6Source)
                        && Arrays.equals(roundTripUdpParsed.destination, ipv6Destination)
                        && Ipv6PacketUtil.isValidTransportChecksum(roundTripIpv6Udp, roundTripUdpParsed)
                        && Arrays.equals(Arrays.copyOfRange(roundTripIpv6Udp,
                                roundTripUdpParsed.transportOffset + 8, roundTripIpv6Udp.length),
                                ipv6UdpPayload),
                "IPv6 UDP translator round-trips addresses, payload and checksum");

        byte[] ipv6WithHopByHop = new byte[ipv6Udp.length + 8];
        System.arraycopy(ipv6Udp, 0, ipv6WithHopByHop, 0, 40);
        ipv6WithHopByHop[6] = (byte) Ipv6PacketUtil.NEXT_HOP_BY_HOP;
        Ipv6PacketUtil.writeU16(ipv6WithHopByHop, 4, ipv6Udp.length - 40 + 8);
        ipv6WithHopByHop[40] = (byte) Ipv6PacketUtil.NEXT_UDP;
        ipv6WithHopByHop[41] = 0;
        System.arraycopy(ipv6Udp, 40, ipv6WithHopByHop, 48, ipv6Udp.length - 40);
        Ipv6PacketUtil.ParsedPacket parsedExtension = Ipv6PacketUtil.parse(
                ipv6WithHopByHop, ipv6WithHopByHop.length);
        check(parsedExtension.transportOffset == 48
                        && Ipv6PacketUtil.isValidTransportChecksum(ipv6WithHopByHop, parsedExtension),
                "IPv6 parser walks a bounded Hop-by-Hop extension header");

        boolean rejectedIpv6Fragment = false;
        byte[] fragmentedIpv6 = new byte[ipv6Udp.length + 8];
        System.arraycopy(ipv6Udp, 0, fragmentedIpv6, 0, 40);
        fragmentedIpv6[6] = (byte) Ipv6PacketUtil.NEXT_FRAGMENT;
        Ipv6PacketUtil.writeU16(fragmentedIpv6, 4, ipv6Udp.length - 40 + 8);
        fragmentedIpv6[40] = (byte) Ipv6PacketUtil.NEXT_UDP;
        Ipv6PacketUtil.writeU16(fragmentedIpv6, 42, 1);
        System.arraycopy(ipv6Udp, 40, fragmentedIpv6, 48, ipv6Udp.length - 40);
        try { Ipv6PacketUtil.parse(fragmentedIpv6, fragmentedIpv6.length); }
        catch (IllegalArgumentException expected) { rejectedIpv6Fragment = true; }
        check(rejectedIpv6Fragment, "IPv6 parser rejects fragmented datagrams until reassembly is implemented");
        // Weekly report covers exactly seven calendar days, fills missing days with zero,
        // ignores older dates, and reports deterministic totals/average/peak.
        Map<String, Long> weeklyHistory = new HashMap<>();
        weeklyHistory.put("2026-12-21", 9999L);
        weeklyHistory.put("2026-12-22", 100L);
        weeklyHistory.put("2026-12-28", 700L);
        String weeklyReport = RuleStore.formatWeeklyUsageReport(weeklyHistory, "2026-12-28");
        check(!weeklyReport.contains("\\n"),
                "Weekly usage report renders real line breaks instead of literal escape sequences");
        check(weeklyReport.split("\\n", -1).length == 13,
                "Weekly usage report renders the header and seven daily rows on separate lines");
        check(weeklyReport.contains("الإجمالي: 800 B"),
                "Weekly usage report sums only the requested seven calendar days");
        check(weeklyReport.contains("المتوسط اليومي: 114 B"),
                "Weekly usage report divides by seven days including missing days");
        check(weeklyReport.contains("أعلى استهلاك: 2026-12-28 — 700 B"),
                "Weekly usage report identifies the peak day and usage");
        check(weeklyReport.contains("2026-12-23: 0 B"),
                "Weekly usage report displays missing dates as zero");
        check(RuleStore.formatWeeklyUsageReport(weeklyHistory, "not-a-date")
                        .contains("التاريخ غير صالح"),
                "Weekly usage report rejects invalid end dates");

        long oneGb = 1024L * 1024L * 1024L;
        check(RuleStore.calculateSmartDailyAllowanceMB(30, 30, 10, 10L * oneGb) == 1024,
                "Smart quota allocates remaining 20 GB across 20 remaining days");
        check(RuleStore.calculateSmartDailyAllowanceMB(30, 30, 10, 25L * oneGb) == 256,
                "Smart quota lowers daily allowance after accelerated early-cycle usage");
        check(RuleStore.calculateSmartDailyAllowanceMB(30, 30, 10, 30L * oneGb) == 0,
                "Smart quota reaches zero after monthly budget is exhausted");
        check(RuleStore.calculateSmartDailyAllowanceMB(30, 30, 30, 0L) == 0,
                "Smart quota does not allocate days beyond the cycle boundary");

        check(HotspotProxyServer.formatConnectedDeviceLabel("192.168.43.2", 1024L)
                        .equals("192.168.43.2 — 1.00 KB"),
                "Hotspot device manager formats connected client IP and byte usage");
        check(HotspotProxyServer.formatConnectedDeviceLabel("192.168.43.3", -1L)
                        .equals("192.168.43.3 — 0 B"),
                "Hotspot device manager clamps negative session counters to zero");

        String wifiQrPayload = SettingsTabBuilder.buildWifiQrPayload("Home;Guest", "pa:ss,word");
        check(wifiQrPayload.contains("S:Home\\;Guest") && wifiQrPayload.contains("P:pa\\:ss\\,word"),
                "Hotspot QR payload escapes reserved Wi-Fi credential characters");
        QrCode hotspotQr = QrCode.encodeText(wifiQrPayload, QrCode.Ecc.MEDIUM);
        check(hotspotQr.size >= 21 && hotspotQr.getModule(0, 0),
                "Offline QR encoder creates a standards-sized matrix with a finder pattern");
        boolean rejectedEmptyQrCredential = false;
        try { SettingsTabBuilder.buildWifiQrPayload("", "password"); }
        catch (IllegalArgumentException expected) { rejectedEmptyQrCredential = true; }
        check(rejectedEmptyQrCredential, "Hotspot QR payload rejects missing SSID");

        // 1) TokenBucket accuracy across agreed presets (16K, 32K, 45K, 180K WA, 200K Hotspot, 4M)
        TokenBucket wa = new TokenBucket(180);
        check(wa.getLimitKBps() == 180, "WA background bucket must be 180 KB/s");

        TokenBucket hs = new TokenBucket(200);
        check(hs.getLimitKBps() == 200, "Hotspot bucket must be 200 KB/s");

        TokenBucket low = new TokenBucket(32);
        check(low.getLimitKBps() == 32, "Hotspot 32K throttle floor must be 32 KB/s");

        TokenBucket fast = new TokenBucket(4096);
        check(fast.getLimitKBps() == 4096, "4M preset must be 4096 KB/s");

        // Test blocking pacing at 100 KB/s over 35 KB (~150-450ms)
        TokenBucket paced = new TokenBucket(100);
        long t0 = System.currentTimeMillis();
        for (int i = 0; i < 12; i++) paced.acquireBlocking(4096); // 48 KB
        long elapsed = System.currentTimeMillis() - t0;
        check(elapsed >= 150 && elapsed < 2000, "Blocking pacer should throttle cleanly (elapsed=" + elapsed + "ms)");

        // Large proxy reads must be paced in burst-sized chunks, not admitted
        // merely because half a burst is available.
        TokenBucket largeRead = new TokenBucket(100);
        long largeStart = System.currentTimeMillis();
        largeRead.acquireBlocking(32 * 1024);
        long largeElapsed = System.currentTimeMillis() - largeStart;
        check(largeElapsed >= 150 && largeElapsed < 2500,
                "Large proxy read must wait for sufficient tokens (elapsed=" + largeElapsed + "ms)");

        // PIN hashing: salted PBKDF2, distinct salts, correct verification, and legacy migration.
        String pinHashA = PinHasher.hash("4826");
        String pinHashB = PinHasher.hash("4826");
        check(PinHasher.isCurrent(pinHashA), "New PIN hash must use versioned PBKDF2 format");
        check(!pinHashA.equals(pinHashB), "PIN hashes must use independent random salts");
        check(PinHasher.verify("4826", pinHashA), "Correct PIN must verify");
        check(!PinHasher.verify("4827", pinHashA), "Incorrect PIN must fail");
        String legacyPin = legacyPinHash("4826");
        check(PinHasher.verify("4826", legacyPin), "Legacy SHA-256 PIN must remain verifiable");
        check(!PinHasher.verify("4827", legacyPin), "Wrong legacy PIN must fail");

        // 1b) UDP queue stress/regression: enforce both ceilings, FIFO, and exact byte accounting.
        BoundedPacketQueue udpQueue = new BoundedPacketQueue(64, 256 * 1024);
        byte[] datagram = new byte[4096];
        for (int i = 0; i < 64; i++) check(udpQueue.offer(datagram), "UDP queue accepts within packet/byte bounds");
        check(udpQueue.size() == 64 && udpQueue.bytes() == 64 * 4096, "UDP queue tracks packet and byte totals");
        check(!udpQueue.offer(datagram), "UDP queue rejects packet 65");
        udpQueue.pollFirst();
        check(udpQueue.size() == 63 && udpQueue.bytes() == 63 * 4096, "UDP queue decrements exact bytes on drain");
        check(udpQueue.offer(datagram), "UDP queue resumes accepting after drain");
        udpQueue.clear();
        check(udpQueue.isEmpty() && udpQueue.bytes() == 0, "UDP queue clear resets all accounting");
        BoundedPacketQueue byteLimited = new BoundedPacketQueue(100, 256 * 1024);
        byte[] maxDatagram = new byte[256 * 1024];
        check(byteLimited.offer(maxDatagram), "UDP queue accepts exact byte ceiling");
        check(!byteLimited.offer(new byte[] { 1 }), "UDP queue rejects byte ceiling overflow");
        byteLimited.pollFirst();
        check(byteLimited.offer(new byte[] { 7 }), "UDP queue recovers after byte-limited drain");

        // DNS cache keys must distinguish QTYPE and QCLASS; expiry must use the answer TTL.
        byte[] dnsA = dnsQuery(1);
        byte[] dnsAAAA = dnsQuery(28);
        String keyA = PacketUtil.dnsQuestionCacheKey(dnsA, 0, dnsA.length);
        String keyAAAA = PacketUtil.dnsQuestionCacheKey(dnsAAAA, 0, dnsAAAA.length);
        check(keyA != null && keyA.equals(PacketUtil.dnsQuestionCacheKey(dnsQuery(1), 0, dnsA.length)),
                "Identical DNS questions must produce identical cache keys");
        check(!keyA.equals(keyAAAA), "DNS cache key must distinguish A and AAAA QTYPE");
        check(PacketUtil.isDnsMessageContentType("application/dns-message"),
                "DoH must accept the DNS message media type");
        check(PacketUtil.isDnsMessageContentType(" Application/DNS-Message ; charset=binary "),
                "DoH media type matching must be case-insensitive and allow parameters");
        check(!PacketUtil.isDnsMessageContentType("application/json"),
                "DoH must reject JSON response media types");
        check(!PacketUtil.isDnsMessageContentType(null),
                "DoH must reject a missing response media type");
        byte[] answer60 = dnsAResponse(dnsA, 60);
        check(PacketUtil.dnsResponseMatchesQuery(dnsA, 0, dnsA.length, answer60, 0, answer60.length),
                "Matching DoH response must be accepted");
        byte[] wrongDnsId = answer60.clone();
        wrongDnsId[1] ^= 0x01;
        check(!PacketUtil.dnsResponseMatchesQuery(dnsA, 0, dnsA.length, wrongDnsId, 0, wrongDnsId.length),
                "DoH response with mismatched transaction ID must be rejected");
        byte[] wrongDnsQuestion = answer60.clone();
        wrongDnsQuestion[13] = 'z';
        check(!PacketUtil.dnsResponseMatchesQuery(dnsA, 0, dnsA.length, wrongDnsQuestion, 0, wrongDnsQuestion.length),
                "DoH response with mismatched QNAME must be rejected");
        byte[] wrongDnsType = answer60.clone();
        wrongDnsType[dnsA.length - 4] = 0;
        wrongDnsType[dnsA.length - 3] = 28;
        check(!PacketUtil.dnsResponseMatchesQuery(dnsA, 0, dnsA.length, wrongDnsType, 0, wrongDnsType.length),
                "DoH response with mismatched QTYPE must be rejected");
        byte[] notDnsResponse = answer60.clone();
        notDnsResponse[2] = (byte) (notDnsResponse[2] & 0x7F);
        check(!PacketUtil.dnsResponseMatchesQuery(dnsA, 0, dnsA.length, notDnsResponse, 0, notDnsResponse.length),
                "DoH payload without QR response flag must be rejected");
        check(PacketUtil.dnsAnswerTtlMillis(answer60, 0, answer60.length) == 60000L,
                "DNS cache expiry must honor the answer TTL");
        byte[] answer0 = dnsAResponse(dnsA, 0);
        check(PacketUtil.dnsAnswerTtlMillis(answer0, 0, answer0.length) == 0L,
                "DNS responses with zero TTL must not be cached");

        // 1c) TCP reliability primitives: wrap arithmetic, reordering, SACK, RTO, and congestion.
        check(TcpReliability.distance(0xfffffff0L, 0x10L) == 32L,
                "TCP serial distance handles 32-bit wraparound");
        check(TcpReliability.before(0xfffffff0L, 0x10L),
                "TCP serial ordering handles 32-bit wraparound");
        TcpReliability.Reassembly reorder = new TcpReliability.Reassembly();
        check(reorder.offer(100L, 110L, "world".getBytes(StandardCharsets.US_ASCII)),
                "Out-of-order TCP segment is buffered");
        check(reorder.peekContiguous(100L, 64).length == 0,
                "Out-of-order data is not exposed across a sequence gap");
        check(reorder.offer(100L, 105L, "there".getBytes(StandardCharsets.US_ASCII)),
                "Second out-of-order segment is buffered");
        byte[] contiguous = reorder.peekContiguous(105L, 64);
        check(new String(contiguous, StandardCharsets.US_ASCII).equals("thereworld"),
                "Adjacent reordered TCP segments are reassembled in sequence order");
        long[][] sack = reorder.sackBlocks(100L, 4);
        check(sack.length == 2 && sack[0][0] == 105L && sack[1][0] == 110L,
                "SACK reports buffered out-of-order ranges");
        reorder.commit(105L, contiguous.length);
        check(reorder.bytes() == 0 && reorder.segments() == 0,
                "TCP reassembly commit releases bounded memory");
        check(reorder.offer(200L, 205L, new byte[8]), "TCP reassembly accepts bounded segment");
        check(reorder.offer(200L, 205L, new byte[8]), "TCP reassembly treats exact retransmit as duplicate");
        check(!reorder.offer(200L, 208L, new byte[8]),
                "TCP reassembly rejects overlapping segments to avoid ambiguous byte streams");
        check(TcpReliability.parseWindowScale(new byte[] { 1, 1, 3, 3, 7, 0 }) == 7,
                "TCP SYN option parser reads Window Scale");
        check(TcpReliability.parseWindowScale(new byte[] { 1, 1, 2, 4, 0 }) == -1,
                "TCP SYN option parser ignores absent Window Scale");
        check(TcpReliability.hasSackPermitted(new byte[] { 4, 2, 1, 1 }),
                "TCP SYN option parser recognizes SACK permitted");
        check(!TcpReliability.hasSackPermitted(new byte[] { 1, 1, 3, 3, 7, 0 }),
                "TCP SYN option parser does not infer SACK when absent");
        byte[] encodedSack = new byte[] {
                5, 18, 0, 0, 0, 100, 0, 0, 0, 120,
                0, 0, 0, (byte) 130, 0, 0, 0, (byte) 150, 0, 0
        };
        long[][] parsedSack = TcpReliability.parseSackBlocks(encodedSack);
        check(parsedSack.length == 2 && parsedSack[0][0] == 100L
                        && parsedSack[0][1] == 120L && parsedSack[1][0] == 130L,
                "TCP SACK parser decodes multiple blocks and wrap-safe sequence edges");
        check(TcpReliability.parseSackBlocks(new byte[] { 5, 9, 0, 0, 0, 1, 0, 0, 0, 2 }).length == 0,
                "TCP SACK parser rejects malformed block lengths");

        long[][] sackBlocks = new long[][] { { 110L, 120L }, { 130L, 140L } };
        byte[] sackOption = TcpReliability.buildSackOption(sackBlocks);
        check(sackOption.length == 20 && (sackOption[0] & 0xff) == 5
                        && (sackOption[1] & 0xff) == 18,
                "TCP SACK option encodes two blocks with legal padding");
        byte[] synAckWithOptions = PacketUtil.buildTcpPacketWithOptions(
                0x01020304, 443, 0x05060708, 50000, 77L, 99L,
                PacketUtil.TCP_SYN | PacketUtil.TCP_ACK, 65535,
                new byte[] { 1, 4, 2, 1, 3, 3, 0, 1 }, null, 0, 0);
        check(((synAckWithOptions[32] & 0xf0) >>> 4) == 8
                        && (synAckWithOptions[44] & 0xff) == 1
                        && (synAckWithOptions[45] & 0xff) == 4,
                "TCP SYN-ACK builder includes negotiated SACK and Window Scale options");
        check(PacketUtil.isValidTransportChecksum(synAckWithOptions, 20,
                        synAckWithOptions.length - 20, 0x01020304, 0x05060708, PacketUtil.PROTO_TCP),
                "TCP checksum remains valid with negotiated options");

        TcpReliability.RtoEstimator rto = new TcpReliability.RtoEstimator();
        check(rto.timeout() == 1000L, "TCP initial retransmission timeout is one second");
        rto.sample(120L);
        check(rto.timeout() >= TcpReliability.MIN_RTO_MS && rto.timeout() <= TcpReliability.MAX_RTO_MS,
                "TCP RTT estimator clamps retransmission timeout");
        long firstRto = rto.timeout();
        rto.onTimeout();
        check(rto.timeout() == Math.min(TcpReliability.MAX_RTO_MS, firstRto * 2),
                "TCP retransmission timeout uses exponential backoff");
        rto.sample(100L);
        check(rto.timeout() <= firstRto, "TCP forward progress resets timeout backoff");
        TcpReliability.Sender karnSender = new TcpReliability.Sender(1360);
        check(karnSender.track(7000L, new byte[200], 1000L), "Karn test sender tracks data");
        check(karnSender.acknowledge(7100L, 1100L) == 100,
                "Karn test sender accepts partial ACK");
        check(karnSender.retransmissionTimeoutMs() == 1000L,
                "Partial ACK must not produce an ambiguous RTT sample");
        check(karnSender.acknowledge(7200L, 1200L) == 100,
                "Karn test sender accepts final ACK");
        check(karnSender.retransmissionTimeoutMs() == 1000L,
                "Final ACK after partial ACK still obeys Karn's rule");

        TcpReliability.Congestion congestion = new TcpReliability.Congestion(1360);
        long initialCwnd = congestion.window();
        congestion.onAck(1360);
        check(congestion.window() > initialCwnd, "TCP congestion window grows on acknowledged data");
        congestion.onLoss();
        check(congestion.window() == 1360L && congestion.slowStartThreshold() >= 2720L,
                "TCP congestion response reduces cwnd and updates slow-start threshold");

        TcpReliability.Sender sender = new TcpReliability.Sender(1360);
        byte[] firstFlight = new byte[1000];
        byte[] secondFlight = new byte[500];
        check(sender.track(0xfffffff0L, firstFlight, 1000L),
                "TCP sender tracks first outstanding segment across sequence wrap");
        check(sender.track((0xfffffff0L + 1000L) & 0xffffffffL, secondFlight, 1001L),
                "TCP sender tracks contiguous outstanding segment");
        TcpReliability.Sender sackSender = new TcpReliability.Sender(1360);
        check(sackSender.track(1000L, new byte[100], 1000L), "SACK sender tracks first segment");
        check(sackSender.track(1100L, new byte[100], 1000L), "SACK sender tracks second segment");
        check(sackSender.track(1200L, new byte[100], 1000L), "SACK sender tracks third segment");
        long[][] receivedOutOfOrder = new long[][] { { 1100L, 1200L } };
        check(sackSender.noteDuplicateAck(1000L, receivedOutOfOrder, 1100L) == null,
                "First duplicate ACK records SACK state without retransmission");
        check(sackSender.noteDuplicateAck(1000L, receivedOutOfOrder, 1101L) == null,
                "Second duplicate ACK does not retransmit prematurely");
        TcpReliability.Sender.Transmission fastRetry =
                sackSender.noteDuplicateAck(1000L, receivedOutOfOrder, 1102L);
        check(fastRetry != null && fastRetry.sequence == 1000L,
                "Third duplicate ACK fast-retransmits the first unsacked hole");
        check(sackSender.congestionWindowBytes() > 1360L,
                "Fast retransmit enters Reno fast recovery rather than timeout collapse");
        TcpReliability.Sender priorSackRecovery = new TcpReliability.Sender(1360);
        check(priorSackRecovery.track(5000L, new byte[100], 1000L),
                "Prior-SACK recovery tracks missing segment");
        check(priorSackRecovery.track(5100L, new byte[100], 1000L),
                "Prior-SACK recovery tracks later segment");
        priorSackRecovery.markSacked(new long[][] { { 5100L, 5200L } });
        check(priorSackRecovery.hasSackedOutstanding(),
                "TCP sender retains prior SACK evidence for an unsacked hole");
        check(!TcpReliability.isFastRetransmitDuplicateAck(
                        5000L, 5000L, 0, 32768, 65535, new long[0][], false),
                "Window-update ACK without prior SACK evidence remains excluded");
        check(TcpReliability.isFastRetransmitDuplicateAck(
                        5000L, 5000L, 0, 32768, 65535, new long[0][], true),
                "Prior SACK evidence preserves duplicate ACK eligibility across a window update");
        check(TcpReliability.isFastRetransmitDuplicateAck(
                        1000L, 1000L, 0, 32768, 65535, receivedOutOfOrder, false),
                "SACK duplicate ACK qualifies despite advertised window update");
        check(!TcpReliability.isFastRetransmitDuplicateAck(
                        1000L, 1000L, 0, 32768, 65535, null, false),
                "Window-only ACK change does not count as duplicate ACK without SACK");
        check(!TcpReliability.isFastRetransmitDuplicateAck(
                        1001L, 1000L, 0, 32768, 65535, receivedOutOfOrder, false),
                "Forward cumulative ACK is never classified as duplicate");
        check(!TcpReliability.isFastRetransmitDuplicateAck(
                        1000L, 1000L, 1, 65535, 65535, receivedOutOfOrder, true),
                "ACK carrying payload is never classified as duplicate");
        TcpReliability.Sender renoSender = new TcpReliability.Sender(1000);
        check(renoSender.track(9000L, new byte[100], 1000L), "Reno test tracks first flight segment");
        check(renoSender.track(9100L, new byte[100], 1000L), "Reno test tracks second flight segment");
        check(renoSender.noteDuplicateAck(9000L, null, 1100L) == null
                        && renoSender.noteDuplicateAck(9000L, null, 1101L) == null,
                "Reno fast recovery waits for three duplicate ACKs");
        check(renoSender.noteDuplicateAck(9000L, null, 1102L) != null,
                "Reno fast recovery retransmits on the third duplicate ACK");
        long recoveryCwnd = renoSender.congestionWindowBytes();
        renoSender.noteDuplicateAck(9000L, null, 1103L);
        check(renoSender.congestionWindowBytes() == recoveryCwnd + 1000L,
                "Reno fast recovery inflates congestion window for each additional duplicate ACK");
        check(renoSender.acknowledge(9100L, 1200L) == 100,
                "Reno fast recovery exits on forward cumulative ACK");
        check(renoSender.congestionWindowBytes() < recoveryCwnd,
                "Reno fast recovery deflates congestion window to slow-start threshold on recovery ACK");

        TcpReliability.Sender timeoutScoreboard = new TcpReliability.Sender(1360);
        check(timeoutScoreboard.track(7000L, new byte[100], 1000L), "RTO scoreboard tracks first segment");
        check(timeoutScoreboard.track(7100L, new byte[100], 1000L), "RTO scoreboard tracks unsacked hole");
        check(timeoutScoreboard.track(7200L, new byte[100], 1000L), "RTO scoreboard tracks tail segment");
        timeoutScoreboard.markSacked(new long[][] { { 7000L, 7100L }, { 7200L, 7300L } });
        TcpReliability.Sender.Transmission holeRetry = timeoutScoreboard.pollExpired(3000L);
        check(holeRetry != null && holeRetry.sequence == 7100L,
                "RTO selects the oldest unsacked hole instead of retransmitting SACKed data");
        TcpReliability.Sender renegingProbe = new TcpReliability.Sender(1360);
        check(renegingProbe.track(8000L, new byte[100], 1000L), "SACK reneging test tracks data");
        renegingProbe.markSacked(new long[][] { { 8000L, 8100L } });
        TcpReliability.Sender.Transmission renegingRetry = renegingProbe.pollExpired(3000L);
        check(renegingRetry != null && renegingRetry.sequence == 8000L,
                "RTO probes oldest data when all SACK blocks may have been reneged");

        // Deterministic end-to-end loss/reordering simulation across sender scoreboard,
        // receiver reassembly, SACK feedback, fast retransmit, and cumulative recovery.
        TcpReliability.Sender networkSender = new TcpReliability.Sender(1360);
        TcpReliability.Reassembly networkReceiver = new TcpReliability.Reassembly();
        byte[][] flight = new byte[][] {
                new byte[100], new byte[100], new byte[100], new byte[100]
        };
        for (int n = 0; n < flight.length; n++) {
            java.util.Arrays.fill(flight[n], (byte) (n + 1));
            check(networkSender.track(1000L + n * 100L, flight[n], 2000L),
                    "Loss simulation tracks each in-flight TCP segment");
        }
        // The first segment is dropped. The following three arrive out of order.
        check(networkReceiver.offer(1000L, 1100L, flight[1]),
                "Receiver buffers the first reordered segment after simulated loss");
        check(networkReceiver.offer(1000L, 1200L, flight[2]),
                "Receiver buffers the second reordered segment after simulated loss");
        check(networkReceiver.offer(1000L, 1300L, flight[3]),
                "Receiver buffers the third reordered segment after simulated loss");
        long[][] networkSack = networkReceiver.sackBlocks(1000L, 4);
        check(networkSack.length == 3,
                "Receiver emits SACK scoreboard for all three out-of-order arrivals");
        check(networkSender.noteDuplicateAck(1000L, networkSack, 2100L) == null,
                "First duplicate ACK does not trigger recovery");
        check(networkSender.noteDuplicateAck(1000L, networkSack, 2101L) == null,
                "Second duplicate ACK does not trigger recovery");
        TcpReliability.Sender.Transmission recovered =
                networkSender.noteDuplicateAck(1000L, networkSack, 2102L);
        check(recovered != null && recovered.sequence == 1000L
                        && recovered.payload[0] == 1,
                "Third duplicate ACK retransmits exactly the simulated missing segment");
        check(networkReceiver.offer(1000L, recovered.sequence, recovered.payload),
                "Receiver accepts retransmitted missing segment");
        byte[] contiguousAfterRecovery = networkReceiver.peekContiguous(1100L, 400);
        check(contiguousAfterRecovery.length == 300,
                "Receiver releases the three buffered segments only after the gap is filled");
        networkReceiver.commit(1100L, contiguousAfterRecovery.length);
        check(networkReceiver.bytes() == 0 && networkReceiver.segments() == 0,
                "Receiver frees reassembly memory after successful recovery");
        check(networkSender.acknowledge(1400L, 2200L) == 400
                        && networkSender.inFlightBytes() == 0,
                "Cumulative ACK closes the recovered four-segment flight");

        TcpReliability.Sender duplicateResetSender = new TcpReliability.Sender(1360);
        check(duplicateResetSender.track(5000L, new byte[100], 1000L),
                "Duplicate ACK reset test tracks a segment");
        duplicateResetSender.noteDuplicateAck(5000L, null, 1001L);
        duplicateResetSender.noteDuplicateAck(5000L, null, 1002L);
        duplicateResetSender.resetDuplicateAcks();
        check(duplicateResetSender.noteDuplicateAck(5000L, null, 1003L) == null
                        && duplicateResetSender.noteDuplicateAck(5000L, null, 1004L) == null,
                "Non-qualifying ACK resets fast retransmit duplicate counter");
        check(duplicateResetSender.noteDuplicateAck(5000L, null, 1005L) != null,
                "Three fresh qualifying duplicate ACKs are required after reset");

        check(sender.inFlightBytes() == 1500L && sender.outstandingSegments() == 2,
                "TCP sender bounds and accounts outstanding data");
        check(sender.acknowledge(0xfffffff0L + 500L, 1100L) == 500,
                "TCP sender accepts partial cumulative ACK");
        check(sender.inFlightBytes() == 1000L,
                "Partial ACK trims only acknowledged bytes");
        check(sender.acknowledge((0xfffffff0L + 1500L) & 0xffffffffL, 1200L) == 1000,
                "TCP sender removes fully acknowledged data across wrap");
        check(sender.inFlightBytes() == 0L && sender.outstandingSegments() == 0,
                "TCP sender releases all acknowledged bytes");
        check(sender.track(3000L, new byte[100], 2000L),
                "TCP sender tracks retransmittable data");
        long senderRto = sender.retransmissionTimeoutMs();
        check(sender.pollExpired(2000L + senderRto - 1L) == null,
                "TCP sender does not retransmit before RTO expires");
        TcpReliability.Sender.Transmission retry = sender.pollExpired(2000L + senderRto);
        check(retry != null && retry.sequence == 3000L && retry.retransmissions == 1,
                "TCP sender retransmits oldest unacknowledged segment at RTO");
        check(sender.congestionWindowBytes() == 1360L,
                "TCP timeout invokes congestion loss response");
        long backedOffRto = sender.retransmissionTimeoutMs();
        check(backedOffRto == Math.min(TcpReliability.MAX_RTO_MS, senderRto * 2),
                "TCP retransmission doubles RTO after first timeout");
        TcpReliability.Sender.Transmission retryAgain =
                sender.pollExpired(2000L + senderRto + backedOffRto);
        check(retryAgain != null && retryAgain.sequence == 3000L
                        && retryAgain.retransmissions == 2,
                "TCP sender retries again after backed-off RTO");
        check(sender.acknowledge(3100L, 5100L) == 100,
                "TCP sender releases retransmitted bytes after cumulative ACK");
        check(sender.pollExpired(100_000L) == null,
                "TCP sender stops retransmitting after cumulative ACK");

        // 2) PacketUtil TCP/UDP/IPv4 checksum & DNS tests
        int srcIp = 0x0A6FDE01; // 10.111.222.1
        int dstIp = 0x01010101; // 1.1.1.1
        byte[] payload = "HELLO".getBytes("US-ASCII");
        byte[] tcp = PacketUtil.buildTcpPacket(srcIp, 51234, dstIp, 443, 1000L, 2000L,
                PacketUtil.TCP_PSH | PacketUtil.TCP_ACK, 32768, payload, 0, payload.length);
        check(tcp.length == 40 + payload.length, "TCP packet length check");
        check(PacketUtil.checksum(tcp, 0, 20, 0) == 0, "IPv4 header checksum valid");
        check(PacketUtil.transportChecksum(tcp, 20, tcp.length - 20, srcIp, dstIp, PacketUtil.PROTO_TCP) == 0,
                "TCP checksum valid");

        check(PacketUtil.isTcpAckInRange(105L, 100L, 120L),
                "TCP ACK inside sent sequence range is accepted");
        check(PacketUtil.isTcpAckInRange(100L, 100L, 120L),
                "Duplicate TCP ACK is accepted");
        check(!PacketUtil.isTcpAckInRange(121L, 100L, 120L),
                "Future TCP ACK beyond sent data is rejected");
        check(!PacketUtil.isTcpAckInRange(99L, 100L, 120L),
                "Stale TCP ACK before acknowledged sequence is rejected");
        check(PacketUtil.tcpWindowAvailable(100L, 110L, 30) == 20,
                "TCP receive window subtracts outstanding bytes");
        check(PacketUtil.tcpWindowAvailable(100L, 130L, 20) == 0,
                "TCP receive window does not go negative");
        check(PacketUtil.tcpWindowAvailable(100L, 110L, 0) == 0,
                "Zero TCP receive window blocks further download");
        check(PacketUtil.isTcpAckInRange(5L, 0xFFFFFFF0L, 0x10L),
                "TCP ACK range handles sequence number wraparound");
        check(PacketUtil.tcpWindowAvailable(0xFFFFFFF0L, 0x10L, 64) == 32,
                "TCP receive window handles sequence number wraparound");

        byte[] udp = PacketUtil.buildUdpPacket(srcIp, 53000, dstIp, 53, payload, 0, payload.length);
        check(PacketUtil.checksum(udp, 0, 20, 0) == 0, "UDP IPv4 header checksum valid");
        check(PacketUtil.transportChecksum(udp, 20, udp.length - 20, srcIp, dstIp, PacketUtil.PROTO_UDP) == 0,
                "UDP checksum valid");

        check(PacketUtil.isValidIpv4HeaderChecksum(tcp, 20),
                "IPv4 header validator accepts a correct checksum");
        byte[] badIpHeader = tcp.clone();
        badIpHeader[12] ^= 0x01;
        check(!PacketUtil.isValidIpv4HeaderChecksum(badIpHeader, 20),
                "IPv4 header validator rejects a corrupted header");
        check(PacketUtil.isValidTransportChecksum(tcp, 20, tcp.length - 20,
                        srcIp, dstIp, PacketUtil.PROTO_TCP),
                "TCP transport validator accepts a correct checksum");
        byte[] badTcp = tcp.clone();
        badTcp[badTcp.length - 1] ^= 0x01;
        check(!PacketUtil.isValidTransportChecksum(badTcp, 20, badTcp.length - 20,
                        srcIp, dstIp, PacketUtil.PROTO_TCP),
                "TCP transport validator rejects a corrupted segment");
        check(PacketUtil.isValidTransportChecksum(udp, 20, udp.length - 20,
                        srcIp, dstIp, PacketUtil.PROTO_UDP),
                "UDP transport validator accepts a correct checksum");
        byte[] maximumUdpPayload = new byte[65507];
        for (int i = 0; i < maximumUdpPayload.length; i++) maximumUdpPayload[i] = (byte) (i * 31);
        byte[] maximumUdpPacket = PacketUtil.buildUdpPacket(
                srcIp, 53001, dstIp, 9000, maximumUdpPayload, 0, maximumUdpPayload.length);
        check(maximumUdpPacket.length == 65535
                        && PacketUtil.readU16(maximumUdpPacket, 2) == 65535,
                "Maximum legal IPv4 UDP payload produces a full 65,535-byte IP packet");
        check(PacketUtil.isValidIpv4HeaderChecksum(maximumUdpPacket, 20),
                "Maximum-size UDP packet retains a valid IPv4 header checksum");
        check(PacketUtil.isValidTransportChecksum(maximumUdpPacket, 20,
                        maximumUdpPacket.length - 20, srcIp, dstIp, PacketUtil.PROTO_UDP),
                "Maximum-size UDP packet retains a valid pseudo-header transport checksum");

        byte[] zeroChecksumUdp = udp.clone();
        zeroChecksumUdp[26] = 0;
        zeroChecksumUdp[27] = 0;
        check(PacketUtil.isValidTransportChecksum(zeroChecksumUdp, 20, zeroChecksumUdp.length - 20,
                        srcIp, dstIp, PacketUtil.PROTO_UDP),
                "IPv4 UDP zero checksum remains valid");
        byte[] badUdp = udp.clone();
        badUdp[badUdp.length - 1] ^= 0x01;
        check(!PacketUtil.isValidTransportChecksum(badUdp, 20, badUdp.length - 20,
                        srcIp, dstIp, PacketUtil.PROTO_UDP),
                "UDP transport validator rejects a corrupted datagram");

        // 2b) Hotspot proxy SSRF guard: reject local, link-local, CGNAT and ULA targets.
        check(!HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("127.0.0.1")),
                "Proxy must reject loopback destinations");
        check(!HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("10.0.0.1")),
                "Proxy must reject RFC1918 destinations");
        check(!HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("169.254.169.254")),
                "Proxy must reject link-local metadata destinations");
        check(!HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("100.64.0.1")),
                "Proxy must reject carrier-grade NAT destinations");
        check(!HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("fd00::1")),
                "Proxy must reject IPv6 unique-local destinations");
        check(!HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("::1")),
                "Proxy must reject IPv6 loopback destinations");
        check(HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("1.1.1.1")),
                "Proxy must allow public IPv4 destinations");
        check(HotspotProxyServer.isPublicProxyAddress(InetAddress.getByName("2606:4700:4700::1111")),
                "Proxy must allow public IPv6 destinations");

        // Shizuku shell is restricted to a fixed allowlist; shell metacharacter injection is rejected.
        check(ShizukuHelper.isAllowedShellCommand("pm disable-user --user 0 com.example.app && am force-stop com.example.app"),
                "Shizuku allowlist accepts the exact freeze operation");
        check(ShizukuHelper.isAllowedShellCommand("tc qdisc show dev wlan1"),
                "Shizuku allowlist accepts read-only tc inspection");
        check(!ShizukuHelper.isAllowedShellCommand("sh -c id"),
                "Shizuku allowlist rejects arbitrary shell commands");
        check(!ShizukuHelper.isAllowedShellCommand("pm disable-user --user 0 com.example.app; rm -rf /"),
                "Shizuku allowlist rejects shell metacharacter injection");

        // 3) AdBlockList Web + OEM + Custom + Whitelist
        check(AdBlockList.isBlocked("pagead2.googlesyndication.com"), "Web ads blocked");
        check(AdBlockList.isOemSystemAdBlocked("ads.oppomobile.com"), "Oppo/ColorOS OEM ads blocked");
        check(AdBlockList.isOemSystemAdBlocked("samsungads.com"), "Samsung OEM ads blocked");
        check(AdBlockList.isOemSystemAdBlocked("ad.xiaomi.com"), "Xiaomi OEM ads blocked");
        check(!AdBlockList.isBlocked("whatsapp.com"), "WhatsApp whitelisted");
        check(!AdBlockList.isBlocked("youtube.com"), "YouTube whitelisted");

        Set<String> custom = new HashSet<>(Collections.singletonList("https://www.TikTok.com/feed"));
        AdBlockList.setCustomDomains(custom);
        check(AdBlockList.isCustomBlocked("api.tiktok.com"), "Custom domain normalized & matched");

        System.out.println("ALL THROTTLE-V2 SELF-TESTS PASSED!");
    }
}
