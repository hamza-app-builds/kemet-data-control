package com.hamza.kemet.datacontrol;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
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
 * Persistent thread-safe rule store, profiles, background-thief detector & quotas (v2.0).
 * Per-app modes:
 *   unlimited       -> full speed
 *   throttle        -> capped KB/s (>=100 KB/s normal, or 45 KB/s when video180p mode)
 *   video_180p      -> forces lowest ~144p-180p video ABR bitrate (45 KB/s) + drops QUIC
 *   foreground_only -> full speed (or limit) only while on-screen; blocked in background
 *   frozen          -> deep network freeze until manually unfrozen by user (works on user & system apps)
 *   block           -> temporary data block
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

    public static final int VIDEO_180P_KBPS = 45; // ~360 kbps -> forces 144p/180p/240p lowest ABR stream!

    private static final String PREFS = "kemet_data_control_v2";

    public static final class AppRule {
        public String pkg;
        public String mode = MODE_UNLIMITED;
        public int limitKBps = 150;
        public int dailyCapMB = 0;
        public String onCapAction = CAP_ACTION_THROTTLE_100;
        public boolean exemptBgLock = false; // whitelist from strict background lock (e.g. WhatsApp)

        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("pkg", pkg);
                j.put("mode", mode);
                j.put("limitKBps", MODE_VIDEO_180P.equals(mode) ? VIDEO_180P_KBPS : Math.max(100, limitKBps));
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
                r.limitKBps = MODE_VIDEO_180P.equals(r.mode) ? VIDEO_180P_KBPS : Math.max(100, lim);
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
    private volatile long totalLiveKBps = 0;
    private volatile String statsDate = todayKey();

    // Global preferences (v2.0)
    public volatile boolean mobileDataOnly = true;
    public volatile boolean screenOffBlock = true;
    public volatile boolean strictBackgroundLock = false; // NEW: strict block of ALL non-foreground apps
    public volatile boolean force180pSocial = false;      // NEW: force <=180p (45 KB/s) on social & browsers
    public volatile boolean fullDeviceMode = false;       // NEW: route & protect ALL apps on device
    public volatile boolean statusBarSpeedMeter = true;   // NEW: live KB/s digit icon in top status bar
    public volatile boolean thiefAlertEnabled = true;     // NEW (#3): alert when background app steals data
    public volatile int thiefThresholdMB = 10;            // alert threshold in MB
    public volatile boolean blockQuic = true;
    public volatile boolean blockAdsDns = true;
    public volatile boolean autoStartBoot = false;
    public volatile int defaultThrottleKBps = 100;
    public volatile String activeProfile = "custom";      // work | kids | travel | home | custom

    private static final String[] SOCIAL_AND_VIDEO_NEEDLES = {
        "youtube", "tiktok", "musically", "kwai", "facebook", "katana", "orca",
        "instagram", "snapchat", "twitter", "threads", "pinterest", "reddit",
        "likee", "netflix", "shahid", "watchit", "viu", "dailymotion", "twitch",
        "chrome", "opera", "firefox", "brave", "ucbrowser", "sbrowser",
        "heytap.browser", "coloros.browser", "sec.android.app.sbrowser", "mi.globalbrowser",
        "duckduckgo", "emmx", "vivaldi"
    };

    private static final String[] CHAT_ESSENTIAL_NEEDLES = {
        "whatsapp", "telegram", "viber", "signal", "messenger", "dialer", "telecom"
    };

    private RuleStore(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    public static RuleStore get(Context ctx) {
        if (instance == null) {
            synchronized (RuleStore.class) {
                if (instance == null) {
                    instance = new RuleStore(ctx);
                }
            }
        }
        return instance;
    }

    public static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    public static boolean isSocialOrBrowserPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : SOCIAL_AND_VIDEO_NEEDLES) {
            if (low.contains(n)) return true;
        }
        return false;
    }

    public static boolean isChatPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        for (String n : CHAT_ESSENTIAL_NEEDLES) {
            if (low.contains(n)) return true;
        }
        return false;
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
            saveStats();
        }
    }

    private synchronized void load() {
        mobileDataOnly = sp.getBoolean("mobileDataOnly", true);
        screenOffBlock = sp.getBoolean("screenOffBlock", true);
        strictBackgroundLock = sp.getBoolean("strictBackgroundLock", false);
        force180pSocial = sp.getBoolean("force180pSocial", false);
        fullDeviceMode = sp.getBoolean("fullDeviceMode", false);
        statusBarSpeedMeter = sp.getBoolean("statusBarSpeedMeter", true);
        thiefAlertEnabled = sp.getBoolean("thiefAlertEnabled", true);
        thiefThresholdMB = Math.max(2, sp.getInt("thiefThresholdMB", 10));
        blockQuic = sp.getBoolean("blockQuic", true);
        blockAdsDns = sp.getBoolean("blockAdsDns", true);
        autoStartBoot = sp.getBoolean("autoStartBoot", false);
        defaultThrottleKBps = Math.max(100, sp.getInt("defaultThrottleKBps", 100));
        activeProfile = sp.getString("activeProfile", "custom");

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
        sp.edit()
            .putBoolean("mobileDataOnly", mobileDataOnly)
            .putBoolean("screenOffBlock", screenOffBlock)
            .putBoolean("strictBackgroundLock", strictBackgroundLock)
            .putBoolean("force180pSocial", force180pSocial)
            .putBoolean("fullDeviceMode", fullDeviceMode)
            .putBoolean("statusBarSpeedMeter", statusBarSpeedMeter)
            .putBoolean("thiefAlertEnabled", thiefAlertEnabled)
            .putInt("thiefThresholdMB", Math.max(2, thiefThresholdMB))
            .putBoolean("blockQuic", blockQuic)
            .putBoolean("blockAdsDns", blockAdsDns)
            .putBoolean("autoStartBoot", autoStartBoot)
            .putInt("defaultThrottleKBps", Math.max(100, defaultThrottleKBps))
            .putString("activeProfile", activeProfile != null ? activeProfile : "custom")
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
            if (v > 0) {
                try { sj.put(e.getKey(), v); } catch (Exception ignored) {}
            }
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

    public AppRule getRule(String pkg) {
        if (pkg == null) return null;
        return rules.get(pkg);
    }

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction, boolean exemptBgLock) {
        if (pkg == null || pkg.isEmpty()) return;
        AppRule r = new AppRule();
        r.pkg = pkg;
        r.mode = mode != null ? mode : MODE_UNLIMITED;
        r.limitKBps = MODE_VIDEO_180P.equals(r.mode) ? VIDEO_180P_KBPS : Math.max(100, limitKBps);
        r.dailyCapMB = Math.max(0, dailyCapMB);
        r.onCapAction = onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100;
        r.exemptBgLock = exemptBgLock;
        if (r.isManaged()) {
            rules.put(pkg, r);
        } else {
            rules.remove(pkg);
        }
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

    public int getFrozenCount() {
        int c = 0;
        for (AppRule r : rules.values()) {
            if (MODE_FROZEN.equals(r.mode)) c++;
        }
        return c;
    }

    public Map<String, AppRule> getAllRulesSnapshot() {
        return new HashMap<>(rules);
    }

    /** Record transferred bytes; returns 80 or 100 for quota alert. */
    public int recordBytes(String pkg, int bytes) {
        if (bytes <= 0) return 0;
        checkMidnightReset();
        totalTodayBytes.addAndGet(bytes);
        if (pkg == null || pkg.isEmpty()) return 0;
        long total = todayBytesByPkg.computeIfAbsent(pkg, k -> new AtomicLong(0)).addAndGet(bytes);
        AppRule r = rules.get(pkg);
        if (r != null && r.dailyCapMB > 0) {
            long capBytes = (long) r.dailyCapMB * 1024L * 1024L;
            if (total >= capBytes && !Boolean.TRUE.equals(capAlertedByPkg.get(pkg + "_100"))) {
                capAlertedByPkg.put(pkg + "_100", true);
                return 100;
            }
            if (total >= (capBytes * 80L) / 100L && !Boolean.TRUE.equals(capAlertedByPkg.get(pkg + "_80"))) {
                capAlertedByPkg.put(pkg + "_80", true);
                return 80;
            }
        }
        return 0;
    }

    /** Track background bytes for thief alert (#3); returns MB consumed in bg if alert should fire now, else 0. */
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

    public long getTodayBytes(String pkg) {
        checkMidnightReset();
        AtomicLong a = todayBytesByPkg.get(pkg);
        return a != null ? a.get() : 0L;
    }

    public long getBackgroundBytes(String pkg) {
        checkMidnightReset();
        AtomicLong a = bgBytesByPkg.get(pkg);
        return a != null ? a.get() : 0L;
    }

    public long getTotalTodayBytes() { checkMidnightReset(); return totalTodayBytes.get(); }
    public void incBlockedAds() { checkMidnightReset(); blockedAdsCount.incrementAndGet(); }
    public long getBlockedAdsCount() { checkMidnightReset(); return blockedAdsCount.get(); }
    public void incBlockedQuic() { checkMidnightReset(); blockedQuicCount.incrementAndGet(); }
    public long getBlockedQuicCount() { checkMidnightReset(); return blockedQuicCount.get(); }
    public void incBlockedBg() { checkMidnightReset(); blockedBgCount.incrementAndGet(); }
    public long getBlockedBgCount() { checkMidnightReset(); return blockedBgCount.get(); }

    public void updateLiveSpeed(String pkg, long kbps) {
        if (pkg != null) liveKBpsByPkg.put(pkg, Math.max(0L, kbps));
    }

    public long getLiveKBps(String pkg) {
        Long v = liveKBpsByPkg.get(pkg);
        return v != null ? v : 0L;
    }

    public void setTotalLiveKBps(long kbps) { this.totalLiveKBps = Math.max(0L, kbps); }
    public long getTotalLiveKBps() { return totalLiveKBps; }

    public boolean isOverDailyCap(String pkg) {
        AppRule r = rules.get(pkg);
        if (r == null || r.dailyCapMB <= 0) return false;
        return getTodayBytes(pkg) >= (long) r.dailyCapMB * 1024L * 1024L;
    }

    /** Apply 1-tap Smart Profiles (#4) & Presets! */
    public int applyProfile(String profileId, Set<String> installedPkgs) {
        int count = 0;
        activeProfile = profileId;

        if ("clear_all".equals(profileId)) {
            rules.clear();
            strictBackgroundLock = false;
            force180pSocial = false;
            fullDeviceMode = false;
            activeProfile = "custom";
            saveSettings();
            saveRules();
            return 0;
        }

        if ("work".equals(profileId)) {
            // 💼 ملف الشغل والخروج: باقة الموبايل فقط + قفل الخلفية الصارم + سوشيال 100K + واتساب مستثنى
            mobileDataOnly = true;
            strictBackgroundLock = true;
            screenOffBlock = true;
            force180pSocial = false;
            fullDeviceMode = true;
            blockAdsDns = true;
            blockQuic = true;
            defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) {
                    setRule(pkg, MODE_THROTTLE, 100, 150, CAP_ACTION_THROTTLE_100, false);
                    count++;
                } else if (isChatPkg(pkg)) {
                    setRule(pkg, MODE_THROTTLE, 150, 0, CAP_ACTION_THROTTLE_100, true);
                    count++;
                }
            }
            saveSettings();
            return count;
        }

        if ("kids".equals(profileId)) {
            // 👶 ملف الأطفال على التابلت: 180p للفيديو والسوشيال + مانع إعلانات + شغال على الواي فاي والباقة!
            mobileDataOnly = false;
            strictBackgroundLock = true;
            screenOffBlock = true;
            force180pSocial = true;
            fullDeviceMode = true;
            blockAdsDns = true;
            blockQuic = true;
            defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) {
                    setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 150, CAP_ACTION_THROTTLE_100, false);
                    count++;
                }
            }
            saveSettings();
            return count;
        }

        if ("travel".equals(profileId) || "end_of_month".equals(profileId)) {
            // ✈️ ملف السفر / آخر الشهر (توفير قصوى على كامل الجهاز + 180p + 100K + قفل خلفي صارم)
            mobileDataOnly = true;
            strictBackgroundLock = true;
            screenOffBlock = true;
            force180pSocial = true;
            fullDeviceMode = true;
            blockAdsDns = true;
            blockQuic = true;
            defaultThrottleKBps = 100;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) {
                    setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 100, CAP_ACTION_THROTTLE_100, false);
                    count++;
                } else if (isChatPkg(pkg)) {
                    setRule(pkg, MODE_THROTTLE, 100, 0, CAP_ACTION_THROTTLE_100, true);
                    count++;
                }
            }
            saveSettings();
            return count;
        }

        if ("home".equals(profileId)) {
            // 🏠 ملف البيت: سرعة مفتوحة مع استمرار مانع الإعلانات DNS فقط
            mobileDataOnly = false;
            strictBackgroundLock = false;
            screenOffBlock = false;
            force180pSocial = false;
            fullDeviceMode = true;
            blockAdsDns = true;
            blockQuic = false;
            rules.clear();
            saveSettings();
            saveRules();
            return installedPkgs.size();
        }

        if ("video_180p_all".equals(profileId)) {
            // 🎬 إجبار 180p لجميع برامج السوشيال والمتصفحات فورًا
            force180pSocial = true;
            blockQuic = true;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) {
                    setRule(pkg, MODE_VIDEO_180P, VIDEO_180P_KBPS, 0, CAP_ACTION_THROTTLE_100, false);
                    count++;
                }
            }
            saveSettings();
            return count;
        }

        if ("balanced".equals(profileId)) {
            mobileDataOnly = true;
            strictBackgroundLock = false;
            force180pSocial = false;
            fullDeviceMode = false;
            for (String pkg : installedPkgs) {
                if (isSocialOrBrowserPkg(pkg)) {
                    setRule(pkg, MODE_THROTTLE, 150, 250, CAP_ACTION_THROTTLE_100, false);
                    count++;
                } else if (isChatPkg(pkg)) {
                    setRule(pkg, MODE_THROTTLE, 200, 0, CAP_ACTION_THROTTLE_100, true);
                    count++;
                }
            }
            saveSettings();
            return count;
        }

        return count;
    }
}
