package com.hamza.kemet.throttle;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Pure-Java IPv4 / TCP / UDP / DNS packet parser, builder & RFC 1071 checksum engine.
 * Zero external dependencies, verified by automated unit tests before APK packaging.
 */
public final class PacketUtil {
    public static final int PROTO_TCP = 6;
    public static final int PROTO_UDP = 17;

    public static final int TCP_FIN = 0x01;
    public static final int TCP_SYN = 0x02;
    public static final int TCP_RST = 0x04;
    public static final int TCP_PSH = 0x08;
    public static final int TCP_ACK = 0x10;

    private static int ipIdCounter = 1;

    private PacketUtil() {}

    public static int readU16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    public static long readU32(byte[] buf, int off) {
        return ((long) (buf[off] & 0xFF) << 24)
             | ((long) (buf[off + 1] & 0xFF) << 16)
             | ((long) (buf[off + 2] & 0xFF) << 8)
             | ((long) (buf[off + 3] & 0xFF));
    }

    public static void writeU16(byte[] buf, int off, int val) {
        buf[off] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 1] = (byte) (val & 0xFF);
    }

    public static void writeU32(byte[] buf, int off, long val) {
        buf[off] = (byte) ((val >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 3] = (byte) (val & 0xFF);
    }

    public static int readIpInt(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24)
             | ((buf[off + 1] & 0xFF) << 16)
             | ((buf[off + 2] & 0xFF) << 8)
             | (buf[off + 3] & 0xFF);
    }

    public static InetAddress intToInet4(int ip) {
        byte[] b = new byte[] {
            (byte) ((ip >>> 24) & 0xFF),
            (byte) ((ip >>> 16) & 0xFF),
            (byte) ((ip >>> 8) & 0xFF),
            (byte) (ip & 0xFF)
        };
        try {
            return InetAddress.getByAddress(b);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Strict dotted-quad parser for test/configuration endpoints; never resolves DNS. */
    public static int parseIpv4(String value) {
        if (value == null) throw new IllegalArgumentException("IPv4 address is required");
        String[] parts = value.trim().split("\\.", -1);
        if (parts.length != 4) throw new IllegalArgumentException("Invalid IPv4 address: " + value);
        int out = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                throw new IllegalArgumentException("Invalid IPv4 address: " + value);
            }
            int octet = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') throw new IllegalArgumentException("Invalid IPv4 address: " + value);
                octet = octet * 10 + (c - '0');
            }
            if (octet > 255) throw new IllegalArgumentException("Invalid IPv4 address: " + value);
            out = (out << 8) | octet;
        }
        return out;
    }

    public static String ipToString(int ip) {
        return ((ip >>> 24) & 0xFF) + "." + ((ip >>> 16) & 0xFF) + "."
             + ((ip >>> 8) & 0xFF) + "." + (ip & 0xFF);
    }

    /** RFC 1071 one's-complement checksum over byte slice. */
    public static int checksum(byte[] buf, int off, int len, long seedSum) {
        long sum = seedSum;
        int i = off;
        int end = off + len;
        while (i + 1 < end) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (buf[i] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >>> 16);
        }
        return (int) (~sum & 0xFFFF);
    }

    public static int ipv4HeaderChecksum(byte[] pkt, int ihlBytes) {
        int prev = readU16(pkt, 10);
        pkt[10] = 0;
        pkt[11] = 0;
        int cs = checksum(pkt, 0, ihlBytes, 0);
        writeU16(pkt, 10, prev);
        return cs;
    }

    public static long pseudoHeaderSum(int srcIp, int dstIp, int proto, int l4Len) {
        long sum = 0;
        sum += (srcIp >>> 16) & 0xFFFF;
        sum += srcIp & 0xFFFF;
        sum += (dstIp >>> 16) & 0xFFFF;
        sum += dstIp & 0xFFFF;
        sum += proto & 0xFF;
        sum += l4Len & 0xFFFF;
        return sum;
    }

    public static int transportChecksum(byte[] pkt, int ipHdrLen, int l4Len, int srcIp, int dstIp, int proto) {
        long pseudo = pseudoHeaderSum(srcIp, dstIp, proto, l4Len);
        return checksum(pkt, ipHdrLen, l4Len, pseudo);
    }

    /** Validate an IPv4 header, including its complete checksum and IHL bounds. */
    public static boolean isValidIpv4HeaderChecksum(byte[] pkt, int ihlBytes) {
        return pkt != null && ihlBytes >= 20 && ihlBytes <= 60
                && ihlBytes <= pkt.length
                && ((pkt[0] & 0x0F) * 4) == ihlBytes
                && checksum(pkt, 0, ihlBytes, 0) == 0;
    }

    /**
     * Validate a TCP/UDP checksum over the exact IPv4 payload.
     * A zero UDP checksum is valid for IPv4 (RFC 768); TCP checksums are mandatory.
     */
    /** Sequence-space helpers for the synthetic TCP endpoint (RFC 793 serial arithmetic). */
    public static boolean isTcpAckInRange(long ack, long lastAck, long nextSeq) {
        final long mask = 0xFFFFFFFFL;
        long sent = (nextSeq - lastAck) & mask;
        long advance = (ack - lastAck) & mask;
        return sent < 0x80000000L && advance <= sent;
    }

    /** Bytes the peer is currently permitting us to have in flight. */
    public static int tcpWindowAvailable(long lastAck, long nextSeq, int advertisedWindow) {
        if (advertisedWindow <= 0) return 0;
        long outstanding = (nextSeq - lastAck) & 0xFFFFFFFFL;
        if (outstanding >= 0x80000000L) return 0;
        return (int) Math.max(0L, (long) advertisedWindow - outstanding);
    }

    public static boolean isValidTransportChecksum(byte[] pkt, int ipHdrLen, int l4Len,
                                                   int srcIp, int dstIp, int proto) {
        if (pkt == null || ipHdrLen < 20 || l4Len < 8
                || ipHdrLen > pkt.length || l4Len > pkt.length - ipHdrLen) return false;
        if (proto == PROTO_TCP) {
            if (l4Len < 20) return false;
            int tcpHeaderLen = ((pkt[ipHdrLen + 12] & 0xF0) >>> 4) * 4;
            if (tcpHeaderLen < 20 || tcpHeaderLen > l4Len) return false;
        } else if (proto == PROTO_UDP) {
            if (l4Len < 8 || readU16(pkt, ipHdrLen + 4) != l4Len) return false;
            if (readU16(pkt, ipHdrLen + 6) == 0) return true;
        } else {
            return false;
        }
        return transportChecksum(pkt, ipHdrLen, l4Len, srcIp, dstIp, proto) == 0;
    }

    /**
     * Build a complete IPv4 + TCP packet ready to write directly to Android TUN fd.
     * Adds MSS=1360 TCP option automatically on SYN packets so segments fit cleanly inside MTU 1500.
     */
    public static byte[] buildTcpPacket(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            long seqNum, long ackNum,
            int flags, int windowSize,
            byte[] payload, int payloadOff, int payloadLen) {
        return buildTcpPacketWithOptions(srcIp, srcPort, dstIp, dstPort, seqNum, ackNum,
                flags, windowSize, null, payload, payloadOff, payloadLen);
    }

    public static byte[] buildTcpPacketWithOptions(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            long seqNum, long ackNum,
            int flags, int windowSize, byte[] tcpOptions,
            byte[] payload, int payloadOff, int payloadLen) {
        return buildTcpPacketWithOptionsInternal(srcIp, srcPort, dstIp, dstPort,
                seqNum, ackNum, flags, windowSize, tcpOptions, payload, payloadOff, payloadLen,
                (flags & TCP_SYN) != 0, 1360);
    }

    /** Builds TCP with the caller's exact options; used when translating an existing SYN. */
    public static byte[] buildTcpPacketWithOptionsExact(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            long seqNum, long ackNum,
            int flags, int windowSize, byte[] tcpOptions,
            byte[] payload, int payloadOff, int payloadLen) {
        return buildTcpPacketWithOptionsInternal(srcIp, srcPort, dstIp, dstPort,
                seqNum, ackNum, flags, windowSize, tcpOptions, payload, payloadOff, payloadLen,
                false, 0);
    }

    private static byte[] buildTcpPacketWithOptionsInternal(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            long seqNum, long ackNum,
            int flags, int windowSize, byte[] tcpOptions,
            byte[] payload, int payloadOff, int payloadLen,
            boolean addMss, int mss) {
        int optionLen = tcpOptions == null ? 0 : tcpOptions.length;
        if (optionLen > 40 || (optionLen & 3) != 0) throw new IllegalArgumentException("Invalid TCP option length");
        if (addMss && optionLen > 36) throw new IllegalArgumentException("SYN options exceed TCP header limit");
        int ipHdrLen = 20;
        int tcpHdrLen = 20 + (addMss ? 4 : 0) + optionLen;
        int pLen = (payload != null && payloadLen > 0) ? payloadLen : 0;
        int totalLen = ipHdrLen + tcpHdrLen + pLen;
        byte[] pkt = new byte[totalLen];

        // IPv4 Header
        pkt[0] = 0x45; // Version 4, IHL 5 (20 bytes)
        pkt[1] = 0x00;
        writeU16(pkt, 2, totalLen);
        int id = (ipIdCounter++) & 0xFFFF;
        writeU16(pkt, 4, id);
        writeU16(pkt, 6, 0x4000); // Don't Fragment
        pkt[8] = 64; // TTL
        pkt[9] = (byte) PROTO_TCP;
        writeU16(pkt, 10, 0);
        writeU32(pkt, 12, srcIp & 0xFFFFFFFFL);
        writeU32(pkt, 16, dstIp & 0xFFFFFFFFL);
        int ipCs = checksum(pkt, 0, ipHdrLen, 0);
        writeU16(pkt, 10, ipCs);

        // TCP Header
        int t = ipHdrLen;
        writeU16(pkt, t, srcPort);
        writeU16(pkt, t + 2, dstPort);
        writeU32(pkt, t + 4, seqNum & 0xFFFFFFFFL);
        writeU32(pkt, t + 8, ackNum & 0xFFFFFFFFL);
        pkt[t + 12] = (byte) ((tcpHdrLen / 4) << 4);
        pkt[t + 13] = (byte) (flags & 0x3F);
        writeU16(pkt, t + 14, Math.max(0, Math.min(65535, windowSize)));
        writeU16(pkt, t + 16, 0); // checksum placeholder
        writeU16(pkt, t + 18, 0); // urgent ptr
        int optionOffset = t + 20;
        if (addMss) {
            pkt[optionOffset] = 0x02; // Kind: MSS
            pkt[optionOffset + 1] = 0x04; // Length: 4
            writeU16(pkt, optionOffset + 2, mss); // advertised MSS
            optionOffset += 4;
        }
        if (optionLen > 0) System.arraycopy(tcpOptions, 0, pkt, optionOffset, optionLen);
        if (pLen > 0) {
            System.arraycopy(payload, payloadOff, pkt, ipHdrLen + tcpHdrLen, pLen);
        }

        int tcpCs = transportChecksum(pkt, ipHdrLen, tcpHdrLen + pLen, srcIp, dstIp, PROTO_TCP);
        writeU16(pkt, t + 16, tcpCs);
        return pkt;
    }

    /** Build a complete IPv4 + UDP packet ready to write directly to Android TUN fd. */
    public static byte[] buildUdpPacket(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            byte[] payload, int payloadOff, int payloadLen) {

        int ipHdrLen = 20;
        int udpLen = 8 + payloadLen;
        int totalLen = ipHdrLen + udpLen;
        byte[] pkt = new byte[totalLen];

        // IPv4 Header
        pkt[0] = 0x45;
        pkt[1] = 0x00;
        writeU16(pkt, 2, totalLen);
        int id = (ipIdCounter++) & 0xFFFF;
        writeU16(pkt, 4, id);
        writeU16(pkt, 6, 0x4000);
        pkt[8] = 64;
        pkt[9] = (byte) PROTO_UDP;
        writeU16(pkt, 10, 0);
        writeU32(pkt, 12, srcIp & 0xFFFFFFFFL);
        writeU32(pkt, 16, dstIp & 0xFFFFFFFFL);
        writeU16(pkt, 10, checksum(pkt, 0, ipHdrLen, 0));

        // UDP Header
        int u = ipHdrLen;
        writeU16(pkt, u, srcPort);
        writeU16(pkt, u + 2, dstPort);
        writeU16(pkt, u + 4, udpLen);
        writeU16(pkt, u + 6, 0);
        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, payloadOff, pkt, u + 8, payloadLen);
        }
        int udpCs = transportChecksum(pkt, ipHdrLen, udpLen, srcIp, dstIp, PROTO_UDP);
        writeU16(pkt, u + 6, udpCs == 0 ? 0xFFFF : udpCs);
        return pkt;
    }

    /** Extract QNAME domain from a raw DNS UDP payload (returns lowercase domain or null). */
    public static String parseDnsQueryDomain(byte[] dns, int off, int len) {
        if (dns == null || len < 17) return null;
        int flags = readU16(dns, off + 2);
        if ((flags & 0x8000) != 0) return null; // response, not query
        int qdCount = readU16(dns, off + 4);
        if (qdCount < 1) return null;

        StringBuilder sb = new StringBuilder();
        int idx = off + 12;
        int end = off + len;
        int guard = 0;
        while (idx < end && guard++ < 64) {
            int labelLen = dns[idx] & 0xFF;
            if (labelLen == 0) break;
            if ((labelLen & 0xC0) != 0) return null; // pointer not expected in query QNAME
            idx++;
            if (idx + labelLen > end) return null;
            if (sb.length() > 0) sb.append('.');
            for (int i = 0; i < labelLen; i++) {
                char c = (char) (dns[idx + i] & 0xFF);
                sb.append(Character.toLowerCase(c));
            }
            idx += labelLen;
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /** Cache key includes the first question's QNAME, QTYPE and QCLASS. Multi-question packets are not cached. */
    public static String dnsQuestionCacheKey(byte[] dns, int off, int len) {
        if (dns == null || off < 0 || len < 17 || off + len > dns.length) return null;
        if ((readU16(dns, off + 2) & 0x8000) != 0 || readU16(dns, off + 4) != 1) return null;
        String domain = parseDnsQueryDomain(dns, off, len);
        if (domain == null) return null;
        int idx = off + 12;
        int end = off + len;
        int guard = 0;
        while (idx < end && guard++ < 128) {
            int label = dns[idx] & 0xFF;
            if (label == 0) { idx++; break; }
            if ((label & 0xC0) != 0 || label > 63 || idx + 1 + label > end) return null;
            idx += 1 + label;
        }
        if (idx + 4 > end) return null;
        int qtype = readU16(dns, idx);
        int qclass = readU16(dns, idx + 2);
        return domain + "|" + qtype + "|" + qclass;
    }

    /** Accept only the RFC 8484 DNS message media type (optional parameters are allowed). */
    public static boolean isDnsMessageContentType(String contentType) {
        if (contentType == null) return false;
        String value = contentType.trim();
        int separator = value.indexOf(';');
        if (separator >= 0) value = value.substring(0, separator).trim();
        return "application/dns-message".equalsIgnoreCase(value);
    }

    /** Validates that a DoH response is a response to the exact single-question DNS query. */
    public static boolean dnsResponseMatchesQuery(byte[] query, int queryOff, int queryLen,
                                                  byte[] response, int responseOff, int responseLen) {
        if (query == null || response == null
                || queryOff < 0 || responseOff < 0
                || queryLen < 17 || responseLen < 17
                || queryOff + queryLen > query.length
                || responseOff + responseLen > response.length) return false;

        int queryFlags = readU16(query, queryOff + 2);
        int responseFlags = readU16(response, responseOff + 2);
        if ((queryFlags & 0x8000) != 0 || (responseFlags & 0x8000) == 0) return false;
        if ((queryFlags & 0x7800) != (responseFlags & 0x7800)) return false;
        if (readU16(query, queryOff + 4) != 1
                || readU16(response, responseOff + 4) != 1) return false;
        if (readU16(query, queryOff) != readU16(response, responseOff)) return false;

        String queryKey = dnsQuestionCacheKey(query, queryOff, queryLen);
        if (queryKey == null) return false;

        byte[] normalizedResponse = new byte[responseLen];
        System.arraycopy(response, responseOff, normalizedResponse, 0, responseLen);
        normalizedResponse[2] = (byte) (normalizedResponse[2] & 0x7F);
        String responseKey = dnsQuestionCacheKey(normalizedResponse, 0, normalizedResponse.length);
        return queryKey.equals(responseKey);
    }

    /** Returns the minimum answer-section TTL in milliseconds, or 0 for uncacheable responses. */
    public static long dnsAnswerTtlMillis(byte[] dns, int off, int len) {
        if (dns == null || off < 0 || len < 12 || off + len > dns.length) return 0L;
        if ((readU16(dns, off + 2) & 0x8000) == 0 || (readU16(dns, off + 2) & 0x000F) != 0) return 0L;
        int questions = readU16(dns, off + 4);
        int answers = readU16(dns, off + 6);
        if (questions < 1 || answers < 1) return 0L;
        int end = off + len;
        int idx = off + 12;
        for (int i = 0; i < questions; i++) {
            idx = skipDnsName(dns, idx, end);
            if (idx < 0 || idx + 4 > end) return 0L;
            idx += 4;
        }
        long minTtl = Long.MAX_VALUE;
        for (int i = 0; i < answers; i++) {
            idx = skipDnsName(dns, idx, end);
            if (idx < 0 || idx + 10 > end) return 0L;
            long ttl = ((long) (dns[idx + 4] & 0xFF) << 24)
                    | ((long) (dns[idx + 5] & 0xFF) << 16)
                    | ((long) (dns[idx + 6] & 0xFF) << 8)
                    | (long) (dns[idx + 7] & 0xFF);
            int rdLength = readU16(dns, idx + 8);
            idx += 10;
            if (idx + rdLength > end) return 0L;
            if (ttl < minTtl) minTtl = ttl;
            idx += rdLength;
        }
        if (minTtl == Long.MAX_VALUE || minTtl <= 0L) return 0L;
        return Math.min(minTtl, 86400L) * 1000L;
    }

    private static int skipDnsName(byte[] dns, int idx, int end) {
        int guard = 0;
        while (idx < end && guard++ < 128) {
            int label = dns[idx] & 0xFF;
            if (label == 0) return idx + 1;
            if ((label & 0xC0) == 0xC0) return idx + 2 <= end ? idx + 2 : -1;
            if ((label & 0xC0) != 0 || label > 63 || idx + 1 + label > end) return -1;
            idx += 1 + label;
        }
        return -1;
    }

    /** Craft an instant DNS NXDOMAIN response for a blocked ad/tracker query. */
    public static byte[] buildDnsNxDomainResponse(byte[] query, int off, int len) {
        if (query == null || len < 12) return null;
        byte[] resp = new byte[len];
        System.arraycopy(query, off, resp, 0, len);
        // Set QR=1 (response), RD preserved, RA=1, RCODE=3 (NXDOMAIN)
        int reqFlags = readU16(resp, 2);
        int respFlags = 0x8083 | (reqFlags & 0x0100);
        writeU16(resp, 2, respFlags);
        writeU16(resp, 6, 0); // ANCOUNT=0
        writeU16(resp, 8, 0); // NSCOUNT=0
        writeU16(resp, 10, 0); // ARCOUNT=0
        return resp;
    }

    /** Returns true if this raw DNS UDP query asks for QTYPE=28 (AAAA / IPv6). */
    public static boolean isDnsAaaaQuery(byte[] dns, int off, int len) {
        if (dns == null || len < 17) return false;
        int flags = readU16(dns, off + 2);
        if ((flags & 0x8000) != 0) return false; // response, not query
        int qdCount = readU16(dns, off + 4);
        if (qdCount < 1) return false;
        int idx = off + 12;
        int end = off + len;
        int guard = 0;
        while (idx < end && guard++ < 64) {
            int labelLen = dns[idx] & 0xFF;
            if (labelLen == 0) {
                idx++;
                break;
            }
            if ((labelLen & 0xC0) != 0) return false;
            idx += 1 + labelLen;
        }
        if (idx + 4 > end) return false;
        int qtype = readU16(dns, idx);
        return qtype == 28; // QTYPE_AAAA
    }

    /** Craft an instant empty NODATA (RCODE=0, ANCOUNT=0) DNS response so Happy Eyeballs immediately uses IPv4! */
    public static byte[] buildDnsEmptyNoDataResponse(byte[] query, int off, int len) {
        if (query == null || len < 12) return null;
        byte[] resp = new byte[len];
        System.arraycopy(query, off, resp, 0, len);
        int reqFlags = readU16(resp, 2);
        int respFlags = 0x8080 | (reqFlags & 0x0100); // QR=1, RA=1, RCODE=0 (NOERROR), ANCOUNT=0
        writeU16(resp, 2, respFlags);
        writeU16(resp, 6, 0);
        writeU16(resp, 8, 0);
        writeU16(resp, 10, 0);
        return resp;
    }
}
