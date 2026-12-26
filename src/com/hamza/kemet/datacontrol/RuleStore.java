package com.hamza.kemet.datacontrol;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.security.MessageDigest;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 3araby Data Saver v5.0 PRO — Persistent Thread-Safe Rule & Telemetry Store.
 * ALL advanced v5.0 features have explicit ON/OFF toggles and default to OFF so the user activates only what they need:
 *  - System/OEM Phone AdBlocker (Oppo/ColorOS, Samsung, Xiaomi, Realme + Mobile Ad Networks)
 *  - Encrypted DNS-over-HTTPS (DoH)
 *  - Live Firewall Connection Log (ring buffer with 1-tap domain block)
 *  - Gaming Ping Booster (auto-prioritizes foreground game & cuts background apps)
 *  - Emergency "Last 50 MB" Mode (WhatsApp text + Maps + Calls only)
 *  - Clear Voice/Video Call Priority Mode
 *  - Auto-Freeze Background Burst Guard
 *  - Optional Floating Speed Pill Overlay
 *  - Hotspot Cap Guard & Kids Safe Mode
 *  - Per-Wi-Fi SSID Auto Rules
 *  - 14-Day Usage History + EGP Money-Saved Calculator
 */
public final class RuleStore {
    public static final String MODE_UNLIMITED = "unlimited";
    public static final String MODE_THROTTLE = "throttle";
    public static final String MODE_VIDEO_180P = "video_180p";
    public static final String MODE_FOREGROUND_ONLY = "foreground_only";
    public static final String MODE_FROZEN = "frozen";
    public static final String MODE_BLOCK = "block";

    public static final String CAP_ACTION_THROTTLE_100 = "throttle100";
    public static final String CAP_ACTION_BLOCK = "block";
    public static final int VIDEO_180P_KBPS = 45;
    public static final int WA_BG_LITE_KBPS = 16;

    private static final String PREFS = "kemet_data_control_v2";
    private static final int MAX_CONN_LOGS = 120;

    public static final class AppRule {
        public String pkg;
        public String mode = MODE_UNLIMITED;
        public int limitKBps = 150;
        public int dailyCapMB = 0;
        public String onCapAction = CAP_ACTION_THROTTLE_100;
        public boolean exemptBgLock = false;

        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("pkg", pkg);
                j.put("mode", mode);
                j.put("limitKBps", MODE_VIDEO_180P.equals(mode) ? VIDEO_180P_KBPS : Math.max(16, limitKBps));
                j.put("dailyCapMB", Math.max(0, dailyCapMB));
                j.put("onCapAction", onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100);
                j.put("exemptBgLock", exemptBgLock);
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
            }
            return r;
        }

        public boolean isManaged() {
            return !MODE_UNLIMITED.equals(mode) || dailyCapMB > 0 || exemptBgLock;
        }
    }

    public static final class ConnectionLogEntry {
        public final long timeMs;
        public final String pkg;
        public final String target;
        public final int port;
        public final String proto;
        public final String action; // ALLOWED | THROTTLED | BLOCKED | AD_BLOCKED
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

    private final AtomicLong totalTodayBytes = new AtomicLong(0);
    private final AtomicLong blockedAdsCount = new AtomicLong(0);
    private final AtomicLong blockedOemAdsCount = new AtomicLong(0);
    private final AtomicLong blockedQuicCount = new AtomicLong(0);
    private final AtomicLong blockedBgCount = new AtomicLong(0);
    private final AtomicLong dnsCacheHits = new AtomicLong(0);
    private final AtomicLong dohQueriesCount = new AtomicLong(0);
    private volatile long totalLiveKBps = 0;
    private volatile String statsDate = todayKey();
    private volatile String lastKnownSsid = "";

    // Core controls
    public volatile boolean mobileDataOnly = false;
    public volatile boolean throttleOnWifi = true;
    public volatile boolean throttleOnMobile = true;
    public volatile boolean fullDeviceMode = true;
    public volatile boolean statusBarSpeedMeter = true;
    public volatile boolean batterySaverMode = true;
    public volatile boolean blockQuic = true;
    public volatile boolean blockAdsDns = false;        // Default OFF — user toggles on demand
    public volatile boolean systemOemAdBlock = false;   // Default OFF — Phone System/OEM AdBlocker (Oppo/Samsung/Xiaomi)
    public volatile boolean screenOffBlock = false;     // Default OFF — prevents unexpected screen-off lock unless user enables
    public volatile boolean strictBackgroundLock = false; // Default OFF — user enables when desired
    public volatile boolean waBgLiteMode = true;        // Keeps WhatsApp messages alive when Strict BG Lock is enabled
    public volatile int globalCustomSpeedKBps = 0;      // 0 = off; >0 = enforce exact speed on whole device
    public volatile boolean force180pSocial = false;
    public volatile boolean thiefAlertEnabled = false;
    public volatile int thiefThresholdMB = 10;
    public volatile boolean autoStartBoot = false;
    public volatile int defaultThrottleKBps = 100;
    public volatile String activeProfile = "custom";
    public volatile String dnsProvider = "cloudflare";  // cloudflare | adguard | family | google | quad9
    public volatile String themeId = "blue_light";      // 5+ themes, Bright Blue Light default

    // v3.0 optional toggles (ALL default OFF)
    public volatile boolean monthlyBudgetEnabled = false;
    public volatile int monthlyBudgetGB = 15;
    public volatile int monthlyCycleDays = 30;
    public volatile boolean scheduleEnabled = false;
    public volatile int scheduleStartHour = 0;
    public volatile int scheduleEndHour = 7;
    public volatile String pinHash = "";
    public volatile boolean blockAutoUpdatesMobile = false;

    // v5.0 PRO optional toggles (ALL default OFF per user request!)
    public volatile boolean dohEnabled = false;             // Encrypted DNS-over-HTTPS
    public volatile boolean liveFirewallLogEnabled = false; // Live Connection Firewall Log
    public volatile boolean gamingModeEnabled = false;      // Gaming Ping Booster
    public volatile boolean emergency50mbEnabled = false;   // Emergency "Last 50 MB" Mode
    public volatile boolean clearCallModeEnabled = false;   // Clear Voice/Video Call Priority
    public volatile boolean autoFreezeBurstEnabled = false; // Auto-Freeze Background Burst Guard
    public volatile int burstLimitMB = 3;
    public volatile boolean floatingPillEnabled = false;    // Optional Floating Speed Pill Overlay
    public volatile boolean hotspotGuardEnabled = false;    // Hotspot Cap Guard
    public volatile int hotspotCapKBps = 150;
    public volatile boolean kidsSafeModeEnabled = false;    // Kids Safe Mode (Family DNS + 180p + AdBlock)
    public volatile boolean perSsidEnabled = false;         // Per-Wi-Fi SSID Auto Rules
    public volatile int egpPerGb = 15;                      // Egyptian Pound per GB for Savings Calculator

    private final Set<String> customBlockedDomains = ConcurrentHashMap.newKeySet();

    private static final String[] SOCIAL_AND_VIDEO_NEEDLES = {
        "youtube", "tiktok", "musically", "kwai", "facebook", "katana", "orca",
        "instagram", "snapchat", "twitter", "threads", "pinterest", "reddit",
        "likee", "netflix", "shahid", "watchit", "viu", "dailymotion", "twitch",
        "chrome", "opera", "firefox", "brave", "ucbrowser", "sbrowser",
        "heytap.browser", "coloros.browser", "sec.android.app.sbrowser", "mi.globalbrowser",
        "duckduckgo", "emmx", "vivaldi", "msedge"
    };

    private static final String[] CHAT_ESSENTIAL_NEEDLES = {
        "whatsapp", "telegram", "viber", "signal", "messenger", "dialer", "telecom", "botim", "duo", "meet"
    };

    private static final String[] EMERGENCY_ALLOWED_NEEDLES = {
        "whatsapp", "maps", "waze", "dialer", "telecom", "phone", "contacts", "sms", "messaging", "kemet.datacontrol"
    };

    private static final String[] GAME_NEEDLES = {
        "pubg", "ig", "tencent.ig", "freefire", "dts.freefire", "codm", "activision.callofduty",
        "mobile.legends", "roblox", "efootball", "pesam", "fifa", "ea.gp", "brawlstars",
        "supercell", "clash", "genshin", "amongus", "subway", "minecraft", "fortnite",
        "valorant", "wildrift", "asphalt", "dreamleague", "ludo", "yalla"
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
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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

    public static boolean isChatPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : CHAT_ESSENTIAL_NEEDLES) if (low.contains(n)) return true;
        return false;
    }

    public static boolean isEmergencyAllowedPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : EMERGENCY_ALLOWED_NEEDLES) if (low.contains(n)) return true;
        return false;
    }

    public static boolean isGamePkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : GAME_NEEDLES) {
            if ("ig".equals(n)) continue;
            if (low.contains(n)) return true;
        }
        return low.equals("com.tencent.ig") || low.equals("com.pubg.krmobile") || low.equals("com.pubg.imobile");
    }

    public static boolean isAutoUpdatePkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : AUTO_UPDATE_NEEDLES) if (low.equals(n) || low.contains(n)) return true;
        return false;
    }

    /** Returns [primaryDns, secondaryDns] for the user's selected Multi-DNS engine. */
    public String[] getDnsServers() {
        if (kidsSafeModeEnabled) return new String[] { "1.1.1.3", "1.0.0.3" };
        String p = dnsProvider != null ? dnsProvider : "cloudflare";
        switch (p) {
            case "adguard": return new String[] { "94.140.14.14", "94.140.15.15" };
            case "family":  return new String[] { "1.1.1.3", "1.0.0.3" };
            case "google":  return new String[] { "8.8.8.8", "8.8.4.4" };
            case "quad9":   return new String[] { "9.9.9.9", "149.112.112.112" };
            default:        return new String[] { "1.1.1.1", "1.0.0.1" };
        }
    }

    /** Returns DoH (DNS-over-HTTPS) RFC 8484 endpoint matching selected provider. */
    public String getDohEndpointUrl() {
        if (kidsSafeModeEnabled) return "https://1.1.1.3/dns-query";
        String p = dnsProvider != null ? dnsProvider : "cloudflare";
        switch (p) {
            case "adguard": return "https://94.140.14.14/dns-query";
            case "family":  return "https://1.1.1.3/dns-query";
            case "google":  return "https://8.8.8.8/dns-query";
            case "quad9":   return "https://9.9.9.9/dns-query";
            default:        return "https://1.1.1.1/dns-query";
        }
    }

    public int getPrimaryDnsInt() {
        String ip = getDnsServers()[0];
        String[] p = ip.split("\\.");
        return ((Integer.parseInt(p[0]) & 0xFF) << 24)
             | ((Integer.parseInt(p[1]) & 0xFF) << 16)
             | ((Integer.parseInt(p[2]) & 0xFF) << 8)
             | (Integer.parseInt(p[3]) & 0xFF);
    }

    public static String hashPin(String pin) {
        if (pin == null || pin.trim().isEmpty()) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(("kemet_pin_salt:" + pin.trim()).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : dig) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(("kemet_pin_salt:" + pin.trim()).hashCode());
        }
    }

    public boolean hasPinLock() { return pinHash != null && !pinHash.isEmpty(); }
    public boolean verifyPin(String pin) { return !hasPinLock() || hashPin(pin).equals(pinHash); }

    public int getDailyBudgetAllowanceMB() {
        if (!monthlyBudgetEnabled || monthlyBudgetGB <= 0) return 0;
        int days = Math.max(1, monthlyCycleDays);
        return Math.max(50, (monthlyBudgetGB * 1024) / days);
    }

    public boolean isOverDailyGlobalBudget() {
        int allowMB = getDailyBudgetAllowanceMB();
        if (allowMB <= 0) return false;
        return getTotalTodayBytes() >= (long) allowMB * 1024L * 1024L;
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

    public Map<String, String> getSsidRulesSnapshot() {
        return new HashMap<>(ssidRules);
    }

    public void recordConnectionEvent(String pkg, String target, int port, String proto, String action, int limitKBps) {
        if (!liveFirewallLogEnabled) return;
        synchronized (connLogs) {
            if (connLogs.size() >= MAX_CONN_LOGS) connLogs.removeLast();
            connLogs.addFirst(new ConnectionLogEntry(System.currentTimeMillis(), pkg, target, port, proto, action, limitKBps));
        }
    }

    public List<ConnectionLogEntry> getConnectionLogsSnapshot() {
        synchronized (connLogs) {
            return new ArrayList<>(connLogs);
        }
    }

    public void clearConnectionLogs() {
        synchronized (connLogs) {
            connLogs.clear();
        }
    }

    /** Tracks rolling 60-second background bytes; returns true if burst limit exceeded and should auto-freeze! */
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
        synchronized (dailyHistoryBytes) {
            out.putAll(dailyHistoryBytes);
        }
        out.put(todayKey(), totalTodayBytes.get());
        return out;
    }

    private synchronized void load() {
        boolean migratedV5 = sp.getBoolean("migrated_v50", false);
        if (!migratedV5) {
            // v5.0 migration: ALL optional/advanced features start cleanly OFF so user activates only what they need!
            mobileDataOnly = false;
            throttleOnWifi = true;
            throttleOnMobile = true;
            fullDeviceMode = true;
            statusBarSpeedMeter = true;
            batterySaverMode = true;
            blockQuic = true;

            strictBackgroundLock = false;
            screenOffBlock = false;
            waBgLiteMode = true;
            blockAdsDns = false;
            systemOemAdBlock = false;
            force180pSocial = false;
            thiefAlertEnabled = false;
            blockAutoUpdatesMobile = false;
            monthlyBudgetEnabled = false;
            scheduleEnabled = false;
            autoStartBoot = false;

            dohEnabled = false;
            liveFirewallLogEnabled = false;
            gamingModeEnabled = false;
            emergency50mbEnabled = false;
            clearCallModeEnabled = false;
            autoFreezeBurstEnabled = false;
            floatingPillEnabled = false;
            hotspotGuardEnabled = false;
            kidsSafeModeEnabled = false;
            perSsidEnabled = false;

            themeId = sp.getString("themeId", "blue_light");
            dnsProvider = sp.getString("dnsProvider", "cloudflare");
            sp.edit()
                .putBoolean("migrated_v50", true)
                .putBoolean("migrated_v40", true)
                .apply();
            saveSettings();
        } else {
            mobileDataOnly = sp.getBoolean("mobileDataOnly", false);
            throttleOnWifi = sp.getBoolean("throttleOnWifi", true);
            throttleOnMobile = sp.getBoolean("throttleOnMobile", true);
            fullDeviceMode = sp.getBoolean("fullDeviceMode", true);
            statusBarSpeedMeter = sp.getBoolean("statusBarSpeedMeter", true);
            batterySaverMode = sp.getBoolean("batterySaverMode", true);
            blockQuic = sp.getBoolean("blockQuic", true);

            strictBackgroundLock = sp.getBoolean("strictBackgroundLock", false);
            screenOffBlock = sp.getBoolean("screenOffBlock", false);
            waBgLiteMode = sp.getBoolean("waBgLiteMode", true);
            blockAdsDns = sp.getBoolean("blockAdsDns", false);
            systemOemAdBlock = sp.getBoolean("systemOemAdBlock", false);
            force180pSocial = sp.getBoolean("force180pSocial", false);
            thiefAlertEnabled = sp.getBoolean("thiefAlertEnabled", false);
            blockAutoUpdatesMobile = sp.getBoolean("blockAutoUpdatesMobile", false);
            monthlyBudgetEnabled = sp.getBoolean("monthlyBudgetEnabled", false);
            scheduleEnabled = sp.getBoolean("scheduleEnabled", false);
            autoStartBoot = sp.getBoolean("autoStartBoot", false);

            dohEnabled = sp.getBoolean("dohEnabled", false);
            liveFirewallLogEnabled = sp.getBoolean("liveFirewallLogEnabled", false);
            gamingModeEnabled = sp.getBoolean("gamingModeEnabled", false);
            emergency50mbEnabled = sp.getBoolean("emergency50mbEnabled", false);
            clearCallModeEnabled = sp.getBoolean("clearCallModeEnabled", false);
            autoFreezeBurstEnabled = sp.getBoolean("autoFreezeBurstEnabled", false);
            floatingPillEnabled = sp.getBoolean("floatingPillEnabled", false);
            hotspotGuardEnabled = sp.getBoolean("hotspotGuardEnabled", false);
            kidsSafeModeEnabled = sp.getBoolean("kidsSafeModeEnabled", false);
            perSsidEnabled = sp.getBoolean("perSsidEnabled", false);

            themeId = sp.getString("themeId", "blue_light");
            dnsProvider = sp.getString("dnsProvider", "cloudflare");
        }

        globalCustomSpeedKBps = Math.max(0, sp.getInt("globalCustomSpeedKBps", 0));
        thiefThresholdMB = Math.max(2, sp.getInt("thiefThresholdMB", 10));
        burstLimitMB = Math.max(1, sp.getInt("burstLimitMB", 3));
        hotspotCapKBps = Math.max(32, sp.getInt("hotspotCapKBps", 150));
        egpPerGb = Math.max(1, sp.getInt("egpPerGb", 15));
        defaultThrottleKBps = Math.max(100, sp.getInt("defaultThrottleKBps", 100));
        activeProfile = sp.getString("activeProfile", "custom");
        monthlyBudgetGB = Math.max(1, sp.getInt("monthlyBudgetGB", 15));
        monthlyCycleDays = Math.max(1, sp.getInt("monthlyCycleDays", 30));
        scheduleStartHour = sp.getInt("scheduleStartHour", 0);
        scheduleEndHour = sp.getInt("scheduleEndHour", 7);
        pinHash = sp.getString("pinHash", "");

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

    public synchronized void saveSettings() {
        mobileDataOnly = !throttleOnWifi;
        JSONArray da = new JSONArray();
        for (String d : customBlockedDomains) da.put(d);
        JSONObject sj = new JSONObject();
        for (Map.Entry<String, String> e : ssidRules.entrySet()) {
            try { sj.put(e.getKey(), e.getValue()); } catch (Exception ignored) {}
        }
        sp.edit()
            .putBoolean("mobileDataOnly", mobileDataOnly)
            .putBoolean("throttleOnWifi", throttleOnWifi)
            .putBoolean("throttleOnMobile", throttleOnMobile)
            .putBoolean("screenOffBlock", screenOffBlock)
            .putBoolean("strictBackgroundLock", strictBackgroundLock)
            .putBoolean("waBgLiteMode", waBgLiteMode)
            .putInt("globalCustomSpeedKBps", Math.max(0, globalCustomSpeedKBps))
            .putBoolean("force180pSocial", force180pSocial)
            .putBoolean("fullDeviceMode", fullDeviceMode)
            .putBoolean("statusBarSpeedMeter", statusBarSpeedMeter)
            .putBoolean("batterySaverMode", batterySaverMode)
            .putBoolean("thiefAlertEnabled", thiefAlertEnabled)
            .putInt("thiefThresholdMB", Math.max(2, thiefThresholdMB))
            .putBoolean("blockQuic", blockQuic)
            .putBoolean("blockAdsDns", blockAdsDns)
            .putBoolean("systemOemAdBlock", systemOemAdBlock)
            .putBoolean("autoStartBoot", autoStartBoot)
            .putInt("defaultThrottleKBps", Math.max(100, defaultThrottleKBps))
            .putString("activeProfile", activeProfile != null ? activeProfile : "custom")
            .putString("dnsProvider", dnsProvider != null ? dnsProvider : "cloudflare")
            .putString("themeId", themeId != null ? themeId : "blue_light")
            .putBoolean("monthlyBudgetEnabled", monthlyBudgetEnabled)
            .putInt("monthlyBudgetGB", Math.max(1, monthlyBudgetGB))
            .putInt("monthlyCycleDays", Math.max(1, monthlyCycleDays))
            .putBoolean("scheduleEnabled", scheduleEnabled)
            .putInt("scheduleStartHour", Math.max(0, Math.min(23, scheduleStartHour)))
            .putInt("scheduleEndHour", Math.max(0, Math.min(23, scheduleEndHour)))
            .putString("pinHash", pinHash != null ? pinHash : "")
            .putBoolean("blockAutoUpdatesMobile", blockAutoUpdatesMobile)
            .putBoolean("dohEnabled", dohEnabled)
            .putBoolean("liveFirewallLogEnabled", liveFirewallLogEnabled)
            .putBoolean("gamingModeEnabled", gamingModeEnabled)
            .putBoolean("emergency50mbEnabled", emergency50mbEnabled)
            .putBoolean("clearCallModeEnabled", clearCallModeEnabled)
            .putBoolean("autoFreezeBurstEnabled", autoFreezeBurstEnabled)
            .putInt("burstLimitMB", Math.max(1, burstLimitMB))
            .putBoolean("floatingPillEnabled", floatingPillEnabled)
            .putBoolean("hotspotGuardEnabled", hotspotGuardEnabled)
            .putInt("hotspotCapKBps", Math.max(32, hotspotCapKBps))
            .putBoolean("kidsSafeModeEnabled", kidsSafeModeEnabled)
            .putBoolean("perSsidEnabled", perSsidEnabled)
            .putInt("egpPerGb", Math.max(1, egpPerGb))
            .putString("custom_domains_json", da.toString())
            .putString("ssid_rules_json", sj.toString())
            .apply();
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
            .putLong("blocked_ads", blockedAdsCount.get())
            .putLong("blocked_oem_ads", blockedOemAdsCount.get())
            .putLong("blocked_quic", blockedQuicCount.get())
            .putLong("blocked_bg", blockedBgCount.get())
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

    public synchronized String exportConfigJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("app", "kemet-data-control");
            root.put("version", 5);
            JSONObject g = new JSONObject();
            g.put("throttleOnWifi", throttleOnWifi);
            g.put("throttleOnMobile", throttleOnMobile);
            g.put("screenOffBlock", screenOffBlock);
            g.put("strictBackgroundLock", strictBackgroundLock);
            g.put("waBgLiteMode", waBgLiteMode);
            g.put("globalCustomSpeedKBps", globalCustomSpeedKBps);
            g.put("force180pSocial", force180pSocial);
            g.put("fullDeviceMode", fullDeviceMode);
            g.put("statusBarSpeedMeter", statusBarSpeedMeter);
            g.put("batterySaverMode", batterySaverMode);
            g.put("thiefAlertEnabled", thiefAlertEnabled);
            g.put("thiefThresholdMB", thiefThresholdMB);
            g.put("blockQuic", blockQuic);
            g.put("blockAdsDns", blockAdsDns);
            g.put("systemOemAdBlock", systemOemAdBlock);
            g.put("autoStartBoot", autoStartBoot);
            g.put("defaultThrottleKBps", defaultThrottleKBps);
            g.put("activeProfile", activeProfile);
            g.put("dnsProvider", dnsProvider);
            g.put("themeId", themeId);
            g.put("monthlyBudgetEnabled", monthlyBudgetEnabled);
            g.put("monthlyBudgetGB", monthlyBudgetGB);
            g.put("monthlyCycleDays", monthlyCycleDays);
            g.put("scheduleEnabled", scheduleEnabled);
            g.put("scheduleStartHour", scheduleStartHour);
            g.put("scheduleEndHour", scheduleEndHour);
            g.put("blockAutoUpdatesMobile", blockAutoUpdatesMobile);
            g.put("dohEnabled", dohEnabled);
            g.put("liveFirewallLogEnabled", liveFirewallLogEnabled);
            g.put("gamingModeEnabled", gamingModeEnabled);
            g.put("emergency50mbEnabled", emergency50mbEnabled);
            g.put("clearCallModeEnabled", clearCallModeEnabled);
            g.put("autoFreezeBurstEnabled", autoFreezeBurstEnabled);
            g.put("burstLimitMB", burstLimitMB);
            g.put("floatingPillEnabled", floatingPillEnabled);
            g.put("hotspotGuardEnabled", hotspotGuardEnabled);
            g.put("hotspotCapKBps", hotspotCapKBps);
            g.put("kidsSafeModeEnabled", kidsSafeModeEnabled);
            g.put("perSsidEnabled", perSsidEnabled);
            g.put("egpPerGb", egpPerGb);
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
            if (!"kemet-data-control".equals(root.optString("app"))) return -1;
            JSONObject g = root.optJSONObject("settings");
            if (g != null) {
                throttleOnWifi = g.optBoolean("throttleOnWifi", throttleOnWifi);
                throttleOnMobile = g.optBoolean("throttleOnMobile", throttleOnMobile);
                screenOffBlock = g.optBoolean("screenOffBlock", screenOffBlock);
                strictBackgroundLock = g.optBoolean("strictBackgroundLock", strictBackgroundLock);
                waBgLiteMode = g.optBoolean("waBgLiteMode", waBgLiteMode);
                globalCustomSpeedKBps = Math.max(0, g.optInt("globalCustomSpeedKBps", globalCustomSpeedKBps));
                force180pSocial = g.optBoolean("force180pSocial", force180pSocial);
                fullDeviceMode = g.optBoolean("fullDeviceMode", fullDeviceMode);
                statusBarSpeedMeter = g.optBoolean("statusBarSpeedMeter", statusBarSpeedMeter);
                batterySaverMode = g.optBoolean("batterySaverMode", batterySaverMode);
                thiefAlertEnabled = g.optBoolean("thiefAlertEnabled", thiefAlertEnabled);
                thiefThresholdMB = Math.max(2, g.optInt("thiefThresholdMB", thiefThresholdMB));
                blockQuic = g.optBoolean("blockQuic", blockQuic);
                blockAdsDns = g.optBoolean("blockAdsDns", blockAdsDns);
                systemOemAdBlock = g.optBoolean("systemOemAdBlock", systemOemAdBlock);
                autoStartBoot = g.optBoolean("autoStartBoot", autoStartBoot);
                defaultThrottleKBps = Math.max(100, g.optInt("defaultThrottleKBps", defaultThrottleKBps));
                activeProfile = g.optString("activeProfile", activeProfile);
                dnsProvider = g.optString("dnsProvider", dnsProvider);
                themeId = g.optString("themeId", themeId);
                monthlyBudgetEnabled = g.optBoolean("monthlyBudgetEnabled", monthlyBudgetEnabled);
                monthlyBudgetGB = Math.max(1, g.optInt("monthlyBudgetGB", monthlyBudgetGB));
                monthlyCycleDays = Math.max(1, g.optInt("monthlyCycleDays", monthlyCycleDays));
                scheduleEnabled = g.optBoolean("scheduleEnabled", scheduleEnabled);
                scheduleStartHour = g.optInt("scheduleStartHour", scheduleStartHour);
                scheduleEndHour = g.optInt("scheduleEndHour", scheduleEndHour);
                blockAutoUpdatesMobile = g.optBoolean("blockAutoUpdatesMobile", blockAutoUpdatesMobile);
                dohEnabled = g.optBoolean("dohEnabled", dohEnabled);
                liveFirewallLogEnabled = g.optBoolean("liveFirewallLogEnabled", liveFirewallLogEnabled);
                gamingModeEnabled = g.optBoolean("gamingModeEnabled", gamingModeEnabled);
                emergency50mbEnabled = g.optBoolean("emergency50mbEnabled", emergency50mbEnabled);
                clearCallModeEnabled = g.optBoolean("clearCallModeEnabled", clearCallModeEnabled);
                autoFreezeBurstEnabled = g.optBoolean("autoFreezeBurstEnabled", autoFreezeBurstEnabled);
                burstLimitMB = Math.max(1, g.optInt("burstLimitMB", burstLimitMB));
                floatingPillEnabled = g.optBoolean("floatingPillEnabled", floatingPillEnabled);
                hotspotGuardEnabled = g.optBoolean("hotspotGuardEnabled", hotspotGuardEnabled);
                hotspotCapKBps = Math.max(32, g.optInt("hotspotCapKBps", hotspotCapKBps));
                kidsSafeModeEnabled = g.optBoolean("kidsSafeModeEnabled", kidsSafeModeEnabled);
                perSsidEnabled = g.optBoolean("perSsidEnabled", perSsidEnabled);
                egpPerGb = Math.max(1, g.optInt("egpPerGb", egpPerGb));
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

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction, boolean exemptBgLock) {
        if (pkg == null || pkg.isEmpty()) return;
        AppRule r = new AppRule();
        r.pkg = pkg;
        r.mode = mode != null ? mode : MODE_UNLIMITED;
        r.limitKBps = MODE_VIDEO_180P.equals(r.mode) ? VIDEO_180P_KBPS : Math.max(16, limitKBps);
        r.dailyCapMB = Math.max(0, dailyCapMB);
        r.onCapAction = onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100;
        r.exemptBgLock = exemptBgLock;
        if (r.isManaged()) rules.put(pkg, r);
        else rules.remove(pkg);
        saveRules();
    }

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction) {
        AppRule prev = rules.get(pkg);
        setRule(pkg, mode, limitKBps, dailyCapMB, onCapAction, prev != null && prev.exemptBgLock);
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
        if (!thiefAlertEnabled || bytes <= 0 || pkg == null || pkg.isEmpty()) return 0.0;
        checkMidnightReset();
        long bgTotal = bgBytesByPkg.computeIfAbsent(pkg, k -> new AtomicLong(0)).addAndGet(bytes);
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

    public int applyProfile(String profileId, Set<String> installedPkgs) {
        int count = 0;
        activeProfile = profileId;

        if ("clear_all".equals(profileId)) {
            rules.clear();
            strictBackgroundLock = false;
            screenOffBlock = false;
            force180pSocial = false;
            emergency50mbEnabled = false;
            kidsSafeModeEnabled = false;
            gamingModeEnabled = false;
            globalCustomSpeedKBps = 0;
            activeProfile = "custom";
            saveSettings(); saveRules(); return 0;
        }
        if ("work".equals(profileId)) {
            throttleOnWifi = false; throttleOnMobile = true; strictBackgroundLock = true; waBgLiteMode = true;
            screenOffBlock = true; force180pSocial = false; fullDeviceMode = true; blockAdsDns = true; blockQuic = true;
            globalCustomSpeedKBps = 0; defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) { setRule(pkg, MODE_THROTTLE, 100, 150, CAP_ACTION_THROTTLE_100, false); count++; }
            }
            saveSettings(); return count;
        }
        if ("kids".equals(profileId)) {
            throttleOnWifi = true; throttleOnMobile = true; strictBackgroundLock = true; waBgLiteMode = false;
            kidsSafeModeEnabled = true; force180pSocial = true; fullDeviceMode = true; blockAdsDns = true; systemOemAdBlock = true; blockQuic = true;
            dnsProvider = "family"; globalCustomSpeedKBps = 0; defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) { setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 150, CAP_ACTION_THROTTLE_100, false); count++; }
            }
            saveSettings(); return count;
        }
        if ("travel".equals(profileId) || "end_of_month".equals(profileId)) {
            throttleOnWifi = true; throttleOnMobile = true; strictBackgroundLock = true; waBgLiteMode = true;
            force180pSocial = true; fullDeviceMode = true; blockAdsDns = true; blockQuic = true;
            globalCustomSpeedKBps = 0; defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) { setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 100, CAP_ACTION_THROTTLE_100, false); count++; }
            }
            saveSettings(); return count;
        }
        if ("home".equals(profileId)) {
            throttleOnWifi = false; throttleOnMobile = true; strictBackgroundLock = false; screenOffBlock = false;
            force180pSocial = false; emergency50mbEnabled = false; globalCustomSpeedKBps = 0; fullDeviceMode = true; blockQuic = false;
            rules.clear(); saveSettings(); saveRules(); return installedPkgs.size();
        }
        if ("video_180p_all".equals(profileId)) {
            throttleOnWifi = true; throttleOnMobile = true; force180pSocial = true; blockQuic = true;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) { setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 0, CAP_ACTION_THROTTLE_100, false); count++; }
            }
            saveSettings(); return count;
        }
        return count;
    }
}
