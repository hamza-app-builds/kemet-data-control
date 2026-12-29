package com.hamza.kemet.throttle;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkRequest;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Build;

/**
 * Multi-Layer Auto-Wake Coordinator (Android 7-15, Samsung OneUI & Oppo ColorOS):
 *  - Layer 1 (Instant): ConnectivityManager.registerNetworkCallback(NetworkRequest, PendingIntent)
 *    held directly inside Android system_server even after full service sleep & process exit!
 *  - Layer 2 (Backup): JobScheduler NETWORK_TYPE_ANY persisted job.
 *  - Layer 3 (Safety Net): Graceful 1-tap notification fallback if OS/OEM ever blocks background FGS.
 */
public final class WakeArmer {
    public static final int JOB_ID_NET_WAKE = 9101;
    public static final int JOB_ID_RETRY_WAKE = 9102;
    public static final int JOB_ID_WATCHDOG = 9103;

    /**
     * Process-death watchdog: while protection is wanted and running, keep
     * one persisted job queued. If the app process is killed, the job
     * survives in system_server and re-wakes the VPN service instead of
     * relying solely on START_STICKY recreation timing.
     */
    public static void armWatchdog(Context ctx) {
        long delay = DataThrottleVpnService.liveTunTestMode ? 20_000L : 300_000L;
        scheduleWakeJob(ctx, JOB_ID_WATCHDOG, delay);
    }
    private static final int REQ_PI_NET_WAKE = 9150;
    private static final int NOTIF_WAKE_FALLBACK = 7799;
    private static final String CH_WAKE = "mahbas_wake_fallback_ch";

    private static volatile long lastWakeAttemptMs = 0L;

    private WakeArmer() {}

    private static PendingIntent buildNetCallbackPendingIntent(Context ctx, boolean mutable) {
        Intent i = new Intent(ctx.getApplicationContext(), NetworkWakeReceiver.class);
        i.setAction(NetworkWakeReceiver.ACTION_NET_CALLBACK_WAKE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= mutable ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !mutable) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx.getApplicationContext(), REQ_PI_NET_WAKE, i, flags);
    }

    public static void armSleepWatchers(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();

        // Layer 1: System-server PendingIntent network callback (API 26+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    NetworkRequest.Builder requestBuilder = new NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
                    // Production waits for validated internet. The isolated CI live-TUN
                    // probe intentionally uses a local host endpoint and must also verify
                    // that the service wakes when the transport returns before validation.
                    if (!DataThrottleVpnService.liveTunTestMode) {
                        requestBuilder.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    }
                    NetworkRequest req = requestBuilder.build();
                    try {
                        PendingIntent pi = buildNetCallbackPendingIntent(app, true);
                        try { cm.unregisterNetworkCallback(pi); } catch (Exception ignored) {}
                        cm.registerNetworkCallback(req, pi);
                        DiagLog.log(app, "WAKE_ARM", "Layer1 ConnectivityManager PendingIntent (mutable) registered");
                    } catch (Exception first) {
                        PendingIntent pi = buildNetCallbackPendingIntent(app, false);
                        try { cm.unregisterNetworkCallback(pi); } catch (Exception ignored) {}
                        cm.registerNetworkCallback(req, pi);
                        DiagLog.log(app, "WAKE_ARM", "Layer1 ConnectivityManager PendingIntent (immutable fallback) registered");
                    }
                }
            } catch (Exception t) {
                DiagLog.log(app, "WAKE_ARM_ERR", "Layer1 PI failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }

        // Layer 2: JobScheduler NETWORK_TYPE_ANY backup
        scheduleWakeJob(app, JOB_ID_NET_WAKE, 2500L);
    }

    public static void scheduleWakeJob(Context ctx, int jobId, long minLatencyMs) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        try {
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            ComponentName cn = new ComponentName(app, NetworkWakeJobService.class);
            JobInfo.Builder b = new JobInfo.Builder(jobId, cn)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(Math.max(500L, minLatencyMs))
                    .setPersisted(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                b.setImportantWhileForeground(true);
            }
            int res = js.schedule(b.build());
            DiagLog.log(app, "WAKE_ARM", "Layer2 JobScheduler id=" + jobId
                    + " delay=" + minLatencyMs + "ms res=" + (res == JobScheduler.RESULT_SUCCESS ? "OK" : "FAIL"));
        } catch (Exception t) {
            DiagLog.log(app, "WAKE_ARM_ERR", "Layer2 Job failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    public static void disarmSleepWatchers(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    try { cm.unregisterNetworkCallback(buildNetCallbackPendingIntent(app, true)); } catch (Exception ignored) {}
                    try { cm.unregisterNetworkCallback(buildNetCallbackPendingIntent(app, false)); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }
        try {
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) {
                js.cancel(JOB_ID_NET_WAKE);
                js.cancel(JOB_ID_RETRY_WAKE);
                js.cancel(JOB_ID_WATCHDOG);
            }
        } catch (Exception ignored) {}
        cancelFallbackWakeNotification(app);
    }

    public static void cancelFallbackWakeNotification(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getApplicationContext()
                    .getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_WAKE_FALLBACK);
        } catch (Exception ignored) {}
    }

    /**
     * Centralized safe wake trigger from any background component. Never throws uncaught exceptions.
     */
    public static synchronized boolean attemptWakeFromBackground(Context ctx, String source, boolean skipDebounce) {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        RuleStore store = RuleStore.get(app);

        if (DataThrottleVpnService.isRunning) {
            DiagLog.log(app, "WAKE_SKIP", source + ": VPN already running");
            armWatchdog(app);
            return true;
        }
        // Network lifecycle follows the user's explicit VPN on/off choice.
        // Auto-wake is not an optional secondary toggle: if the user left protection
        // enabled, restore it whenever validated internet returns.
        if (!store.userWantedVpn) {
            DiagLog.log(app, "WAKE_SKIP", source + ": user disabled protection");
            return false;
        }

        long now = System.currentTimeMillis();
        if (!skipDebounce && (now - lastWakeAttemptMs) < 1800L) {
            DiagLog.log(app, "WAKE_SKIP", source + ": debounced");
            return false;
        }

        String nets = NetworkStateHelper.describeNetworks(app);
        if ("NONE".equals(nets) && DataThrottleVpnService.liveTunTestMode
                && NetworkStateHelper.hasInternetNetwork(app, false)) {
            nets = "TEST_INTERNET_TRANSPORT";
        }
        if ("NONE".equals(nets)) {
            DiagLog.log(app, "WAKE_WAIT", source + ": no real internet yet (" + nets + ")");
            return false;
        }

        boolean hasConsent;
        try {
            hasConsent = (VpnService.prepare(app) == null);
        } catch (Exception t) {
            hasConsent = false;
        }
        if (!hasConsent) {
            DiagLog.log(app, "WAKE_ERR", source + ": VPN consent missing/revoked");
            showFallbackWakeNotification(app, "الإنترنت عاد — اضغط لتأكيد إذن VPN وتشغيل محبس الداتا");
            return false;
        }

        lastWakeAttemptMs = now;
        boolean battExempt = NetworkStateHelper.isIgnoringBatteryOptimizations(app);
        DiagLog.log(app, "WAKE_TRY", source + ": nets=" + nets + " battExempt=" + battExempt);

        Intent startIntent = new Intent(app, DataThrottleVpnService.class);
        startIntent.setAction(DataThrottleVpnService.ACTION_WAKE_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(startIntent);
            } else {
                app.startService(startIntent);
            }
            DiagLog.log(app, "WAKE_OK", source + ": startForegroundService dispatched cleanly");
            return true;
        } catch (Exception t) {
            DiagLog.log(app, "WAKE_BLOCKED", source + ": " + t.getClass().getSimpleName()
                    + ": " + t.getMessage() + " | battExempt=" + battExempt);
            showFallbackWakeNotification(app,
                    battExempt
                            ? "النت رجع — النظام قيّد التشغيل الخلفي، اضغط هنا للتشغيل الفوري"
                            : "النت رجع — اضغط للتشغيل (فعّل استثناء البطارية ليعمل تلقائيًا)");
            scheduleWakeJob(app, JOB_ID_RETRY_WAKE, 12_000L);
            return false;
        }
    }

    public static void showFallbackWakeNotification(Context ctx, String body) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CH_WAKE, "تنبيه استيقاظ محبس الداتا", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("يظهر فقط إذا منع النظام تشغيل المحبس تلقائيًا عند عودة الإنترنت");
                nm.createNotificationChannel(ch);
            }
            Intent tap = new Intent(app, WakeTrampolineActivity.class);
            tap.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(app, 9199, tap,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(app, CH_WAKE)
                    : new Notification.Builder(app);
            nm.notify(NOTIF_WAKE_FALLBACK,
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("🌐 النت رجع — اضغط للتشغيل")
                      .setContentText(body)
                      .setStyle(new Notification.BigTextStyle().bigText(body))
                      .setContentIntent(pi)
                      .addAction(0, "▶ تشغيل الآن", pi)
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }
}
