package com.hamza.kemet.throttle;

import java.util.ArrayDeque;

/**
 * FIFO byte-array queue with independent packet and byte ceilings.
 * Access is synchronized because producer and selector callbacks may differ.
 */
final class BoundedPacketQueue {
    private final ArrayDeque<byte[]> packets = new ArrayDeque<>();
    private final int maxPackets;
    private final int maxBytes;
    private int queuedBytes;

    BoundedPacketQueue(int maxPackets, int maxBytes) {
        if (maxPackets <= 0 || maxBytes <= 0) throw new IllegalArgumentException("Queue limits must be positive");
        this.maxPackets = maxPackets;
        this.maxBytes = maxBytes;
    }

    synchronized boolean offer(byte[] packet) {
        if (packet == null || packet.length == 0) return false;
        if (packets.size() >= maxPackets || packet.length > maxBytes - queuedBytes) return false;
        packets.addLast(packet);
        queuedBytes += packet.length;
        return true;
    }

    synchronized byte[] peekFirst() { return packets.peekFirst(); }

    synchronized byte[] pollFirst() {
        byte[] packet = packets.pollFirst();
        if (packet != null) queuedBytes = Math.max(0, queuedBytes - packet.length);
        return packet;
    }

    synchronized int size() { return packets.size(); }
    synchronized int bytes() { return queuedBytes; }
    synchronized boolean isEmpty() { return packets.isEmpty(); }

    synchronized void clear() {
        packets.clear();
        queuedBytes = 0;
    }
}
