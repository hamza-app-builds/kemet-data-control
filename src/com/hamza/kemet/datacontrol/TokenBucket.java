package com.hamza.kemet.datacontrol;

/**
 * High-precision non-blocking Token Bucket rate limiter + live speed telemetry (v2.0).
 * Supports normal throttle floor (>=100 KB/s) AND explicit 180p Video Lock mode (45 KB/s).
 */
public final class TokenBucket {
    public static final int MIN_THROTTLE_KBPS = 100;
    public static final int VIDEO_180P_KBPS = 45;

    private long rateBytesPerSec; // 0 = unlimited
    private double tokens;
    private double maxBurstBytes;
    private long lastRefillNs;

    private long windowStartMs;
    private long windowBytes;
    private volatile long lastMeasuredBytesPerSec;
    private volatile long totalBytes;

    public TokenBucket(int limitKBps) {
        this.lastRefillNs = System.nanoTime();
        this.windowStartMs = System.currentTimeMillis();
        setLimitKBps(limitKBps, false);
    }

    public synchronized void setLimitKBps(int limitKBps) {
        setLimitKBps(limitKBps, false);
    }

    public synchronized void setLimitKBps(int limitKBps, boolean allowVideo180pFloor) {
        if (limitKBps <= 0) {
            this.rateBytesPerSec = 0;
            this.maxBurstBytes = 0;
            this.tokens = 0;
            return;
        }
        int floor = allowVideo180pFloor ? VIDEO_180P_KBPS : MIN_THROTTLE_KBPS;
        int clamped = Math.max(floor, limitKBps);
        this.rateBytesPerSec = (long) clamped * 1024L;
        // Tighter burst for 180p mode so YouTube/TikTok ABR immediately selects 144p/180p!
        double burstFactor = allowVideo180pFloor ? 0.16 : 0.25;
        this.maxBurstBytes = Math.max(allowVideo180pFloor ? 8192.0 : 16384.0, this.rateBytesPerSec * burstFactor);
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

    public synchronized int availableForRead(int maxWanted) {
        if (rateBytesPerSec <= 0) return maxWanted;
        refillLocked(System.nanoTime());
        int avail = (int) Math.floor(tokens);
        if (avail <= 0) return 0;
        return Math.min(maxWanted, avail);
    }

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
