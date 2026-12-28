package com.hamza.kemet.throttle;

/**
 * High-precision non-blocking Token Bucket rate limiter + live speed telemetry.
 * Supports speeds from 16 KB/s (low floor) / 32 KB/s (hotspot throttle) / 45 KB/s (180p) /
 * 180 KB/s (WhatsApp BG) up to 4096+ KB/s (4 MB/s+).
 */
public final class TokenBucket {
    public static final int LOW_FLOOR_KBPS = 16;
    public static final int HOTSPOT_THROTTLE_KBPS = 32;
    public static final int VIDEO_180P_KBPS = 45;
    public static final int MIN_THROTTLE_KBPS = 100;
    public static final int WA_BG_DEFAULT_KBPS = 180;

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
        setLimitKBps(limitKBps, true);
    }

    public synchronized void setLimitKBps(int limitKBps) {
        setLimitKBps(limitKBps, true);
    }

    public synchronized void setLimitKBps(int limitKBps, boolean allowLowFloor) {
        if (limitKBps <= 0) {
            this.rateBytesPerSec = 0;
            this.maxBurstBytes = 0;
            this.tokens = 0;
            return;
        }
        int floor = allowLowFloor ? LOW_FLOOR_KBPS : MIN_THROTTLE_KBPS;
        int clamped = Math.max(floor, limitKBps);
        this.rateBytesPerSec = (long) clamped * 1024L;
        double burstFactor = clamped <= 250 ? 0.08 : 0.12;
        double minBurst = clamped <= 250 ? 4096.0 : 8192.0;
        this.maxBurstBytes = Math.max(minBurst, this.rateBytesPerSec * burstFactor);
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

    /**
     * Blocking acquire helper for Hotspot HTTP/SOCKS5 proxy threads.
     * Reserves every byte before forwarding it; large reads are split into
     * burst-sized chunks so a partial token balance can never authorize an
     * oversized write.
     */
    public void acquireBlocking(int bytes) throws InterruptedException {
        if (bytes <= 0) return;
        int remaining = bytes;
        while (remaining > 0) {
            long waitMs = 0L;
            synchronized (this) {
                if (rateBytesPerSec <= 0) {
                    consume(remaining);
                    return;
                }
                refillLocked(System.nanoTime());
                int chunk = (int) Math.min((long) remaining, Math.max(1L, (long) maxBurstBytes));
                if (tokens >= chunk) {
                    consume(chunk);
                    remaining -= chunk;
                    continue;
                }
                double deficit = chunk - tokens;
                waitMs = Math.max(1L, Math.min(250L,
                        (long) Math.ceil((deficit / (double) rateBytesPerSec) * 1000.0)));
            }
            Thread.sleep(waitMs);
        }
    }

    public void acquireBlocking(int bytes) throws InterruptedException {
        if (bytes <= 0) return;
        int remaining = bytes;
        while (remaining > 0) {
            long waitMs = 0L;
            synchronized (this) {
                if (rateBytesPerSec <= 0) {
                    consume(remaining);
                    return;
                }
                refillLocked(System.nanoTime());
                int chunk = (int) Math.min((long) remaining, Math.max(1L, (long) maxBurstBytes));
                if (tokens >= chunk) {
                    consume(chunk);
                    remaining -= chunk;
                    continue;
                }
                double deficit = chunk - tokens;
                waitMs = Math.max(1L, Math.min(250L,
                        (long) Math.ceil((deficit / (double) rateBytesPerSec) * 1000.0)));
            }
            Thread.sleep(waitMs);
        }
    }

    public synchronized long getWaitMs(int neededBytes) {
        if (rateBytesPerSec <= 0) return 0L;
        refillLocked(System.nanoTime());
        double deficit = neededBytes - tokens;
        if (deficit <= 0) return 0L;
        long ms = (long) Math.ceil((deficit / (double) rateBytesPerSec) * 1000.0);
        return Math.max(5L, Math.min(600L, ms));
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
