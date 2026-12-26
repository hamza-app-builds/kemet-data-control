package com.hamza.kemet.throttle;

import android.content.Context;
import android.os.Build;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Persistent thread-safe circular diagnostics log for wake attempts, sleep transitions,
 * network callbacks, OEM restrictions, and crash traces.
 */
public final class DiagLog {
    private static final String FILE_NAME = "mahbas_diag_log.txt";
    private static final int MAX_BYTES = 64 * 1024;
    private static final Object LOCK = new Object();

    private DiagLog() {}

    public static void log(Context ctx, String tag, String msg) {
        if (ctx == null) return;
        synchronized (LOCK) {
            try {
                File f = new File(ctx.getApplicationContext().getFilesDir(), FILE_NAME);
                if (f.exists() && f.length() > MAX_BYTES) {
                    trimHalf(f);
                }
                String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                String line = "[" + ts + "] [" + (tag != null ? tag : "INFO") + "] "
                        + (msg != null ? msg : "") + "\n";
                try (FileOutputStream fos = new FileOutputStream(f, true)) {
                    fos.write(line.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
            } catch (Throwable ignored) {}
        }
    }

    public static String readAll(Context ctx) {
        if (ctx == null) return "";
        synchronized (LOCK) {
            try {
                File f = new File(ctx.getApplicationContext().getFilesDir(), FILE_NAME);
                if (!f.exists()) {
                    return "السجل فارغ حتى الآن.\n" + deviceHeader();
                }
                StringBuilder sb = new StringBuilder();
                sb.append(deviceHeader()).append("\n");
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                }
                return sb.toString();
            } catch (Throwable t) {
                return "خطأ قراءة السجل: " + t.getMessage();
            }
        }
    }

    public static void clear(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            try {
                File f = new File(ctx.getApplicationContext().getFilesDir(), FILE_NAME);
                if (f.exists()) f.delete();
                log(ctx, "DIAG", "Log cleared by user");
            } catch (Throwable ignored) {}
        }
    }

    public static String deviceHeader() {
        return "=== محبس الداتا v2.0 | " + Build.MANUFACTURER + " " + Build.MODEL
                + " | Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") ===";
    }

    private static void trimHalf(File f) {
        try {
            byte[] all = new byte[(int) f.length()];
            try (FileInputStream fis = new FileInputStream(f)) {
                int off = 0;
                while (off < all.length) {
                    int n = fis.read(all, off, all.length - off);
                    if (n <= 0) break;
                    off += n;
                }
            }
            int cut = all.length / 2;
            while (cut < all.length && all[cut] != '\n') cut++;
            if (cut < all.length) cut++;
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                fos.write(all, cut, all.length - cut);
                fos.flush();
            }
        } catch (Throwable ignored) {}
    }
}
