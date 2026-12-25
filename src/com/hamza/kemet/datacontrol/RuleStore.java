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
 * Persistent thread-safe rule store, daily MB quota tracker & smart presets.
 * Supports per-app modes: unlimited | throttle (>=100 KB/s) | foreground_only | block.
 */
public final class RuleStore {
    public static final String MODE_UNLIMITED = "unlimited";
    public static final String MODE_THROTTLE = "throttle";
    public static final String MODE_FOREGROUND_ONLY = "foreground_only";
    public static final String MODE_BLOCK = "block";

    public static final String CAP_ACTION_THROTTLE_100 = "throttle100";
    public static final String CAP_ACTION_BLOCK = "block";

    private static final String PREFS = "kemet_data_control_v1";

    public static final class AppRule {
        public String pkg;
        public String mode = MODE_UNLIMITED;
        public int limitKBps = 150;     // minimum 100 KB/s
        public int dailyCapMB = 0;      // 0 = unlimited daily quota
        public String onCapAction = CAP_ACTION_THROTTLE_100;

        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("pkg", pkg);
                j.put("mode", mode);
                j.put("limitKBps", Math.max(100, limitKBps));
                j.put("dailyCapMB", Math.max(0, dailyCapMB));
                j.put("onCapAction", onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100);
            } catch (Exception ignored) {}
            return j;
        }

        public static AppRule fromJson(String pkg, JSONObject j) {
            AppRule r = new AppRule();
            r.pkg = pkg;
            if (j != null) {
                r.mode = j.optString("mode", MODE_UNLIMITED);
                r.limitKBps = Math.max(100, j.optInt("limitKBps", 150));
                r.dailyCapMB = Math.max(0, j.optInt("dailyCapMB", 0));
                r.onCapAction = j.optString("onCapAction", CAP_ACTION_THROTTLE_100);
            }
            return r;
        }

        public boolean isManaged() {
            return !MODE_UNLIMITED.equals(mode) || dailyCapMB > 0;
        }
    }

    private static volatile RuleStore instance;

    private final SharedPreferences sp;
    private final ConcurrentHashMap<String, AppRule> rules = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> todayBytesByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> liveKBpsByPkg = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> capAlertedByPkg = new ConcurrentHashMap<>();
    private final AtomicLong totalTodayBytes = new AtomicLong(0);
    private final AtomicLong blockedAdsCount = new AtomicLong(0);
    private final AtomicLong blockedQuicCount = new AtomicLong(0);
    private volatile long totalLiveKBps = 0;
    private volatile String statsDate = todayKey();

    // Global preferences
    public volatile boolean mobileDataOnly = true;
    public volatile boolean screenOffBlock = true;
    public volatile boolean blockQuic = true;
    public volatile boolean blockAdsDns = true;
    public volatile boolean autoStartBoot = false;
    public volatile int defaultThrottleKBps = 150;
    public volatile int dailyGlobalBudgetMB = 0; // 0 = no global budget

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

    private synchronized void checkMidnightReset() {
        String today = todayKey();
        if (!today.equals(statsDate)) {
            statsDate = today;
            todayBytesByPkg.clear();
            capAlertedByPkg.clear();
            totalTodayBytes.set(0);
            blockedAdsCount.set(0);
            blockedQuicCount.set(0);
            saveStats();
        }
    }

    private synchronized void load() {
        mobileDataOnly = sp.getBoolean("mobileDataOnly", true);
        screenOffBlock = sp.getBoolean("screenOffBlock", true);
        blockQuic = sp.getBoolean("blockQuic", true);
        blockAdsDns = sp.getBoolean("blockAdsDns", true);
        autoStartBoot = sp.getBoolean("autoStartBoot", false);
        defaultThrottleKBps = Math.max(100, sp.getInt("defaultThrottleKBps", 150));
        dailyGlobalBudgetMB = Math.max(0, sp.getInt("dailyGlobalBudgetMB", 0));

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
            .putBoolean("blockQuic", blockQuic)
            .putBoolean("blockAdsDns", blockAdsDns)
            .putBoolean("autoStartBoot", autoStartBoot)
            .putInt("defaultThrottleKBps", Math.max(100, defaultThrottleKBps))
            .putInt("dailyGlobalBudgetMB", Math.max(0, dailyGlobalBudgetMB))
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
            .putString("stats_pkg_json", sj.toString())
            .apply();
    }

    public AppRule getRule(String pkg) {
        if (pkg == null) return null;
        return rules.get(pkg);
    }

    public void setRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction) {
        if (pkg == null || pkg.isEmpty()) return;
        AppRule r = new AppRule();
        r.pkg = pkg;
        r.mode = mode != null ? mode : MODE_UNLIMITED;
        r.limitKBps = Math.max(100, limitKBps);
        r.dailyCapMB = Math.max(0, dailyCapMB);
        r.onCapAction = onCapAction != null ? onCapAction : CAP_ACTION_THROTTLE_100;
        if (r.isManaged()) {
            rules.put(pkg, r);
        } else {
            rules.remove(pkg);
        }
        saveRules();
    }

    public Set<String> getManagedPackages() {
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, AppRule> e : rules.entrySet()) {
            if (e.getValue().isManaged()) out.add(e.getKey());
        }
        return out;
    }

    public Map<String, AppRule> getAllRulesSnapshot() {
        return new HashMap<>(rules);
    }

    /** Record transferred bytes for a package; returns true if 80% or 100% cap alert should fire. */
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

    public long getTodayBytes(String pkg) {
        checkMidnightReset();
        AtomicLong a = todayBytesByPkg.get(pkg);
        return a != null ? a.get() : 0L;
    }

    public long getTotalTodayBytes() {
        checkMidnightReset();
        return totalTodayBytes.get();
    }

    public void incBlockedAds() {
        checkMidnightReset();
        blockedAdsCount.incrementAndGet();
    }

    public long getBlockedAdsCount() {
        checkMidnightReset();
        return blockedAdsCount.get();
    }

    public void incBlockedQuic() {
        checkMidnightReset();
        blockedQuicCount.incrementAndGet();
    }

    public long getBlockedQuicCount() {
        checkMidnightReset();
        return blockedQuicCount.get();
    }

    public void updateLiveSpeed(String pkg, long kbps) {
        if (pkg != null) liveKBpsByPkg.put(pkg, Math.max(0L, kbps));
    }

    public long getLiveKBps(String pkg) {
        Long v = liveKBpsByPkg.get(pkg);
        return v != null ? v : 0L;
    }

    public void setTotalLiveKBps(long kbps) {
        this.totalLiveKBps = Math.max(0L, kbps);
    }

    public long getTotalLiveKBps() {
        return totalLiveKBps;
    }

    public boolean isOverDailyCap(String pkg) {
        AppRule r = rules.get(pkg);
        if (r == null || r.dailyCapMB <= 0) return false;
        return getTodayBytes(pkg) >= (long) r.dailyCapMB * 1024L * 1024L;
    }

    /** Apply one-tap smart preset across installed user packages. */
    public int applyPreset(String presetId, Set<String> installedPkgs) {
        int count = 0;
        if ("clear_all".equals(presetId)) {
            rules.clear();
            saveRules();
            return 0;
        }
        String[] heavyVideo = { "youtube", "tiktok", "musically", "kwai", "netflix", "shahid", "watchit", "viu", "dailymotion", "twitch" };
        String[] socialApps = { "facebook", "katana", "orca", "instagram", "snapchat", "twitter", "threads", "pinterest", "reddit", "likee" };
        String[] chatBrowsers = { "whatsapp", "telegram", "chrome", "opera", "firefox", "brave", "ucbrowser", "sbrowser", "heytap.browser" };

        for (String pkg : installedPkgs) {
            String low = pkg.toLowerCase(Locale.US);
            boolean isVideo = matchesAny(low, heavyVideo);
            boolean isSocial = matchesAny(low, socialApps);
            boolean isChat = matchesAny(low, chatBrowsers);

            if ("end_of_month".equals(presetId)) {
                if (isVideo || isSocial) {
                    setRule(pkg, MODE_THROTTLE, 100, 150, CAP_ACTION_THROTTLE_100);
                    count++;
                } else if (isChat) {
                    setRule(pkg, MODE_THROTTLE, 150, 0, CAP_ACTION_THROTTLE_100);
                    count++;
                }
            } else if ("balanced".equals(presetId)) {
                if (isVideo) {
                    setRule(pkg, MODE_THROTTLE, 250, 300, CAP_ACTION_THROTTLE_100);
                    count++;
                } else if (isSocial) {
                    setRule(pkg, MODE_THROTTLE, 150, 200, CAP_ACTION_THROTTLE_100);
                    count++;
                } else if (isChat) {
                    setRule(pkg, MODE_THROTTLE, 200, 0, CAP_ACTION_THROTTLE_100);
                    count++;
                }
            } else if ("foreground_saver".equals(presetId)) {
                if (isVideo || isSocial || isChat) {
                    setRule(pkg, MODE_FOREGROUND_ONLY, 250, 0, CAP_ACTION_THROTTLE_100);
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean matchesAny(String target, String[] needles) {
        for (String n : needles) {
            if (target.contains(n)) return true;
        }
        return false;
    }
}
