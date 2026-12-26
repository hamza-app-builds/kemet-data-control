package com.hamza.kemet.datacontrol;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.service.quicksettings.TileService;
import android.system.OsConstants;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 3araby Data Saver v4.0 — Ultra Low-Battery Local On-Device VpnService:
 * - Pauses UI notification ticker completely while screen is OFF (0% ticker battery drain!)
 * - Skips redundant notification Bitmap allocations when speed & MB haven't changed
 * - Zero-restart live rule updates when whole-device VPN is already active (eliminates 2s UI freeze!)
 * - Multi-DNS fast servers + IPv6 leak closure + Big 96x96 status-bar speedometer
 */
public final class DataThrottleVpnService extends VpnService implements TunProxyEngine.HostCallbacks {
    public static final String ACTION_START = "com.hamza.kemet.datacontrol.START";
    public static final String ACTION_STOP = "com.hamza.kemet.datacontrol.STOP";
    public static final String ACTION_RECONFIGURE = "com.hamza.kemet.datacontrol.RECONFIGURE";
    public static final String ACTION_KILL_PKG = "com.hamza.kemet.datacontrol.KILL_PKG";
    public static final String ACTION_KILL_ALL_BG = "com.hamza.kemet.datacontrol.KILL_ALL_BG";
    public static final String ACTION_THROTTLE_100 = "com.hamza.kemet.datacontrol.THROTTLE_100";
    public static final String ACTION_FREEZE_PKG = "com.hamza.kemet.datacontrol.FREEZE_PKG";
    public static final String EXTRA_PKG = "pkg";

    private static final String CH_SERVICE = "kemet_data_vpn_ch";
    private static final String CH_ALERTS = "kemet_data_alerts_ch";
    private static final int NOTIF_ID = 7701;

    public static volatile boolean isRunning = false;
    public static volatile boolean isPausedOnWifi = false;
    public static volatile int activeManagedCount = 0;
    public static volatile long deviceLiveBytesPerSec = 0L;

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

    // Smart reconfigure tracking (avoids restarting TUN on every button tap!)
    private boolean currentWholeDevice = false;
    private String currentDnsProvider = "";

    // Notification diffing (prevents wasted Bitmap + IPC wakeups when idle!)
    private long lastNotifKBps = -1L;
    private long lastNotifTenthMb = -1L;
    private boolean lastNotifPaused = false;
    private boolean lastNotifMeter = true;

    private long prevTrafficBytes = -1L;
    private long prevTrafficTimeMs = 0L;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                screenOn = false;
                // BATTERY SAVER: pause notification & widget ticker while screen is OFF!
                handler.removeCallbacks(statsTicker);
                if (store != null) store.saveStats();
                if (engine != null && store != null && (store.screenOffBlock || store.strictBackgroundLock)) {
                    engine.killAllBackgroundSessions();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                screenOn = true;
                if (isRunning) {
                    prevTrafficBytes = -1L;
                    handler.removeCallbacks(statsTicker);
                    handler.postDelayed(statsTicker, 500L);
                }
            }
        }
    };

    private final ConnectivityManager.NetworkCallback netCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
            onWifi = nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            isPausedOnWifi = onWifi && store != null && !store.throttleOnWifi;
        }
        @Override
        public void onLost(Network network) { refreshNetworkType(); }
    };

    private final Runnable statsTicker = new Runnable() {
        int ticks = 0;
        @Override
        public void run() {
            if (!isRunning || !screenOn) return;
            sampleDeviceLiveSpeed();
            if (engine != null) engine.refreshLiveSpeeds();
            updateForegroundNotification(false);
            if (++ticks % 10 == 0 && store != null) {
                store.saveStats();
            }
            if (ticks % 4 == 0) {
                syncQuickTile();
            }
            // Adaptive battery-friendly interval: 1.5s when active, 3s when speed == 0!
            long vpnK = store != null ? store.getTotalLiveKBps() : 0L;
            long delay = (vpnK > 0 || deviceLiveBytesPerSec > 2048L) ? 1500L : 3000L;
            handler.postDelayed(this, delay);
        }
    };

    private void sampleDeviceLiveSpeed() {
        try {
            long rx = TrafficStats.getTotalRxBytes();
            long tx = TrafficStats.getTotalTxBytes();
            if (rx >= 0 && tx >= 0) {
                long total = rx + tx;
                long now = System.currentTimeMillis();
                if (prevTrafficBytes >= 0 && now > prevTrafficTimeMs) {
                    long deltaBytes = Math.max(0L, total - prevTrafficBytes);
                    long dt = now - prevTrafficTimeMs;
                    deviceLiveBytesPerSec = (deltaBytes * 1000L) / Math.max(1L, dt);
                }
                prevTrafficBytes = total;
                prevTrafficTimeMs = now;
            }
        } catch (Throwable ignored) {}
    }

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
            syncQuickTile();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_KILL_PKG.equals(action)) {
            String pkg = intent.getStringExtra(EXTRA_PKG);
            if (engine != null && pkg != null) engine.killSessionsForPackage(pkg);
            killBgProcess(pkg);
            return START_STICKY;
        }

        if (ACTION_KILL_ALL_BG.equals(action)) {
            if (engine != null) engine.killAllBackgroundSessions();
            return START_STICKY;
        }

        if (ACTION_THROTTLE_100.equals(action)) {
            String pkg = intent.getStringExtra(EXTRA_PKG);
            if (pkg != null && !pkg.isEmpty()) {
                store.setRule(pkg, RuleStore.MODE_THROTTLE, 100, 100, RuleStore.CAP_ACTION_THROTTLE_100);
                cancelAlertNotif(pkg);
                if (isRunning) smartReconfigure();
            }
            return START_STICKY;
        }

        if (ACTION_FREEZE_PKG.equals(action)) {
            String pkg = intent.getStringExtra(EXTRA_PKG);
            if (pkg != null && !pkg.isEmpty()) {
                store.setRule(pkg, RuleStore.MODE_FROZEN, 100, 0, RuleStore.CAP_ACTION_BLOCK);
                if (engine != null) engine.killSessionsForPackage(pkg);
                killBgProcess(pkg);
                cancelAlertNotif(pkg);
                if (isRunning) smartReconfigure();
            }
            return START_STICKY;
        }

        if (ACTION_RECONFIGURE.equals(action) && isRunning) {
            smartReconfigure();
            return START_STICKY;
        }

        startOrReconfigureVpn();
        return START_STICKY;
    }

    /** Zero-freeze live update: if whole-device TUN & DNS haven't changed, RuleStore takes effect immediately! */
    private void smartReconfigure() {
        refreshNetworkType();
        activeManagedCount = store.getManagedPackages().size();
        boolean wantWhole = shouldRouteWholeDevice();
        String wantDns = store.dnsProvider != null ? store.dnsProvider : "cloudflare";
        if (currentWholeDevice && wantWhole && wantDns.equals(currentDnsProvider) && engine != null && tunFd != null) {
            updateForegroundNotification(true);
            syncQuickTile();
            return;
        }
        startOrReconfigureVpn();
    }

    private boolean shouldRouteWholeDevice() {
        return store.fullDeviceMode
                || store.strictBackgroundLock
                || store.force180pSocial
                || store.globalCustomSpeedKBps > 0
                || store.blockAutoUpdatesMobile
                || store.monthlyBudgetEnabled
                || store.scheduleEnabled
                || !store.getCustomDomains().isEmpty()
                || store.getManagedPackages().isEmpty();
    }

    private void killBgProcess(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) am.killBackgroundProcesses(pkg);
        } catch (Throwable ignored) {}
    }

    private void cancelAlertNotif(String pkg) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && pkg != null) nm.cancel(7900 + Math.abs(pkg.hashCode() % 100));
        } catch (Exception ignored) {}
    }

    @Override
    public void onRevoke() {
        stopVpnInternal();
        stopForeground(true);
        syncQuickTile();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        stopVpnInternal();
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        try { if (cm != null) cm.unregisterNetworkCallback(netCallback); } catch (Exception ignored) {}
        syncQuickTile();
        super.onDestroy();
    }

    private void syncQuickTile() {
        DataWidgetProvider.updateAllWidgets(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try { TileService.requestListeningState(this, new ComponentName(this, DataTileService.class)); }
            catch (Throwable ignored) {}
        }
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
        isPausedOnWifi = onWifi && store != null && !store.throttleOnWifi;
    }

    private void startOrReconfigureVpn() {
        stopVpnInternal();
        refreshNetworkType();
        startForegroundCompat(buildNotification());

        try {
            Builder b = new Builder();
            b.setSession("3araby Data Saver v4.0");
            b.setMtu(1500);
            b.addAddress("10.111.222.1", 32);
            b.addRoute("0.0.0.0", 0);
            try {
                b.addAddress("fd00:1:fd00:1:fd00:1:fd00:1", 128);
                b.addRoute("::", 0);
            } catch (Throwable ignored) {}

            String[] dns = store.getDnsServers();
            b.addDnsServer(dns[0]);
            b.addDnsServer(dns[1]);
            currentDnsProvider = store.dnsProvider != null ? store.dnsProvider : "cloudflare";

            Set<String> managed = store.getManagedPackages();
            activeManagedCount = managed.size();
            boolean routeWholeDevice = shouldRouteWholeDevice();
            currentWholeDevice = routeWholeDevice;

            if (!routeWholeDevice) {
                int added = 0;
                for (String pkg : managed) {
                    if (pkg.equals(getPackageName())) continue;
                    try { b.addAllowedApplication(pkg); added++; }
                    catch (PackageManager.NameNotFoundException ignored) {}
                }
                if (added == 0) {
                    try { b.addDisallowedApplication(getPackageName()); } catch (Exception ignored) {}
                    currentWholeDevice = true;
                }
            } else {
                try { b.addDisallowedApplication(getPackageName()); } catch (Exception ignored) {}
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                b.setMetered(false);
            }

            tunFd = b.establish();
            if (tunFd == null) {
                isRunning = false;
                stopForeground(true);
                syncQuickTile();
                stopSelf();
                return;
            }

            engine = new TunProxyEngine(this, tunFd, store, this);
            engine.start();
            isRunning = true;
            prevTrafficBytes = -1L;
            handler.removeCallbacks(statsTicker);
            if (screenOn) handler.postDelayed(statsTicker, 1200L);
            updateForegroundNotification(true);
            syncQuickTile();
        } catch (Throwable t) {
            isRunning = false;
            stopVpnInternal();
            stopForeground(true);
            syncQuickTile();
            stopSelf();
        }
    }

    private void stopVpnInternal() {
        isRunning = false;
        deviceLiveBytesPerSec = 0L;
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
            NotificationChannel ch = new NotificationChannel(CH_SERVICE, "3araby Data Saver · عداد السرعة الحي", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            NotificationChannel al = new NotificationChannel(CH_ALERTS, "تنبيهات سرقة الخلفية والحصة اليومية", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(al);
        }
    }

    private long computeDisplayBytesPerSec() {
        long vpnKBps = store != null ? store.getTotalLiveKBps() : 0L;
        long vpnBytesSec = vpnKBps * 1024L;
        return (!isPausedOnWifi && isRunning && vpnBytesSec > 0)
                ? vpnBytesSec
                : (isRunning ? (deviceLiveBytesPerSec / 2L) : deviceLiveBytesPerSec);
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, DataThrottleVpnService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent killBgIntent = new Intent(this, DataThrottleVpnService.class).setAction(ACTION_KILL_ALL_BG);
        PendingIntent killBgPi = PendingIntent.getService(this, 3, killBgIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        long realBytesSec = computeDisplayBytesPerSec();
        long displayKBps = realBytesSec / 1024L;
        double todayMb = store != null ? (store.getTotalTodayBytes() / (1024.0 * 1024.0)) : 0.0;
        long ads = store != null ? store.getBlockedAdsCount() : 0;
        long bgBlocked = store != null ? store.getBlockedBgCount() : 0;

        String title;
        if (isPausedOnWifi) {
            title = String.format(Locale.US, "📶 واي فاي مفتوح · %d KB/s", displayKBps);
        } else if (store != null && store.globalCustomSpeedKBps > 0) {
            title = String.format(Locale.US, "🛡️ 3araby Data Saver · حد %dK · حي %d KB/s", store.globalCustomSpeedKBps, displayKBps);
        } else {
            title = String.format(Locale.US, "🛡️ 3araby Data Saver · %d KB/s", displayKBps);
        }
        String text = String.format(Locale.US, "اليوم: %.1f MB · خلفيات مقفولة: %d · إعلانات: %d",
                todayMb, bgBlocked, ads);

        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_SERVICE)
                : new Notification.Builder(this);

        if (store != null && store.statusBarSpeedMeter) {
            nb.setSmallIcon(SpeedIconRenderer.createSpeedIcon(realBytesSec));
        } else {
            nb.setSmallIcon(R.mipmap.ic_launcher);
        }

        return nb.setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(0, "⚡ قفل الخلفيات", killBgPi)
                .addAction(0, "⏹ إيقاف", stopPi)
                .build();
    }

    private void updateForegroundNotification(boolean force) {
        try {
            long realBytesSec = computeDisplayBytesPerSec();
            long kb = realBytesSec / 1024L;
            long tenthMb = store != null ? (store.getTotalTodayBytes() / 104857L) : 0L;
            boolean meterOn = store != null && store.statusBarSpeedMeter;
            if (!force && kb == lastNotifKBps && tenthMb == lastNotifTenthMb
                    && isPausedOnWifi == lastNotifPaused && meterOn == lastNotifMeter) {
                return; // BATTERY SAVER: skip redundant Bitmap + IPC wake when idle!
            }
            lastNotifKBps = kb;
            lastNotifTenthMb = tenthMb;
            lastNotifPaused = isPausedOnWifi;
            lastNotifMeter = meterOn;

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && isRunning) {
                nm.notify(NOTIF_ID, buildNotification());
            }
        } catch (Exception ignored) {}
    }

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
    public boolean isScreenOn() { return screenOn; }

    @Override
    public boolean isOnWifi() { return onWifi; }

    @Override
    public String getForegroundPackage() {
        if (!screenOn) return "";
        long now = System.currentTimeMillis();
        if (now - lastFgPollMs < 1200L) return cachedForegroundPkg;
        lastFgPollMs = now;
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {
                UsageEvents events = usm.queryEvents(now - 15_000L, now);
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

    private String resolveAppLabel(String pkg) {
        try { return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); }
        catch (Exception ignored) { return pkg; }
    }

    @Override
    public void onQuotaAlert(String pkg, int pct) {
        try {
            String appLabel = resolveAppLabel(pkg);
            RuleStore.AppRule r = store.getRule(pkg);
            String msg = pct >= 100
                    ? ("وصل «" + appLabel + "» لـ 100% من حصته اليومية — تم "
                       + (r != null && RuleStore.CAP_ACTION_BLOCK.equals(r.onCapAction)
                          ? "إيقاف بياناته لحد بكرة."
                          : "تخفيف سرعته تلقائيًا إلى 100 KB/s!"))
                    : ("تنبيه: «" + appLabel + "» استهلك 80% من حصته اليومية!");

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            nm.notify(7800 + Math.abs(pkg.hashCode() % 100),
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("⚠️ 3araby Data Saver · الحصة اليومية")
                      .setContentText(msg)
                      .setStyle(new Notification.BigTextStyle().bigText(msg))
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }

    @Override
    public void onBackgroundThiefAlert(String pkg, double bgMb) {
        try {
            String appLabel = resolveAppLabel(pkg);
            String msg = String.format(Locale.US, "تطبيق «%s» سحب %.1f MB في الخلفية من غير ما تفتحه!", appLabel, bgMb);

            Intent lock100 = new Intent(this, DataThrottleVpnService.class)
                    .setAction(ACTION_THROTTLE_100).putExtra(EXTRA_PKG, pkg);
            PendingIntent lockPi = PendingIntent.getService(this, 8100 + Math.abs(pkg.hashCode() % 100), lock100,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent freeze = new Intent(this, DataThrottleVpnService.class)
                    .setAction(ACTION_FREEZE_PKG).putExtra(EXTRA_PKG, pkg);
            PendingIntent freezePi = PendingIntent.getService(this, 8200 + Math.abs(pkg.hashCode() % 100), freeze,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            nm.notify(7900 + Math.abs(pkg.hashCode() % 100),
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("🚨 تطبيق بيسرق الباقة في الخلفية!")
                      .setContentText(msg)
                      .setStyle(new Notification.BigTextStyle().bigText(msg))
                      .addAction(0, "🔒 اقفله على 100K", lockPi)
                      .addAction(0, "🧊 جمّده فورًا", freezePi)
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }
}
