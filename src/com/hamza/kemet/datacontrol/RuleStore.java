package com.hamza.kemet.datacontrol;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 3araby Data Saver v4.0 — Persistent thread-safe rule store:
 * - Global Custom Device Speed (user types any KB/s and applies to entire device in 1 tap!)
 * - Strict Foreground-Only Background Cut-Off + WhatsApp Background Messages-Only Lite (16 KB/s)
 * - Multi-DNS Fast Browsing Selector (Cloudflare, AdGuard, Family, Google, Quad9)
 * - 5 App Themes (Bright Blue Light default + Royal Dark + Emerald Light + AMOLED Black + Cyber Violet)
 * - Battery-Saver Engine Mode + Google Play Services background guard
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

    private static volatile RuleStore instance;

    private final SharedPreferences sp;
    private final ConcurrentHashMap<String, AppRule> rules = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> todayBytesByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> bgBytesByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> liveKBpsByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> capAlertedByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> thiefAlertedAtMs = new ConcurrentHashMap<>();
    private final AtomicLong totalTodayBytes = new AtomicLong(0);
    private final AtomicLong blockedAdsCount = new AtomicLong(0);
    private final AtomicLong blockedQuicCount = new AtomicLong(0);
    private final AtomicLong blockedBgCount = new AtomicLong(0);
    private final AtomicLong dnsCacheHits = new AtomicLong(0);
    private volatile long totalLiveKBps = 0;
    private volatile String statsDate = todayKey();

    // Global preferences (v4.0)
    public volatile boolean mobileDataOnly = false;
    public volatile boolean throttleOnWifi = true;
    public volatile boolean throttleOnMobile = true;
    public volatile boolean screenOffBlock = true;
    public volatile boolean strictBackgroundLock = true;  // ON by default: only foreground app gets internet!
    public volatile boolean waBgLiteMode = true;          // WhatsApp gets 16 KB/s messages-only in background!
    public volatile int globalCustomSpeedKBps = 0;        // 0 = off; >0 = enforce this exact speed across whole device!
    public volatile boolean force180pSocial = false;
    public volatile boolean fullDeviceMode = true;
    public volatile boolean statusBarSpeedMeter = true;
    public volatile boolean batterySaverMode = true;
    public volatile boolean thiefAlertEnabled = true;
    public volatile int thiefThresholdMB = 10;
    public volatile boolean blockQuic = true;
    public volatile boolean blockAdsDns = true;
    public volatile boolean autoStartBoot = false;
    public volatile int defaultThrottleKBps = 100;
    public volatile String activeProfile = "custom";
    public volatile String dnsProvider = "cloudflare";    // cloudflare | adguard | family | google | quad9
    public volatile String themeId = "blue_light";        // blue_light | royal_dark | emerald_light | amoled_black | violet_dark

    // v3.0 features preserved
    public volatile boolean monthlyBudgetEnabled = false;
    public volatile int monthlyBudgetGB = 15;
    public volatile int monthlyCycleDays = 30;
    public volatile boolean scheduleEnabled = false;
    public volatile int scheduleStartHour = 0;
    public volatile int scheduleEndHour = 7;
    public volatile String pinHash = "";
    public volatile boolean blockAutoUpdatesMobile = true;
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
        "whatsapp", "telegram", "viber", "signal", "messenger", "dialer", "telecom"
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

    public static boolean isAutoUpdatePkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : AUTO_UPDATE_NEEDLES) if (low.equals(n) || low.contains(n)) return true;
        return false;
    }

    /** Returns [primaryDns, secondaryDns] for the user's selected Multi-DNS engine. */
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

    private synchronized void checkMidnightReset() {
        String today = todayKey();
        if (!today.equals(statsDate)) {
            statsDate = today;
            todayBytesByPkg.clear();
            bgBytesByPkg.clear();
            capAlertedByPkg.clear();
            thiefAlertedAtMs.clear();
            totalTodayBytes.set(0);
            blockedAdsCount.set(0);
            blockedQuicCount.set(0);
            blockedBgCount.set(0);
            dnsCacheHits.set(0);
            saveStats();
        }
    }

    private synchronized void load() {
        boolean migratedV4 = sp.getBoolean("migrated_v40", false);
        if (!migratedV4) {
            mobileDataOnly = false;
            throttleOnWifi = true;
            throttleOnMobile = true;
            strictBackgroundLock = true;
            waBgLiteMode = true;
            fullDeviceMode = true;
            batterySaverMode = true;
            themeId = "blue_light";
            sp.edit()
                .putBoolean("mobileDataOnly", false)
                .putBoolean("throttleOnWifi", true)
                .putBoolean("throttleOnMobile", true)
                .putBoolean("strictBackgroundLock", true)
                .putBoolean("waBgLiteMode", true)
                .putBoolean("fullDeviceMode", true)
                .putBoolean("batterySaverMode", true)
                .putString("themeId", "blue_light")
                .putBoolean("migrated_v40", true)
                .apply();
        } else {
            mobileDataOnly = sp.getBoolean("mobileDataOnly", false);
            throttleOnWifi = sp.getBoolean("throttleOnWifi", !mobileDataOnly);
            throttleOnMobile = sp.getBoolean("throttleOnMobile", true);
            strictBackgroundLock = sp.getBoolean("strictBackgroundLock", true);
            waBgLiteMode = sp.getBoolean("waBgLiteMode", true);
            fullDeviceMode = sp.getBoolean("fullDeviceMode", true);
            batterySaverMode = sp.getBoolean("batterySaverMode", true);
            themeId = sp.getString("themeId", "blue_light");
        }
        screenOffBlock = sp.getBoolean("screenOffBlock", true);
        globalCustomSpeedKBps = Math.max(0, sp.getInt("globalCustomSpeedKBps", 0));
        force180pSocial = sp.getBoolean("force180pSocial", false);
        statusBarSpeedMeter = sp.getBoolean("statusBarSpeedMeter", true);
        thiefAlertEnabled = sp.getBoolean("thiefAlertEnabled", true);
        thiefThresholdMB = Math.max(2, sp.getInt("thiefThresholdMB", 10));
        blockQuic = sp.getBoolean("blockQuic", true);
        blockAdsDns = sp.getBoolean("blockAdsDns", true);
        autoStartBoot = sp.getBoolean("autoStartBoot", false);
        defaultThrottleKBps = Math.max(100, sp.getInt("defaultThrottleKBps", 100));
        activeProfile = sp.getString("activeProfile", "custom");
        dnsProvider = sp.getString("dnsProvider", "cloudflare");

        monthlyBudgetEnabled = sp.getBoolean("monthlyBudgetEnabled", false);
        monthlyBudgetGB = Math.max(1, sp.getInt("monthlyBudgetGB", 15));
        monthlyCycleDays = Math.max(1, sp.getInt("monthlyCycleDays", 30));
        scheduleEnabled = sp.getBoolean("scheduleEnabled", false);
        scheduleStartHour = sp.getInt("scheduleStartHour", 0);
        scheduleEndHour = sp.getInt("scheduleEndHour", 7);
        pinHash = sp.getString("pinHash", "");
        blockAutoUpdatesMobile = sp.getBoolean("blockAutoUpdatesMobile", true);

        customBlockedDomains.clear();
        try {
            JSONArray da = new JSONArray(sp.getString("custom_domains_json", "[]"));
            for (int i = 0; i < da.length(); i++) {
                String d = AdBlockList.normalizeDomain(da.optString(i, ""));
                if (!d.isEmpty()) customBlockedDomains.add(d);
            }
        } catch (Exception ignored) {}
        AdBlockList.setCustomDomains(customBlockedDomains);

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
            .putString("custom_domains_json", da.toString())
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
        sp.edit()
            .putString("stats_date", statsDate)
            .putLong("total_today_bytes", totalTodayBytes.get())
            .putLong("blocked_ads", blockedAdsCount.get())
            .putLong("blocked_quic", blockedQuicCount.get())
            .putLong("blocked_bg", blockedBgCount.get())
            .putString("stats_pkg_json", sj.toString())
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
            root.put("version", 4);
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
            root.put("settings", g);

            JSONArray da = new JSONArray();
            for (String d : customBlockedDomains) da.put(d);
            root.put("customDomains", da);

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
    public void incBlockedQuic() { checkMidnightReset(); blockedQuicCount.incrementAndGet(); }
    public long getBlockedQuicCount() { checkMidnightReset(); return blockedQuicCount.get(); }
    public void incBlockedBg() { checkMidnightReset(); blockedBgCount.incrementAndGet(); }
    public long getBlockedBgCount() { checkMidnightReset(); return blockedBgCount.get(); }
    public void incDnsCacheHits() { checkMidnightReset(); dnsCacheHits.incrementAndGet(); }
    public long getDnsCacheHits() { checkMidnightReset(); return dnsCacheHits.get(); }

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
            force180pSocial = false;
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
            screenOffBlock = true; force180pSocial = true; fullDeviceMode = true; blockAdsDns = true; blockQuic = true;
            dnsProvider = "family"; globalCustomSpeedKBps = 0; defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) { setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 150, CAP_ACTION_THROTTLE_100, false); count++; }
            }
            saveSettings(); return count;
        }
        if ("travel".equals(profileId) || "end_of_month".equals(profileId)) {
            throttleOnWifi = true; throttleOnMobile = true; strictBackgroundLock = true; waBgLiteMode = true;
            screenOffBlock = true; force180pSocial = true; fullDeviceMode = true; blockAdsDns = true; blockQuic = true;
            globalCustomSpeedKBps = 0; defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) { setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 100, CAP_ACTION_THROTTLE_100, false); count++; }
            }
            saveSettings(); return count;
        }
        if ("home".equals(profileId)) {
            throttleOnWifi = false; throttleOnMobile = true; strictBackgroundLock = false; screenOffBlock = false;
            force180pSocial = false; globalCustomSpeedKBps = 0; fullDeviceMode = true; blockAdsDns = true; blockQuic = false;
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
