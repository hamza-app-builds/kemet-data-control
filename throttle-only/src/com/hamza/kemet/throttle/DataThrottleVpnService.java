package com.hamza.kemet.throttle;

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
import android.graphics.PixelFormat;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * محبس الداتا v2.0 — Crash-Proof Local VpnService with Full-Sleep / Instant Auto-Wake.
 *
 * Key stability guarantees for Android 12-15 (Samsung OneUI / Oppo ColorOS):
 *  1. Calls startForegroundCompat() IMMEDIATELY on every onStartCommand() entry so Android
 *     NEVER throws ForegroundServiceDidNotStartInTimeException.
 *  2. Uses RECEIVER_NOT_EXPORTED on API 33+ to prevent SecurityException on Android 14+.
 *  3. Debounces network-lost by 3.5s before entering full sleep (removes notification & stops TUN)
 *     and arms WakeArmer (ConnectivityManager PendingIntent + JobScheduler backup).
 *  4. Hosts customizable FloatingSpeedView (5 approved shapes).
 */
public final class DataThrottleVpnService extends VpnService implements TunProxyEngine.HostCallbacks {
    public static final String ACTION_START = "com.hamza.kemet.throttle.START";
    public static final String ACTION_WAKE_START = "com.hamza.kemet.throttle.WAKE_START";
    public static final String ACTION_STOP = "com.hamza.kemet.throttle.STOP";
    public static final String ACTION_CLOSE_ALL = "com.hamza.kemet.throttle.CLOSE_ALL";
    public static final String ACTION_TOGGLE_PAUSE = "com.hamza.kemet.throttle.TOGGLE_PAUSE";
    public static final String ACTION_RECONFIGURE = "com.hamza.kemet.throttle.RECONFIGURE";
    public static final String ACTION_REFRESH_OVERLAY = "com.hamza.kemet.throttle.REFRESH_OVERLAY";
    public static final String ACTION_KILL_PKG = "com.hamza.kemet.throttle.KILL_PKG";
    public static final String ACTION_KILL_ALL_BG = "com.hamza.kemet.throttle.KILL_ALL_BG";
    public static final String ACTION_THROTTLE_100 = "com.hamza.kemet.throttle.THROTTLE_100";
    public static final String ACTION_FREEZE_PKG = "com.hamza.kemet.throttle.FREEZE_PKG";
    public static final String EXTRA_PKG = "pkg";
    public static final String EXTRA_TEST_INCLUDE_SELF = "test_include_self";
    private static final String LIVE_TUN_TEST_PREFS = "live_tun_test_state";
    private static final String LIVE_TUN_TEST_STARTED_AT = "started_at";

    private static final String CH_SERVICE = "mahbas_vpn_service_ch";
    private static final String CH_SERVICE_SILENT = "mahbas_vpn_silent_ch";
    private static final String CH_ALERTS = "mahbas_alerts_ch";
    private static final int NOTIF_ID = 7701;

    public static volatile boolean isRunning = false;
    public static volatile long vpnStartGeneration = 0L;
    public static volatile boolean liveTunTestReady = false;
    public static volatile boolean isPausedOnWifi = false;
    public static volatile boolean isPausedOnMobile = false;
    public static volatile int activeManagedCount = 0;
    public static volatile long deviceLiveBytesPerSec = 0L;
    public static volatile long mobileHardwareBytesPerSec = 0L;

    private RuleStore store;
    private ParcelFileDescriptor tunFd;
    private TunProxyEngine engine;
    private ConnectivityManager cm;
    private PackageManager pm;
    private PowerManager powerManager;
    private WifiManager wifiManager;
    private WindowManager windowManager;

    private final ConcurrentHashMap<Integer, String> uidPkgCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> recentFgExpiryMs = new ConcurrentHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    public static volatile boolean liveTunTestMode = false;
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
    private volatile boolean physicalNetworkWasLost = false;
    private volatile long physicalNetworkLostAtMs = 0L;
    private volatile boolean hasSeenValidatedPhysicalNetwork = false;
    private volatile String lastUnderlyingNetworkSignature = null;
    private volatile boolean networkReturnRebuildScheduled = false;

    private boolean currentWholeDevice = false;
    private String currentDnsProvider = "";
    private boolean screenReceiverRegistered = false;
    private boolean netCallbackRegistered = false;

    private long lastNotifKBps = -1L;
    private long lastNotifTenthMb = -1L;
    private boolean lastNotifPaused = false;
    private boolean lastNotifUserPaused = false;
    private boolean lastNotifMeter = true;
    private boolean lastNotifPersistent = true;

    private long prevTrafficBytes = -1L;
    private long prevMobileBytes = -1L;
    private long prevTrafficTimeMs = 0L;

    private FloatingSpeedView floatingView;
    private WindowManager.LayoutParams floatParams;

    private final Runnable sleepDebounceTask = new Runnable() {
        @Override
        public void run() {
            if (liveTunTestMode || !isRunning || store == null) return;
            if (NetworkStateHelper.hasRealInternet(DataThrottleVpnService.this)) {
                DiagLog.log(DataThrottleVpnService.this, "SLEEP_ABORT", "Network still present after debounce: "
                        + NetworkStateHelper.describeNetworks(DataThrottleVpnService.this));
                refreshNetworkType();
                return;
            }
            enterFullSleepForNoInternet();
        }
    };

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
                unlockGraceUntilMs = now + 3500L;
                lastFgPollMs = 0L;
                forceRefreshForegroundPackage();
                if (engine != null) engine.onScreenUnlocked();
                if (isRunning) {
                    prevTrafficBytes = -1L;
                    handler.removeCallbacks(statsTicker);
                    handler.postDelayed(statsTicker, 350L);
                }
            }
        }
    };

    private void updateNoInternetSleepTimer() {
        if (liveTunTestMode || !isRunning || store == null) return;
        handler.removeCallbacks(sleepDebounceTask);
        if (!NetworkStateHelper.hasRealInternet(this)) {
            handler.postDelayed(sleepDebounceTask, 3500L);
        }
    }

    /**
     * Distinguishes a first, still-unvalidated network announcement from a real loss
     * after Internet was previously validated. Android emits onAvailable before the
     * initial VALIDATED capability; treating that startup window as a loss restarts
     * an otherwise healthy TUN in the middle of its first flows.
     */
    private synchronized void updateVpnUnderlyingNetworks(String source) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return;
        Network[] underlying = NetworkStateHelper.getUnderlyingInternetNetworks(this);
        // Never advertise an empty underlay set: it can sever the VPN's own protected
        // upstream sockets. But skipping it must not leave the dedupe signature armed:
        // when the physical network is lost, Android drops it from the VPN underlay
        // itself, so if the same network later returns, an unchanged signature would
        // suppress the setUnderlyingNetworks call that reattaches it and protected
        // upstream sockets stall mid-receive. Clear the signature so the returning
        // non-empty set is always republished, and re-check shortly in case no
        // further callback arrives after validation.
        if (underlying == null || underlying.length == 0) {
            lastUnderlyingNetworkSignature = null;
            if (liveTunTestMode) {
                android.util.Log.i("TUN_LIVE_TEST", "VPN_UNDERLYING_NETWORKS source="
                        + source + " count=0 skipped=empty signatureCleared=true");
            }
            if (isRunning && !source.endsWith("-retry")) {
                handler.postDelayed(() -> updateVpnUnderlyingNetworks(source + "-retry"), 750L);
            }
            return;
        }
        java.util.ArrayList<String> handles = new java.util.ArrayList<>();
        for (Network network : underlying) handles.add(network.toString());
        java.util.Collections.sort(handles);
        StringBuilder signatureBuilder = new StringBuilder();
        for (String handle : handles) {
            if (signatureBuilder.length() > 0) signatureBuilder.append(',');
            signatureBuilder.append(handle);
        }
        String signature = signatureBuilder.toString();
        // ConnectivityManager may emit repeated onCapabilitiesChanged callbacks for
        // an unchanged network. Reapplying the same underlay can reset active VPN
        // sockets, so only call setUnderlyingNetworks when the actual set changes.
        if (signature.equals(lastUnderlyingNetworkSignature)) return;
        try {
            boolean accepted = setUnderlyingNetworks(underlying);
            if (accepted) lastUnderlyingNetworkSignature = signature;
            if (liveTunTestMode) {
                android.util.Log.i("TUN_LIVE_TEST", "VPN_UNDERLYING_NETWORKS source=" + source
                        + " count=" + underlying.length + " changed=true accepted=" + accepted);
            }
        } catch (Exception error) {
            DiagLog.log(this, "VPN_UNDERLYING_NETWORKS_ERROR",
                    source + " " + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    private void observePhysicalNetworkState() {
        boolean validated = NetworkStateHelper.hasRealInternet(this);
        if (validated) {
            if (!hasSeenValidatedPhysicalNetwork) {
                hasSeenValidatedPhysicalNetwork = true;
                // In production, a VPN already running before the first usable network
                // should be rebuilt once Internet is validated. The isolated live probe
                // intentionally starts before its local host route is validated.
                if (!liveTunTestMode && isRunning) {
                    physicalNetworkWasLost = true;
                    // First-validation rebuild is deliberate, not a flap.
                    physicalNetworkLostAtMs = System.currentTimeMillis() - 10_000L;
                }
            }
        } else if (hasSeenValidatedPhysicalNetwork && !physicalNetworkWasLost) {
            physicalNetworkWasLost = true;
            physicalNetworkLostAtMs = System.currentTimeMillis();
        }
    }

    private final ConnectivityManager.NetworkCallback realNetCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            refreshNetworkType();
            updateVpnUnderlyingNetworks("available");
            observePhysicalNetworkState();
            updateNoInternetSleepTimer();
            maybeRestartVpnAfterNetworkReturn("available");
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
            refreshNetworkType();
            lastSsidCheckMs = 0L;
            updateVpnUnderlyingNetworks("capabilities");
            observePhysicalNetworkState();
            updateNoInternetSleepTimer();
            maybeRestartVpnAfterNetworkReturn("capabilities");
        }

        @Override
        public void onLost(Network network) {
            refreshNetworkType();
            updateVpnUnderlyingNetworks("lost");
            observePhysicalNetworkState();
            if (isRunning && store != null) {
                handler.removeCallbacks(sleepDebounceTask);
                handler.postDelayed(sleepDebounceTask, 3500L);
            }
        }
    };

    private synchronized void maybeRestartVpnAfterNetworkReturn(String source) {
        if (!physicalNetworkWasLost || networkReturnRebuildScheduled || !isRunning
                || store == null || !store.userWantedVpn
                || !NetworkStateHelper.hasRealInternet(this)) return;
        networkReturnRebuildScheduled = true;
        handler.postDelayed(() -> {
            if (!physicalNetworkWasLost || !isRunning || store == null || !store.userWantedVpn
                    || !NetworkStateHelper.hasRealInternet(DataThrottleVpnService.this)) {
                networkReturnRebuildScheduled = false;
                return;
            }
            // A brief validated-network flap (capabilities churn while the
            // VPN establishes) must not rebuild the TUN and kill every live
            // flow: republishing the underlying networks already reattaches
            // protected sockets. Only a sustained loss earns a rebuild.
            long lostForMs = System.currentTimeMillis() - physicalNetworkLostAtMs;
            if (lostForMs < 3_000L) {
                physicalNetworkWasLost = false;
                networkReturnRebuildScheduled = false;
                if (liveTunTestMode) {
                    android.util.Log.i("TUN_LIVE_TEST",
                            "NETWORK_FLAP_ABSORBED lostForMs=" + lostForMs);
                }
                return;
            }
            if (liveTunTestMode && engine != null && engine.hasActiveTcpSessions()) {
                // Never tear down the TUN under an in-flight measured flow;
                // recheck shortly. The airplane recovery stage rebuilds
                // when no session is active.
                networkReturnRebuildScheduled = false;
                handler.postDelayed(() -> maybeRestartVpnAfterNetworkReturn(source + "-deferred"), 2_000L);
                return;
            }
            DiagLog.log(DataThrottleVpnService.this, "NETWORK_RETURN",
                    "Rebuilding TUN after validated physical network return via " + source);
            if (liveTunTestMode) {
                android.util.Log.i("TUN_LIVE_TEST", "NETWORK_RETURN_REBUILD source=" + source);
            }
            startOrReconfigureVpn(false);
        }, 900L);
    }

    private final Runnable statsTicker = new Runnable() {
        int ticks = 0;
        @Override
        public void run() {
            if (!isRunning || !isScreenOn()) return;
            sampleDeviceLiveSpeed();
            if (engine != null) engine.refreshLiveSpeeds();
            updateForegroundNotification(false);
            updateFloatingMeterSpeed();
            if (++ticks % 10 == 0 && store != null) {
                store.saveStats();
            }
            if (ticks % 4 == 0) {
                syncQuickTile();
            }
            if (ticks % 6 == 0 && store != null
                    && !NetworkStateHelper.hasRealInternet(DataThrottleVpnService.this)) {
                handler.removeCallbacks(sleepDebounceTask);
                handler.postDelayed(sleepDebounceTask, 3500L);
            }
            long vpnK = store != null ? store.getTotalLiveKBps() : 0L;
            long delay = (vpnK > 0 || deviceLiveBytesPerSec > 2048L) ? 1200L : 2600L;
            handler.postDelayed(this, delay);
        }
    };

    private void sampleDeviceLiveSpeed() {
        try {
            long rx = TrafficStats.getTotalRxBytes();
            long tx = TrafficStats.getTotalTxBytes();
            long mRx = TrafficStats.getMobileRxBytes();
            long mTx = TrafficStats.getMobileTxBytes();
            long now = System.currentTimeMillis();
            if (rx >= 0 && tx >= 0) {
                long total = rx + tx;
                if (prevTrafficBytes >= 0 && now > prevTrafficTimeMs) {
                    long deltaBytes = Math.max(0L, total - prevTrafficBytes);
                    long dt = now - prevTrafficTimeMs;
                    deviceLiveBytesPerSec = (deltaBytes * 1000L) / Math.max(1L, dt);
                }
                prevTrafficBytes = total;
            }
            if (mRx >= 0 && mTx >= 0) {
                long mobTotal = mRx + mTx;
                if (prevMobileBytes >= 0 && now > prevTrafficTimeMs) {
                    long mDelta = Math.max(0L, mobTotal - prevMobileBytes);
                    long dt = now - prevTrafficTimeMs;
                    mobileHardwareBytesPerSec = (mDelta * 1000L) / Math.max(1L, dt);
                }
                prevMobileBytes = mobTotal;
            } else {
                mobileHardwareBytesPerSec = 0L;
            }
            prevTrafficTimeMs = now;
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        store = RuleStore.get(this);
        long liveTestStartedAt = getSharedPreferences(LIVE_TUN_TEST_PREFS, MODE_PRIVATE)
                .getLong(LIVE_TUN_TEST_STARTED_AT, 0L);
        long liveTestAge = System.currentTimeMillis() - liveTestStartedAt;
        liveTunTestMode = liveTestStartedAt > 0L && liveTestAge >= 0L && liveTestAge < 300_000L;
        if (liveTestStartedAt > 0L) {
            android.util.Log.i("TUN_LIVE_TEST", "VPN_SERVICE_CREATE liveTestMode="
                    + liveTunTestMode + " liveTestAgeMs=" + liveTestAge);
        }
        if (liveTestStartedAt > 0L && !liveTunTestMode) {
            getSharedPreferences(LIVE_TUN_TEST_PREFS, MODE_PRIVATE).edit().clear().apply();
        }
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        pm = getPackageManager();
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        screenOn = powerManager == null || powerManager.isInteractive();
        refreshNetworkType();
        createNotificationChannels();

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, f);
            }
            screenReceiverRegistered = true;
        } catch (Exception t) {
            DiagLog.log(this, "SVC_WARN", "registerReceiver failed: " + t.getMessage());
        }

        try {
            if (cm != null) {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build();
                cm.registerNetworkCallback(req, realNetCallback);
                netCallbackRegistered = true;
            }
        } catch (Exception t) {
            DiagLog.log(this, "SVC_WARN", "registerNetworkCallback failed: " + t.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;
        if (intent == null && liveTunTestMode) {
            // START_STICKY recreation after process death delivers a null
            // intent; live-test mode was restored from prefs in onCreate.
            android.util.Log.i("TUN_LIVE_TEST", "VPN_SERVICE_STICKY_RESTART liveTestMode=true");
        }
        if (intent != null && intent.getBooleanExtra(EXTRA_TEST_INCLUDE_SELF, false)) {
            liveTunTestMode = true;
            liveTunTestReady = false;
            getSharedPreferences(LIVE_TUN_TEST_PREFS, MODE_PRIVATE).edit()
                    .putLong(LIVE_TUN_TEST_STARTED_AT, System.currentTimeMillis()).commit();
            android.util.Log.i("TUN_LIVE_TEST", "VPN_SERVICE_START liveTestMode=true action=" + action);
        }

        // CRITICAL ANDROID 12-15 RULE: ALWAYS promote immediately on any start/wake action
        // so startForegroundService() NEVER times out and crashes the app!
        if (!ACTION_KILL_PKG.equals(action)
                && !ACTION_KILL_ALL_BG.equals(action)
                && !ACTION_THROTTLE_100.equals(action)
                && !ACTION_FREEZE_PKG.equals(action)
                && !ACTION_REFRESH_OVERLAY.equals(action)) {
            try {
                startForegroundCompat(buildNotification());
            } catch (Exception t) {
                DiagLog.log(this, "FGS_ERR", "Immediate startForeground failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }

        if (ACTION_STOP.equals(action) || ACTION_CLOSE_ALL.equals(action)) {
            liveTunTestMode = false;
            liveTunTestReady = false;
            getSharedPreferences(LIVE_TUN_TEST_PREFS, MODE_PRIVATE).edit().clear().commit();
            DiagLog.log(this, "SVC", "Manual stop/close action=" + action);
            handler.removeCallbacks(sleepDebounceTask);
            store.userWantedVpn = false;
            store.sleepingForNoNet = false;
            store.pausedByUser = false;
            store.saveSettingsSync();
            WakeArmer.disarmSleepWatchers(this);
            removeFloatingMeter();
            stopVpnInternal();
            stopForegroundCompat(true);
            syncQuickTile();
            // A stale ACTION_STOP must not terminate a later ACTION_START.
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (ACTION_TOGGLE_PAUSE.equals(action)) {
            store.pausedByUser = !store.pausedByUser;
            store.saveSettings();
            if (isRunning) {
                if (!store.pausedByUser && engine != null) engine.onScreenUnlocked();
                updateForegroundNotification(true);
                syncQuickTile();
            } else {
                startOrReconfigureVpn(false);
            }
            return START_STICKY;
        }

        if (ACTION_KILL_PKG.equals(action)) {
            String pkg = intent != null ? intent.getStringExtra(EXTRA_PKG) : null;
            if (engine != null && pkg != null) engine.killSessionsForPackage(pkg);
            return START_STICKY;
        }

        if (ACTION_KILL_ALL_BG.equals(action)) {
            if (engine != null) engine.killAllBackgroundSessions();
            return START_STICKY;
        }

        if (ACTION_THROTTLE_100.equals(action)) {
            String pkg = intent != null ? intent.getStringExtra(EXTRA_PKG) : null;
            if (pkg != null && !pkg.isEmpty()) {
                store.setRule(pkg, RuleStore.MODE_THROTTLE, 100, 100, RuleStore.CAP_ACTION_THROTTLE_100);
                cancelAlertNotif(pkg);
                if (isRunning) smartReconfigure();
            }
            return START_STICKY;
        }

        if (ACTION_FREEZE_PKG.equals(action)) {
            String pkg = intent != null ? intent.getStringExtra(EXTRA_PKG) : null;
            if (pkg != null && !pkg.isEmpty()) {
                store.setRule(pkg, RuleStore.MODE_FROZEN, 100, 0, RuleStore.CAP_ACTION_BLOCK);
                if (engine != null) engine.killSessionsForPackage(pkg);
                    cancelAlertNotif(pkg);
                if (isRunning) smartReconfigure();
            }
            return START_STICKY;
        }

        if (ACTION_REFRESH_OVERLAY.equals(action)) {
            syncFloatingMeter();
            if (isRunning) applyNotificationVisibility();
            return START_STICKY;
        }

        if (ACTION_RECONFIGURE.equals(action) && isRunning) {
            if (!liveTunTestMode) smartReconfigure();
            return START_STICKY;
        }

        // A duplicate start/wake must not replace the TUN generation while the
        // protected live probe is measuring it.
        if (liveTunTestMode && liveTunTestReady && isRunning
                && (ACTION_START.equals(action) || ACTION_WAKE_START.equals(action))) {
            return START_STICKY;
        }

        boolean fromWake = ACTION_WAKE_START.equals(action);
        if (fromWake) {
            DiagLog.log(this, "SVC_WAKE", "onStartCommand(ACTION_WAKE_START) nets="
                    + NetworkStateHelper.describeNetworks(this));
        } else {
            DiagLog.log(this, "SVC_START", "onStartCommand(ACTION_START) nets="
                    + NetworkStateHelper.describeNetworks(this));
        }

        store.userWantedVpn = true;
        store.sleepingForNoNet = false;
        store.pausedByUser = false;
        store.saveSettingsSync();
        WakeArmer.disarmSleepWatchers(this);

        // If no network has validated internet, sleep and arm the automatic wake watchers.
        // The emulator live probe intentionally targets the host endpoint and must
        // still establish TUN even if Android has not marked the network validated.
        // The live TUN integration test deliberately targets loopback TCP/UDP
        // endpoints; it must not depend on emulator Internet validation.
        if (!liveTunTestMode && !NetworkStateHelper.hasRealInternet(this)) {
            DiagLog.log(this, "SVC_SLEEP_INIT", "Started with no internet -> arming auto-wake and sleeping cleanly");
            enterFullSleepForNoInternet();
            return START_NOT_STICKY;
        }

        startOrReconfigureVpn(fromWake);
        return START_STICKY;
    }

    private void enterFullSleepForNoInternet() {
        DiagLog.log(this, "ENTER_SLEEP", "Both Wi-Fi & Mobile Data OFF -> stopping VPN, removing notification, arming wake watchers");
        handler.removeCallbacks(sleepDebounceTask);
        store.userWantedVpn = true;
        store.sleepingForNoNet = true;
        store.saveSettingsSync();

        removeFloatingMeter();
        stopVpnInternal();

        // Arm Layer 1 (ConnectivityManager PendingIntent) + Layer 2 (JobScheduler) BEFORE stopSelf()!
        WakeArmer.armSleepWatchers(this);

        stopForegroundCompat(true);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        syncQuickTile();
        stopSelf();
    }

    private void smartReconfigure() {
        refreshNetworkType();
        activeManagedCount = store.getManagedPackages().size();
        syncFloatingMeter();
        applyNotificationVisibility();

        boolean wantWhole = shouldRouteWholeDevice();
        String wantDns = store.dnsProvider != null ? store.dnsProvider : "cloudflare";
        if (currentWholeDevice && wantWhole && wantDns.equals(currentDnsProvider) && engine != null && tunFd != null) {
            engine.onScreenUnlocked();
            updateForegroundNotification(true);
            syncQuickTile();
            return;
        }
        startOrReconfigureVpn(false);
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
                || store.perSsidEnabled
                || !store.getCustomDomains().isEmpty()
                || store.getManagedPackages().isEmpty();
    }

    private void cancelAlertNotif(String pkg) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && pkg != null) nm.cancel(7900 + Math.abs(pkg.hashCode() % 100));
        } catch (Exception ignored) {}
    }

    // K2: protection stopping because another VPN took over must never be
    // silent. Post a high-importance alert before tearing anything down.
    private void notifyProtectionRevoked() {
        try {
            createNotificationChannels();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Intent openIntent = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openPi = PendingIntent.getActivity(this, 7702, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            Notification alert = builder
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("⚠️ حماية محبس الداتا وقفت")
                    .setContentText("VPN تاني أو النظام وقف الحماية. اضغط عشان تشغلها تاني.")
                    .setStyle(new Notification.BigTextStyle().bigText(
                            "حماية محبس الداتا وقفت لأن VPN تاني اشتغل أو النظام سحب الإذن. "
                                    + "الداتا دلوقتي مش محمية. اضغط عشان ترجع تشغل الحماية."))
                    .setContentIntent(openPi)
                    .setAutoCancel(true)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .build();
            nm.notify(7702, alert);
        } catch (Exception ignored) {}
    }

    @Override
    public void onRevoke() {
        DiagLog.log(this, "SVC_REVOKE", "VPN revoked by OS or another VPN app");
        notifyProtectionRevoked();
        handler.removeCallbacks(sleepDebounceTask);
        store.userWantedVpn = false;
        store.sleepingForNoNet = false;
        store.saveSettingsSync();
        WakeArmer.disarmSleepWatchers(this);
        removeFloatingMeter();
        stopVpnInternal();
        stopForegroundCompat(true);
        syncQuickTile();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(sleepDebounceTask);
        handler.removeCallbacks(statsTicker);
        removeFloatingMeter();
        stopVpnInternal();
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
            screenReceiverRegistered = false;
        }
        if (netCallbackRegistered && cm != null) {
            try { cm.unregisterNetworkCallback(realNetCallback); } catch (Exception ignored) {}
            netCallbackRegistered = false;
        }
        syncQuickTile();
        super.onDestroy();
    }

    private void syncQuickTile() {
        try { DataWidgetProvider.updateAllWidgets(this); } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try { TileService.requestListeningState(this, new ComponentName(this, DataTileService.class)); }
            catch (Exception ignored) {}
        }
    }

    private void refreshNetworkType() {
        boolean wifi = NetworkStateHelper.isOnWifi(this);
        onWifi = wifi;
        isPausedOnWifi = onWifi && store != null && !store.throttleOnWifi;
        isPausedOnMobile = !onWifi && store != null && !store.throttleOnMobile;
    }

    /* ==================== CUSTOMIZABLE FLOATING SPEED METER ==================== */
    private void syncFloatingMeter() {
        handler.post(() -> {
            if (!isRunning || store == null || !store.floatingMeterEnabled) {
                removeFloatingMeter();
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                return;
            }
            try {
                if (floatingView != null) {
                    floatingView.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
                    floatingView.setSpeed(computeDisplayBytesPerSec(), store.globalCustomSpeedKBps);
                    try { windowManager.updateViewLayout(floatingView, floatParams); } catch (Exception ignored) {}
                    return;
                }
                FloatingSpeedView v = new FloatingSpeedView(this);
                v.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
                v.setSpeed(computeDisplayBytesPerSec(), store.globalCustomSpeedKBps);

                int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                floatParams = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                floatParams.gravity = Gravity.TOP | Gravity.START;
                floatParams.x = store.floatingX;
                floatParams.y = store.floatingY;

                v.setOnTouchListener(new View.OnTouchListener() {
                    int initX, initY;
                    float touchX, touchY;
                    boolean moved;

                    @Override
                    public boolean onTouch(View view, MotionEvent e) {
                        if (e.getAction() == MotionEvent.ACTION_DOWN) {
                            initX = floatParams.x;
                            initY = floatParams.y;
                            touchX = e.getRawX();
                            touchY = e.getRawY();
                            moved = false;
                            return true;
                        } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                            int dx = (int) (e.getRawX() - touchX);
                            int dy = (int) (e.getRawY() - touchY);
                            if (Math.abs(dx) > 6 || Math.abs(dy) > 6) moved = true;
                            floatParams.x = initX + dx;
                            floatParams.y = initY + dy;
                            try { windowManager.updateViewLayout(view, floatParams); } catch (Exception ignored) {}
                            return true;
                        } else if (e.getAction() == MotionEvent.ACTION_UP) {
                            if (moved && store != null) {
                                store.saveFloatingPos(floatParams.x, floatParams.y);
                            }
                            return true;
                        }
                        return false;
                    }
                });

                windowManager.addView(v, floatParams);
                floatingView = v;
            } catch (Exception t) {
                DiagLog.log(this, "FLOAT_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        });
    }

    private void updateFloatingMeterSpeed() {
        if (floatingView == null) return;
        handler.post(() -> {
            if (floatingView != null && store != null) {
                floatingView.setSpeed(computeDisplayBytesPerSec(), store.globalCustomSpeedKBps);
            }
        });
    }

    private void removeFloatingMeter() {
        handler.post(() -> {
            if (floatingView != null) {
                try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
                floatingView = null;
            }
        });
    }

    /* ==================== VPN ESTABLISH & LIFECYCLE ==================== */
    private void startOrReconfigureVpn(boolean fromWake) {
        startOrReconfigureVpnInternal(fromWake, 0);
    }

    private void startOrReconfigureVpnInternal(boolean fromWake, int retryCount) {
        stopVpnInternal();
        refreshNetworkType();
        try {
            startForegroundCompat(buildNotification());
        } catch (Exception t) {
            DiagLog.log(this, "FGS_ERR", "startForeground in startOrReconfigure failed: " + t.getMessage());
        }

        try {
            Builder b = new Builder();
            b.setSession("محبس الداتا v2.0");
            b.setMtu(1500);
            b.addAddress("10.111.222.1", 32);
            b.addRoute("0.0.0.0", 0);
            if (liveTunTestMode) {
                // 10.0.2.2 is the emulator host bridge. Its physical /24 route is
                // more specific than ::/0-style VPN defaults, so explicitly route the
                // test endpoint /32 into TUN. TunProxyEngine.protect() bypasses VPN for
                // its upstream socket, preventing a loop while proving real interception.
                b.addRoute("10.0.2.2", 32);
                DiagLog.log(this, "LIVE_TEST_HOST_ROUTE", "10.0.2.2/32 routed into TUN");
            }
            // Capture the IPv6 default route in the VPN network. The translator forwards
            // only validated global-unicast TCP/UDP; unsupported and non-global packets fail
            // closed inside TUN instead of opening a protected upstream socket.
            b.addAddress("fd42:6d61:6862:6173::1", 128);
            // Explicitly enable the IPv6 address family as well as installing ::/0.
            // Some Android/emulator network stacks otherwise publish the LinkProperties
            // route without delivering IPv6 app sockets to the VPN TUN descriptor.
            b.allowFamily(OsConstants.AF_INET6);
            b.addRoute("::", 0);
            DiagLog.log(this, "IPV6_TUN", "IPv6 ::/0 routed into VPN; translator drops non-global/unsupported packets before upstream socket creation.");

            String[] dns = store.getDnsServers();
            b.addDnsServer(dns[0]);
            b.addDnsServer(dns[1]);
            currentDnsProvider = store.dnsProvider != null ? store.dnsProvider : "cloudflare";

            Set<String> managed = store.getManagedPackages();
            activeManagedCount = managed.size();
            boolean routeWholeDevice = liveTunTestMode || shouldRouteWholeDevice();
            currentWholeDevice = routeWholeDevice;

            if (liveTunTestMode) {
                // Android excludes the VPN app from its own VPN by default. Include only
                // this app in the isolated probe so its sockets truly traverse TUN; all
                // engine upstream sockets are explicitly protected before connecting.
                try { b.addAllowedApplication(getPackageName()); }
                catch (PackageManager.NameNotFoundException missingSelf) {
                    throw new IllegalStateException("Cannot include live TUN probe app", missingSelf);
                }
            } else if (!routeWholeDevice) {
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
                b.setMetered(!onWifi);
            }

            tunFd = b.establish();
            if (tunFd == null) {
                if (fromWake && retryCount < 1) {
                    DiagLog.log(this, "VPN_RETRY", "establish() returned null on wake; retrying in 1200ms");
                    handler.postDelayed(() -> startOrReconfigureVpnInternal(true, retryCount + 1), 1200L);
                    return;
                }
                DiagLog.log(this, "VPN_ERR", "Builder.establish() returned null (consent missing?)");
                if (liveTunTestMode) {
                    android.util.Log.i("TUN_LIVE_TEST", "VPN_ESTABLISH_NULL fromWake=" + fromWake);
                }
                isRunning = false;
                if (fromWake) {
                    WakeArmer.showFallbackWakeNotification(this, "الإنترنت عاد — اضغط لتشغيل محبس الداتا");
                }
                stopForegroundCompat(true);
                syncQuickTile();
                stopSelf();
                return;
            }
            lastUnderlyingNetworkSignature = null;
            updateVpnUnderlyingNetworks("established");

            engine = new TunProxyEngine(this, tunFd, store, this);
            engine.start();
            isRunning = true;
            physicalNetworkWasLost = false;
            networkReturnRebuildScheduled = false;
            if (NetworkStateHelper.hasRealInternet(this)) hasSeenValidatedPhysicalNetwork = true;
            vpnStartGeneration++;
            liveTunTestReady = liveTunTestMode;
            if (liveTunTestReady) {
                // Refresh the live-test window on every TUN rebuild so a
                // sticky restart during the later recovery/soak stages
                // (which run minutes after the initial probe) still
                // restores live-test mode in onCreate instead of expiring.
                getSharedPreferences(LIVE_TUN_TEST_PREFS, MODE_PRIVATE).edit()
                        .putLong(LIVE_TUN_TEST_STARTED_AT, System.currentTimeMillis()).commit();
                DiagLog.log(this, "TUN_TEST_READY", "Live test TUN generation=" + vpnStartGeneration);
                android.util.Log.i("TUN_LIVE_TEST", "VPN_TUN_READY generation=" + vpnStartGeneration);
            }
            WakeArmer.armWatchdog(this);
            prevTrafficBytes = -1L;
            prevMobileBytes = -1L;
            handler.removeCallbacks(statsTicker);
            if (isScreenOn()) handler.postDelayed(statsTicker, 900L);

            applyNotificationVisibility();
            syncFloatingMeter();
            syncQuickTile();
            DiagLog.log(this, fromWake ? "VPN_AWAKE" : "VPN_ON",
                    "TUN established | global=" + store.globalCustomSpeedKBps
                    + "K | cut=" + store.getBlockedCount() + " | frozen=" + store.getFrozenCount());
        } catch (Exception t) {
            DiagLog.log(this, "VPN_CRASH_AVOIDED", t.getClass().getSimpleName() + ": " + t.getMessage());
            if (liveTunTestMode) {
                android.util.Log.i("TUN_LIVE_TEST", "VPN_ESTABLISH_EXCEPTION "
                        + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            isRunning = false;
            stopVpnInternal();
            stopForegroundCompat(true);
            syncQuickTile();
            stopSelf();
        }
    }

    private void stopVpnInternal() {
        isRunning = false;
        liveTunTestReady = false;
        lastUnderlyingNetworkSignature = null;
        deviceLiveBytesPerSec = 0L;
        mobileHardwareBytesPerSec = 0L;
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

    private void stopForegroundCompat(boolean removeNotif) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(removeNotif ? STOP_FOREGROUND_REMOVE : STOP_FOREGROUND_DETACH);
            } else {
                stopForeground(removeNotif);
            }
        } catch (Exception ignored) {}
    }

    /**
     * Honors user toggle for Persistent Notification:
     *  - ON: rich ongoing notification with 3 action buttons (Pause/Resume, Stop, Close).
     *  - OFF + statusBarSpeedMeter OFF: removes ongoing notification cleanly after FGS handshake.
     *  - OFF + statusBarSpeedMeter ON: minimal silent channel needed solely to host status-bar digits.
     */
    private void applyNotificationVisibility() {
        if (!isRunning || store == null) return;
        // A running VPN must remain a foreground service so Android can restart it
        // after process death. buildNotification() already switches to the silent,
        // action-free channel when the user disables the persistent details.
        // Never drop foreground state while the TUN is active: START_STICKY alone
        // is not a reliable restart contract for a demoted background service.
        try {
            startForegroundCompat(buildNotification());
        } catch (Exception ignored) {}
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            NotificationChannel ch = new NotificationChannel(CH_SERVICE, "محبس الداتا · الإشعار الدائم وعداد السرعة", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            NotificationChannel silent = new NotificationChannel(CH_SERVICE_SILENT, "محبس الداتا · عداد شريط الحالة فقط", NotificationManager.IMPORTANCE_MIN);
            silent.setShowBadge(false);
            nm.createNotificationChannel(silent);

            NotificationChannel al = new NotificationChannel(CH_ALERTS, "تنبيهات الحصة وسرقة الخلفية", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(al);
        }
    }

    /** Per-app cap: meter shows fastest app vs cap; aggregate: device total. */
    private long displayRateForMeter() {
        if (store != null && store.globalSpeedPerApp && store.globalCustomSpeedKBps > 0 && engine != null) {
            return engine.topAppBytesPerSec();
        }
        return computeDisplayBytesPerSec();
    }

    private long computeDisplayBytesPerSec() {
        long vpnKBps = store != null ? store.getTotalLiveKBps() : 0L;
        long vpnBytesSec = vpnKBps * 1024L;
        if (!onWifi && isRunning && mobileHardwareBytesPerSec > 0) {
            return mobileHardwareBytesPerSec;
        }
        return (!isPausedOnWifi && isRunning && vpnBytesSec > 0)
                ? vpnBytesSec
                : deviceLiveBytesPerSec; // never halve: meter must read real KB/s
    }

    private PendingIntent buildServiceActionPi(int reqCode, Intent intent) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(this, reqCode, intent, flags);
        }
        return PendingIntent.getService(this, reqCode, intent, flags);
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent pauseIntent = new Intent(this, DataThrottleVpnService.class).setAction(ACTION_TOGGLE_PAUSE);
        PendingIntent pausePi = buildServiceActionPi(2, pauseIntent);

        Intent stopIntent = new Intent(this, DataThrottleVpnService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = buildServiceActionPi(3, stopIntent);

        Intent closeIntent = new Intent(this, DataThrottleVpnService.class).setAction(ACTION_CLOSE_ALL);
        PendingIntent closePi = buildServiceActionPi(4, closeIntent);

        long realBytesSec = computeDisplayBytesPerSec();
        long displayKBps = realBytesSec / 1024L;
        double todayMb = store != null ? (store.getTotalTodayBytes() / (1024.0 * 1024.0)) : 0.0;
        long ads = store != null ? store.getBlockedAdsCount() : 0;
        long bgBlocked = store != null ? store.getBlockedBgCount() : 0;
        boolean paused = store != null && store.pausedByUser;

        String title;
        if (paused) {
            title = String.format(Locale.US, "⏸ محبس الداتا (متوقف مؤقتًا) · %d KB/s", displayKBps);
        } else if (isPausedOnWifi) {
            title = String.format(Locale.US, "📶 واي فاي مفتوح · %d KB/s", displayKBps);
        } else if (isPausedOnMobile) {
            title = String.format(Locale.US, "📡 الداتا مفتوحة · %d KB/s", displayKBps);
        } else if (store != null && store.globalCustomSpeedKBps > 0) {
            title = String.format(Locale.US, "🛡️ محبس الداتا (%s) · سقف %dK · %d KB/s",
                    onWifi ? "واي فاي" : "داتا", store.globalCustomSpeedKBps, displayKBps);
        } else {
            title = String.format(Locale.US, "🛡️ محبس الداتا (%s) · %d KB/s",
                    onWifi ? "واي فاي" : "داتا", displayKBps);
        }
        String text = String.format(Locale.US, "اليوم: %.1f MB · خلفيات مقفولة: %d · إعلانات: %d",
                todayMb, bgBlocked, ads);

        String channelId = (store != null && !store.persistentNotificationEnabled) ? CH_SERVICE_SILENT : CH_SERVICE;
        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);

        if (store != null && store.statusBarSpeedMeter) {
            nb.setSmallIcon(SpeedIconRenderer.createSpeedIcon(realBytesSec));
        } else {
            nb.setSmallIcon(R.mipmap.ic_launcher);
        }

        nb.setContentTitle(title)
          .setContentText(text)
          .setOngoing(true)
          .setOnlyAlertOnce(true)
          .setContentIntent(openPi);

        if (store == null || store.persistentNotificationEnabled) {
            nb.addAction(0, paused ? "▶ استئناف" : "⏸ إيقاف مؤقت", pausePi);
            nb.addAction(0, "⏹ إيقاف", stopPi);
            nb.addAction(0, "✖ إغلاق", closePi);
        }
        return nb.build();
    }

    private void updateForegroundNotification(boolean force) {
        if (store != null && !store.persistentNotificationEnabled && !store.statusBarSpeedMeter) return;
        try {
            long realBytesSec = computeDisplayBytesPerSec();
            long kb = realBytesSec / 1024L;
            long tenthMb = store != null ? (store.getTotalTodayBytes() / 104857L) : 0L;
            boolean meterOn = store != null && store.statusBarSpeedMeter;
            boolean userPaused = store != null && store.pausedByUser;
            boolean persistOn = store == null || store.persistentNotificationEnabled;
            if (!force && kb == lastNotifKBps && tenthMb == lastNotifTenthMb
                    && isPausedOnWifi == lastNotifPaused && userPaused == lastNotifUserPaused
                    && meterOn == lastNotifMeter && persistOn == lastNotifPersistent) {
                return;
            }
            lastNotifKBps = kb;
            lastNotifTenthMb = tenthMb;
            lastNotifPaused = isPausedOnWifi;
            lastNotifUserPaused = userPaused;
            lastNotifMeter = meterOn;
            lastNotifPersistent = persistOn;

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && isRunning) {
                nm.notify(NOTIF_ID, buildNotification());
            }
        } catch (Exception ignored) {}
    }

    /* ==================== HOST CALLBACKS ==================== */
    @Override
    public String resolvePackageForConnection(int protocol, int srcIp, int srcPort, int dstIp, int dstPort) {
        return resolvePackageForAddresses(protocol,
                PacketUtil.intToInet4(srcIp), srcPort,
                PacketUtil.intToInet4(dstIp), dstPort);
    }

    @Override
    public String resolvePackageForIpv6Connection(int protocol, byte[] srcIp, int srcPort,
                                                  byte[] dstIp, int dstPort) {
        try {
            return resolvePackageForAddresses(protocol,
                    InetAddress.getByAddress(srcIp), srcPort,
                    InetAddress.getByAddress(dstIp), dstPort);
        } catch (Exception ignored) {
            return "";
        }
    }

    private String resolvePackageForAddresses(int protocol, InetAddress srcIp, int srcPort,
                                              InetAddress dstIp, int dstPort) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cm != null) {
            try {
                int osProto = (protocol == PacketUtil.PROTO_TCP) ? OsConstants.IPPROTO_TCP : OsConstants.IPPROTO_UDP;
                InetSocketAddress local = new InetSocketAddress(srcIp, srcPort);
                InetSocketAddress remote = new InetSocketAddress(dstIp, dstPort);
                int uid = cm.getConnectionOwnerUid(osProto, local, remote);
                if (uid > 0) {
                    String cached = uidPkgCache.get(uid);
                    if (cached != null) return cached;
                    String[] pkgs = pm.getPackagesForUid(uid);
                    // Shared UIDs cannot be attributed to one package reliably.
                    // Return unknown instead of charging the first package returned.
                    if (pkgs != null && pkgs.length == 1 && pkgs[0] != null && !pkgs[0].isEmpty()) {
                        uidPkgCache.put(uid, pkgs[0]);
                        return pkgs[0];
                    }
                }
            } catch (Exception ignored) {}
        }
        return "";
    }

    @Override
    public boolean isScreenOn() {
        long now = System.currentTimeMillis();
        if (powerManager != null && now - lastScreenCheckMs > 250L) {
            boolean realInteractive = powerManager.isInteractive();
            if (realInteractive && !screenOn) {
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
    public boolean isWithinUnlockGrace() { return System.currentTimeMillis() < unlockGraceUntilMs; }

    @Override
    public boolean isOnWifi() { return onWifi; }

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
        } catch (Exception ignored) {}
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
        } catch (Exception ignored) { cachedUsagePerm = false; }
        return cachedUsagePerm;
    }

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
                UsageEvents events = usm.queryEvents(now - 120_000L, now);
                UsageEvents.Event ev = new UsageEvents.Event();
                String latest = "";
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    int type = ev.getEventType();
                    if (type == UsageEvents.Event.MOVE_TO_FOREGROUND || type == 1) {
                        String p = ev.getPackageName();
                        if (!isTransientSystemOverlay(p)) latest = p;
                    }
                }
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
        } catch (Exception ignored) {}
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
                          ? "قطع الإنترنت عنه حتى الغد."
                          : "تخفيف سرعته تلقائيًا إلى 100 KB/s."))
                    : ("تنبيه: «" + appLabel + "» استهلك 80% من حصته اليومية!");

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            nm.notify(7800 + Math.abs(pkg.hashCode() % 100),
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("⚠️ محبس الداتا · الحصة اليومية")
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
            String msg = String.format(Locale.US, "تطبيق «%s» سحب %.1f MB في الخلفية!", appLabel, bgMb);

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
                      .setContentTitle("🚨 رادار الخلفية · سحب خفي")
                      .setContentText(msg)
                      .setStyle(new Notification.BigTextStyle().bigText(msg))
                      .addAction(0, "🔒 100K", lockPi)
                      .addAction(0, "🧊 تجميد", freezePi)
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }

    @Override
    public void onAutoFreezeBurst(String pkg, int burstMb) {
        try {
            String appLabel = resolveAppLabel(pkg);
            String msg = "تم تجميد «" + appLabel + "» تلقائيًا بعد سحبه " + burstMb + " MB مفاجئة في دقيقة!";
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ALERTS)
                    : new Notification.Builder(this);
            nm.notify(7950 + Math.abs(pkg.hashCode() % 100),
                    nb.setSmallIcon(R.mipmap.ic_launcher)
                      .setContentTitle("🧊 تجميد تلقائي للسحب المفاجئ")
                      .setContentText(msg)
                      .setAutoCancel(true)
                      .build());
        } catch (Exception ignored) {}
    }
}
