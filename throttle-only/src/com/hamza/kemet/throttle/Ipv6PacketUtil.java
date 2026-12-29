package com.hamza.kemet.throttle;

import java.util.Arrays;

/** IPv6 base/extension-header parser and TCP/UDP pseudo-header checksum helpers. */
public final class Ipv6PacketUtil {
    public static final int NEXT_HOP_BY_HOP = 0;
    public static final int NEXT_TCP = 6;
    public static final int NEXT_UDP = 17;
    public static final int NEXT_ROUTING = 43;
    public static final int NEXT_FRAGMENT = 44;
    public static final int NEXT_ESP = 50;
    public static final int NEXT_AH = 51;
    public static final int NEXT_DESTINATION = 60;
    public static final int NEXT_NO_NEXT = 59;
    private static final int IPV6_HEADER_BYTES = 40;
    private static final int MAX_EXTENSION_HEADERS = 8;
    private static final int MAX_EXTENSION_BYTES = 256;

    private Ipv6PacketUtil() {}

    /** Only global-unicast 2000::/3 is accepted; other IPv6 traffic fails closed inside TUN. */
    public static boolean isGlobalUnicast(byte[] address) {
        if (address == null || address.length != 16 || (address[0] & 0xE0) != 0x20) return false;
        int first = address[0] & 0xFF;
        int second = address[1] & 0xFF;
        int third = address[2] & 0xFF;
        int fourth = address[3] & 0xFF;
        // Exclude IETF protocol assignments (2001::/23), documentation (2001:db8::/32),
        // deprecated 6to4 (2002::/16), and documentation (3fff::/20).
        if (first == 0x20 && second == 0x01 && (third & 0xFE) == 0x00) return false;
        if (first == 0x20 && second == 0x01 && third == 0x0D && fourth == 0xB8) return false;
        if (first == 0x20 && second == 0x02) return false;
        if (first == 0x3F && second == 0xFF && (third & 0xF0) == 0x00) return false;
        return true;
    }
    /** The only non-global source allowed from the VPN TUN interface. */
    public static boolean isTunAddress(byte[] address) {
        if (address == null || address.length != 16) return false;
        int[] expected = {0xFD, 0x42, 0x6D, 0x61, 0x68, 0x62, 0x61, 0x73,
                0, 0, 0, 0, 0, 0, 0, 1};
        for (int i = 0; i < expected.length; i++) {
            if ((address[i] & 0xFF) != expected[i]) return false;
        }
        return true;
    }

    public static final class ParsedPacket {
        public final byte[] source;
        public final byte[] destination;
        public final int nextHeader;
        public final int transportOffset;
        public final int transportLength;
        public final int packetLength;

        private ParsedPacket(byte[] source, byte[] destination, int nextHeader,
                             int transportOffset, int transportLength, int packetLength) {
            this.source = source;
            this.destination = destination;
            this.nextHeader = nextHeader;
            this.transportOffset = transportOffset;
            this.transportLength = transportLength;
            this.packetLength = packetLength;
        }
    }

    /** Parses IPv6 and bounded extension chains. Non-atomic fragments and jumbograms are rejected. */
    public static ParsedPacket parse(byte[] packet, int availableLength) {
        if (packet == null || availableLength < IPV6_HEADER_BYTES || availableLength > packet.length) {
            throw new IllegalArgumentException("Truncated IPv6 header");
        }
        if (((packet[0] >>> 4) & 0x0F) != 6) throw new IllegalArgumentException("Not an IPv6 packet");
        int payloadLength = readU16(packet, 4);
        if (payloadLength == 0) throw new IllegalArgumentException("IPv6 jumbograms are not supported");
        int packetLength = IPV6_HEADER_BYTES + payloadLength;
        if (packetLength > availableLength) throw new IllegalArgumentException("Truncated IPv6 payload");

        byte[] source = Arrays.copyOfRange(packet, 8, 24);
        byte[] destination = Arrays.copyOfRange(packet, 24, 40);
        int next = packet[6] & 0xFF;
        int offset = IPV6_HEADER_BYTES;
        int extensionBytes = 0;
        int extensionCount = 0;

        while (next == NEXT_HOP_BY_HOP || next == NEXT_ROUTING
                || next == NEXT_DESTINATION || next == NEXT_FRAGMENT || next == NEXT_AH) {
            if (++extensionCount > MAX_EXTENSION_HEADERS) {
                throw new IllegalArgumentException("IPv6 extension-header chain exceeds limit");
            }
            if (next == NEXT_FRAGMENT) {
                if (offset + 8 > packetLength) throw new IllegalArgumentException("Truncated IPv6 fragment header");
                int fragmentField = readU16(packet, offset + 2);
                if ((fragmentField & 0xFFF8) != 0 || (fragmentField & 0x0007) != 0) {
                    throw new IllegalArgumentException("Fragmented IPv6 datagrams require reassembly");
                }
                next = packet[offset] & 0xFF;
                offset += 8;
            } else {
                if (next == NEXT_HOP_BY_HOP && offset != IPV6_HEADER_BYTES) {
                    throw new IllegalArgumentException("IPv6 Hop-by-Hop header must immediately follow the base header");
                }
                if (offset + 2 > packetLength) throw new IllegalArgumentException("Truncated IPv6 extension header");
                int following = packet[offset] & 0xFF;
                int headerLength = next == NEXT_AH
                        ? ((packet[offset + 1] & 0xFF) + 2) * 4
                        : ((packet[offset + 1] & 0xFF) + 1) * 8;
                if (headerLength < (next == NEXT_AH ? 12 : 8) || offset + headerLength > packetLength) {
                    throw new IllegalArgumentException("Invalid IPv6 extension-header length");
                }
                next = following;
                offset += headerLength;
            }
            extensionBytes = offset - IPV6_HEADER_BYTES;
            if (extensionBytes > MAX_EXTENSION_BYTES) {
                throw new IllegalArgumentException("IPv6 extension headers exceed byte limit");
            }
        }
        return new ParsedPacket(source, destination, next, offset, packetLength - offset, packetLength);
    }

    public static boolean isValidTransportChecksum(byte[] packet, ParsedPacket parsed) {
        if (packet == null || parsed == null || parsed.transportLength <= 0) return false;
        int length = parsed.transportLength;
        if (parsed.nextHeader == NEXT_TCP) {
            if (length < 20) return false;
            int headerLength = ((packet[parsed.transportOffset + 12] >>> 4) & 0x0F) * 4;
            if (headerLength < 20 || headerLength > length) return false;
        } else if (parsed.nextHeader == NEXT_UDP) {
            if (length < 8) return false;
            int udpLength = readU16(packet, parsed.transportOffset + 4);
            if (udpLength < 8 || udpLength != length) return false;
            if (readU16(packet, parsed.transportOffset + 6) == 0) return false;
            length = udpLength;
        } else {
            return false;
        }
        return checksumSum(packet, parsed.transportOffset, length,
                parsed.source, parsed.destination, parsed.nextHeader) == 0xFFFF;
    }

    public static byte[] buildUdpPacket(byte[] source, int sourcePort, byte[] destination,
                                        int destinationPort, byte[] payload) {
        requireAddress(source);
        requireAddress(destination);
        if (payload == null) payload = new byte[0];
        int udpLength = 8 + payload.length;
        if (udpLength > 65535) throw new IllegalArgumentException("IPv6 UDP payload is too large");
        byte[] packet = new byte[IPV6_HEADER_BYTES + udpLength];
        initHeader(packet, source, destination, NEXT_UDP, udpLength);
        writeU16(packet, 40, sourcePort);
        writeU16(packet, 42, destinationPort);
        writeU16(packet, 44, udpLength);
        System.arraycopy(payload, 0, packet, 48, payload.length);
        int checksum = checksumValue(packet, 40, udpLength, source, destination, NEXT_UDP);
        writeU16(packet, 46, checksum == 0 ? 0xFFFF : checksum);
        return packet;
    }

    public static byte[] buildTcpPacket(byte[] source, int sourcePort, byte[] destination,
                                        int destinationPort, long sequence, long acknowledgement,
                                        int flags, int window, byte[] payload) {
        return buildTcpPacketWithOptions(source, sourcePort, destination, destinationPort,
                sequence, acknowledgement, flags, window, new byte[0], payload);
    }

    /** Builds an IPv6 TCP packet with aligned TCP options and a valid pseudo-header checksum. */
    public static byte[] buildTcpPacketWithOptions(byte[] source, int sourcePort, byte[] destination,
                                                   int destinationPort, long sequence, long acknowledgement,
                                                   int flags, int window, byte[] options, byte[] payload) {
        requireAddress(source);
        requireAddress(destination);
        if (options == null) options = new byte[0];
        if ((options.length & 3) != 0 || options.length > 40) {
            throw new IllegalArgumentException("IPv6 TCP options must be 4-byte aligned and at most 40 bytes");
        }
        if (payload == null) payload = new byte[0];
        int tcpHeaderLength = 20 + options.length;
        int tcpLength = tcpHeaderLength + payload.length;
        if (tcpLength > 65535) throw new IllegalArgumentException("IPv6 TCP payload is too large");
        byte[] packet = new byte[IPV6_HEADER_BYTES + tcpLength];
        initHeader(packet, source, destination, NEXT_TCP, tcpLength);
        writeU16(packet, 40, sourcePort);
        writeU16(packet, 42, destinationPort);
        writeU32(packet, 44, sequence);
        writeU32(packet, 48, acknowledgement);
        packet[52] = (byte) ((tcpHeaderLength / 4) << 4);
        packet[53] = (byte) (flags & 0xFF);
        writeU16(packet, 54, window);
        System.arraycopy(options, 0, packet, 60, options.length);
        System.arraycopy(payload, 0, packet, 40 + tcpHeaderLength, payload.length);
        writeU16(packet, 56, checksumValue(packet, 40, tcpLength, source, destination, NEXT_TCP));
        return packet;
    }

    private static void initHeader(byte[] packet, byte[] source, byte[] destination,
                                   int nextHeader, int payloadLength) {
        packet[0] = 0x60;
        writeU16(packet, 4, payloadLength);
        packet[6] = (byte) nextHeader;
        packet[7] = 64;
        System.arraycopy(source, 0, packet, 8, 16);
        System.arraycopy(destination, 0, packet, 24, 16);
    }

    private static int checksumValue(byte[] packet, int offset, int length,
                                     byte[] source, byte[] destination, int nextHeader) {
        long sum = 0;
        sum = addBytes(sum, source, 0, 16);
        sum = addBytes(sum, destination, 0, 16);
        sum += (length >>> 16) & 0xFFFF;
        sum += length & 0xFFFF;
        sum += nextHeader & 0xFF;
        sum = addBytes(sum, packet, offset, length);
        while ((sum >>> 16) != 0) sum = (sum & 0xFFFF) + (sum >>> 16);
        return (int) (~sum) & 0xFFFF;
    }

    private static int checksumSum(byte[] packet, int offset, int length,
                                   byte[] source, byte[] destination, int nextHeader) {
        long sum = 0;
        sum = addBytes(sum, source, 0, 16);
        sum = addBytes(sum, destination, 0, 16);
        sum += (length >>> 16) & 0xFFFF;
        sum += length & 0xFFFF;
        sum += nextHeader & 0xFF;
        sum = addBytes(sum, packet, offset, length);
        while ((sum >>> 16) != 0) sum = (sum & 0xFFFF) + (sum >>> 16);
        return (int) sum & 0xFFFF;
    }

    private static long addBytes(long sum, byte[] data, int offset, int length) {
        int end = offset + length;
        for (int i = offset; i + 1 < end; i += 2) {
            sum += ((data[i] & 0xFF) << 8) | (data[i + 1] & 0xFF);
        }
        if ((length & 1) != 0) sum += (data[end - 1] & 0xFF) << 8;
        return sum;
    }

    private static void requireAddress(byte[] address) {
        if (address == null || address.length != 16) {
            throw new IllegalArgumentException("IPv6 address must contain 16 bytes");
        }
    }

    public static int readU16(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    public static void writeU16(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >>> 8);
        data[offset + 1] = (byte) value;
    }

    public static void writeU32(byte[] data, int offset, long value) {
        data[offset] = (byte) (value >>> 24);
        data[offset + 1] = (byte) (value >>> 16);
        data[offset + 2] = (byte) (value >>> 8);
        data[offset + 3] = (byte) value;
    }
}
