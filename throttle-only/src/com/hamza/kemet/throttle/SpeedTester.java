package com.hamza.kemet.throttle;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.Locale;

/**
 * Real TCP Ping (Cloudflare / Google / AdGuard) & Download Throughput Tester.
 */
public final class SpeedTester {
    public static final class Result {
        public final long pingCloudflareMs;
        public final long pingGoogleMs;
        public final long pingAdguardMs;
        public final double downloadKBps;
        public final String summary;

        public Result(long cf, long gg, long ag, double dlKBps) {
            this.pingCloudflareMs = cf;
            this.pingGoogleMs = gg;
            this.pingAdguardMs = ag;
            this.downloadKBps = dlKBps;
            String dlStr = dlKBps >= 1024.0
                    ? String.format(Locale.US, "%.2f MB/s (%.0f KB/s)", dlKBps / 1024.0, dlKBps)
                    : String.format(Locale.US, "%.0f KB/s", dlKBps);
            this.summary = String.format(Locale.US,
                    "⚡ بنج Cloudflare (1.1.1.1): %s\n"
                    + "🌐 بنج Google (8.8.8.8): %s\n"
                    + "🛡️ بنج AdGuard (94.140.14.14): %s\n"
                    + "⬇️ سرعة التحميل الفعلية: %s",
                    fmtPing(cf), fmtPing(gg), fmtPing(ag), dlKBps > 0 ? dlStr : "تعذّر القياس");
        }

        private static String fmtPing(long ms) {
            return ms >= 0 ? (ms + " ms") : "غير متاح";
        }
    }

    private SpeedTester() {}

    public static Result runNow() {
        long cf = tcpPing("1.1.1.1", 443);
        long gg = tcpPing("8.8.8.8", 443);
        long ag = tcpPing("94.140.14.14", 443);
        double dl = measureDownloadKBps();
        return new Result(cf, gg, ag, dl);
    }

    private static long tcpPing(String host, int port) {
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 2500);
            return Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static double measureDownloadKBps() {
        String[] urls = {
            "https://speed.cloudflare.com/__down?bytes=300000",
            "https://www.google.com/images/branding/googlelogo/2x/googlelogo_color_272x92dp.png"
        };
        for (String u : urls) {
            HttpURLConnection conn = null;
            try {
                long t0 = System.nanoTime();
                conn = (HttpURLConnection) new URL(u).openConnection();
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(4500);
                conn.setUseCaches(false);
                if (conn.getResponseCode() == 200) {
                    long total = 0L;
                    byte[] buf = new byte[8192];
                    try (InputStream is = conn.getInputStream()) {
                        int n;
                        while ((n = is.read(buf)) > 0 && total < 512_000L) {
                            total += n;
                        }
                    }
                    long dtMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
                    if (total > 4096L) {
                        return (total / 1024.0) / (dtMs / 1000.0);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
        return 0.0;
    }
}
