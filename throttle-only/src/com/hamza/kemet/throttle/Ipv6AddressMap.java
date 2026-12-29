package com.hamza.kemet.throttle;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/** Maps IPv6 endpoints to private synthetic IPv4 identities for the existing TCP/UDP state machines. */
public final class Ipv6AddressMap {
    private static final long FIRST_SYNTHETIC = 0xF0000001L;
    private static final long LAST_SYNTHETIC = 0xFFFFFFFEL;
    private final AtomicLong nextSynthetic = new AtomicLong(FIRST_SYNTHETIC);
    private final ConcurrentMap<String, Integer> ipv6ToSynthetic = new ConcurrentHashMap<>();
    private final ConcurrentMap<Integer, byte[]> syntheticToIpv6 = new ConcurrentHashMap<>();
    private final int maxMappings;

    public Ipv6AddressMap() {
        this(8192);
    }

    public Ipv6AddressMap(int maxMappings) {
        if (maxMappings <= 0) throw new IllegalArgumentException("IPv6 mapping limit must be positive");
        this.maxMappings = maxMappings;
    }

    public int toSyntheticIpv4(byte[] address) {
        requireIpv6(address);
        String key = key(address);
        Integer existing = ipv6ToSynthetic.get(key);
        if (existing != null) return existing;
        if (ipv6ToSynthetic.size() >= maxMappings) {
            throw new IllegalStateException("Synthetic IPv6 address map is full");
        }
        long candidate = nextSynthetic.getAndIncrement();
        if (candidate > LAST_SYNTHETIC) throw new IllegalStateException("Synthetic IPv4 address pool exhausted");
        int synthetic = (int) candidate;
        Integer raced = ipv6ToSynthetic.putIfAbsent(key, synthetic);
        if (raced != null) return raced;
        syntheticToIpv6.put(synthetic, address.clone());
        return synthetic;
    }

    public byte[] toIpv6(int syntheticIpv4) {
        byte[] address = syntheticToIpv6.get(syntheticIpv4);
        return address == null ? null : address.clone();
    }

    public boolean isSyntheticIpv4(int address) {
        return syntheticToIpv6.containsKey(address);
    }

    public int size() {
        return ipv6ToSynthetic.size();
    }

    private static void requireIpv6(byte[] address) {
        if (address == null || address.length != 16) {
            throw new IllegalArgumentException("IPv6 address must contain exactly 16 bytes");
        }
    }

    private static String key(byte[] address) {
        final char[] hex = "0123456789abcdef".toCharArray();
        StringBuilder out = new StringBuilder(32);
        for (byte value : address) {
            out.append(hex[(value >>> 4) & 0x0F]);
            out.append(hex[value & 0x0F]);
        }
        return out.toString();
    }
}
