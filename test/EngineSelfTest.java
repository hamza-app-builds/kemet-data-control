import com.hamza.kemet.datacontrol.AdBlockList;
import com.hamza.kemet.datacontrol.PacketUtil;
import com.hamza.kemet.datacontrol.TokenBucket;

import java.nio.charset.StandardCharsets;

public final class EngineSelfTest {
    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    public static void main(String[] args) throws Exception {
        int srcIp = 0x0A6FDE01; // 10.111.222.1
        int dstIp = 0x08080808; // 8.8.8.8

        // 1) TCP SYN-ACK with MSS=1360 & RFC 1071 checksum verification
        byte[] synAck = PacketUtil.buildTcpPacket(
                dstIp, 443, srcIp, 54321,
                1000L, 2001L,
                PacketUtil.TCP_SYN | PacketUtil.TCP_ACK, 65535,
                null, 0, 0);
        assertTrue(synAck.length == 44, "SYN-ACK with MSS option must be 44 bytes");
        assertTrue(PacketUtil.checksum(synAck, 0, 20, 0) == 0, "IPv4 checksum on SYN-ACK must verify to 0");
        assertTrue(PacketUtil.transportChecksum(synAck, 20, 24, dstIp, srcIp, PacketUtil.PROTO_TCP) == 0,
                "TCP checksum on SYN-ACK must verify to 0");
        assertTrue(PacketUtil.readU16(synAck, 42) == 1360, "TCP MSS option must be 1360");

        // 2) TCP PSH+ACK data packet with odd-length payload (tests odd-byte padding in checksum!)
        byte[] payload = "Hello Kemet Data Control 100KB/s!".getBytes(StandardCharsets.UTF_8); // 33 bytes (odd)
        byte[] dataPkt = PacketUtil.buildTcpPacket(
                dstIp, 443, srcIp, 54321,
                1001L, 2001L,
                PacketUtil.TCP_PSH | PacketUtil.TCP_ACK, 65535,
                payload, 0, payload.length);
        assertTrue(dataPkt.length == 40 + payload.length, "Data packet length mismatch");
        assertTrue(PacketUtil.checksum(dataPkt, 0, 20, 0) == 0, "IPv4 checksum on data packet must verify to 0");
        assertTrue(PacketUtil.transportChecksum(dataPkt, 20, 20 + payload.length, dstIp, srcIp, PacketUtil.PROTO_TCP) == 0,
                "TCP checksum on odd-length data packet must verify to 0");

        // 3) UDP packet + DNS QNAME parser + AdBlockList + NXDOMAIN craft
        byte[] dnsQuery = buildSampleDnsQuery("ads.tiktok.com");
        String domain = PacketUtil.parseDnsQueryDomain(dnsQuery, 0, dnsQuery.length);
        assertTrue("ads.tiktok.com".equals(domain), "Parsed DNS domain mismatch: " + domain);
        assertTrue(AdBlockList.isBlocked("ads.tiktok.com"), "ads.tiktok.com must be blocked");
        assertTrue(AdBlockList.isBlocked("pagead2.googlesyndication.com"), "googlesyndication ad must be blocked");
        assertTrue(!AdBlockList.isBlocked("www.youtube.com"), "youtube.com must NEVER be blocked");
        assertTrue(!AdBlockList.isBlocked("web.whatsapp.com"), "whatsapp must NEVER be blocked");

        byte[] nx = PacketUtil.buildDnsNxDomainResponse(dnsQuery, 0, dnsQuery.length);
        assertTrue((PacketUtil.readU16(nx, 2) & 0x800F) == 0x8003, "DNS response must be QR=1 RCODE=NXDOMAIN(3)");
        byte[] udpPkt = PacketUtil.buildUdpPacket(dstIp, 53, srcIp, 51234, nx, 0, nx.length);
        assertTrue(PacketUtil.checksum(udpPkt, 0, 20, 0) == 0, "UDP IPv4 checksum must verify to 0");
        assertTrue(PacketUtil.transportChecksum(udpPkt, 20, 8 + nx.length, dstIp, srcIp, PacketUtil.PROTO_UDP) == 0,
                "UDP transport checksum must verify to 0");

        // 4) TokenBucket minimum 100 KB/s clamp + pacing test
        TokenBucket tb = new TokenBucket(50); // below floor -> must clamp to 100 KB/s!
        assertTrue(tb.getLimitKBps() == 100, "TokenBucket must clamp floor to 100 KB/s, got " + tb.getLimitKBps());
        long t0 = System.currentTimeMillis();
        int sent = 0;
        int target = 60 * 1024; // 60 KB at 100 KB/s (25 KB initial burst + 35 KB paced ~ 350ms)
        while (sent < target) {
            int avail = tb.availableForRead(1360);
            if (avail > 0) {
                tb.consume(avail);
                sent += avail;
            } else {
                long w = tb.getWaitMs(1024);
                Thread.sleep(Math.min(w, 20));
            }
        }
        long elapsedMs = System.currentTimeMillis() - t0;
        assertTrue(elapsedMs >= 260 && elapsedMs <= 700,
                "100 KB/s pacing timing out of expected 260..700ms window: " + elapsedMs + "ms");

        // 5) IPv6 AAAA DNS query -> empty NODATA (fixes Facebook Reels IPv6 bypass!)
        byte[] aaaaQ = buildSampleDnsQuery("video.fcai19-1.fna.fbcdn.net", 28);
        assertTrue(PacketUtil.isDnsAaaaQuery(aaaaQ, 0, aaaaQ.length), "Must detect QTYPE=28 AAAA");
        assertTrue(!PacketUtil.isDnsAaaaQuery(dnsQuery, 0, dnsQuery.length), "Must NOT flag QTYPE=1 A as AAAA");
        byte[] nodata = PacketUtil.buildDnsEmptyNoDataResponse(aaaaQ, 0, aaaaQ.length);
        assertTrue((PacketUtil.readU16(nodata, 2) & 0x800F) == 0x8000, "NODATA must be QR=1 RCODE=0");
        assertTrue(PacketUtil.readU16(nodata, 6) == 0, "NODATA ANCOUNT must be 0");

        // 6) 180p Video Lock (45 KB/s) TokenBucket mode
        TokenBucket tb180 = new TokenBucket(100);
        tb180.setLimitKBps(45, true);
        assertTrue(tb180.getLimitKBps() == 45, "180p mode must allow 45 KB/s");

        // 7) v5.0 Phone OEM System AdBlocker (Oppo/ColorOS, Samsung, Xiaomi) + Safe Whitelist
        assertTrue(AdBlockList.isOemSystemAdBlocked("adx.ads.oppomobile.com"), "Oppo stock app ad must be blocked");
        assertTrue(AdBlockList.isOemSystemAdBlocked("ads.heytapmobile.com"), "HeyTap stock ad must be blocked");
        assertTrue(AdBlockList.isOemSystemAdBlocked("samsungads.com"), "Samsung stock ad must be blocked");
        assertTrue(AdBlockList.isOemSystemAdBlocked("api.ad.xiaomi.com"), "Xiaomi stock ad must be blocked");
        assertTrue(!AdBlockList.isOemSystemAdBlocked("web.whatsapp.com"), "WhatsApp must stay whitelisted");
        assertTrue(!AdBlockList.isOemSystemAdBlocked("rr1---sn.googlevideo.com"), "YouTube video playback must stay whitelisted");

        // 8) v5.0 3araby Browser Pro URL AdFilter & Media Sniffer
        assertTrue(AdBlockList.isBrowserAdUrl("https://www.youtube.com/pagead/adview?ai=123"), "YouTube ad endpoint must be blocked");
        assertTrue(!AdBlockList.isBrowserAdUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"), "YouTube watch page must NOT be blocked");
        assertTrue("dQw4w9WgXcQ".equals(com.hamza.kemet.datacontrol.MediaExtractorHelper.extractYouTubeId("https://m.youtube.com/watch?v=dQw4w9WgXcQ")), "YouTube ID extraction");
        assertTrue("abc12345678".equals(com.hamza.kemet.datacontrol.MediaExtractorHelper.extractYouTubeId("https://youtube.com/shorts/abc12345678?feature=share")), "YouTube Shorts ID extraction");
        assertTrue(com.hamza.kemet.datacontrol.MediaExtractorHelper.isLikelyMediaUrl("https://video.fcai19.fbcdn.net/v/t42/sample.mp4"), "Facebook Reels MP4 sniffer");

        System.out.println("ALL v5.0 ENGINE + BROWSER SELF-TESTS PASSED 100%! (RFC1071 checksums, MSS=1360, IPv6 AAAA NODATA, OEM AdBlock=" + AdBlockList.getTotalRuleCount() + " rules, Browser AdFilter, Snaptube Extractor, 45KB/s & 100KB/s paced 60KB in " + elapsedMs + "ms)");
    }

    private static byte[] buildSampleDnsQuery(String host) {
        return buildSampleDnsQuery(host, 1);
    }

    private static byte[] buildSampleDnsQuery(String host, int qtype) {
        String[] parts = host.split("\\.");
        int qLen = 1;
        for (String p : parts) qLen += 1 + p.length();
        byte[] b = new byte[12 + qLen + 4];
        PacketUtil.writeU16(b, 0, 0x1234);
        PacketUtil.writeU16(b, 2, 0x0100);
        PacketUtil.writeU16(b, 4, 1);
        int off = 12;
        for (String p : parts) {
            b[off++] = (byte) p.length();
            byte[] pb = p.getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(pb, 0, b, off, pb.length);
            off += pb.length;
        }
        b[off++] = 0;
        PacketUtil.writeU16(b, off, qtype);
        PacketUtil.writeU16(b, off + 2, 1);
        return b;
    }
}
