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

        public Congestion(int mss) {
            if (mss < 256 || mss > 65_535) throw new IllegalArgumentException("invalid MSS");
            this.mss = mss;
            this.cwnd = Math.min(10L * mss, 14_600L);
        }
        public synchronized long window() { return cwnd; }
        public synchronized long slowStartThreshold() { return ssthresh; }
        public synchronized void onAck(long newlyAckedBytes) {
            if (newlyAckedBytes <= 0) return;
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
        }
        public synchronized void onDuplicateAck() {
            ssthresh = Math.max(2L * mss, cwnd / 2L);
            cwnd = ssthresh + 3L * mss;
        }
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
