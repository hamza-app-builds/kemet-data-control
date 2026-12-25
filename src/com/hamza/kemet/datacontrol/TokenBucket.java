package com.hamza.kemet.datacontrol;

/**
 * High-precision non-blocking Token Bucket rate limiter + live speed telemetry.
 * Minimum throttle floor is 100 KB/s (102,400 B/s) as requested so apps keep working
 * smoothly while automatically dropping video resolution and stopping heavy preloads.
 */
public final class TokenBucket {
    public static final int MIN_THROTTLE_KBPS = 100;

    private long rateBytesPerSec; // 0 = unlimited
    private double tokens;
    private double maxBurstBytes;
    private long lastRefillNs;

    // Rolling 1-second speed measurement
    private long windowStartMs;
    private long windowBytes;
    private volatile long lastMeasuredBytesPerSec;
    private volatile long totalBytes;

    public TokenBucket(int limitKBps) {
        this.lastRefillNs = System.nanoTime();
        this.windowStartMs = System.currentTimeMillis();
        setLimitKBps(limitKBps);
    }

    public synchronized void setLimitKBps(int limitKBps) {
        if (limitKBps <= 0) {
            this.rateBytesPerSec = 0;
            this.maxBurstBytes = 0;
            this.tokens = 0;
            return;
        }
        int clamped = Math.max(MIN_THROTTLE_KBPS, limitKBps);
        this.rateBytesPerSec = (long) clamped * 1024L;
        // 250ms burst keeps TLS handshakes & chat messages snappy while clamping sustained video streams
        this.maxBurstBytes = Math.max(16384.0, this.rateBytesPerSec * 0.25);
        if (this.tokens <= 0 || this.tokens > this.maxBurstBytes) {
            this.tokens = this.maxBurstBytes;
        }
    }

    public synchronized int getLimitKBps() {
        return (int) (rateBytesPerSec / 1024L);
    }

    private void refillLocked(long nowNs) {
        if (rateBytesPerSec <= 0) return;
        long deltaNs = nowNs - lastRefillNs;
        if (deltaNs > 0) {
            double added = (deltaNs / 1_000_000_000.0) * rateBytesPerSec;
            tokens = Math.min(maxBurstBytes, tokens + added);
            lastRefillNs = nowNs;
        }
    }

    /**
     * Returns how many bytes may be sent immediately (up to maxWanted).
     * Returns 0 if caller must wait; call getWaitMs(minChunk) to know exact sleep/select delay.
     */
    public synchronized int availableForRead(int maxWanted) {
        if (rateBytesPerSec <= 0) return maxWanted;
        refillLocked(System.nanoTime());
        int avail = (int) Math.floor(tokens);
        if (avail <= 0) return 0;
        return Math.min(maxWanted, avail);
    }

    /** Consume actually transferred bytes and update live speed meter. */
    public synchronized void consume(int bytes) {
        if (bytes <= 0) return;
        if (rateBytesPerSec > 0) {
            refillLocked(System.nanoTime());
            tokens = Math.max(-maxBurstBytes * 0.2, tokens - bytes);
        }
        totalBytes += bytes;
        long nowMs = System.currentTimeMillis();
        long elapsed = nowMs - windowStartMs;
        windowBytes += bytes;
        if (elapsed >= 1000L) {
            lastMeasuredBytesPerSec = (windowBytes * 1000L) / Math.max(1L, elapsed);
            windowBytes = 0;
            windowStartMs = nowMs;
        }
    }

    /** Exact milliseconds until at least `neededBytes` tokens will be ready. */
    public synchronized long getWaitMs(int neededBytes) {
        if (rateBytesPerSec <= 0) return 0L;
        refillLocked(System.nanoTime());
        double deficit = neededBytes - tokens;
        if (deficit <= 0) return 0L;
        long ms = (long) Math.ceil((deficit / (double) rateBytesPerSec) * 1000.0);
        return Math.max(5L, Math.min(500L, ms));
    }

    public synchronized long getCurrentBytesPerSec() {
        long nowMs = System.currentTimeMillis();
        long elapsed = nowMs - windowStartMs;
        if (elapsed > 2500L) {
            lastMeasuredBytesPerSec = 0;
            windowBytes = 0;
            windowStartMs = nowMs;
            return 0L;
        }
        if (elapsed >= 500L && windowBytes > 0) {
            return Math.max(lastMeasuredBytesPerSec, (windowBytes * 1000L) / elapsed);
        }
        return lastMeasuredBytesPerSec;
    }

    public long getTotalBytes() {
        return totalBytes;
    }
}
