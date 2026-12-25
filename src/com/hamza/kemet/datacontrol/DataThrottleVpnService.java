package com.hamza.kemet.datacontrol;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.system.OsConstants;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Local On-Device Android VpnService for Per-App Data Throttling (>=100 KB/s).
 * - Zero external servers, zero root, zero cloud telemetry.
 * - Routes ONLY apps with active rules via Builder.addAllowedApplication() so other apps
 *   bypass the VPN at 100% native hardware speed.
 * - Live notification bar with real-time speed, daily MB usage, ads blocked & Pause/Stop toggle.
 */
public final class DataThrottleVpnService extends VpnService implements TunProxyEngine.HostCallbacks {
    public static final String ACTION_START = "com.hamza.kemet.datacontrol.START";
    public static final String ACTION_STOP = "com.hamza.kemet.datacontrol.STOP";
    public static final String ACTION_RECONFIGURE = "com.hamza.kemet.datacontrol.RECONFIGURE";

    private static final String CH_SERVICE = "kemet_data_vpn_ch";
    private static final String CH_ALERTS = "kemet_data_alerts_ch";
    private static final int NOTIF_ID = 7701;

    public static volatile boolean isRunning = false;
    public static volatile boolean isPausedOnWifi = false;
    public static volatile int activeManagedCount = 0;

    private RuleStore store;
    private ParcelFileDescriptor tunFd;
    private TunProxyEngine engine;
    private ConnectivityManager cm;
    private PackageManager pm;

    private final ConcurrentHashMap<Integer, String> uidPkgCache = new ConcurrentHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile boolean screenOn = true;
    private volatile boolean onWifi = false;
    private volatile String cachedForegroundPkg = "";
    private volatile long lastFgPollMs = 0L;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                screenOn = false;
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                screenOn = true;
            }
        }
    };

    private final ConnectivityManager.NetworkCallback netCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
            onWifi = nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            isPausedOnWifi = onWifi && store != null && store.mobileDataOnly;
        }
        @Override
        public void onLost(Network network) {
            refreshNetworkType();
        }
    };

    private final Runnable statsTicker = new Runnable() {
        int ticks = 0;
        @Override
        public void run() {
            if (!isRunning) return;
            if (engine != null) engine.refreshLiveSpeeds();
            updateForegroundNotification();
            if (++ticks % 5 == 0 && store != null) {
                store.saveStats();
            }
            handler.postDelayed(this, 2000L);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        store = RuleStore.get(this);
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        pm = getPackageManager();
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        screenOn = power == null || power.isInteractive();
        refreshNetworkType();
        createNotificationChannels();

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        try { registerReceiver(screenReceiver, f); } catch (Exception ignored) {}
        try {
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(netCallback);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopVpnInternal();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        startOrReconfigureVpn();
        return START_STICKY;
    }

    @Override
    public void onRevoke() {
        stopVpnInternal();
        stopForeground(true);
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        stopVpnInternal();
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        try { if (cm != null) cm.unregisterNetworkCallback(netCallback); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void refreshNetworkType() {
        boolean wifi = false;
        try {
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                NetworkCapabilities nc = active != null ? cm.getNetworkCapabilities(active) : null;
                wifi = nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            }
        } catch (Exception ignored) {}
        onWifi = wifi;
        isPausedOnWifi = onWifi && store != null && store.mobileDataOnly;
    }

    private void startOrReconfigureVpn() {
        stopVpnInternal();
        refreshNetworkType();
        startForegroundCompat(buildNotification());

        try {
            Builder b = new Builder();
            b.setSession("محبس الداتا — Kemet Data Control");
            b.setMtu(1500);
            b.addAddress("10.111.222.1", 32);
            b.addRoute("0.0.0.0", 0);
            b.addDnsServer("1.1.1.1");
            b.addDnsServer("8.8.8.8");

            Set<String> managed = store.getManagedPackages();
            activeManagedCount = managed.size();

            if (!managed.isEmpty()) {
                int added = 0;
                for (String pkg : managed) {
                    if (pkg.equals(getPackageName())) continue;
                    try {
                        b.addAllowedApplication(pkg);
                        added++;
                    } catch (PackageManager.NameNotFoundException ignored) {}
                }
                if (added == 0) {
                    try { b.addDisallowedApplication(getPackageName()); } catch (Exception ignored) {}
                }
            } else {
                // No per-app rules yet -> exclude our own app so DNS ad-blocking & default saver work safely
                try { b.addDisallowedApplication(getPackageName()); } catch (Exception ignored) {}
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                b.setMetered(false);
            }

            tunFd = b.establish();
            if (tunFd == null) {
                isRunning = false;
                stopForeground(true);
                stopSelf();
                return;
            }

            engine = new TunProxyEngine(this, tunFd, store, this);
            engine.start();
            isRunning = true;
            handler.removeCallbacks(statsTicker);
            handler.postDelayed(statsTicker, 1500L);
            updateForegroundNotification();
        } catch (Throwable t) {
            isRunning = false;
            stopVpnInternal();
            stopForeground(true);
            stopSelf();
        }
    }

    private void stopVpnInternal() {
        isRunning = false;
        handler.removeCallbacks(statsTicker);
        if (engine != null) {
            try { engine.stop(); } catch (Exception ignored) {}
            engine = null;
        }
        if (tunFd != null) {
            try { tunFd.close(); } catch (Exception ignored) {}
            tunFd = null;
        }
        if (store != null) {
            store.setTotalLiveKBps(0);
            store.saveStats();
        }
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CH_SERVICE, "محبس الداتا (شغال بالخلفية)", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            NotificationChannel al = new NotificationChannel(CH_ALERTS, "تنبيهات الحصة اليومية للداتا", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(al);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, DataThrottleVpnService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        long speed = store != null ? store.getTotalLiveKBps() : 0;
        double todayMb = store != null ? (store.getTotalTodayBytes() / (1024.0 * 1024.0)) : 0.0;
        long ads = store != null ? store.getBlockedAdsCount() : 0;

        String title;
        if (isPausedOnWifi) {
            title = "📶 محبس الداتا متوقف مؤقتًا (واي فاي متصل)";
        } else {
            title = String.format(Locale.US, "🛡️ محبس الداتا شغال · %d KB/s", speed);
        }
        String text = String.format(Locale.US, "اليوم: %.1f MB · محكوم: %d تطبيق · إعلانات محجوبة: %d",
                todayMb, activeManagedCount, ads);

        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_SERVICE)
                : new Notification.Builder(this);

        return nb.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(0, "إيقاف المحبس", stopPi)
                .build();
    }

    private void updateForegroundNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && isRunning) {
                nm.notify(NOTIF_ID, buildNotification());
            }
        } catch (Exception ignored) {}
    }

    /* ==================== HostCallbacks ==================== */
    @Override
    public String resolvePackageForConnection(int protocol, int srcIp, int srcPort, int dstIp, int dstPort) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cm != null) {
            try {
                int osProto = (protocol == PacketUtil.PROTO_TCP) ? OsConstants.IPPROTO_TCP : OsConstants.IPPROTO_UDP;
                InetSocketAddress local = new InetSocketAddress(PacketUtil.intToInet4(srcIp), srcPort);
                InetSocketAddress remote = new InetSocketAddress(PacketUtil.intToInet4(dstIp), dstPort);
                int uid = cm.getConnectionOwnerUid(osProto, local, remote);
                if (uid > 0) {
                    String cached = uidPkgCache.get(uid);
                    if (cached != null) return cached;
                    String[] pkgs = pm.getPackagesForUid(uid);
                    if (pkgs != null && pkgs.length > 0) {
                        uidPkgCache.put(uid, pkgs[0]);
                        return pkgs[0];
                    }
                }
            } catch (Throwable ignored) {}
        }
        return "";
    }

    @Override
    public boolean isScreenOn() {
        return screenOn;
    }

    @Override
    public boolean isOnWifi() {
        return onWifi;
    }

    @Override
    public String getForegroundPackage() {
        long now = System.currentTimeMillis();
        if (now - lastFgPollMs < 1500L) return cachedForegroundPkg;
        lastFgPollMs = now;
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {
                UsageEvents events = usm.queryEvents(now - 10_000L, now);
                UsageEvents.Event ev = new UsageEvents.Event();
                String latest = cachedForegroundPkg;
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    if (ev.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                        latest = ev.getPackageName();
                    }
                }
                cachedForegroundPkg = latest != null ? latest : "";
            }
        } catch (Throwable ignored) {}
        return cachedForegroundPkg;
    }

    @Override
    public void onQuotaAlert(String pkg, int pct) {
        try {
            String appLabel = pkg;
            try {
                appLabel = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (Exception ignored) {}
            RuleStore.AppRule r = store.getRule(pkg);
            String msg = pct >= 100
                    ? ("وصل تطبيق «" + appLabel + "» لـ 100% من حصته اليومية — تم "
                       + (r != null && RuleStore.CAP_ACTION_BLOCK.equals(r.onCapAction)
                          ? "إيقاف بياناته لحد بكرة."
                          : "تخفيف سرعته تلقائيًا إلى 100 KB/s لتوفير الباقة!"))
                    : ("تنبيه: تطبيق «" + appLabel + "» استهلك 80% من حصته اليومية!");

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            nm.notify(7800 + Math.abs(pkg.hashCode() % 100),
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("⚠️ تنبيه محبس الداتا")
                      .setContentText(msg)
                      .setStyle(new Notification.BigTextStyle().bigText(msg))
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }
}
