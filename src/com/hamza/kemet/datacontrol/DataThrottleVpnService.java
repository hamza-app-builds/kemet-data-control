package com.hamza.kemet.datacontrol;

import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.net.VpnService;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.service.quicksettings.TileService;
import android.system.OsConstants;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 3araby Data Saver v5.0 PRO — Ultra Low-Battery Local On-Device VpnService.
 *  - BULLETPROOF Screen-Unlock & Foreground App Reconnect (fixes Opera/Facebook staying offline after lock!)
 *  - Filters out systemui / lockscreen / keyboards from hijacking foreground state
 *  - Zero-restart live rule updates + Optional Floating Speed Pill Overlay + Active Call & Wi-Fi SSID sensing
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
    private PowerManager powerManager;
    private AudioManager audioManager;
    private WifiManager wifiManager;
    private WindowManager windowManager;

    private final ConcurrentHashMap<Integer, String> uidPkgCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> recentFgExpiryMs = new ConcurrentHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile boolean screenOn = true;
    private volatile long lastScreenCheckMs = 0L;
    private volatile long unlockGraceUntilMs = 0L;
    private volatile boolean onWifi = false;
    private volatile String cachedForegroundPkg = "";
    private volatile long lastFgPollMs = 0L;
    private volatile boolean cachedUsagePerm = false;
    private volatile long lastUsagePermCheckMs = 0L;
    private volatile String cachedSsid = "";
    private volatile long lastSsidCheckMs = 0L;

    // Smart reconfigure tracking
    private boolean currentWholeDevice = false;
    private String currentDnsProvider = "";

    // Notification diffing
    private long lastNotifKBps = -1L;
    private long lastNotifTenthMb = -1L;
    private boolean lastNotifPaused = false;
    private boolean lastNotifMeter = true;

    private long prevTrafficBytes = -1L;
    private long prevTrafficTimeMs = 0L;

    // Optional Floating Speed Pill overlay (only shown if user enables it + grants overlay permission)
    private TextView floatingPillView;
    private WindowManager.LayoutParams pillParams;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String act = intent != null ? intent.getAction() : "";
            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                screenOn = false;
                lastScreenCheckMs = System.currentTimeMillis();
                handler.removeCallbacks(statsTicker);
                if (store != null) store.saveStats();
                if (engine != null && store != null && (store.screenOffBlock || store.strictBackgroundLock)) {
                    engine.killAllBackgroundSessions();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(act) || Intent.ACTION_USER_PRESENT.equals(act)) {
                screenOn = true;
                long now = System.currentTimeMillis();
                lastScreenCheckMs = now;
                unlockGraceUntilMs = now + 3500L; // 3.5s smooth unlock grace so foreground apps reconnect instantly!
                lastFgPollMs = 0L; // Force fresh UsageStats read!
                forceRefreshForegroundPackage();
                if (engine != null) engine.onScreenUnlocked();
                if (isRunning) {
                    prevTrafficBytes = -1L;
                    handler.removeCallbacks(statsTicker);
                    handler.postDelayed(statsTicker, 400L);
                }
            }
        }
    };

    private final ConnectivityManager.NetworkCallback netCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
            onWifi = nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            isPausedOnWifi = onWifi && store != null && !store.throttleOnWifi;
            lastSsidCheckMs = 0L;
        }
        @Override
        public void onLost(Network network) { refreshNetworkType(); }
    };

    private final Runnable statsTicker = new Runnable() {
        int ticks = 0;
        @Override
        public void run() {
            if (!isRunning || !isScreenOn()) return;
            sampleDeviceLiveSpeed();
            if (engine != null) engine.refreshLiveSpeeds();
            updateForegroundNotification(false);
            updateFloatingPillText();
            if (++ticks % 10 == 0 && store != null) {
                store.saveStats();
            }
            if (ticks % 4 == 0) {
                syncQuickTile();
            }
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
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        screenOn = powerManager == null || powerManager.isInteractive();
        refreshNetworkType();
        createNotificationChannels();

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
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
            removeFloatingPill();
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

    private void smartReconfigure() {
        refreshNetworkType();
        activeManagedCount = store.getManagedPackages().size();
        syncFloatingPill();
        boolean wantWhole = shouldRouteWholeDevice();
        String wantDns = (store.kidsSafeModeEnabled ? "family" : (store.dnsProvider != null ? store.dnsProvider : "cloudflare"));
        if (currentWholeDevice && wantWhole && wantDns.equals(currentDnsProvider) && engine != null && tunFd != null) {
            engine.onScreenUnlocked();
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
                || store.blockAdsDns
                || store.systemOemAdBlock
                || store.dohEnabled
                || store.liveFirewallLogEnabled
                || store.gamingModeEnabled
                || store.emergency50mbEnabled
                || store.clearCallModeEnabled
                || store.hotspotGuardEnabled
                || store.kidsSafeModeEnabled
                || store.perSsidEnabled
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
        removeFloatingPill();
        stopVpnInternal();
        stopForeground(true);
        syncQuickTile();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        removeFloatingPill();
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

    /* ==================== OPTIONAL FLOATING SPEED PILL OVERLAY ==================== */
    private void syncFloatingPill() {
        handler.post(() -> {
            if (!isRunning || store == null || !store.floatingPillEnabled) {
                removeFloatingPill();
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                return;
            }
            if (floatingPillView != null) {
                updateFloatingPillText();
                return;
            }
            try {
                TextView tv = new TextView(this);
                tv.setText("⚡ 0K");
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(12f);
                tv.setPadding(22, 10, 22, 10);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xDD1D4ED8);
                bg.setCornerRadius(40f);
                bg.setStroke(2, 0x99FFFFFF);
                tv.setBackground(bg);

                int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                pillParams = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                        PixelFormat.TRANSLUCENT);
                pillParams.gravity = Gravity.TOP | Gravity.START;
                pillParams.x = 24;
                pillParams.y = 220;

                tv.setOnTouchListener(new View.OnTouchListener() {
                    int initX, initY;
                    float touchX, touchY;
                    boolean moved;
                    @Override
                    public boolean onTouch(View v, MotionEvent e) {
                        if (e.getAction() == MotionEvent.ACTION_DOWN) {
                            initX = pillParams.x; initY = pillParams.y;
                            touchX = e.getRawX(); touchY = e.getRawY();
                            moved = false;
                            return true;
                        } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                            int dx = (int) (e.getRawX() - touchX);
                            int dy = (int) (e.getRawY() - touchY);
                            if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true;
                            pillParams.x = initX + dx;
                            pillParams.y = initY + dy;
                            try { windowManager.updateViewLayout(v, pillParams); } catch (Exception ignored) {}
                            return true;
                        } else if (e.getAction() == MotionEvent.ACTION_UP && !moved) {
                            cycleQuickSpeedFromPill();
                            return true;
                        }
                        return false;
                    }
                });
                windowManager.addView(tv, pillParams);
                floatingPillView = tv;
                updateFloatingPillText();
            } catch (Throwable ignored) {}
        });
    }

    private void cycleQuickSpeedFromPill() {
        if (store == null) return;
        int cur = store.globalCustomSpeedKBps;
        int next = (cur == 0) ? 100 : (cur == 100 ? 45 : (cur == 45 ? 300 : 0));
        store.globalCustomSpeedKBps = next;
        store.saveSettings();
        String msg = next == 0 ? "⚡ السرعة: حسب القواعد" : (next == 45 ? "🎬 وضع 180p (45K)" : ("🔒 حد الجهاز: " + next + " KB/s"));
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        updateFloatingPillText();
        updateForegroundNotification(true);
    }

    private void updateFloatingPillText() {
        if (floatingPillView == null) return;
        handler.post(() -> {
            if (floatingPillView == null) return;
            long kbps = computeDisplayBytesPerSec() / 1024L;
            String lim = (store != null && store.globalCustomSpeedKBps > 0) ? ("/" + store.globalCustomSpeedKBps + "K") : "";
            String spd = kbps >= 1024 ? String.format(Locale.US, "%.1fM", kbps / 1024.0) : (kbps + "K");
            floatingPillView.setText("⚡ " + spd + lim);
        });
    }

    private void removeFloatingPill() {
        handler.post(() -> {
            if (floatingPillView != null) {
                try { windowManager.removeView(floatingPillView); } catch (Throwable ignored) {}
                floatingPillView = null;
            }
        });
    }

    private void startOrReconfigureVpn() {
        stopVpnInternal();
        refreshNetworkType();
        startForegroundCompat(buildNotification());

        try {
            Builder b = new Builder();
            b.setSession("3araby Data Saver v5.0 PRO");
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
            currentDnsProvider = store.kidsSafeModeEnabled ? "family" : (store.dnsProvider != null ? store.dnsProvider : "cloudflare");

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
            if (isScreenOn()) handler.postDelayed(statsTicker, 1200L);
            updateForegroundNotification(true);
            syncFloatingPill();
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
        if (store != null && store.emergency50mbEnabled) {
            title = String.format(Locale.US, "🆘 وضع الطوارئ 50MB · %d KB/s", displayKBps);
        } else if (isPausedOnWifi) {
            title = String.format(Locale.US, "📶 واي فاي مفتوح · %d KB/s", displayKBps);
        } else if (store != null && store.globalCustomSpeedKBps > 0) {
            title = String.format(Locale.US, "🛡️ 3araby Data Saver · حد %dK · حي %d KB/s", store.globalCustomSpeedKBps, displayKBps);
        } else {
            title = String.format(Locale.US, "🛡️ 3araby Data Saver · %d KB/s", displayKBps);
        }
        String text = String.format(Locale.US, "اليوم: %.1f MB · خلفيات مقفولة: %d · إعلانات محجوبة: %d",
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
                return;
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
    public boolean isScreenOn() {
        long now = System.currentTimeMillis();
        if (powerManager != null && now - lastScreenCheckMs > 250L) {
            boolean realInteractive = powerManager.isInteractive();
            if (realInteractive && !screenOn) {
                // Recovered from missed ACTION_SCREEN_ON broadcast (e.g. Oppo Doze)!
                unlockGraceUntilMs = now + 3500L;
                lastFgPollMs = 0L;
                if (engine != null) engine.onScreenUnlocked();
            }
            screenOn = realInteractive;
            lastScreenCheckMs = now;
        }
        return screenOn;
    }

    @Override
    public boolean isWithinUnlockGrace() {
        return System.currentTimeMillis() < unlockGraceUntilMs;
    }

    @Override
    public boolean isOnWifi() { return onWifi; }

    @Override
    public boolean isInActiveCall() {
        try {
            if (audioManager != null) {
                int m = audioManager.getMode();
                return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @Override
    public String getCurrentWifiSsid() {
        if (!onWifi) return "";
        long now = System.currentTimeMillis();
        if (now - lastSsidCheckMs < 15_000L) return cachedSsid;
        lastSsidCheckMs = now;
        try {
            if (wifiManager != null) {
                WifiInfo info = wifiManager.getConnectionInfo();
                if (info != null && info.getSSID() != null) {
                    String s = info.getSSID().replace("\"", "").trim();
                    if (!"<unknown ssid>".equalsIgnoreCase(s)) {
                        cachedSsid = s;
                        if (store != null) store.setLastKnownSsid(s);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return cachedSsid;
    }

    private boolean hasUsageStatsPermissionCached() {
        long now = System.currentTimeMillis();
        if (now - lastUsagePermCheckMs < 5000L) return cachedUsagePerm;
        lastUsagePermCheckMs = now;
        try {
            AppOpsManager appOps = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            int mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            cachedUsagePerm = (mode == AppOpsManager.MODE_ALLOWED);
        } catch (Throwable ignored) { cachedUsagePerm = false; }
        return cachedUsagePerm;
    }

    /** Transient Android overlays/keyboards/lockscreen that must NEVER steal foreground status from Opera/Facebook! */
    private static boolean isTransientSystemOverlay(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        String low = pkg.toLowerCase(Locale.US);
        return low.equals("com.android.systemui")
                || low.equals("android")
                || low.contains("inputmethod")
                || low.contains("honeyboard")
                || low.contains("gboard")
                || low.contains("swiftkey")
                || low.contains("permissioncontroller")
                || low.contains("keyguard")
                || low.contains("recents")
                || low.contains("screenlock");
    }

    @Override
    public boolean isRecentlyForeground(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        Long exp = recentFgExpiryMs.get(pkg);
        return exp != null && exp > System.currentTimeMillis();
    }

    @Override
    public String getForegroundPackage() {
        if (!isScreenOn()) return "";
        if (!hasUsageStatsPermissionCached()) return "";
        long now = System.currentTimeMillis();
        if (now - lastFgPollMs < 300L) return cachedForegroundPkg;
        return pollForegroundPackageNow(now);
    }

    @Override
    public String forceRefreshForegroundPackage() {
        if (!isScreenOn() || !hasUsageStatsPermissionCached()) return "";
        return pollForegroundPackageNow(System.currentTimeMillis());
    }

    private String pollForegroundPackageNow(long now) {
        lastFgPollMs = now;
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {
                // 1) Look back 2 full minutes in UsageEvents so unlocking back into Opera/Facebook is ALWAYS caught!
                UsageEvents events = usm.queryEvents(now - 120_000L, now);
                UsageEvents.Event ev = new UsageEvents.Event();
                String latest = "";
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    int type = ev.getEventType();
                    if (type == UsageEvents.Event.MOVE_TO_FOREGROUND || type == 1 /* ACTIVITY_RESUMED */) {
                        String p = ev.getPackageName();
                        if (!isTransientSystemOverlay(p)) {
                            latest = p;
                        }
                    }
                }
                // 2) Fallback: if screen was off > 2 mins & user unlocked straight back to an already-open app!
                if (latest.isEmpty()) {
                    List<UsageStats> stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - 3600_000L, now);
                    long bestTime = 0L;
                    if (stats != null) {
                        for (UsageStats u : stats) {
                            String p = u.getPackageName();
                            if (!isTransientSystemOverlay(p) && u.getLastTimeUsed() > bestTime) {
                                bestTime = u.getLastTimeUsed();
                                latest = p;
                            }
                        }
                    }
                }
                if (!latest.isEmpty()) {
                    if (!latest.equals(cachedForegroundPkg) && !cachedForegroundPkg.isEmpty()) {
                        recentFgExpiryMs.put(cachedForegroundPkg, now + 2000L);
                    }
                    cachedForegroundPkg = latest;
                    recentFgExpiryMs.put(latest, now + 3000L);
                }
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

    @Override
    public void onAutoFreezeBurst(String pkg, int burstMb) {
        try {
            String appLabel = resolveAppLabel(pkg);
            String msg = "تم تجميد «" + appLabel + "» تلقائيًا بعد سحبه " + burstMb + " MB مفاجئة في الخلفية!";
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            nm.notify(7950 + Math.abs(pkg.hashCode() % 100),
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("🧊 رادار السحب المفاجئ · تجميد تلقائي")
                      .setContentText(msg)
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }
}
