package com.hamza.kemet.throttle;

import java.util.Arrays;

/** Converts validated IPv6 TCP/UDP packets to synthetic IPv4 packets and back without losing flow identity. */
public final class Ipv6PacketTranslator {
    private final Ipv6AddressMap addressMap;

    public Ipv6PacketTranslator(Ipv6AddressMap addressMap) {
        if (addressMap == null) throw new IllegalArgumentException("IPv6 address map is required");
        this.addressMap = addressMap;
    }

    public byte[] toIpv4(byte[] packet, int availableLength) {
        Ipv6PacketUtil.ParsedPacket parsed;
        try {
            parsed = Ipv6PacketUtil.parse(packet, availableLength);
        } catch (RuntimeException malformed) {
            return null;
        }
        boolean allowedSource = parsed != null
                && (Ipv6PacketUtil.isGlobalUnicast(parsed.source)
                    || Ipv6PacketUtil.isTunAddress(parsed.source));
        if (parsed == null || !allowedSource
                || !Ipv6PacketUtil.isGlobalUnicast(parsed.destination)
                || !Ipv6PacketUtil.isValidTransportChecksum(packet, parsed)) return null;
        // Fail closed: only global destinations enter the policy engine, so a
        // misrouted local/multicast packet can never leak through a native socket.
        if (!Ipv6PacketUtil.isGlobalUnicast(parsed.destination)) return null;
        int offset = parsed.transportOffset;
        int length = parsed.packetLength - offset;
        int source;
        int destination;
        try {
            source = addressMap.toSyntheticIpv4(parsed.source);
            destination = addressMap.toSyntheticIpv4(parsed.destination);
        } catch (IllegalStateException addressMapFull) {
            return null; // Fail closed for new flows instead of growing without bound.
        }

        if (parsed.nextHeader == Ipv6PacketUtil.NEXT_TCP) {
            if (length < 20) return null;
            int headerLength = ((packet[offset + 12] & 0xF0) >>> 4) * 4;
            if (headerLength < 20 || headerLength > length) return null;
            int optionLength = headerLength - 20;
            byte[] options = Arrays.copyOfRange(packet, offset + 20, offset + headerLength);
            byte[] payload = Arrays.copyOfRange(packet, offset + headerLength, parsed.packetLength);
            return PacketUtil.buildTcpPacketWithOptionsExact(
                    source, PacketUtil.readU16(packet, offset),
                    destination, PacketUtil.readU16(packet, offset + 2),
                    PacketUtil.readU32(packet, offset + 4),
                    PacketUtil.readU32(packet, offset + 8),
                    packet[offset + 13] & 0x3F,
                    PacketUtil.readU16(packet, offset + 14),
                    options, payload, 0, payload.length);
        }
        if (parsed.nextHeader == Ipv6PacketUtil.NEXT_UDP) {
            if (length < 8) return null;
            int udpLength = PacketUtil.readU16(packet, offset + 4);
            if (udpLength < 8 || udpLength > length) return null;
            byte[] payload = Arrays.copyOfRange(packet, offset + 8, offset + udpLength);
            return PacketUtil.buildUdpPacket(source, PacketUtil.readU16(packet, offset),
                    destination, PacketUtil.readU16(packet, offset + 2), payload, 0, payload.length);
        }
        return null;
    }

    /** Returns null unless both IPv4 endpoints belong to an active synthetic IPv6 mapping. */
    public byte[] toIpv6(byte[] packet, int availableLength) {
        if (packet == null || availableLength < 20 || (packet[0] >>> 4 & 0x0F) != 4) return null;
        int ipHeaderLength = (packet[0] & 0x0F) * 4;
        if (ipHeaderLength < 20 || ipHeaderLength > availableLength) return null;
        int totalLength = PacketUtil.readU16(packet, 2);
        if (totalLength < ipHeaderLength || totalLength > availableLength
                || !PacketUtil.isValidIpv4HeaderChecksum(packet, ipHeaderLength)) return null;
        int fragmentField = PacketUtil.readU16(packet, 6);
        if ((fragmentField & 0x3FFF) != 0) return null;
        int protocol = packet[9] & 0xFF;
        if (protocol != Ipv6PacketUtil.NEXT_TCP && protocol != Ipv6PacketUtil.NEXT_UDP) return null;
        int source = (int) PacketUtil.readU32(packet, 12);
        int destination = (int) PacketUtil.readU32(packet, 16);
        byte[] source6 = addressMap.toIpv6(source);
        byte[] destination6 = addressMap.toIpv6(destination);
        if (source6 == null || destination6 == null
                || !Ipv6PacketUtil.isGlobalUnicast(source6)
                || !(Ipv6PacketUtil.isGlobalUnicast(destination6)
                    || Ipv6PacketUtil.isTunAddress(destination6))) return null;
        int transportLength = totalLength - ipHeaderLength;
        if (!PacketUtil.isValidTransportChecksum(packet, ipHeaderLength, transportLength,
                source, destination, protocol)) return null;

        int offset = ipHeaderLength;
        if (protocol == Ipv6PacketUtil.NEXT_TCP) {
            if (transportLength < 20) return null;
            int headerLength = ((packet[offset + 12] & 0xF0) >>> 4) * 4;
            if (headerLength < 20 || headerLength > transportLength) return null;
            byte[] options = Arrays.copyOfRange(packet, offset + 20, offset + headerLength);
            byte[] payload = Arrays.copyOfRange(packet, offset + headerLength, totalLength);
            return Ipv6PacketUtil.buildTcpPacketWithOptions(
                    source6, PacketUtil.readU16(packet, offset),
                    destination6, PacketUtil.readU16(packet, offset + 2),
                    PacketUtil.readU32(packet, offset + 4),
                    PacketUtil.readU32(packet, offset + 8),
                    packet[offset + 13] & 0x3F,
                    PacketUtil.readU16(packet, offset + 14),
                    options, payload);
        }
        if (transportLength < 8) return null;
        int udpLength = PacketUtil.readU16(packet, offset + 4);
        if (udpLength < 8 || udpLength > transportLength) return null;
        byte[] payload = Arrays.copyOfRange(packet, offset + 8, offset + udpLength);
        return Ipv6PacketUtil.buildUdpPacket(
                source6, PacketUtil.readU16(packet, offset),
                destination6, PacketUtil.readU16(packet, offset + 2), payload);
    }

    public byte[] getIpv6Address(int syntheticIpv4) {
        return addressMap.toIpv6(syntheticIpv4);
    }

    public boolean isSyntheticIpv4(int address) {
        return addressMap.isSyntheticIpv4(address);
    }

    public int getSyntheticIpv4(byte[] address) {
        return addressMap.toSyntheticIpv4(address);
    }
}
