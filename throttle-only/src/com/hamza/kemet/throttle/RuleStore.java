package com.hamza.kemet.throttle;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * محبس الداتا v2.0 — Clean Thread-Safe Persistent Store.
 * Contains ONLY agreed throttle, firewall, hotspot, floating meter, and auto-wake settings.
 */
public final class RuleStore {
    public static final String MODE_UNLIMITED = "unlimited";
    public static final String MODE_THROTTLE = "throttle";
    public static final String MODE_VIDEO_180P = "video_180p";
    public static final String MODE_FOREGROUND_ONLY = "foreground_only";
    public static final String MODE_FROZEN = "frozen";
    public static final String MODE_BLOCK = "block";

    public static final String BG_POLICY_INHERIT = "inherit";
    public static final String BG_POLICY_EXEMPT = "exempt";
    public static final String BG_POLICY_BLOCK = "block";

    public static final String CAP_ACTION_THROTTLE_100 = "throttle100";
    public static final String CAP_ACTION_BLOCK = "block";
    public static final String HOTSPOT_ACTION_BLOCK = "block";
    public static final String HOTSPOT_ACTION_THROTTLE32 = "throttle32";

    public static final int VIDEO_180P_KBPS = 45;
    public static final int WA_BG_KBPS = 180;

    // 5 approved floating meter shapes ONLY (bar removed, replaced by colored arc gauge)
    public static final String SHAPE_CAPSULE = "capsule";
    public static final String SHAPE_RECT = "rect";
    public static final String SHAPE_CIRCLE = "circle";
    public static final String SHAPE_ARC = "arc";
    public static final String SHAPE_MINIMAL = "minimal";

    private static final String PREFS = "mahbas_eldata_v2_prefs";
    private static final int MAX_CONN_LOGS = 120;

    public static final class AppRule {
        public String pkg;
        public String mode = MODE_UNLIMITED;
        public int limitKBps = 150;
        public int dailyCapMB = 0;
        public String onCapAction = CAP_ACTION_THROTTLE_100;
        public boolean exemptBgLock = false;
        public boolean frozenViaShizuku = false;
        public boolean backgroundManaged = false;
        public int backgroundLimitKBps = 64;
        public String backgroundPolicy = BG_POLICY_INHERIT;

        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("pkg", pkg);
                j.put("mode", mode);
                j.put("limitKBps", MODE_VIDEO_180P.equals(mode) ? VIDEO_180P_KBPS : Math.max(16, limitKBps));
                j.put("dailyCapMB", Math.max(0, dailyCapMB));
                j.put("onCapAction", onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100);
                j.put("exemptBgLock", exemptBgLock);
                j.put("frozenViaShizuku", frozenViaShizuku);
                j.put("backgroundManaged", backgroundManaged);
                j.put("backgroundLimitKBps", Math.max(0, Math.min(20000, backgroundLimitKBps)));
                j.put("backgroundPolicy", backgroundPolicy != null ? backgroundPolicy : BG_POLICY_INHERIT);
            } catch (Exception ignored) {}
            return j;
        }

        public static AppRule fromJson(String pkg, JSONObject j) {
            AppRule r = new AppRule();
            r.pkg = pkg;
            if (j != null) {
                r.mode = j.optString("mode", MODE_UNLIMITED);
                int lim = j.optInt("limitKBps", 150);
                r.limitKBps = MODE_VIDEO_180P.equals(r.mode) ? VIDEO_180P_KBPS : Math.max(16, lim);
                r.dailyCapMB = Math.max(0, j.optInt("dailyCapMB", 0));
                r.onCapAction = j.optString("onCapAction", CAP_ACTION_THROTTLE_100);
                r.exemptBgLock = j.optBoolean("exemptBgLock", false);
                r.frozenViaShizuku = j.optBoolean("frozenViaShizuku", false);
                r.backgroundManaged = j.optBoolean("backgroundManaged", false);
                r.backgroundLimitKBps = Math.max(0, Math.min(20000, j.optInt("backgroundLimitKBps", 64)));
                String bp = j.optString("backgroundPolicy", BG_POLICY_INHERIT);
                r.backgroundPolicy = BG_POLICY_EXEMPT.equals(bp) || BG_POLICY_BLOCK.equals(bp) ? bp : BG_POLICY_INHERIT;
            }
            return r;
        }

        public boolean isManaged() {
            return !MODE_UNLIMITED.equals(mode) || dailyCapMB > 0 || exemptBgLock || backgroundManaged;
        }
    }

    public static final class ConnectionLogEntry {
        public final long timeMs;
        public final String pkg;
        public final String target;
        public final int port;
        public final String proto;
        public final String action;
        public final int limitKBps;

        public ConnectionLogEntry(long t, String pkg, String target, int port, String proto, String action, int limit) {
            this.timeMs = t;
            this.pkg = pkg != null ? pkg : "";
            this.target = target != null ? target : "";
            this.port = port;
            this.proto = proto != null ? proto : "TCP";
            this.action = action != null ? action : "ALLOWED";
            this.limitKBps = limit;
        }
    }

    private static final class BurstWindow {
        long windowStartMs;
        long bytes;
    }

    private static volatile RuleStore instance;

    private final Context appContext;
    private final SharedPreferences sp;
    private final ConcurrentHashMap<String, AppRule> rules = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> todayBytesByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> bgBytesByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> liveKBpsByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> capAlertedByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> thiefAlertedAtMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, BurstWindow> bgBurstByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> ssidRules = new ConcurrentHashMap<>();
    private final Map<String, Long> dailyHistoryBytes = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Deque<ConnectionLogEntry> connLogs = new ArrayDeque<>(MAX_CONN_LOGS + 4);
    private final Set<String> customBlockedDomains = ConcurrentHashMap.newKeySet();

    private final AtomicLong totalTodayBytes = new AtomicLong(0);
    private final AtomicLong monthlyCycleBytes = new AtomicLong(0);
    private volatile String monthlyCycleStartDate = todayKey();
    private final AtomicLong blockedAdsCount = new AtomicLong(0);
    private final AtomicLong blockedOemAdsCount = new AtomicLong(0);
    private final AtomicLong blockedQuicCount = new AtomicLong(0);
    private final AtomicLong blockedBgCount = new AtomicLong(0);
    private final AtomicLong dnsCacheHits = new AtomicLong(0);
    private final AtomicLong dohQueriesCount = new AtomicLong(0);
    private final AtomicLong hotspotUsedBytes = new AtomicLong(0);
    private volatile long totalLiveKBps = 0;
    private volatile String statsDate = todayKey();
    private volatile String lastKnownSsid = "";

    // Core throttle & network controls
    public volatile boolean throttleOnWifi = true;
    public volatile boolean throttleOnMobile = true;
    public volatile boolean fullDeviceMode = true;
    public volatile boolean blockQuic = false;
    public volatile int globalCustomSpeedKBps = 0;       // 0 = per-app/default; >0 = whole-device cap
    public volatile int defaultThrottleKBps = 0;         // 0 = open unless global/app rule set

    // Strict background lock + WhatsApp full throttle exemption (180 KB/s in BG for notifications)
    public volatile boolean strictBackgroundLock = false;
    public volatile boolean waExemptFromThrottle = true;
    public volatile boolean waBgLiteMode = true;
    public volatile int waBgSpeedKBps = WA_BG_KBPS;      // 180 KB/s as explicitly agreed
    public volatile boolean screenOffBlock = false;

    // Auto-wake & full sleep state
    public volatile boolean autoWakeEnabled = true;
    public volatile boolean userWantedVpn = false;
    public volatile boolean sleepingForNoNet = false;
    public volatile boolean pausedByUser = false;

    // Notifications & Dual Live Speed Meter
    public volatile boolean persistentNotificationEnabled = true;
    public volatile boolean statusBarSpeedMeter = true;
    public volatile boolean floatingMeterEnabled = false;
    public volatile String floatingShape = SHAPE_CAPSULE;
    public volatile String floatingTheme = "blue";       // blue | green | dark | red | gold | glass
    public volatile int floatingScale = 100;             // 75..140
    public volatile int floatingAlpha = 92;              // 30..100
    public volatile int floatingX = 24;
    public volatile int floatingY = 220;

    // DNS & Ad blocking
    public volatile String dnsProvider = "cloudflare";   // cloudflare | adguard | google | family | quad9
    public volatile boolean dohEnabled = false;
    public volatile boolean blockAdsDns = false;
    public volatile boolean systemOemAdBlock = false;
    public volatile boolean liveFirewallLogEnabled = false;

    // Protection & scheduling
    public volatile boolean batterySaverMode = true;
    public volatile boolean blockAutoUpdatesMobile = false;
    public volatile boolean force180pSocial = false;
    public volatile boolean autoStartBoot = true;
    public volatile boolean thiefAlertEnabled = false;
    public volatile int thiefThresholdMB = 10;
    public volatile boolean autoFreezeBurstEnabled = false;
    public volatile int burstLimitMB = 3;
    public volatile boolean perSsidEnabled = false;
    public volatile boolean scheduleEnabled = false;
    public volatile int scheduleStartHour = 0;
    public volatile int scheduleEndHour = 7;
    public volatile boolean monthlyBudgetEnabled = false;
    public volatile int monthlyBudgetGB = 15;
    public volatile int monthlyCycleDays = 30;
    public volatile int egpPerGb = 15;

    // Hotspot Guard (Path A: Shizuku tc + Path B: HTTP/SOCKS5 Proxy :8899)
    public volatile boolean hotspotGuardEnabled = false;
    public volatile int hotspotCapKBps = 200;
    public volatile String hotspotProxyToken = "";
    public volatile double hotspotQuotaGB = 0.0;         // 0 = unlimited
    public volatile String hotspotQuotaAction = HOTSPOT_ACTION_THROTTLE32; // block | throttle32
    // TLS is the default credential transport. Plaintext is an explicit, persisted
    // compatibility opt-in; a TLS startup failure must never silently enable it.
    public volatile boolean hotspotLegacyCleartextEnabled = false;
    public volatile int hotspotPerDeviceCapKBps = 0;   // 0 = shared hotspot cap only
    public volatile int hotspotPerDeviceQuotaMB = 0;   // 0 = no per-client-IP session quota

    // App lock (Biometric + PIN fallback)
    public volatile String pinHash = "";
    public volatile boolean biometricEnabled = true;
    private int pinFailedAttempts = 0;
    private long pinLockUntilMs = 0L;

    // Theme & first-launch permissions wizard
    public volatile String themeId = "blue_light";       // blue_light | royal_dark | emerald_light | amoled_black | violet_dark
    public volatile boolean wizardDone = false;
    public volatile int wizardStep = 0;

    private static final String[] SOCIAL_AND_VIDEO_NEEDLES = {
        "youtube", "tiktok", "musically", "kwai", "facebook", "katana", "orca",
        "instagram", "snapchat", "twitter", "threads", "pinterest", "reddit",
        "likee", "netflix", "shahid", "watchit", "viu", "dailymotion", "twitch",
        "chrome", "opera", "firefox", "brave", "ucbrowser", "sbrowser",
        "heytap.browser", "coloros.browser", "sec.android.app.sbrowser", "mi.globalbrowser",
        "duckduckgo", "emmx", "vivaldi", "msedge"
    };

    private static final String[] AUTO_UPDATE_NEEDLES = {
        "com.android.vending",
        "com.google.android.gms",
        "com.sec.android.app.samsungapps",
        "com.samsung.android.scloud",
        "com.wssyncmldm",
        "com.sec.android.soagent",
        "com.heytap.market",
        "com.oppo.market",
        "com.oplus.ota",
        "com.coloros.backuprestore",
        "com.google.android.apps.photos",
        "com.google.android.apps.docs",
        "com.microsoft.skydrive",
        "com.dropbox.android",
        "com.xiaomi.mipicks"
    };

    private RuleStore(Context ctx) {
        this.appContext = ctx.getApplicationContext();
        this.sp = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    public static RuleStore get(Context ctx) {
        if (instance == null) {
            synchronized (RuleStore.class) {
                if (instance == null) instance = new RuleStore(ctx);
            }
        }
        return instance;
    }

    public static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    public static boolean isWhatsAppPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        return low.equals("com.whatsapp") || low.equals("com.whatsapp.w4b") || low.contains("whatsapp");
    }

    public static boolean isSocialOrBrowserPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : SOCIAL_AND_VIDEO_NEEDLES) if (low.contains(n)) return true;
        return false;
    }

    public static boolean isAutoUpdatePkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : AUTO_UPDATE_NEEDLES) if (low.equals(n) || low.contains(n)) return true;
        return false;
    }

    public String[] getDnsServers() {
        String p = dnsProvider != null ? dnsProvider : "cloudflare";
        switch (p) {
            case "adguard": return new String[] { "94.140.14.14", "94.140.15.15" };
            case "family":  return new String[] { "1.1.1.3", "1.0.0.3" };
            case "google":  return new String[] { "8.8.8.8", "8.8.4.4" };
            case "quad9":   return new String[] { "9.9.9.9", "149.112.112.112" };
            default:        return new String[] { "1.1.1.1", "1.0.0.1" };
        }
    }

    public String getDohEndpointUrl() {
        String p = dnsProvider != null ? dnsProvider : "cloudflare";
        switch (p) {
            case "adguard": return "https://94.140.14.14/dns-query";
            case "family":  return "https://1.1.1.3/dns-query";
            case "google":  return "https://8.8.8.8/dns-query";
            case "quad9":   return "https://9.9.9.9/dns-query";
            default:        return "https://1.1.1.1/dns-query";
        }
    }

    /** Selected provider first, followed by independent HTTPS resolvers as failover. */
    public List<String> getDohFallbackEndpointUrls() {
        Set<String> endpoints = new LinkedHashSet<>();
        endpoints.add(getDohEndpointUrl());
        endpoints.add("https://1.1.1.1/dns-query");
        endpoints.add("https://94.140.14.14/dns-query");
        endpoints.add("https://8.8.8.8/dns-query");
        endpoints.add("https://9.9.9.9/dns-query");
        return new ArrayList<>(endpoints);
    }

    public int getPrimaryDnsInt() {
        String ip = getDnsServers()[0];
        String[] p = ip.split("\\.");
        return ((Integer.parseInt(p[0]) & 0xFF) << 24)
             | ((Integer.parseInt(p[1]) & 0xFF) << 16)
             | ((Integer.parseInt(p[2]) & 0xFF) << 8)
             | (Integer.parseInt(p[3]) & 0xFF);
    }

    /** New PIN hashes use PBKDF2; legacy SHA-256 hashes are upgraded after a successful login. */
    public static String hashPin(String pin) { return PinHasher.hash(pin); }

    public boolean hasPinLock() { return pinHash != null && !pinHash.isEmpty(); }

    public synchronized void setPin(String pin) {
        this.pinHash = hashPin(pin);
        this.pinFailedAttempts = 0;
        this.pinLockUntilMs = 0L;
        saveSettings();
    }

    public synchronized void clearPin() {
        this.pinHash = "";
        this.pinFailedAttempts = 0;
        this.pinLockUntilMs = 0L;
        saveSettings();
    }

    public synchronized long getPinLockRemainingMs() {
        return Math.max(0L, pinLockUntilMs - System.currentTimeMillis());
    }

    public synchronized boolean verifyPin(String pin) {
        if (!hasPinLock()) return true;
        long now = System.currentTimeMillis();
        if (pinLockUntilMs > now) return false;

        boolean valid = PinHasher.verify(pin, pinHash);
        if (valid) {
            pinFailedAttempts = 0;
            pinLockUntilMs = 0L;
            if (!PinHasher.isCurrent(pinHash)) pinHash = PinHasher.hash(pin);
            saveSettings();
            return true;
        }

        pinFailedAttempts++;
        if (pinFailedAttempts >= 5) {
            int tier = pinFailedAttempts >= 10 ? 3 : (pinFailedAttempts >= 8 ? 2 : 1);
            long lockMs = tier == 1 ? 30_000L : (tier == 2 ? 120_000L : 900_000L);
            pinLockUntilMs = now + lockMs;
        }
        saveSettings();
        return false;
    }

    public int getDailyBudgetAllowanceMB() {
        if (!monthlyBudgetEnabled || monthlyBudgetGB <= 0) return 0;
        checkMonthlyCycleReset();
        int elapsedDays = Math.max(0, daysBetweenDateKeys(monthlyCycleStartDate, todayKey()));
        long todayBytes = getTotalTodayBytes();
        long consumedBeforeToday = Math.max(0L, monthlyCycleBytes.get() - todayBytes);
        return calculateSmartDailyAllowanceMB(monthlyBudgetGB, monthlyCycleDays, elapsedDays, consumedBeforeToday);
    }

    /** Rebalances today's allowance using the remaining monthly budget and remaining cycle days. */
    public static int calculateSmartDailyAllowanceMB(int budgetGB, int cycleDays, int elapsedDays, long consumedBeforeTodayBytes) {
        if (budgetGB <= 0 || cycleDays <= 0 || elapsedDays < 0 || elapsedDays >= cycleDays) return 0;
        long budgetBytes = budgetGB > Long.MAX_VALUE / (1024L * 1024L * 1024L)
                ? Long.MAX_VALUE : (long) budgetGB * 1024L * 1024L * 1024L;
        long consumed = Math.max(0L, consumedBeforeTodayBytes);
        long remaining = Math.max(0L, budgetBytes - Math.min(budgetBytes, consumed));
        if (remaining == 0L) return 0;
        int daysRemaining = Math.max(1, cycleDays - elapsedDays);
        long allowanceMB = (remaining / daysRemaining) / (1024L * 1024L);
        return (int) Math.max(1L, Math.min((long) Integer.MAX_VALUE, allowanceMB));
    }

    public synchronized void setMonthlyBudgetEnabled(boolean enabled) {
        if (enabled && !monthlyBudgetEnabled) {
            monthlyCycleStartDate = todayKey();
            monthlyCycleBytes.set(getTotalTodayBytes());
        }
        monthlyBudgetEnabled = enabled;
        saveSettings();
        saveStats();
    }

    private synchronized void checkMonthlyCycleReset() {
        if (!monthlyBudgetEnabled) return;
        int elapsed = daysBetweenDateKeys(monthlyCycleStartDate, todayKey());
        if (elapsed < 0 || elapsed >= Math.max(1, monthlyCycleDays)) {
            monthlyCycleStartDate = todayKey();
            monthlyCycleBytes.set(0L);
            saveStats();
        }
    }

    private static int daysBetweenDateKeys(String startDate, String endDate) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        fmt.setLenient(false);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        try {
            Date start = fmt.parse(startDate);
            Date end = fmt.parse(endDate);
            if (start == null || end == null) return -1;
            long difference = (end.getTime() / 86_400_000L) - (start.getTime() / 86_400_000L);
            if (difference > Integer.MAX_VALUE || difference < Integer.MIN_VALUE) return -1;
            return (int) difference;
        } catch (Exception ignored) {
            return -1;
        }
    }

    public boolean isOverDailyGlobalBudget() {
        if (!monthlyBudgetEnabled || monthlyBudgetGB <= 0) return false;
        checkMonthlyCycleReset();
        long budgetBytes = (long) monthlyBudgetGB * 1024L * 1024L * 1024L;
        if (monthlyCycleBytes.get() >= budgetBytes) return true;
        int allowMB = getDailyBudgetAllowanceMB();
        return allowMB > 0 && getTotalTodayBytes() >= (long) allowMB * 1024L * 1024L;
    }

    /** Deterministic smart-quota projection used by both policy and UI. */
    public static final class SmartQuotaForecast {
        public final long projectedCycleBytes;
        public final int projectedExhaustionDay; // 1-based cycle day, or -1 when not projected
        public final int riskPercent;
        public final int gradualCapKBps; // 0 = no gradual ceiling yet

        SmartQuotaForecast(long projectedCycleBytes, int projectedExhaustionDay,
                           int riskPercent, int gradualCapKBps) {
            this.projectedCycleBytes = projectedCycleBytes;
            this.projectedExhaustionDay = projectedExhaustionDay;
            this.riskPercent = riskPercent;
            this.gradualCapKBps = gradualCapKBps;
        }
    }

    public SmartQuotaForecast getSmartQuotaForecast() {
        if (!monthlyBudgetEnabled || monthlyBudgetGB <= 0) {
            return new SmartQuotaForecast(0L, -1, 0, 0);
        }
        checkMonthlyCycleReset();
        int elapsedDays = Math.max(0, daysBetweenDateKeys(monthlyCycleStartDate, todayKey()));
        long todayBytes = getTotalTodayBytes();
        long consumedBeforeToday = Math.max(0L, monthlyCycleBytes.get() - todayBytes);
        Calendar now = Calendar.getInstance();
        int minuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        return calculateSmartQuotaForecast(monthlyBudgetGB, monthlyCycleDays, elapsedDays,
                consumedBeforeToday, todayBytes, minuteOfDay);
    }

    public int getSmartQuotaGradualCapKBps() {
        return getSmartQuotaForecast().gradualCapKBps;
    }

    /**
     * Projects the whole cycle from completed-day pace plus today's pace so far.
     * The ceiling tightens in stages before the daily allowance is exhausted;
     * it is a ceiling only and must never raise a stricter user/app limit.
     */
    public static SmartQuotaForecast calculateSmartQuotaForecast(
            int budgetGB, int cycleDays, int elapsedDays,
            long consumedBeforeTodayBytes, long todayBytes, int minuteOfDay) {
        if (budgetGB <= 0 || cycleDays <= 0) return new SmartQuotaForecast(0L, -1, 0, 0);
        long budgetBytes = budgetGB > Long.MAX_VALUE / (1024L * 1024L * 1024L)
                ? Long.MAX_VALUE : (long) budgetGB * 1024L * 1024L * 1024L;
        int elapsed = Math.max(0, Math.min(cycleDays - 1, elapsedDays));
        long consumedBefore = Math.max(0L, consumedBeforeTodayBytes);
        long today = Math.max(0L, todayBytes);
        int allowanceMB = calculateSmartDailyAllowanceMB(
                budgetGB, cycleDays, elapsed, consumedBefore);
        long allowanceBytes = (long) allowanceMB * 1024L * 1024L;
        double averageCompletedDay = elapsed > 0
                ? (double) consumedBefore / (double) elapsed
                : (double) Math.max(allowanceBytes, 1L);
        int minute = Math.max(0, Math.min(1440, minuteOfDay));
        double projectedToday = minute <= 60
                ? (double) today
                : Math.max((double) today, (double) today * 1440.0 / (double) minute);
        int daysAfterToday = Math.max(0, cycleDays - elapsed - 1);
        double projected = (double) consumedBefore + projectedToday
                + averageCompletedDay * (double) daysAfterToday;
        long projectedBytes = projected >= (double) Long.MAX_VALUE
                ? Long.MAX_VALUE : Math.max(0L, Math.round(projected));
        int riskPercent = budgetBytes <= 0L ? 0
                : (int) Math.min(999L, Math.round(projected * 100.0 / (double) budgetBytes));

        int exhaustionDay = -1;
        long consumedNow = consumedBefore > Long.MAX_VALUE - today
                ? Long.MAX_VALUE : consumedBefore + today;
        if (consumedNow >= budgetBytes) {
            exhaustionDay = elapsed + 1;
        } else {
            double dailyPace = Math.max(averageCompletedDay, projectedToday);
            if (dailyPace > 0.0) {
                double daysUntil = Math.ceil(((double) budgetBytes - (double) consumedNow) / dailyPace);
                long day = (long) elapsed + 1L + (long) daysUntil;
                if (day <= cycleDays) exhaustionDay = (int) Math.max(1L, day);
            }
        }

        double todayRatio = allowanceBytes > 0L
                ? (double) today / (double) allowanceBytes
                : (consumedNow >= budgetBytes ? 1.0 : 0.0);
        int gradualCap;
        if (todayRatio >= 1.0 || consumedNow >= budgetBytes) gradualCap = 100;
        else if (todayRatio >= 0.90 || riskPercent >= 125) gradualCap = 250;
        else if (todayRatio >= 0.80 || riskPercent >= 110) gradualCap = 600;
        else if (todayRatio >= 0.65 && riskPercent >= 100) gradualCap = 1200;
        else gradualCap = 0;
        return new SmartQuotaForecast(projectedBytes, exhaustionDay, riskPercent, gradualCap);
    }

    public boolean isInsideScheduleWindow() {
        if (!scheduleEnabled) return false;
        int hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        int start = Math.max(0, Math.min(23, scheduleStartHour));
        int end = Math.max(0, Math.min(23, scheduleEndHour));
        if (start == end) return true;
        if (start < end) return hr >= start && hr < end;
        return hr >= start || hr < end;
    }

    public void setLastKnownSsid(String ssid) {
        this.lastKnownSsid = ssid != null ? ssid.replace("\"", "").trim() : "";
    }
    public String getLastKnownSsid() { return lastKnownSsid; }

    public String getSsidRule(String ssid) {
        if (!perSsidEnabled || ssid == null || ssid.isEmpty()) return "";
        String clean = ssid.replace("\"", "").trim();
        String v = ssidRules.get(clean);
        return v != null ? v : "";
    }

    public synchronized void setSsidRule(String ssid, String mode) {
        if (ssid == null) return;
        String clean = ssid.replace("\"", "").trim();
        if (clean.isEmpty()) return;
        if (mode == null || mode.isEmpty() || "default".equals(mode)) ssidRules.remove(clean);
        else ssidRules.put(clean, mode);
        saveSettings();
    }

    public Map<String, String> getSsidRulesSnapshot() { return new HashMap<>(ssidRules); }

    public void recordConnectionEvent(String pkg, String target, int port, String proto, String action, int limitKBps) {
        if (!liveFirewallLogEnabled) return;
        synchronized (connLogs) {
            if (connLogs.size() >= MAX_CONN_LOGS) connLogs.removeLast();
            connLogs.addFirst(new ConnectionLogEntry(System.currentTimeMillis(), pkg, target, port, proto, action, limitKBps));
        }
    }

    public List<ConnectionLogEntry> getConnectionLogsSnapshot() {
        synchronized (connLogs) { return new ArrayList<>(connLogs); }
    }

    public void clearConnectionLogs() {
        synchronized (connLogs) { connLogs.clear(); }
    }

    public boolean checkBackgroundBurstExceeded(String pkg, int bytes) {
        if (!autoFreezeBurstEnabled || bytes <= 0 || pkg == null || pkg.isEmpty()) return false;
        if (isWhatsAppPkg(pkg) && waBgLiteMode) return false;
        long now = System.currentTimeMillis();
        BurstWindow bw = bgBurstByPkg.computeIfAbsent(pkg, k -> {
            BurstWindow w = new BurstWindow();
            w.windowStartMs = now;
            return w;
        });
        synchronized (bw) {
            if (now - bw.windowStartMs > 60_000L) {
                bw.windowStartMs = now;
                bw.bytes = 0L;
            }
            bw.bytes += bytes;
            long limitBytes = (long) Math.max(1, burstLimitMB) * 1024L * 1024L;
            if (bw.bytes >= limitBytes) {
                bw.bytes = 0L;
                bw.windowStartMs = now;
                return true;
            }
        }
        return false;
    }

    // Hotspot quota helpers

    private static boolean isValidProxyToken(String token) {
        if (token == null || token.length() != 64) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Per-installation random credential for the hotspot proxy. */
    public synchronized String getHotspotProxyToken() {
        if (!isValidProxyToken(hotspotProxyToken)) return rotateHotspotProxyToken();
        return hotspotProxyToken;
    }

    public synchronized String rotateHotspotProxyToken() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        StringBuilder out = new StringBuilder(64);
        for (byte b : random) out.append(String.format(Locale.US, "%02x", b & 0xff));
        hotspotProxyToken = out.toString();
        if (!ProxyTokenVault.store(sp, hotspotProxyToken)) {
            hotspotProxyToken = "";
            DiagLog.log(appContext, "PROXY_TOKEN", "Secure credential storage failed; hotspot proxy authentication disabled");
        }
        return hotspotProxyToken;
    }

    public long getHotspotUsedBytes() { return hotspotUsedBytes.get(); }
    public void addHotspotUsedBytes(long bytes) {
        if (bytes > 0) hotspotUsedBytes.addAndGet(bytes);
    }
    public void resetHotspotUsedBytes() {
        hotspotUsedBytes.set(0L);
        sp.edit().putLong("hotspotUsedBytes", 0L).apply();
    }
    public boolean isHotspotQuotaExceeded() {
        if (hotspotQuotaGB <= 0.0) return false;
        long capBytes = (long) (hotspotQuotaGB * 1024.0 * 1024.0 * 1024.0);
        return hotspotUsedBytes.get() >= capBytes;
    }

    private synchronized void checkMidnightReset() {
        String today = todayKey();
        if (!today.equals(statsDate)) {
            if (totalTodayBytes.get() > 0) {
                dailyHistoryBytes.put(statsDate, totalTodayBytes.get());
                trimDailyHistory();
            }
            statsDate = today;
            todayBytesByPkg.clear();
            bgBytesByPkg.clear();
            capAlertedByPkg.clear();
            thiefAlertedAtMs.clear();
            bgBurstByPkg.clear();
            totalTodayBytes.set(0);
            blockedAdsCount.set(0);
            blockedOemAdsCount.set(0);
            blockedQuicCount.set(0);
            blockedBgCount.set(0);
            dnsCacheHits.set(0);
            dohQueriesCount.set(0);
            saveStats();
        }
        // Run after the daily rollover so the first day of a new quota cycle starts at zero.
        checkMonthlyCycleReset();
    }

    private void trimDailyHistory() {
        synchronized (dailyHistoryBytes) {
            while (dailyHistoryBytes.size() > 14) {
                Iterator<String> it = dailyHistoryBytes.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); } else break;
            }
        }
    }

    public Map<String, Long> getDailyHistorySnapshot() {
        checkMidnightReset();
        Map<String, Long> out = new LinkedHashMap<>();
        synchronized (dailyHistoryBytes) { out.putAll(dailyHistoryBytes); }
        out.put(todayKey(), totalTodayBytes.get());
        return out;
    }

    /**
     * Builds a seven-calendar-day usage report from persisted daily totals.
     * Missing dates are shown as zero; malformed dates and negative values are ignored.
     * The end date is injectable so the calculation is deterministic in JVM tests.
     */
    /** Seven daily totals ending at endDate; invalid dates return an empty array. */
    public static long[] weeklyUsageBytes(Map<String, Long> history, String endDate) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        dateFormat.setLenient(false);
        Calendar day = Calendar.getInstance(Locale.US);
        try {
            Date parsed = dateFormat.parse(endDate);
            if (parsed == null) return new long[0];
            day.setTime(parsed);
        } catch (Exception e) {
            return new long[0];
        }
        day.add(Calendar.DAY_OF_YEAR, -6);
        long[] out = new long[7];
        for (int i = 0; i < out.length; i++) {
            Long raw = history != null ? history.get(dateFormat.format(day.getTime())) : null;
            out[i] = raw != null ? Math.max(0L, raw) : 0L;
            day.add(Calendar.DAY_OF_YEAR, 1);
        }
        return out;
    }

    public static String formatWeeklyUsageReport(Map<String, Long> history, String endDate) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        dateFormat.setLenient(false);
        Calendar end = Calendar.getInstance(Locale.US);
        try {
            Date parsed = dateFormat.parse(endDate);
            if (parsed == null) return "تعذر إنشاء التقرير: التاريخ غير صالح.";
            end.setTime(parsed);
        } catch (Exception e) {
            return "تعذر إنشاء التقرير: التاريخ غير صالح.";
        }

        TreeMap<String, Long> days = new TreeMap<>();
        long total = 0L;
        long peak = -1L;
        String peakDate = "";
        Calendar day = (Calendar) end.clone();
        day.add(Calendar.DAY_OF_YEAR, -6);
        StringBuilder detail = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            String key = dateFormat.format(day.getTime());
            Long raw = history != null ? history.get(key) : null;
            long bytes = raw != null ? Math.max(0L, raw) : 0L;
            days.put(key, bytes);
            total = bytes > Long.MAX_VALUE - total ? Long.MAX_VALUE : total + bytes;
            if (bytes > peak) { peak = bytes; peakDate = key; }
            detail.append(key).append(": ").append(formatUsageBytes(bytes));
            if (i < 6) detail.append("\n");
            day.add(Calendar.DAY_OF_YEAR, 1);
        }
        long average = total / 7L;
        String startDate = days.firstKey();
        return "تقرير استهلاك آخر 7 أيام\n"
                + "من " + startDate + " إلى " + endDate + "\n"
                + "الإجمالي: " + formatUsageBytes(total) + "\n"
                + "المتوسط اليومي: " + formatUsageBytes(average) + "\n"
                + "أعلى استهلاك: " + peakDate + " — " + formatUsageBytes(Math.max(0L, peak)) + "\n\n"
                + detail;
    }


    private static String formatUsageBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        if (bytes >= 1024L) return String.format(Locale.US, "%.2f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private synchronized void load() {
        throttleOnWifi = sp.getBoolean("throttleOnWifi", true);
        throttleOnMobile = sp.getBoolean("throttleOnMobile", true);
        fullDeviceMode = sp.getBoolean("fullDeviceMode", true);
        blockQuic = sp.getBoolean("blockQuic", false);
        globalCustomSpeedKBps = Math.max(0, sp.getInt("globalCustomSpeedKBps", 0));
        defaultThrottleKBps = Math.max(0, sp.getInt("defaultThrottleKBps", 0));

        strictBackgroundLock = sp.getBoolean("strictBackgroundLock", false);
        waExemptFromThrottle = sp.getBoolean("waExemptFromThrottle", true);
        waBgLiteMode = sp.getBoolean("waBgLiteMode", true);
        int rawWa = sp.getInt("waBgSpeedKBps", WA_BG_KBPS);
        waBgSpeedKBps = (rawWa <= 0) ? 0 : Math.max(16, rawWa);
        screenOffBlock = sp.getBoolean("screenOffBlock", false);

        autoWakeEnabled = sp.getBoolean("autoWakeEnabled", true);
        userWantedVpn = sp.getBoolean("userWantedVpn", false);
        sleepingForNoNet = sp.getBoolean("sleepingForNoNet", false);
        pausedByUser = sp.getBoolean("pausedByUser", false);

        persistentNotificationEnabled = sp.getBoolean("persistentNotificationEnabled", true);
        statusBarSpeedMeter = sp.getBoolean("statusBarSpeedMeter", true);
        floatingMeterEnabled = sp.getBoolean("floatingMeterEnabled", false);
        floatingShape = sp.getString("floatingShape", SHAPE_CAPSULE);
        floatingTheme = sp.getString("floatingTheme", "blue");
        floatingScale = Math.max(75, Math.min(140, sp.getInt("floatingScale", 100)));
        floatingAlpha = Math.max(30, Math.min(100, sp.getInt("floatingAlpha", 92)));
        floatingX = sp.getInt("floatingX", 24);
        floatingY = sp.getInt("floatingY", 220);

        dnsProvider = sp.getString("dnsProvider", "cloudflare");
        dohEnabled = sp.getBoolean("dohEnabled", false);
        blockAdsDns = sp.getBoolean("blockAdsDns", false);
        systemOemAdBlock = sp.getBoolean("systemOemAdBlock", false);
        liveFirewallLogEnabled = sp.getBoolean("liveFirewallLogEnabled", false);

        batterySaverMode = sp.getBoolean("batterySaverMode", true);
        blockAutoUpdatesMobile = sp.getBoolean("blockAutoUpdatesMobile", false);
        force180pSocial = sp.getBoolean("force180pSocial", false);
        autoStartBoot = sp.getBoolean("autoStartBoot", true);
        thiefAlertEnabled = sp.getBoolean("thiefAlertEnabled", false);
        thiefThresholdMB = Math.max(2, sp.getInt("thiefThresholdMB", 10));
        autoFreezeBurstEnabled = sp.getBoolean("autoFreezeBurstEnabled", false);
        burstLimitMB = Math.max(1, sp.getInt("burstLimitMB", 3));
        perSsidEnabled = sp.getBoolean("perSsidEnabled", false);
        scheduleEnabled = sp.getBoolean("scheduleEnabled", false);
        scheduleStartHour = sp.getInt("scheduleStartHour", 0);
        scheduleEndHour = sp.getInt("scheduleEndHour", 7);
        monthlyBudgetEnabled = sp.getBoolean("monthlyBudgetEnabled", false);
        monthlyBudgetGB = Math.max(1, sp.getInt("monthlyBudgetGB", 15));
        monthlyCycleDays = Math.max(1, sp.getInt("monthlyCycleDays", 30));
        egpPerGb = Math.max(1, sp.getInt("egpPerGb", 15));

        hotspotGuardEnabled = sp.getBoolean("hotspotGuardEnabled", false);
        hotspotCapKBps = Math.max(32, sp.getInt("hotspotCapKBps", 200));
        hotspotQuotaGB = Double.longBitsToDouble(sp.getLong("hotspotQuotaGB_bits", Double.doubleToLongBits(0.0)));
        hotspotQuotaAction = sp.getString("hotspotQuotaAction", HOTSPOT_ACTION_THROTTLE32);
        hotspotLegacyCleartextEnabled = sp.getBoolean("hotspotLegacyCleartextEnabled", false);
        hotspotPerDeviceCapKBps = Math.max(0, Math.min(20000, sp.getInt("hotspotPerDeviceCapKBps", 0)));
        hotspotPerDeviceQuotaMB = Math.max(0, Math.min(102400, sp.getInt("hotspotPerDeviceQuotaMB", 0)));
        hotspotUsedBytes.set(Math.max(0L, sp.getLong("hotspotUsedBytes", 0L)));
        hotspotProxyToken = ProxyTokenVault.loadOrMigrate(sp);

        pinHash = sp.getString("pinHash", "");
        biometricEnabled = sp.getBoolean("biometricEnabled", true);
        pinFailedAttempts = Math.max(0, sp.getInt("pinFailedAttempts", 0));
        pinLockUntilMs = Math.max(0L, sp.getLong("pinLockUntilMs", 0L));
        themeId = sp.getString("themeId", "blue_light");
        wizardDone = sp.getBoolean("wizardDone", false);
        wizardStep = Math.max(0, sp.getInt("wizardStep", 0));

        customBlockedDomains.clear();
        try {
            JSONArray da = new JSONArray(sp.getString("custom_domains_json", "[]"));
            for (int i = 0; i < da.length(); i++) {
                String d = AdBlockList.normalizeDomain(da.optString(i, ""));
                if (!d.isEmpty()) customBlockedDomains.add(d);
            }
        } catch (Exception ignored) {}
        AdBlockList.setCustomDomains(customBlockedDomains);

        ssidRules.clear();
        try {
            JSONObject sj = new JSONObject(sp.getString("ssid_rules_json", "{}"));
            Iterator<String> it = sj.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = sj.optString(k, "");
                if (!k.isEmpty() && !v.isEmpty()) ssidRules.put(k, v);
            }
        } catch (Exception ignored) {}

        dailyHistoryBytes.clear();
        try {
            JSONObject hj = new JSONObject(sp.getString("daily_history_json", "{}"));
            Iterator<String> it = hj.keys();
            while (it.hasNext()) {
                String k = it.next();
                dailyHistoryBytes.put(k, hj.optLong(k, 0L));
            }
        } catch (Exception ignored) {}

        rules.clear();
        try {
            JSONObject rj = new JSONObject(sp.getString("rules_json", "{}"));
            Iterator<String> it = rj.keys();
            while (it.hasNext()) {
                String pkg = it.next();
                rules.put(pkg, AppRule.fromJson(pkg, rj.optJSONObject(pkg)));
            }
        } catch (Exception ignored) {}

        statsDate = sp.getString("stats_date", todayKey());
        monthlyCycleStartDate = sp.getString("monthly_cycle_start_date", todayKey());
        monthlyCycleBytes.set(Math.max(0L, sp.getLong("monthly_cycle_bytes", 0L)));
        if (todayKey().equals(statsDate)) {
            totalTodayBytes.set(sp.getLong("total_today_bytes", 0));
            blockedAdsCount.set(sp.getLong("blocked_ads", 0));
            blockedOemAdsCount.set(sp.getLong("blocked_oem_ads", 0));
            blockedQuicCount.set(sp.getLong("blocked_quic", 0));
            blockedBgCount.set(sp.getLong("blocked_bg", 0));
            try {
                JSONObject sj = new JSONObject(sp.getString("stats_pkg_json", "{}"));
                Iterator<String> it = sj.keys();
                while (it.hasNext()) {
                    String pkg = it.next();
                    todayBytesByPkg.put(pkg, new AtomicLong(sj.optLong(pkg, 0)));
                }
            } catch (Exception ignored) {}
        } else {
            statsDate = todayKey();
        }
    }

    private SharedPreferences.Editor buildSettingsEditor() {
        JSONArray da = new JSONArray();
        for (String d : customBlockedDomains) da.put(d);
        JSONObject sj = new JSONObject();
        for (Map.Entry<String, String> e : ssidRules.entrySet()) {
            try { sj.put(e.getKey(), e.getValue()); } catch (Exception ignored) {}
        }
        return sp.edit()
            .putBoolean("throttleOnWifi", throttleOnWifi)
            .putBoolean("throttleOnMobile", throttleOnMobile)
            .putBoolean("fullDeviceMode", fullDeviceMode)
            .putBoolean("blockQuic", blockQuic)
            .putInt("globalCustomSpeedKBps", Math.max(0, globalCustomSpeedKBps))
            .putInt("defaultThrottleKBps", Math.max(0, defaultThrottleKBps))
            .putBoolean("strictBackgroundLock", strictBackgroundLock)
            .putBoolean("waExemptFromThrottle", waExemptFromThrottle)
            .putBoolean("waBgLiteMode", waBgLiteMode)
            .putInt("waBgSpeedKBps", waBgSpeedKBps <= 0 ? 0 : Math.max(16, waBgSpeedKBps))
            .putBoolean("screenOffBlock", screenOffBlock)
            .putBoolean("autoWakeEnabled", autoWakeEnabled)
            .putBoolean("userWantedVpn", userWantedVpn)
            .putBoolean("sleepingForNoNet", sleepingForNoNet)
            .putBoolean("pausedByUser", pausedByUser)
            .putBoolean("persistentNotificationEnabled", persistentNotificationEnabled)
            .putBoolean("statusBarSpeedMeter", statusBarSpeedMeter)
            .putBoolean("floatingMeterEnabled", floatingMeterEnabled)
            .putString("floatingShape", floatingShape != null ? floatingShape : SHAPE_CAPSULE)
            .putString("floatingTheme", floatingTheme != null ? floatingTheme : "blue")
            .putInt("floatingScale", Math.max(75, Math.min(140, floatingScale)))
            .putInt("floatingAlpha", Math.max(30, Math.min(100, floatingAlpha)))
            .putInt("floatingX", floatingX)
            .putInt("floatingY", floatingY)
            .putString("dnsProvider", dnsProvider != null ? dnsProvider : "cloudflare")
            .putBoolean("dohEnabled", dohEnabled)
            .putBoolean("blockAdsDns", blockAdsDns)
            .putBoolean("systemOemAdBlock", systemOemAdBlock)
            .putBoolean("liveFirewallLogEnabled", liveFirewallLogEnabled)
            .putBoolean("batterySaverMode", batterySaverMode)
            .putBoolean("blockAutoUpdatesMobile", blockAutoUpdatesMobile)
            .putBoolean("force180pSocial", force180pSocial)
            .putBoolean("autoStartBoot", autoStartBoot)
            .putBoolean("thiefAlertEnabled", thiefAlertEnabled)
            .putInt("thiefThresholdMB", Math.max(2, thiefThresholdMB))
            .putBoolean("autoFreezeBurstEnabled", autoFreezeBurstEnabled)
            .putInt("burstLimitMB", Math.max(1, burstLimitMB))
            .putBoolean("perSsidEnabled", perSsidEnabled)
            .putBoolean("scheduleEnabled", scheduleEnabled)
            .putInt("scheduleStartHour", Math.max(0, Math.min(23, scheduleStartHour)))
            .putInt("scheduleEndHour", Math.max(0, Math.min(23, scheduleEndHour)))
            .putBoolean("monthlyBudgetEnabled", monthlyBudgetEnabled)
            .putInt("monthlyBudgetGB", Math.max(1, monthlyBudgetGB))
            .putInt("monthlyCycleDays", Math.max(1, monthlyCycleDays))
            .putInt("egpPerGb", Math.max(1, egpPerGb))
            .putBoolean("hotspotGuardEnabled", hotspotGuardEnabled)
            .putInt("hotspotCapKBps", Math.max(32, hotspotCapKBps))
            .putLong("hotspotQuotaGB_bits", Double.doubleToLongBits(Math.max(0.0, hotspotQuotaGB)))
            .putString("hotspotQuotaAction", hotspotQuotaAction != null ? hotspotQuotaAction : HOTSPOT_ACTION_THROTTLE32)
            .putBoolean("hotspotLegacyCleartextEnabled", hotspotLegacyCleartextEnabled)
            .putInt("hotspotPerDeviceCapKBps", Math.max(0, Math.min(20000, hotspotPerDeviceCapKBps)))
            .putInt("hotspotPerDeviceQuotaMB", Math.max(0, Math.min(102400, hotspotPerDeviceQuotaMB)))
            .putLong("hotspotUsedBytes", hotspotUsedBytes.get())
            .putString("pinHash", pinHash != null ? pinHash : "")
            .putBoolean("biometricEnabled", biometricEnabled)
            .putInt("pinFailedAttempts", Math.max(0, pinFailedAttempts))
            .putLong("pinLockUntilMs", Math.max(0L, pinLockUntilMs))
            .putString("themeId", themeId != null ? themeId : "blue_light")
            .putBoolean("wizardDone", wizardDone)
            .putInt("wizardStep", Math.max(0, wizardStep))
            .putString("custom_domains_json", da.toString())
            .putString("ssid_rules_json", sj.toString());
    }

    public synchronized void saveSettings() {
        buildSettingsEditor().apply();
    }

    /** Synchronous commit() for critical wake/sleep state transitions before stopSelf(). */
    public synchronized void saveSettingsSync() {
        buildSettingsEditor().commit();
    }

    public synchronized void saveFloatingPos(int x, int y) {
        this.floatingX = x;
        this.floatingY = y;
        sp.edit().putInt("floatingX", x).putInt("floatingY", y).apply();
    }

    public synchronized void saveWizardState(int step, boolean done) {
        this.wizardStep = Math.max(0, step);
        this.wizardDone = done;
        sp.edit().putInt("wizardStep", this.wizardStep).putBoolean("wizardDone", done).commit();
    }

    public synchronized void saveRules() {
        JSONObject rj = new JSONObject();
        for (Map.Entry<String, AppRule> e : rules.entrySet()) {
            if (e.getValue().isManaged()) {
                try { rj.put(e.getKey(), e.getValue().toJson()); } catch (Exception ignored) {}
            }
        }
        sp.edit().putString("rules_json", rj.toString()).apply();
    }

    public synchronized void saveStats() {
        JSONObject sj = new JSONObject();
        for (Map.Entry<String, AtomicLong> e : todayBytesByPkg.entrySet()) {
            long v = e.getValue().get();
            if (v > 0) { try { sj.put(e.getKey(), v); } catch (Exception ignored) {} }
        }
        JSONObject hj = new JSONObject();
        synchronized (dailyHistoryBytes) {
            for (Map.Entry<String, Long> e : dailyHistoryBytes.entrySet()) {
                try { hj.put(e.getKey(), e.getValue()); } catch (Exception ignored) {}
            }
        }
        sp.edit()
            .putString("stats_date", statsDate)
            .putLong("total_today_bytes", totalTodayBytes.get())
            .putLong("monthly_cycle_bytes", monthlyCycleBytes.get())
            .putString("monthly_cycle_start_date", monthlyCycleStartDate)
            .putLong("blocked_ads", blockedAdsCount.get())
            .putLong("blocked_oem_ads", blockedOemAdsCount.get())
            .putLong("blocked_quic", blockedQuicCount.get())
            .putLong("blocked_bg", blockedBgCount.get())
            .putLong("hotspotUsedBytes", hotspotUsedBytes.get())
            .putString("stats_pkg_json", sj.toString())
            .putString("daily_history_json", hj.toString())
            .apply();
    }

    public synchronized boolean addCustomDomain(String raw) {
        String clean = AdBlockList.normalizeDomain(raw);
        if (clean.isEmpty() || !clean.contains(".")) return false;
        customBlockedDomains.add(clean);
        AdBlockList.setCustomDomains(customBlockedDomains);
        saveSettings();
        return true;
    }

    public synchronized void removeCustomDomain(String raw) {
        String clean = AdBlockList.normalizeDomain(raw);
        customBlockedDomains.remove(clean);
        AdBlockList.setCustomDomains(customBlockedDomains);
        saveSettings();
    }

    public Set<String> getCustomDomains() { return new HashSet<>(customBlockedDomains); }

    public synchronized void resetAllRules() {
        rules.clear();
        globalCustomSpeedKBps = 0;
        force180pSocial = false;
        screenOffBlock = false;
        saveSettings();
        saveRules();
    }

    public synchronized String exportConfigJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("app", "mahbas-eldata");
            root.put("version", 2);
            JSONObject g = new JSONObject();
            g.put("throttleOnWifi", throttleOnWifi);
            g.put("throttleOnMobile", throttleOnMobile);
            g.put("strictBackgroundLock", strictBackgroundLock);
            g.put("waExemptFromThrottle", waExemptFromThrottle);
            g.put("waBgLiteMode", waBgLiteMode);
            g.put("waBgSpeedKBps", waBgSpeedKBps);
            g.put("screenOffBlock", screenOffBlock);
            g.put("globalCustomSpeedKBps", globalCustomSpeedKBps);
            g.put("autoWakeEnabled", autoWakeEnabled);
            g.put("persistentNotificationEnabled", persistentNotificationEnabled);
            g.put("statusBarSpeedMeter", statusBarSpeedMeter);
            g.put("floatingMeterEnabled", floatingMeterEnabled);
            g.put("floatingShape", floatingShape);
            g.put("floatingTheme", floatingTheme);
            g.put("floatingScale", floatingScale);
            g.put("floatingAlpha", floatingAlpha);
            g.put("dnsProvider", dnsProvider);
            g.put("dohEnabled", dohEnabled);
            g.put("blockAdsDns", blockAdsDns);
            g.put("systemOemAdBlock", systemOemAdBlock);
            g.put("liveFirewallLogEnabled", liveFirewallLogEnabled);
            g.put("batterySaverMode", batterySaverMode);
            g.put("blockAutoUpdatesMobile", blockAutoUpdatesMobile);
            g.put("force180pSocial", force180pSocial);
            g.put("autoStartBoot", autoStartBoot);
            g.put("thiefAlertEnabled", thiefAlertEnabled);
            g.put("thiefThresholdMB", thiefThresholdMB);
            g.put("autoFreezeBurstEnabled", autoFreezeBurstEnabled);
            g.put("burstLimitMB", burstLimitMB);
            g.put("perSsidEnabled", perSsidEnabled);
            g.put("scheduleEnabled", scheduleEnabled);
            g.put("scheduleStartHour", scheduleStartHour);
            g.put("scheduleEndHour", scheduleEndHour);
            g.put("monthlyBudgetEnabled", monthlyBudgetEnabled);
            g.put("monthlyBudgetGB", monthlyBudgetGB);
            g.put("monthlyCycleDays", monthlyCycleDays);
            g.put("egpPerGb", egpPerGb);
            g.put("hotspotGuardEnabled", hotspotGuardEnabled);
            g.put("hotspotCapKBps", hotspotCapKBps);
            g.put("hotspotQuotaGB", hotspotQuotaGB);
            g.put("hotspotQuotaAction", hotspotQuotaAction);
            g.put("hotspotLegacyCleartextEnabled", hotspotLegacyCleartextEnabled);
            g.put("hotspotPerDeviceCapKBps", hotspotPerDeviceCapKBps);
            g.put("hotspotPerDeviceQuotaMB", hotspotPerDeviceQuotaMB);
            g.put("themeId", themeId);
            root.put("settings", g);

            JSONArray da = new JSONArray();
            for (String d : customBlockedDomains) da.put(d);
            root.put("customDomains", da);

            JSONObject sj = new JSONObject();
            for (Map.Entry<String, String> e : ssidRules.entrySet()) sj.put(e.getKey(), e.getValue());
            root.put("ssidRules", sj);

            JSONObject rj = new JSONObject();
            for (Map.Entry<String, AppRule> e : rules.entrySet()) {
                if (e.getValue().isManaged()) rj.put(e.getKey(), e.getValue().toJson());
            }
            root.put("rules", rj);
        } catch (Exception ignored) {}
        return root.toString();
    }

    public synchronized int importConfigJson(String jsonStr) {
        try {
            JSONObject root = new JSONObject(jsonStr);
            String app = root.optString("app", "");
            if (!"mahbas-eldata".equals(app) && !"kemet-data-control".equals(app)) return -1;
            JSONObject g = root.optJSONObject("settings");
            if (g != null) {
                throttleOnWifi = g.optBoolean("throttleOnWifi", throttleOnWifi);
                throttleOnMobile = g.optBoolean("throttleOnMobile", throttleOnMobile);
                strictBackgroundLock = g.optBoolean("strictBackgroundLock", strictBackgroundLock);
                waExemptFromThrottle = g.optBoolean("waExemptFromThrottle", waExemptFromThrottle);
                waBgLiteMode = g.optBoolean("waBgLiteMode", waBgLiteMode);
                waBgSpeedKBps = Math.max(16, g.optInt("waBgSpeedKBps", waBgSpeedKBps));
                screenOffBlock = g.optBoolean("screenOffBlock", screenOffBlock);
                globalCustomSpeedKBps = Math.max(0, g.optInt("globalCustomSpeedKBps", globalCustomSpeedKBps));
                autoWakeEnabled = g.optBoolean("autoWakeEnabled", autoWakeEnabled);
                persistentNotificationEnabled = g.optBoolean("persistentNotificationEnabled", persistentNotificationEnabled);
                statusBarSpeedMeter = g.optBoolean("statusBarSpeedMeter", statusBarSpeedMeter);
                floatingMeterEnabled = g.optBoolean("floatingMeterEnabled", floatingMeterEnabled);
                floatingShape = g.optString("floatingShape", floatingShape);
                floatingTheme = g.optString("floatingTheme", floatingTheme);
                floatingScale = Math.max(75, Math.min(140, g.optInt("floatingScale", floatingScale)));
                floatingAlpha = Math.max(30, Math.min(100, g.optInt("floatingAlpha", floatingAlpha)));
                dnsProvider = g.optString("dnsProvider", dnsProvider);
                dohEnabled = g.optBoolean("dohEnabled", dohEnabled);
                blockAdsDns = g.optBoolean("blockAdsDns", blockAdsDns);
                systemOemAdBlock = g.optBoolean("systemOemAdBlock", systemOemAdBlock);
                liveFirewallLogEnabled = g.optBoolean("liveFirewallLogEnabled", liveFirewallLogEnabled);
                batterySaverMode = g.optBoolean("batterySaverMode", batterySaverMode);
                blockAutoUpdatesMobile = g.optBoolean("blockAutoUpdatesMobile", blockAutoUpdatesMobile);
                force180pSocial = g.optBoolean("force180pSocial", force180pSocial);
                autoStartBoot = g.optBoolean("autoStartBoot", autoStartBoot);
                thiefAlertEnabled = g.optBoolean("thiefAlertEnabled", thiefAlertEnabled);
                thiefThresholdMB = Math.max(2, g.optInt("thiefThresholdMB", thiefThresholdMB));
                autoFreezeBurstEnabled = g.optBoolean("autoFreezeBurstEnabled", autoFreezeBurstEnabled);
                burstLimitMB = Math.max(1, g.optInt("burstLimitMB", burstLimitMB));
                perSsidEnabled = g.optBoolean("perSsidEnabled", perSsidEnabled);
                scheduleEnabled = g.optBoolean("scheduleEnabled", scheduleEnabled);
                scheduleStartHour = g.optInt("scheduleStartHour", scheduleStartHour);
                scheduleEndHour = g.optInt("scheduleEndHour", scheduleEndHour);
                monthlyBudgetEnabled = g.optBoolean("monthlyBudgetEnabled", monthlyBudgetEnabled);
                monthlyBudgetGB = Math.max(1, g.optInt("monthlyBudgetGB", monthlyBudgetGB));
                monthlyCycleDays = Math.max(1, g.optInt("monthlyCycleDays", monthlyCycleDays));
                egpPerGb = Math.max(1, g.optInt("egpPerGb", egpPerGb));
                hotspotGuardEnabled = g.optBoolean("hotspotGuardEnabled", hotspotGuardEnabled);
                hotspotCapKBps = Math.max(32, g.optInt("hotspotCapKBps", hotspotCapKBps));
                hotspotQuotaGB = Math.max(0.0, g.optDouble("hotspotQuotaGB", hotspotQuotaGB));
                hotspotQuotaAction = g.optString("hotspotQuotaAction", hotspotQuotaAction);
                hotspotLegacyCleartextEnabled = g.optBoolean("hotspotLegacyCleartextEnabled", hotspotLegacyCleartextEnabled);
                hotspotPerDeviceCapKBps = Math.max(0, Math.min(20000, g.optInt("hotspotPerDeviceCapKBps", hotspotPerDeviceCapKBps)));
                hotspotPerDeviceQuotaMB = Math.max(0, Math.min(102400, g.optInt("hotspotPerDeviceQuotaMB", hotspotPerDeviceQuotaMB)));
                themeId = g.optString("themeId", themeId);
            }
            JSONArray da = root.optJSONArray("customDomains");
            if (da != null) {
                customBlockedDomains.clear();
                for (int i = 0; i < da.length(); i++) {
                    String d = AdBlockList.normalizeDomain(da.optString(i, ""));
                    if (!d.isEmpty()) customBlockedDomains.add(d);
                }
                AdBlockList.setCustomDomains(customBlockedDomains);
            }
            JSONObject sj = root.optJSONObject("ssidRules");
            if (sj != null) {
                ssidRules.clear();
                Iterator<String> it = sj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = sj.optString(k, "");
                    if (!k.isEmpty() && !v.isEmpty()) ssidRules.put(k, v);
                }
            }
            JSONObject rj = root.optJSONObject("rules");
            int count = 0;
            if (rj != null) {
                rules.clear();
                Iterator<String> it = rj.keys();
                while (it.hasNext()) {
                    String pkg = it.next();
                    AppRule r = AppRule.fromJson(pkg, rj.optJSONObject(pkg));
                    if (r.isManaged()) { rules.put(pkg, r); count++; }
                }
            }
            saveSettings();
            saveRules();
            return count;
        } catch (Exception e) {
            return -1;
        }
    }

    public AppRule getRule(String pkg) { return pkg != null ? rules.get(pkg) : null; }

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction, boolean exemptBgLock, boolean frozenViaShizuku) {
        if (pkg == null || pkg.isEmpty()) return;
        AppRule r = new AppRule();
        r.pkg = pkg;
        r.mode = mode != null ? mode : MODE_UNLIMITED;
        r.limitKBps = MODE_VIDEO_180P.equals(r.mode) ? VIDEO_180P_KBPS : Math.max(16, limitKBps);
        r.dailyCapMB = Math.max(0, dailyCapMB);
        r.onCapAction = onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100;
        r.exemptBgLock = exemptBgLock;
        r.frozenViaShizuku = frozenViaShizuku;
        // Preserve the independent background policy when foreground controls are edited.
        AppRule previous = rules.get(pkg);
        if (previous != null) {
            r.backgroundManaged = previous.backgroundManaged;
            r.backgroundLimitKBps = previous.backgroundLimitKBps;
            r.backgroundPolicy = previous.backgroundPolicy;
        }
        if (r.isManaged()) rules.put(pkg, r);
        else rules.remove(pkg);
        saveRules();
    }

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction, boolean exemptBgLock) {
        AppRule prev = rules.get(pkg);
        setRule(pkg, mode, limitKBps, dailyCapMB, onCapAction, exemptBgLock, prev != null && prev.frozenViaShizuku);
    }

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction) {
        AppRule prev = rules.get(pkg);
        setRule(pkg, mode, limitKBps, dailyCapMB, onCapAction, prev != null && prev.exemptBgLock, prev != null && prev.frozenViaShizuku);
    }

    public synchronized void setBackgroundRule(String pkg, boolean enabled, int limitKBps, String policy) {
        if (pkg == null || pkg.isEmpty()) return;
        AppRule r = rules.get(pkg);
        if (r == null) {
            r = new AppRule();
            r.pkg = pkg;
        }
        r.backgroundManaged = enabled;
        r.backgroundLimitKBps = Math.max(0, Math.min(20000, limitKBps));
        r.backgroundPolicy = BG_POLICY_EXEMPT.equals(policy) || BG_POLICY_BLOCK.equals(policy)
                ? policy : BG_POLICY_INHERIT;
        if (r.isManaged()) rules.put(pkg, r); else rules.remove(pkg);
        saveRules();
    }

    public Set<String> getBackgroundManagedPackages() {
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, AppRule> e : rules.entrySet()) {
            if (e.getValue().backgroundManaged) out.add(e.getKey());
        }
        return out;
    }

    public Set<String> getManagedPackages() {
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, AppRule> e : rules.entrySet()) {
            if (e.getValue().isManaged()) out.add(e.getKey());
        }
        return out;
    }

    public int getFrozenCount() { int c = 0; for (AppRule r : rules.values()) if (MODE_FROZEN.equals(r.mode)) c++; return c; }
    public int getBlockedCount() { int c = 0; for (AppRule r : rules.values()) if (MODE_BLOCK.equals(r.mode)) c++; return c; }
    public Map<String, AppRule> getAllRulesSnapshot() { return new HashMap<>(rules); }

    public int recordBytes(String pkg, int bytes) {
        if (bytes <= 0) return 0;
        checkMidnightReset();
        totalTodayBytes.addAndGet(bytes);
        if (monthlyBudgetEnabled) {
            monthlyCycleBytes.updateAndGet(current ->
                    bytes > Long.MAX_VALUE - current ? Long.MAX_VALUE : current + bytes);
        }
        if (pkg == null || pkg.isEmpty()) return 0;
        long total = todayBytesByPkg.computeIfAbsent(pkg, k -> new AtomicLong(0)).addAndGet(bytes);
        AppRule r = rules.get(pkg);
        if (r != null && r.dailyCapMB > 0) {
            long capBytes = (long) r.dailyCapMB * 1024L * 1024L;
            if (total >= capBytes && !Boolean.TRUE.equals(capAlertedByPkg.get(pkg + "_100"))) { capAlertedByPkg.put(pkg + "_100", true); return 100; }
            if (total >= (capBytes * 80L) / 100L && !Boolean.TRUE.equals(capAlertedByPkg.get(pkg + "_80"))) { capAlertedByPkg.put(pkg + "_80", true); return 80; }
        }
        return 0;
    }

    public double recordBackgroundBytes(String pkg, int bytes) {
        if (bytes <= 0 || pkg == null || pkg.isEmpty()) return 0.0;
        checkMidnightReset();
        long bgTotal = bgBytesByPkg.computeIfAbsent(pkg, k -> new AtomicLong(0)).addAndGet(bytes);
        if (!thiefAlertEnabled) return 0.0;
        long threshBytes = (long) Math.max(2, thiefThresholdMB) * 1024L * 1024L;
        if (bgTotal >= threshBytes) {
            long now = System.currentTimeMillis();
            Long lastAlert = thiefAlertedAtMs.get(pkg);
            if (lastAlert == null || (now - lastAlert) > 30 * 60_000L) {
                thiefAlertedAtMs.put(pkg, now);
                return bgTotal / (1024.0 * 1024.0);
            }
        }
        return 0.0;
    }

    public long getTodayBytes(String pkg) { checkMidnightReset(); AtomicLong a = todayBytesByPkg.get(pkg); return a != null ? a.get() : 0L; }
    public long getBackgroundBytes(String pkg) { checkMidnightReset(); AtomicLong a = bgBytesByPkg.get(pkg); return a != null ? a.get() : 0L; }
    public Map<String, Long> getTodayBytesSnapshot() {
        checkMidnightReset();
        Map<String, Long> out = new HashMap<>();
        for (Map.Entry<String, AtomicLong> e : todayBytesByPkg.entrySet()) {
            long v = e.getValue().get();
            if (v > 0) out.put(e.getKey(), v);
        }
        return out;
    }
    public Map<String, Long> getBgBytesSnapshot() {
        checkMidnightReset();
        Map<String, Long> out = new HashMap<>();
        for (Map.Entry<String, AtomicLong> e : bgBytesByPkg.entrySet()) {
            long v = e.getValue().get();
            if (v > 0) out.put(e.getKey(), v);
        }
        return out;
    }
    public long getTotalTodayBytes() { checkMidnightReset(); return totalTodayBytes.get(); }
    public void incBlockedAds() { checkMidnightReset(); blockedAdsCount.incrementAndGet(); }
    public long getBlockedAdsCount() { checkMidnightReset(); return blockedAdsCount.get(); }
    public void incBlockedOemAds() { checkMidnightReset(); blockedOemAdsCount.incrementAndGet(); blockedAdsCount.incrementAndGet(); }
    public long getBlockedOemAdsCount() { checkMidnightReset(); return blockedOemAdsCount.get(); }
    public void incBlockedQuic() { checkMidnightReset(); blockedQuicCount.incrementAndGet(); }
    public long getBlockedQuicCount() { checkMidnightReset(); return blockedQuicCount.get(); }
    public void incBlockedBg() { checkMidnightReset(); blockedBgCount.incrementAndGet(); }
    public long getBlockedBgCount() { checkMidnightReset(); return blockedBgCount.get(); }
    public void incDnsCacheHits() { checkMidnightReset(); dnsCacheHits.incrementAndGet(); }
    public long getDnsCacheHits() { checkMidnightReset(); return dnsCacheHits.get(); }
    public void incDohQueries() { checkMidnightReset(); dohQueriesCount.incrementAndGet(); }
    public long getDohQueriesCount() { checkMidnightReset(); return dohQueriesCount.get(); }

    public void updateLiveSpeed(String pkg, long kbps) { if (pkg != null) liveKBpsByPkg.put(pkg, Math.max(0L, kbps)); }
    public long getLiveKBps(String pkg) { Long v = liveKBpsByPkg.get(pkg); return v != null ? v : 0L; }
    public void setTotalLiveKBps(long kbps) { this.totalLiveKBps = Math.max(0L, kbps); }
    public long getTotalLiveKBps() { return totalLiveKBps; }

    public boolean isOverDailyCap(String pkg) {
        AppRule r = rules.get(pkg);
        if (r == null || r.dailyCapMB <= 0) return false;
        return getTodayBytes(pkg) >= (long) r.dailyCapMB * 1024L * 1024L;
    }
}
