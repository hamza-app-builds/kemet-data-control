package com.hamza.kemet.throttle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Bounded TCP reliability primitives for the userspace tunnel.
 *
 * This class deliberately owns protocol arithmetic and bounded receive reassembly
 * independently of Android APIs so the same logic can be exercised by JVM tests.
 */
public final class TcpReliability {
    /** A SACK-bearing duplicate ACK remains actionable even when the advertised receive window changes. */
    public static boolean isFastRetransmitDuplicateAck(long ackNumber, long lastAck, int dataLength,
                                                       int advertisedWindow, int previousWindow,
                                                       long[][] sackBlocks, boolean priorSackRecovery) {
        return ackNumber == lastAck && dataLength == 0
                && (advertisedWindow == previousWindow
                    || (sackBlocks != null && sackBlocks.length > 0)
                    || priorSackRecovery);
    }

    public static final int MAX_REORDERED_SEGMENTS = 64;
    public static final int MAX_REORDERED_BYTES = 256 * 1024;
    public static final long MIN_RTO_MS = 200L;
    public static final long MAX_RTO_MS = 60_000L;

    private TcpReliability() {}

    /** RFC 793 serial-number arithmetic; valid when compared distance is < 2^31. */
    public static long distance(long from, long to) {
        return (to - from) & 0xffffffffL;
    }

    public static boolean before(long a, long b) {
        return (int) ((a - b) & 0xffffffffL) < 0;
    }

    public static boolean inWindow(long seq, long start, long length) {
        long d = distance(start, seq);
        return d < length;
    }

    public static final class Reassembly {
        private static final class Segment {
            final long seq;
            final byte[] data;
            Segment(long seq, byte[] data) { this.seq = seq; this.data = data; }
        }

        private final List<Segment> segments = new ArrayList<>();
        private int bytes;

        /** Stores a future segment. Old/duplicate bytes are trimmed; overlaps are rejected. */
        public synchronized boolean offer(long expected, long seq, byte[] payload) {
            if (payload == null || payload.length == 0) return true;
            long offset = distance(expected, seq);
            if (offset >= 0x80000000L) {
                long already = distance(seq, expected);
                if (already >= payload.length) return true;
                int trim = (int) already;
                payload = Arrays.copyOfRange(payload, trim, payload.length);
                seq = (seq + trim) & 0xffffffffL;
                offset = 0;
            }
            if (offset == 0) return true; // caller forwards in-order data directly
            if (offset > MAX_REORDERED_BYTES || payload.length > MAX_REORDERED_BYTES - offset) return false;
            long end = offset + payload.length;
            for (Segment s : segments) {
                long existing = distance(expected, s.seq);
                long existingEnd = existing + s.data.length;
                if (offset == existing && payload.length == s.data.length) return true;
                if (offset < existingEnd && existing < end) return false;
            }
            if (segments.size() >= MAX_REORDERED_SEGMENTS || bytes + payload.length > MAX_REORDERED_BYTES) return false;
            byte[] copy = Arrays.copyOf(payload, payload.length);
            segments.add(new Segment(seq, copy));
            bytes += copy.length;
            segments.sort(Comparator.comparingLong(s -> distance(expected, s.seq)));
            return true;
        }

        /** Returns contiguous bytes beginning at expected; removes them only on caller commit. */
        public synchronized byte[] peekContiguous(long expected, int maxBytes) {
            if (maxBytes <= 0) return new byte[0];
            int total = 0;
            long cursor = expected;
            List<Segment> chain = new ArrayList<>();
            for (Segment s : segments) {
                if (s.seq != cursor) continue;
                if (total + s.data.length > maxBytes) break;
                chain.add(s);
                total += s.data.length;
                cursor = (cursor + s.data.length) & 0xffffffffL;
            }
            if (total == 0) return new byte[0];
            byte[] result = new byte[total];
            int at = 0;
            for (Segment s : chain) {
                System.arraycopy(s.data, 0, result, at, s.data.length);
                at += s.data.length;
            }
            return result;
        }

        /** Commit exactly the bytes previously made contiguous after the caller queues them. */
        public synchronized void commit(long expected, int length) {
            if (length <= 0) return;
            long cursor = expected;
            int remaining = length;
            while (remaining > 0) {
                Segment found = null;
                for (Segment s : segments) if (s.seq == cursor) { found = s; break; }
                if (found == null) throw new IllegalStateException("reassembly commit is not contiguous");
                segments.remove(found);
                int take = Math.min(remaining, found.data.length);
                bytes -= take;
                remaining -= take;
                cursor = (cursor + take) & 0xffffffffL;
                if (take < found.data.length) {
                    byte[] tail = Arrays.copyOfRange(found.data, take, found.data.length);
                    segments.add(new Segment(cursor, tail));
                    bytes += tail.length;
                }
            }
        }

        public synchronized long[][] sackBlocks(long expected, int maxBlocks) {
            List<long[]> blocks = new ArrayList<>();
            for (Segment s : segments) {
                if (blocks.size() >= maxBlocks) break;
                blocks.add(new long[] { s.seq, (s.seq + s.data.length) & 0xffffffffL });
            }
            return blocks.toArray(new long[blocks.size()][]);
        }

        public synchronized int bytes() { return bytes; }
        public synchronized int segments() { return segments.size(); }
    }

    /** Bounded sender scoreboard for retransmission, cumulative ACK, and congestion accounting. */
    public static final class Sender {
        public static final int MAX_OUTSTANDING_SEGMENTS = 128;
        public static final int MAX_OUTSTANDING_BYTES = 256 * 1024;

        public static final class Transmission {
            public final long sequence;
            public final byte[] payload;
            public final int retransmissions;
            private Transmission(long sequence, byte[] payload, int retransmissions) {
                this.sequence = sequence;
                this.payload = Arrays.copyOf(payload, payload.length);
                this.retransmissions = retransmissions;
            }
        }

        private static final class Outstanding {
            long sequence;
            byte[] payload;
            long lastSentAt;
            int retransmissions;
            boolean rttSampleEligible = true;
            boolean sacked;
            Outstanding(long seq, byte[] data, long now) {
                sequence = seq; payload = Arrays.copyOf(data, data.length); lastSentAt = now;
            }
            long end() { return (sequence + payload.length) & 0xffffffffL; }
        }

        private final List<Outstanding> outstanding = new ArrayList<>();
        private final RtoEstimator rto = new RtoEstimator();
        private final Congestion congestion;
        private int outstandingBytes;
        private long lastAckProgressAt;
        private long lastAck = -1L;
        private int duplicateAcks;

        public Sender(int mss) { congestion = new Congestion(mss); }

        public synchronized boolean track(long sequence, byte[] payload, long nowMs) {
            if (payload == null || payload.length == 0) return true;
            if (outstanding.size() >= MAX_OUTSTANDING_SEGMENTS
                    || outstandingBytes + payload.length > MAX_OUTSTANDING_BYTES) return false;
            long expected = outstanding.isEmpty() ? sequence : outstanding.get(outstanding.size() - 1).end();
            if (sequence != expected) return false;
            outstanding.add(new Outstanding(sequence, payload, nowMs));
            outstandingBytes += payload.length;
            return true;
        }

        /** Removes cumulatively acknowledged bytes, including partial ACKs. */
        public synchronized int acknowledge(long ack, long nowMs) {
            int removed = 0;
            while (!outstanding.isEmpty()) {
                Outstanding first = outstanding.get(0);
                long covered = distance(first.sequence, ack);
                if (covered == 0 || covered >= 0x80000000L) break;
                int take = (int) Math.min((long) first.payload.length, covered);
                if (take == first.payload.length) {
                    if (first.rttSampleEligible && first.retransmissions == 0)
                        rto.sample(Math.max(1L, nowMs - first.lastSentAt));
                    outstanding.remove(0);
                } else {
                    first.sequence = (first.sequence + take) & 0xffffffffL;
                    first.payload = Arrays.copyOfRange(first.payload, take, first.payload.length);
                    // Karn's rule: do not sample RTT from a segment that was retransmitted.
                    first.rttSampleEligible = false; // Karn's rule: partial ACK is not a new transmission.
                }
                outstandingBytes -= take;
                removed += take;
                if (covered < take) break;
            }
            if (removed > 0) {
                congestion.onAck(removed);
                lastAckProgressAt = nowMs;
                duplicateAcks = 0;
                lastAck = ack;
                rto.onProgress();
            }
            return removed;
        }

        /** Applies valid SACK ranges to fully covered transmissions in the bounded scoreboard. */
        public synchronized void markSacked(long[][] blocks) {
            if (blocks == null) return;
            for (Outstanding item : outstanding) {
                long itemEnd = item.end();
                for (long[] block : blocks) {
                    if (block == null || block.length < 2) continue;
                    long span = distance(block[0], block[1]);
                    long start = distance(block[0], item.sequence);
                    long end = distance(block[0], itemEnd);
                    if (span < 0x80000000L && start < span && end <= span && start < end) {
                        item.sacked = true;
                        break;
                    }
                }
            }
        }

        /** True while SACK evidence identifies later received data beyond an unsacked hole. */
        public synchronized boolean hasSackedOutstanding() {
            for (Outstanding item : outstanding) if (item.sacked) return true;
            return false;
        }

        /** Reset duplicate-ACK counting when an ACK does not qualify for fast recovery. */
        public synchronized void resetDuplicateAcks() { duplicateAcks = 0; }

        /** Three qualifying duplicate ACKs trigger one Reno fast retransmission of the first unsacked hole. */
        public synchronized Transmission noteDuplicateAck(long ack, long[][] sackBlocks, long nowMs) {
            if (lastAck != ack) {
                lastAck = ack;
                duplicateAcks = 1;
            } else {
                duplicateAcks++;
            }
            markSacked(sackBlocks);
            if (duplicateAcks > 3) {
                congestion.onAdditionalDuplicateAck();
                return null;
            }
            if (duplicateAcks != 3 || outstanding.isEmpty()) return null;
            Outstanding hole = null;
            for (Outstanding item : outstanding) {
                if (!item.sacked) { hole = item; break; }
            }
            if (hole == null) hole = outstanding.get(0); // SACK is renegable; recover conservatively.
            hole.lastSentAt = nowMs;
            hole.retransmissions++;
            congestion.onDuplicateAck();
            return new Transmission(hole.sequence, hole.payload, hole.retransmissions);
        }

        /** Returns at most the oldest due segment and applies timeout backoff/loss response. */
        public synchronized Transmission pollExpired(long nowMs) {
            if (outstanding.isEmpty()) return null;
            // SACKed segments are still cumulatively outstanding, but should not
            // displace a known unsacked hole as the retransmission candidate.
            Outstanding first = null;
            for (Outstanding item : outstanding) {
                if (!item.sacked) { first = item; break; }
            }
            // SACK is renegable. If every outstanding segment was SACKed, probe
            // the oldest one after RTO so receiver reneging cannot stall forever.
            if (first == null) first = outstanding.get(0);
            if (nowMs - first.lastSentAt < rto.timeout()) return null;
            first.lastSentAt = nowMs;
            first.retransmissions++;
            congestion.onLoss();
            rto.onTimeout();
            return new Transmission(first.sequence, first.payload, first.retransmissions);
        }

        public synchronized long inFlightBytes() { return outstandingBytes; }
        public synchronized long congestionWindowBytes() { return congestion.window(); }
        public synchronized int outstandingSegments() { return outstanding.size(); }
        public synchronized long retransmissionTimeoutMs() { return rto.timeout(); }
        public synchronized long lastAckProgressAt() { return lastAckProgressAt; }
    }

    /** RFC 6298-style smoothed RTT/RTO estimator with bounded exponential backoff. */
    public static final class RtoEstimator {
        private double srtt;
        private double rttvar;
        private long rto = 1_000L;
        private int backoff;

        public synchronized void sample(long sampleMs) {
            if (sampleMs <= 0) return;
            if (srtt == 0) {
                srtt = sampleMs;
                rttvar = sampleMs / 2.0;
            } else {
                rttvar = 0.75 * rttvar + 0.25 * Math.abs(srtt - sampleMs);
                srtt = 0.875 * srtt + 0.125 * sampleMs;
            }
            rto = clamp((long) (srtt + Math.max(10.0, 4.0 * rttvar)));
            backoff = 0;
        }

        public synchronized long timeout() {
            long value = rto;
            for (int i = 0; i < backoff && value < MAX_RTO_MS; i++) value = Math.min(MAX_RTO_MS, value * 2);
            return value;
        }

        public synchronized void onTimeout() { if (backoff < 16) backoff++; }
        public synchronized void onProgress() { backoff = 0; }
        private static long clamp(long value) { return Math.max(MIN_RTO_MS, Math.min(MAX_RTO_MS, value)); }
    }

    /** Reno-style congestion window accounting in bytes. */
    public static final class Congestion {
        private final int mss;
        private long cwnd;
        private long ssthresh = 64 * 1024L;
        private long additiveRemainder;
        private boolean fastRecovery;

        public Congestion(int mss) {
            if (mss < 256 || mss > 65_535) throw new IllegalArgumentException("invalid MSS");
            this.mss = mss;
            this.cwnd = Math.min(10L * mss, 14_600L);
        }
        public synchronized long window() { return cwnd; }
        public synchronized long slowStartThreshold() { return ssthresh; }
        public synchronized void onAck(long newlyAckedBytes) {
            if (newlyAckedBytes <= 0) return;
            if (fastRecovery) {
                cwnd = ssthresh;
                fastRecovery = false;
                additiveRemainder = 0;
                return;
            }
            if (cwnd < ssthresh) {
                cwnd += Math.min(newlyAckedBytes, 2L * mss);
            } else {
                additiveRemainder += (long) mss * newlyAckedBytes;
                long increase = additiveRemainder / Math.max(1L, cwnd);
                additiveRemainder %= Math.max(1L, cwnd);
                cwnd += increase;
            }
            cwnd = Math.max(mss, Math.min(cwnd, 16L * 1024 * 1024));
        }
        public synchronized void onLoss() {
            ssthresh = Math.max(2L * mss, cwnd / 2L);
            cwnd = mss;
            additiveRemainder = 0;
            fastRecovery = false;
        }
        public synchronized void onDuplicateAck() {
            ssthresh = Math.max(2L * mss, cwnd / 2L);
            cwnd = ssthresh + 3L * mss;
            fastRecovery = true;
        }
        public synchronized void onAdditionalDuplicateAck() {
            if (fastRecovery) cwnd = Math.min(16L * 1024 * 1024, cwnd + mss);
        }
    }

    public static boolean hasSackPermitted(byte[] options) {
        if (options == null) return false;
        int i = 0;
        while (i < options.length) {
            int kind = options[i] & 0xff;
            if (kind == 0) break;
            if (kind == 1) { i++; continue; }
            if (i + 1 >= options.length) return false;
            int len = options[i + 1] & 0xff;
            if (len < 2 || i + len > options.length) return false;
            if (kind == 4) return len == 2;
            i += len;
        }
        return false;
    }

    /** Parses the SACK option from a TCP options field; malformed options are ignored. */
    public static long[][] parseSackBlocks(byte[] options) {
        if (options == null) return new long[0][];
        int i = 0;
        while (i < options.length) {
            int kind = options[i] & 0xff;
            if (kind == 0) break;
            if (kind == 1) { i++; continue; }
            if (i + 1 >= options.length) return new long[0][];
            int len = options[i + 1] & 0xff;
            if (len < 2 || i + len > options.length) return new long[0][];
            if (kind == 5) {
                if (len < 10 || ((len - 2) % 8) != 0) return new long[0][];
                int count = (len - 2) / 8;
                long[][] blocks = new long[count][2];
                for (int n = 0; n < count; n++) {
                    blocks[n][0] = readU32(options, i + 2 + n * 8);
                    blocks[n][1] = readU32(options, i + 6 + n * 8);
                    long span = distance(blocks[n][0], blocks[n][1]);
                    if (span == 0 || span >= 0x80000000L) return new long[0][];
                }
                return blocks;
            }
            i += len;
        }
        return new long[0][];
    }

    private static long readU32(byte[] data, int offset) {
        return ((long)(data[offset] & 0xff) << 24)
                | ((long)(data[offset + 1] & 0xff) << 16)
                | ((long)(data[offset + 2] & 0xff) << 8)
                | (long)(data[offset + 3] & 0xff);
    }

    /** Encodes up to three SACK blocks as a correctly padded TCP option. */
    public static byte[] buildSackOption(long[][] blocks) {
        if (blocks == null || blocks.length == 0) return new byte[0];
        int count = Math.min(3, blocks.length);
        int rawLength = 2 + count * 8;
        int paddedLength = (rawLength + 3) & ~3;
        byte[] option = new byte[paddedLength];
        option[0] = 5;
        option[1] = (byte) rawLength;
        for (int i = 0; i < count; i++) {
            if (blocks[i] == null || blocks[i].length < 2) return new byte[0];
            writeU32(option, 2 + i * 8, blocks[i][0]);
            writeU32(option, 6 + i * 8, blocks[i][1]);
        }
        return option;
    }

    private static void writeU32(byte[] out, int off, long value) {
        out[off] = (byte) (value >>> 24);
        out[off + 1] = (byte) (value >>> 16);
        out[off + 2] = (byte) (value >>> 8);
        out[off + 3] = (byte) value;
    }

    /** Reads the Window Scale shift from a SYN options field; -1 means absent/invalid. */
    public static int parseWindowScale(byte[] options) {
        if (options == null) return -1;
        int i = 0;
        while (i < options.length) {
            int kind = options[i] & 0xff;
            if (kind == 0) break;
            if (kind == 1) { i++; continue; }
            if (i + 1 >= options.length) return -1;
            int len = options[i + 1] & 0xff;
            if (len < 2 || i + len > options.length) return -1;
            if (kind == 3) return len == 3 ? Math.min(14, options[i + 2] & 0xff) : -1;
            i += len;
        }
        return -1;
    }
}
