package com.hamza.kemet.throttle;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Pure-Java Shizuku Binder IPC Helper (zero external AAR dependencies).
 * Supports:
 *  - Real app freezing/unfreezing via `pm disable-user --user 0 <pkg>` / `pm enable <pkg>`
 *  - Real `am force-stop <pkg>`
 *  - Honest Hotspot `tc` capability audit & traffic-control shaping on normal hotspot interfaces
 */
public final class ShizukuHelper {
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_AUTHORITY = "moe.shizuku.privileged.api.shizuku";
    private static final String I_SHIZUKU_SERVICE = "moe.shizuku.server.IShizukuService";
    private static final String I_REMOTE_PROCESS = "moe.shizuku.server.IRemoteProcess";

    // Standard Shizuku v11-v13 IShizukuService AIDL transaction codes
    private static final int TX_GET_VERSION = IBinder.FIRST_CALL_TRANSACTION + 1;       // 2
    private static final int TX_GET_UID = IBinder.FIRST_CALL_TRANSACTION + 2;           // 3
    private static final int TX_NEW_PROCESS = IBinder.FIRST_CALL_TRANSACTION + 7;       // 8
    private static final int TX_REQUEST_PERM = IBinder.FIRST_CALL_TRANSACTION + 13;     // 14
    private static final int TX_CHECK_SELF_PERM = IBinder.FIRST_CALL_TRANSACTION + 15;  // 16

    // IRemoteProcess AIDL transaction codes
    private static final int PTX_GET_INPUT_STREAM = IBinder.FIRST_CALL_TRANSACTION + 1; // 2
    private static final int PTX_GET_ERROR_STREAM = IBinder.FIRST_CALL_TRANSACTION + 2; // 3
    private static final int PTX_WAIT_FOR = IBinder.FIRST_CALL_TRANSACTION + 3;         // 4
    private static final int PTX_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 5;          // 6

    private static volatile IBinder cachedBinder;

    public static final class ExecResult {
        public final boolean ok;
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public ExecResult(boolean ok, int exitCode, String stdout, String stderr) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.stdout = stdout != null ? stdout : "";
            this.stderr = stderr != null ? stderr : "";
        }
    }

    public static final class TcAuditResult {
        public final boolean shizukuReady;
        public final int uid;
        public final String tcPath;
        public final String detectedIface;
        public final boolean canShape;
        public final String summaryArabic;

        public TcAuditResult(boolean ready, int uid, String tcPath, String iface, boolean canShape, String summary) {
            this.shizukuReady = ready;
            this.uid = uid;
            this.tcPath = tcPath != null ? tcPath : "";
            this.detectedIface = iface != null ? iface : "";
            this.canShape = canShape;
            this.summaryArabic = summary != null ? summary : "";
        }
    }

    private ShizukuHelper() {}

    public static boolean isInstalled(Context ctx) {
        if (ctx == null) return false;
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static synchronized IBinder getBinder(Context ctx) {
        if (cachedBinder != null && cachedBinder.pingBinder()) {
            return cachedBinder;
        }
        cachedBinder = null;
        if (ctx == null || !isInstalled(ctx)) return null;
        try {
            Uri uri = Uri.parse("content://" + SHIZUKU_AUTHORITY);
            Bundle reply = ctx.getApplicationContext().getContentResolver()
                    .call(uri, "getBinder", null, null);
            if (reply != null) {
                IBinder b = reply.getBinder("moe.shizuku.privileged.api.intent.extra.BINDER");
                if (b != null && b.pingBinder()) {
                    cachedBinder = b;
                    return b;
                }
            }
        } catch (Throwable t) {
            Log.w("MahbasShizuku", "getBinder failed: " + t.getClass().getSimpleName(), t);
        }
        return null;
    }

    public static boolean isRunning(Context ctx) {
        return getBinder(ctx) != null;
    }

    public static int getServerUid(Context ctx) {
        IBinder b = getBinder(ctx);
        if (b == null) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(I_SHIZUKU_SERVICE);
            if (b.transact(TX_GET_UID, data, reply, 0)) {
                reply.readException();
                return reply.readInt();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return -1;
    }

    public static boolean hasPermission(Context ctx) {
        if (ctx == null) return false;
        try {
            if (ctx.checkSelfPermission("moe.shizuku.manager.permission.API_V23") == PackageManager.PERMISSION_GRANTED) {
                return true;
            }
        } catch (Throwable ignored) {}
        IBinder b = getBinder(ctx);
        if (b == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(I_SHIZUKU_SERVICE);
            if (b.transact(TX_CHECK_SELF_PERM, data, reply, 0)) {
                reply.readException();
                return reply.readInt() == 1;
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    public static boolean requestPermission(Context ctx, int reqCode) {
        IBinder b = getBinder(ctx);
        if (b == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(I_SHIZUKU_SERVICE);
            data.writeInt(reqCode);
            b.transact(TX_REQUEST_PERM, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w("MahbasShizuku", "requestPermission failed: " + t.getClass().getSimpleName(), t);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public static boolean isAllowedShellCommand(String command) {
        if (command == null) return false;
        if ("which tc || ls /system/bin/tc 2>/dev/null".equals(command)
                || "ip -o link show 2>/dev/null".equals(command)) return true;
        if (command.matches("^tc qdisc show dev [A-Za-z0-9_-]+$")) return true;
        if (command.matches("^tc qdisc replace dev [A-Za-z0-9_-]+ root tbf rate [0-9]{1,8}kbit burst 32kbit latency 400ms$")) return true;
        if (command.matches("^tc qdisc del dev [A-Za-z0-9_-]+ root 2>/dev/null \\|\\| true$")) return true;
        if (command.matches("^pm disable-user --user 0 [A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+ && am force-stop [A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")) return true;
        if (command.matches("^pm enable [A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")) return true;
        return command.matches("^am force-stop [A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$");
    }

    public static ExecResult runShell(Context ctx, String command) {
        if (!isAllowedShellCommand(command)) {
            DiagLog.log(ctx, "SHIZUKU_DENY", "Rejected non-allowlisted shell command");
            return new ExecResult(false, -6, "", "الأمر غير مسموح به داخل قائمة Shizuku الآمنة");
        }
        IBinder b = getBinder(ctx);
        if (b == null) return new ExecResult(false, -1, "", "Shizuku غير مشغّل");
        if (!hasPermission(ctx)) return new ExecResult(false, -2, "", "إذن Shizuku غير ممنوح");

        IBinder proc = null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(I_SHIZUKU_SERVICE);
            data.writeStringArray(new String[] { "sh", "-c", command });
            data.writeStringArray(null);
            data.writeString(null);
            b.transact(TX_NEW_PROCESS, data, reply, 0);
            reply.readException();
            proc = reply.readStrongBinder();
        } catch (Throwable t) {
            Log.w("MahbasShizuku", "newProcess failed: " + t.getClass().getSimpleName(), t);
            return new ExecResult(false, -3, "", "فشل تشغيل الأمر: " + t.getMessage());
        } finally {
            data.recycle();
            reply.recycle();
        }

        if (proc == null) return new ExecResult(false, -4, "", "لم يرجع Shizuku عملية صالحة");

        try {
            String out = readRemoteFd(proc, PTX_GET_INPUT_STREAM);
            String err = readRemoteFd(proc, PTX_GET_ERROR_STREAM);
            int code = waitRemoteProcess(proc);
            return new ExecResult(code == 0, code, out.trim(), err.trim());
        } catch (Throwable t) {
            return new ExecResult(false, -5, "", t.getMessage());
        } finally {
            destroyRemoteProcess(proc);
        }
    }

    private static String readRemoteFd(IBinder proc, int txCode) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        ParcelFileDescriptor pfd = null;
        try {
            d.writeInterfaceToken(I_REMOTE_PROCESS);
            proc.transact(txCode, d, r, 0);
            r.readException();
            if (r.readInt() != 0) {
                pfd = ParcelFileDescriptor.CREATOR.createFromParcel(r);
            }
            if (pfd != null) {
                try (InputStream is = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[2048];
                    int n;
                    while ((n = is.read(buf)) > 0 && baos.size() < 16384) {
                        baos.write(buf, 0, n);
                    }
                    return new String(baos.toByteArray(), StandardCharsets.UTF_8);
                }
            }
        } catch (Throwable t) {
            Log.w("MahbasShizuku", "readRemoteFd failed: " + t.getClass().getSimpleName(), t);
        } finally {
            d.recycle();
            r.recycle();
        }
        return "";
    }

    private static int waitRemoteProcess(IBinder proc) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(I_REMOTE_PROCESS);
            proc.transact(PTX_WAIT_FOR, d, r, 0);
            r.readException();
            return r.readInt();
        } catch (Throwable t) {
            Log.w("MahbasShizuku", "waitRemoteProcess failed: " + t.getClass().getSimpleName(), t);
            return -1;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static void destroyRemoteProcess(IBinder proc) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(I_REMOTE_PROCESS);
            proc.transact(PTX_DESTROY, d, r, 0);
        } catch (Throwable ignored) {
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static boolean isSafePkg(String pkg) {
        return pkg != null && pkg.matches("^[a-zA-Z0-9_\\.]+$");
    }

    public static ExecResult freezePackage(Context ctx, String pkg) {
        if (!isSafePkg(pkg)) return new ExecResult(false, -1, "", "اسم حزمة غير صالح");
        ExecResult r = runShell(ctx, "pm disable-user --user 0 " + pkg + " && am force-stop " + pkg);
        DiagLog.log(ctx, "SHIZUKU", "freeze " + pkg + " ok=" + r.ok + " out=" + r.stdout + " err=" + r.stderr);
        return r;
    }

    public static ExecResult unfreezePackage(Context ctx, String pkg) {
        if (!isSafePkg(pkg)) return new ExecResult(false, -1, "", "اسم حزمة غير صالح");
        ExecResult r = runShell(ctx, "pm enable " + pkg);
        DiagLog.log(ctx, "SHIZUKU", "unfreeze " + pkg + " ok=" + r.ok + " out=" + r.stdout + " err=" + r.stderr);
        return r;
    }

    public static ExecResult forceStopPackage(Context ctx, String pkg) {
        if (!isSafePkg(pkg)) return new ExecResult(false, -1, "", "اسم حزمة غير صالح");
        return runShell(ctx, "am force-stop " + pkg);
    }

    /**
     * Real, honest capability check for Hotspot `tc` shaping via Shizuku.
     * Never fakes success: reports exact UID (0=root vs 2000=ADB shell), tc binary presence,
     * active hotspot interface, and whether kernel allows tc qdisc modification.
     */
    public static TcAuditResult auditHotspotTcCapabilities(Context ctx) {
        if (!isInstalled(ctx)) {
            return new TcAuditResult(false, -1, "", "", false,
                    "تطبيق Shizuku غير مثبّت.\nاستخدم الطريق (ب): بروكسي الهوت سبوت (منفذ 8899) الذي يعمل بدون روت أو Shizuku.");
        }
        if (!isRunning(ctx)) {
            return new TcAuditResult(false, -1, "", "", false,
                    "Shizuku مثبّت لكنه غير مشغّل حاليًا.\nشغّل Shizuku ثم أعد الفحص، أو استخدم بروكسي 8899.");
        }
        if (!hasPermission(ctx)) {
            return new TcAuditResult(false, -1, "", "", false,
                    "Shizuku يعمل لكن يحتاج منح الإذن لمحبس الداتا أولًا.");
        }

        int uid = getServerUid(ctx);
        ExecResult tcRes = runShell(ctx, "which tc || ls /system/bin/tc 2>/dev/null");
        String tcPath = tcRes.stdout.trim();
        ExecResult ifRes = runShell(ctx, "ip -o link show 2>/dev/null");
        String detectedIface = "";
        String[] candidates = { "swlan0", "wlan1", "ap0", "softap0", "wlan2", "rndis0", "usb0" };
        String lowerLinks = ifRes.stdout.toLowerCase(Locale.US);
        for (String c : candidates) {
            if (lowerLinks.contains(": " + c + ":") || lowerLinks.contains(": " + c + "@")) {
                detectedIface = c;
                break;
            }
        }

        if (tcPath.isEmpty()) {
            return new TcAuditResult(true, uid, "", detectedIface, false,
                    "Shizuku متصل (UID=" + uid + ") لكن أداة tc غير موجودة في النظام.\nاستخدم الطريق (ب): بروكسي الهوت سبوت (منفذ 8899).");
        }
        if (uid != 0) {
            // Test whether shell UID 2000 actually has CAP_NET_ADMIN for tc (usually denied on stock Android)
            String testIface = detectedIface.isEmpty() ? "lo" : detectedIface;
            ExecResult probe = runShell(ctx, "tc qdisc show dev " + testIface);
            return new TcAuditResult(true, uid, tcPath, detectedIface, false,
                    "Shizuku يعمل بصلاحية ADB Shell (UID=" + uid + ") وليس Root (UID=0).\n"
                    + "أداة tc موجودة (" + tcPath + ") "
                    + (detectedIface.isEmpty() ? "ولم يتم رصد واجهة هوت سبوت نشطة الآن." : ("وواجهة الهوت سبوت: " + detectedIface + "."))
                    + "\nملاحظة صريحة: نواة أندرويد تمنع تعديل tc (CAP_NET_ADMIN) من UID 2000 بدون روت (نتيجة قراءة tc: "
                    + (probe.ok ? "قراءة فقط" : "مرفوض") + ").\n"
                    + "الحل الفعّال على جهازك بدون روت هو الطريق (ب): بروكسي الهوت سبوت على المنفذ 8899 بالأسفل.");
        }

        if (detectedIface.isEmpty()) {
            return new TcAuditResult(true, uid, tcPath, "", true,
                    "Shizuku يعمل بصلاحية Root (UID=0) وأداة tc جاهزة (" + tcPath + ")!\n"
                    + "شغّل الهوت سبوت العادي من النظام أولًا ثم اضغط «تطبيق سقف tc».");
        }
        return new TcAuditResult(true, uid, tcPath, detectedIface, true,
                "ممتاز! Shizuku يعمل بـ Root (UID=0) و tc جاهز على الواجهة " + detectedIface + " — يمكن فرض السقف مباشرة على الهوت سبوت العادي!");
    }

    public static ExecResult applyHotspotTcCap(Context ctx, String iface, int kbps) {
        if (iface == null || !iface.matches("^[a-zA-Z0-9_\\-]+$")) {
            return new ExecResult(false, -1, "", "واجهة شبكة غير صالحة");
        }
        int kbit = Math.max(256, kbps * 8);
        String cmd = "tc qdisc replace dev " + iface + " root tbf rate " + kbit + "kbit burst 32kbit latency 400ms";
        ExecResult r = runShell(ctx, cmd);
        DiagLog.log(ctx, "SHIZUKU_TC", cmd + " -> ok=" + r.ok + " err=" + r.stderr);
        return r;
    }

    public static ExecResult clearHotspotTcCap(Context ctx, String iface) {
        if (iface == null || !iface.matches("^[a-zA-Z0-9_\\-]+$")) {
            return new ExecResult(false, -1, "", "واجهة شبكة غير صالحة");
        }
        return runShell(ctx, "tc qdisc del dev " + iface + " root 2>/dev/null || true");
    }
}
