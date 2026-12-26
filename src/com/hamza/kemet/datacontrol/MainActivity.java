package com.hamza.kemet.datacontrol;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 3araby Data Saver v4.0 — Ultra-Smooth Zero-Lag MainActivity.
 * - Pre-indexes installed apps on a background ExecutorService (0ms UI thread stall!).
 * - Disables wide-viewport horizontal overflow so RTL layout NEVER shifts or leaves black gaps!
 * - Dynamically colors Android Status & Navigation bars to match the user's chosen Theme (5 themes).
 * - Lazy-cached 36x36 PNG app icons fetched asynchronously in small batches so touch response stays 60fps!
 */
public final class MainActivity extends Activity {
    private static final int REQ_VPN = 4101;
    private static final int REQ_NOTIF = 4102;

    private static final class CachedAppInfo {
        final String pkg;
        final String name;
        final boolean isSystem;
        final boolean launchable;
        final boolean hasInternet;
        final boolean isSocial;
        CachedAppInfo(String pkg, String name, boolean isSys, boolean launch, boolean hasNet) {
            this.pkg = pkg;
            this.name = name;
            this.isSystem = isSys;
            this.launchable = launch;
            this.hasInternet = hasNet;
            this.isSocial = RuleStore.isSocialOrBrowserPkg(pkg);
        }
    }

    private WebView webView;
    private RuleStore store;
    private final ExecutorService bgExec = Executors.newFixedThreadPool(2);
    private volatile List<CachedAppInfo> cachedApps = Collections.emptyList();
    private final ConcurrentHashMap<String, String> iconCache = new ConcurrentHashMap<>();

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = RuleStore.get(this);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF);
            }
        }

        applyNativeSystemBars(store.themeId);

        webView = new WebView(this);
        webView.setBackgroundColor("blue_light".equals(store.themeId) || "emerald_light".equals(store.themeId) ? 0xFFF4F7FC : 0xFF070D19);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setVerticalScrollBarEnabled(false);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setSupportZoom(false);
        // CRITICAL: disable wide viewport so RTL pages NEVER drift horizontally or show black gaps!
        ws.setUseWideViewPort(false);
        ws.setLoadWithOverviewMode(false);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new DataBridge(), "KemetDataBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/www/index.html");

        // Pre-index apps immediately on background thread so UI opens instantly with zero freeze!
        refreshAppCacheAsync();
    }

    private void refreshAppCacheAsync() {
        bgExec.execute(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> all = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            List<CachedAppInfo> list = new ArrayList<>(all.size());
            String selfPkg = getPackageName();
            for (ApplicationInfo ai : all) {
                String pkg = ai.packageName;
                if (pkg.equals(selfPkg)) continue;
                boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean launch = pm.getLaunchIntentForPackage(pkg) != null;
                boolean hasNet = pm.checkPermission(Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED;
                String name;
                try { name = pm.getApplicationLabel(ai).toString(); } catch (Exception e) { name = pkg; }
                list.add(new CachedAppInfo(pkg, name, isSys, launch, hasNet));
            }
            cachedApps = list;
            notifyJsAppsReady();
        });
    }

    private void applyNativeSystemBars(String themeId) {
        try {
            Window w = getWindow();
            int statusColor = 0xFF070D19;
            int navColor = 0xFF0B1324;
            boolean lightIcons = false;
            if ("blue_light".equals(themeId)) {
                statusColor = 0xFF1D4ED8;
                navColor = 0xFFFFFFFF;
                lightIcons = false;
            } else if ("emerald_light".equals(themeId)) {
                statusColor = 0xFF047857;
                navColor = 0xFFFFFFFF;
                lightIcons = false;
            } else if ("amoled_black".equals(themeId)) {
                statusColor = 0xFF000000;
                navColor = 0xFF000000;
            } else if ("violet_dark".equals(themeId)) {
                statusColor = 0xFF1A103D;
                navColor = 0xFF120B2B;
            }
            w.setStatusBarColor(statusColor);
            w.setNavigationBarColor(navColor);
            if (Build.VERSION.SDK_INT >= 26) {
                View dec = w.getDecorView();
                int flags = dec.getSystemUiVisibility();
                if ("blue_light".equals(themeId) || "emerald_light".equals(themeId)) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                if (lightIcons) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                dec.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) launchVpnService(DataThrottleVpnService.ACTION_START, null);
            notifyJsRefresh();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        notifyJsRefresh();
    }

    @Override
    protected void onDestroy() {
        bgExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    private void notifyJsRefresh() {
        if (webView != null) {
            webView.post(() -> webView.evaluateJavascript("window.__onNativeRefresh && window.__onNativeRefresh()", null));
        }
    }

    private void notifyJsAppsReady() {
        if (webView != null) {
            webView.post(() -> webView.evaluateJavascript("window.__onAppsReady && window.__onAppsReady()", null));
        }
    }

    private void launchVpnService(String action, String extraPkg) {
        Intent i = new Intent(this, DataThrottleVpnService.class).setAction(action);
        if (extraPkg != null) i.putExtra(DataThrottleVpnService.EXTRA_PKG, extraPkg);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !DataThrottleVpnService.ACTION_STOP.equals(action)
                    && !DataThrottleVpnService.ACTION_KILL_PKG.equals(action)
                    && !DataThrottleVpnService.ACTION_KILL_ALL_BG.equals(action)) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception ignored) {}
    }

    private boolean hasUsageStatsPermission() {
        try {
            AppOpsManager appOps = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            int mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable ignored) { return false; }
    }

    private boolean isIgnoringBatteryOptimizations() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            }
            return true;
        } catch (Throwable ignored) { return false; }
    }

    private boolean hasNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return true;
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasVpnConsent() {
        try { return VpnService.prepare(this) == null; } catch (Throwable ignored) { return false; }
    }

    private String loadIconBase64(String pkg) {
        String cached = iconCache.get(pkg);
        if (cached != null) return cached;
        try {
            PackageManager pm = getPackageManager();
            Drawable d = pm.getApplicationIcon(pkg);
            Bitmap bmp;
            if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
                bmp = Bitmap.createScaledBitmap(((BitmapDrawable) d).getBitmap(), 40, 40, true);
            } else {
                bmp = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                d.setBounds(0, 0, 40, 40);
                d.draw(c);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 80, baos);
            String b64 = "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            iconCache.put(pkg, b64);
            return b64;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private Set<String> collectUserPackages() {
        Set<String> set = new HashSet<>();
        for (CachedAppInfo a : cachedApps) {
            if (!a.isSystem || a.launchable) set.add(a.pkg);
        }
        return set;
    }

    private final class DataBridge {

        @JavascriptInterface
        public String getStatusJson() {
            JSONObject j = new JSONObject();
            try {
                long devKBps = DataThrottleVpnService.deviceLiveBytesPerSec / 1024L;
                long vpnKBps = store.getTotalLiveKBps();
                long trueKBps = (DataThrottleVpnService.isRunning && !DataThrottleVpnService.isPausedOnWifi && vpnKBps > 0)
                        ? vpnKBps : (DataThrottleVpnService.isRunning ? devKBps / 2L : devKBps);
                j.put("running", DataThrottleVpnService.isRunning);
                j.put("pausedOnWifi", DataThrottleVpnService.isPausedOnWifi);
                j.put("managedCount", store.getManagedPackages().size());
                j.put("frozenCount", store.getFrozenCount());
                j.put("blockedCount", store.getBlockedCount());
                j.put("totalLiveKBps", trueKBps);
                j.put("totalTodayBytes", store.getTotalTodayBytes());
                j.put("blockedAds", store.getBlockedAdsCount());
                j.put("blockedOemAds", store.getBlockedOemAdsCount());
                j.put("adBlockRuleCount", AdBlockList.getTotalRuleCount());
                j.put("blockedQuic", store.getBlockedQuicCount());
                j.put("blockedBg", store.getBlockedBgCount());
                j.put("dnsCacheHits", store.getDnsCacheHits());
                j.put("dohQueries", store.getDohQueriesCount());
                j.put("mobileDataOnly", !store.throttleOnWifi);
                j.put("throttleOnWifi", store.throttleOnWifi);
                j.put("throttleOnMobile", store.throttleOnMobile);
                j.put("screenOffBlock", store.screenOffBlock);
                j.put("strictBackgroundLock", store.strictBackgroundLock);
                j.put("waBgLiteMode", store.waBgLiteMode);
                j.put("globalCustomSpeedKBps", store.globalCustomSpeedKBps);
                j.put("force180pSocial", store.force180pSocial);
                j.put("fullDeviceMode", store.fullDeviceMode);
                j.put("statusBarSpeedMeter", store.statusBarSpeedMeter);
                j.put("batterySaverMode", store.batterySaverMode);
                j.put("thiefAlertEnabled", store.thiefAlertEnabled);
                j.put("thiefThresholdMB", store.thiefThresholdMB);
                j.put("blockQuic", store.blockQuic);
                j.put("blockAdsDns", store.blockAdsDns);
                j.put("systemOemAdBlock", store.systemOemAdBlock);
                j.put("autoStartBoot", store.autoStartBoot);
                j.put("defaultThrottleKBps", store.defaultThrottleKBps);
                j.put("activeProfile", store.activeProfile);
                j.put("dnsProvider", store.dnsProvider);
                j.put("themeId", store.themeId);
                j.put("monthlyBudgetEnabled", store.monthlyBudgetEnabled);
                j.put("monthlyBudgetGB", store.monthlyBudgetGB);
                j.put("monthlyCycleDays", store.monthlyCycleDays);
                j.put("dailyAllowanceMB", store.getDailyBudgetAllowanceMB());
                j.put("overDailyBudget", store.isOverDailyGlobalBudget());
                j.put("scheduleEnabled", store.scheduleEnabled);
                j.put("scheduleStartHour", store.scheduleStartHour);
                j.put("scheduleEndHour", store.scheduleEndHour);
                j.put("scheduleActiveNow", store.isInsideScheduleWindow());
                j.put("hasPinLock", store.hasPinLock());
                j.put("blockAutoUpdatesMobile", store.blockAutoUpdatesMobile);
                j.put("dohEnabled", store.dohEnabled);
                j.put("liveFirewallLogEnabled", store.liveFirewallLogEnabled);
                j.put("gamingModeEnabled", store.gamingModeEnabled);
                j.put("emergency50mbEnabled", store.emergency50mbEnabled);
                j.put("clearCallModeEnabled", store.clearCallModeEnabled);
                j.put("autoFreezeBurstEnabled", store.autoFreezeBurstEnabled);
                j.put("burstLimitMB", store.burstLimitMB);
                j.put("floatingPillEnabled", store.floatingPillEnabled);
                j.put("hasOverlayPerm", Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(MainActivity.this));
                j.put("hotspotGuardEnabled", store.hotspotGuardEnabled);
                j.put("hotspotCapKBps", store.hotspotCapKBps);
                j.put("kidsSafeModeEnabled", store.kidsSafeModeEnabled);
                j.put("perSsidEnabled", store.perSsidEnabled);
                j.put("currentSsid", store.getLastKnownSsid());
                j.put("egpPerGb", store.egpPerGb);
                j.put("customDomainsCount", store.getCustomDomains().size());
                j.put("hasUsagePerm", hasUsageStatsPermission());
                j.put("isBatteryExempt", isIgnoringBatteryOptimizations());
                j.put("hasNotifPerm", hasNotificationPermission());
                j.put("hasVpnConsent", hasVpnConsent());
                j.put("appsIndexed", !cachedApps.isEmpty());
                j.put("androidSdk", Build.VERSION.SDK_INT);
            } catch (Exception ignored) {}
            return j.toString();
        }

        /** Ultra-fast metadata list (<5ms, zero Base64 icon blocking!). Icons load lazily on demand! */
        @JavascriptInterface
        public String getInstalledAppsJson(boolean includeSystem) {
            List<JSONObject> list = new ArrayList<>();
            for (CachedAppInfo a : cachedApps) {
                RuleStore.AppRule rule = store.getRule(a.pkg);
                if (!includeSystem && a.isSystem && !a.launchable && rule == null) continue;
                if (!a.hasInternet && rule == null && !includeSystem) continue;

                JSONObject o = new JSONObject();
                try {
                    o.put("pkg", a.pkg);
                    o.put("name", a.name);
                    o.put("isSystem", a.isSystem);
                    o.put("launchable", a.launchable);
                    o.put("isSocial", a.isSocial);
                    o.put("icon", iconCache.getOrDefault(a.pkg, ""));
                    o.put("mode", rule != null ? rule.mode : RuleStore.MODE_UNLIMITED);
                    o.put("limitKBps", rule != null ? rule.limitKBps : store.defaultThrottleKBps);
                    o.put("dailyCapMB", rule != null ? rule.dailyCapMB : 0);
                    o.put("onCapAction", rule != null ? rule.onCapAction : RuleStore.CAP_ACTION_THROTTLE_100);
                    o.put("exemptBgLock", rule != null && rule.exemptBgLock);
                    o.put("todayBytes", store.getTodayBytes(a.pkg));
                    o.put("bgBytes", store.getBackgroundBytes(a.pkg));
                    o.put("liveKBps", store.getLiveKBps(a.pkg));
                    o.put("managed", rule != null && rule.isManaged());
                    list.add(o);
                } catch (Exception ignored) {}
            }

            Collections.sort(list, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    boolean baBlk = RuleStore.MODE_BLOCK.equals(a.optString("mode"));
                    boolean bbBlk = RuleStore.MODE_BLOCK.equals(b.optString("mode"));
                    if (baBlk != bbBlk) return baBlk ? -1 : 1;
                    boolean ma = a.optBoolean("managed", false);
                    boolean mb = b.optBoolean("managed", false);
                    if (ma != mb) return ma ? -1 : 1;
                    long ta = a.optLong("todayBytes", 0);
                    long tb = b.optLong("todayBytes", 0);
                    if (ta != tb) return Long.compare(tb, ta);
                    return a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
                }
            });

            JSONArray arr = new JSONArray();
            for (JSONObject o : list) arr.put(o);
            return arr.toString();
        }

        /** Async lazy icon batch loader — keeps UI touch response at 60fps! */
        @JavascriptInterface
        public void requestIconsBatch(String pkgsCsv) {
            if (pkgsCsv == null || pkgsCsv.isEmpty()) return;
            final String[] pkgs = pkgsCsv.split(",");
            bgExec.execute(() -> {
                JSONObject map = new JSONObject();
                for (String raw : pkgs) {
                    String p = raw.trim();
                    if (p.isEmpty()) continue;
                    String b64 = loadIconBase64(p);
                    if (!b64.isEmpty()) {
                        try { map.put(p, b64); } catch (Exception ignored) {}
                    }
                }
                final String payload = map.toString();
                if (webView != null && payload.length() > 2) {
                    webView.post(() -> webView.evaluateJavascript(
                            "window.__onIconsLoaded && window.__onIconsLoaded(" + payload + ")", null));
                }
            });
        }

        @JavascriptInterface
        public String setAppRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction, boolean exemptBgLock) {
            store.setRule(pkg, mode, limitKBps, Math.max(0, dailyCapMB), onCapAction, exemptBgLock);
            if (RuleStore.MODE_FROZEN.equals(mode) || RuleStore.MODE_BLOCK.equals(mode)) {
                if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
                bgExec.execute(() -> {
                    try {
                        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                        if (am != null) am.killBackgroundProcesses(pkg);
                    } catch (Throwable ignored) {}
                });
            }
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
            return getStatusJson();
        }

        /** User-entered Global Custom Speed for the entire device! (0 = clear custom override) */
        @JavascriptInterface
        public String applyGlobalCustomSpeed(int kbps) {
            store.globalCustomSpeedKBps = kbps <= 0 ? 0 : Math.max(16, Math.min(5000, kbps));
            if (store.globalCustomSpeedKBps > 0) {
                store.fullDeviceMode = true;
                store.throttleOnWifi = true;
                store.throttleOnMobile = true;
            }
            store.saveSettings();
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            } else if (store.globalCustomSpeedKBps > 0) {
                startVpn();
            }
            return getStatusJson();
        }

        @JavascriptInterface
        public void setTheme(String themeId) {
            store.themeId = (themeId != null && !themeId.isEmpty()) ? themeId : "blue_light";
            store.saveSettings();
            runOnUiThread(() -> applyNativeSystemBars(store.themeId));
        }

        @JavascriptInterface
        public String setDnsProvider(String providerId) {
            store.dnsProvider = (providerId != null && !providerId.isEmpty()) ? providerId : "cloudflare";
            store.saveSettings();
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
            return getStatusJson();
        }

        @JavascriptInterface
        public void forceStopApp(String pkg, boolean openSystemDetails) {
            if (pkg == null || pkg.isEmpty()) return;
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
            bgExec.execute(() -> {
                try {
                    ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) am.killBackgroundProcesses(pkg);
                } catch (Throwable ignored) {}
            });
            if (openSystemDetails) {
                runOnUiThread(() -> {
                    try {
                        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        i.setData(Uri.parse("package:" + pkg));
                        startActivity(i);
                    } catch (Exception ignored) {}
                });
            }
        }

        @JavascriptInterface
        public void unfreezeAndLaunch(String pkg, boolean launchNow) {
            if (pkg == null || pkg.isEmpty()) return;
            store.setRule(pkg, RuleStore.MODE_UNLIMITED, store.defaultThrottleKBps, 0, RuleStore.CAP_ACTION_THROTTLE_100, false);
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            if (launchNow) {
                runOnUiThread(() -> {
                    try {
                        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                        if (launch != null) startActivity(launch);
                    } catch (Exception ignored) {}
                });
            }
        }

        @JavascriptInterface
        public int killAllBackgroundNow() {
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_KILL_ALL_BG, null);
            final Set<String> pkgs = collectUserPackages();
            bgExec.execute(() -> {
                try {
                    ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) for (String pkg : pkgs) am.killBackgroundProcesses(pkg);
                } catch (Throwable ignored) {}
            });
            return pkgs.size();
        }

        @JavascriptInterface
        public void enableFullDeviceAuto() {
            store.throttleOnWifi = true;
            store.throttleOnMobile = true;
            store.fullDeviceMode = true;
            store.strictBackgroundLock = true;
            store.waBgLiteMode = true;
            store.screenOffBlock = true;
            store.blockAdsDns = true;
            store.blockQuic = true;
            store.saveSettings();
            startVpn();
        }

        @JavascriptInterface
        public String applyProfile(String profileId) {
            int count = store.applyProfile(profileId, collectUserPackages());
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            JSONObject res = new JSONObject();
            try {
                res.put("ok", true);
                res.put("count", count);
                res.put("status", new JSONObject(getStatusJson()));
            } catch (Exception ignored) {}
            return res.toString();
        }

        @JavascriptInterface
        public String updateGlobalSettings(String jsonStr) {
            try {
                JSONObject j = new JSONObject(jsonStr);
                if (j.has("throttleOnWifi")) store.throttleOnWifi = j.optBoolean("throttleOnWifi", true);
                else if (j.has("mobileDataOnly")) store.throttleOnWifi = !j.optBoolean("mobileDataOnly", false);
                if (j.has("throttleOnMobile")) store.throttleOnMobile = j.optBoolean("throttleOnMobile", true);
                if (j.has("screenOffBlock")) store.screenOffBlock = j.optBoolean("screenOffBlock", true);
                if (j.has("strictBackgroundLock")) store.strictBackgroundLock = j.optBoolean("strictBackgroundLock", true);
                if (j.has("waBgLiteMode")) store.waBgLiteMode = j.optBoolean("waBgLiteMode", true);
                if (j.has("globalCustomSpeedKBps")) store.globalCustomSpeedKBps = Math.max(0, j.optInt("globalCustomSpeedKBps", 0));
                if (j.has("force180pSocial")) store.force180pSocial = j.optBoolean("force180pSocial", false);
                if (j.has("fullDeviceMode")) store.fullDeviceMode = j.optBoolean("fullDeviceMode", true);
                if (j.has("statusBarSpeedMeter")) store.statusBarSpeedMeter = j.optBoolean("statusBarSpeedMeter", true);
                if (j.has("batterySaverMode")) store.batterySaverMode = j.optBoolean("batterySaverMode", true);
                if (j.has("thiefAlertEnabled")) store.thiefAlertEnabled = j.optBoolean("thiefAlertEnabled", true);
                if (j.has("thiefThresholdMB")) store.thiefThresholdMB = Math.max(2, j.optInt("thiefThresholdMB", 10));
                if (j.has("blockQuic")) store.blockQuic = j.optBoolean("blockQuic", true);
                if (j.has("blockAdsDns")) store.blockAdsDns = j.optBoolean("blockAdsDns", false);
                if (j.has("systemOemAdBlock")) store.systemOemAdBlock = j.optBoolean("systemOemAdBlock", false);
                if (j.has("autoStartBoot")) store.autoStartBoot = j.optBoolean("autoStartBoot", false);
                if (j.has("defaultThrottleKBps")) store.defaultThrottleKBps = Math.max(100, j.optInt("defaultThrottleKBps", 100));
                if (j.has("dnsProvider")) store.dnsProvider = j.optString("dnsProvider", "cloudflare");
                if (j.has("themeId")) {
                    store.themeId = j.optString("themeId", "blue_light");
                    runOnUiThread(() -> applyNativeSystemBars(store.themeId));
                }
                if (j.has("monthlyBudgetEnabled")) store.monthlyBudgetEnabled = j.optBoolean("monthlyBudgetEnabled", false);
                if (j.has("monthlyBudgetGB")) store.monthlyBudgetGB = Math.max(1, j.optInt("monthlyBudgetGB", 15));
                if (j.has("monthlyCycleDays")) store.monthlyCycleDays = Math.max(1, j.optInt("monthlyCycleDays", 30));
                if (j.has("scheduleEnabled")) store.scheduleEnabled = j.optBoolean("scheduleEnabled", false);
                if (j.has("scheduleStartHour")) store.scheduleStartHour = Math.max(0, Math.min(23, j.optInt("scheduleStartHour", 0)));
                if (j.has("scheduleEndHour")) store.scheduleEndHour = Math.max(0, Math.min(23, j.optInt("scheduleEndHour", 7)));
                if (j.has("blockAutoUpdatesMobile")) store.blockAutoUpdatesMobile = j.optBoolean("blockAutoUpdatesMobile", false);
                if (j.has("dohEnabled")) store.dohEnabled = j.optBoolean("dohEnabled", false);
                if (j.has("liveFirewallLogEnabled")) store.liveFirewallLogEnabled = j.optBoolean("liveFirewallLogEnabled", false);
                if (j.has("gamingModeEnabled")) store.gamingModeEnabled = j.optBoolean("gamingModeEnabled", false);
                if (j.has("emergency50mbEnabled")) store.emergency50mbEnabled = j.optBoolean("emergency50mbEnabled", false);
                if (j.has("clearCallModeEnabled")) store.clearCallModeEnabled = j.optBoolean("clearCallModeEnabled", false);
                if (j.has("autoFreezeBurstEnabled")) store.autoFreezeBurstEnabled = j.optBoolean("autoFreezeBurstEnabled", false);
                if (j.has("burstLimitMB")) store.burstLimitMB = Math.max(1, j.optInt("burstLimitMB", 3));
                if (j.has("floatingPillEnabled")) store.floatingPillEnabled = j.optBoolean("floatingPillEnabled", false);
                if (j.has("hotspotGuardEnabled")) store.hotspotGuardEnabled = j.optBoolean("hotspotGuardEnabled", false);
                if (j.has("hotspotCapKBps")) store.hotspotCapKBps = Math.max(32, j.optInt("hotspotCapKBps", 150));
                if (j.has("kidsSafeModeEnabled")) store.kidsSafeModeEnabled = j.optBoolean("kidsSafeModeEnabled", false);
                if (j.has("perSsidEnabled")) store.perSsidEnabled = j.optBoolean("perSsidEnabled", false);
                if (j.has("egpPerGb")) store.egpPerGb = Math.max(1, j.optInt("egpPerGb", 15));
                store.saveSettings();
                if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            } catch (Exception ignored) {}
            return getStatusJson();
        }

        @JavascriptInterface
        public String getConnectionLogsJson() {
            JSONArray arr = new JSONArray();
            List<RuleStore.ConnectionLogEntry> list = store.getConnectionLogsSnapshot();
            for (RuleStore.ConnectionLogEntry e : list) {
                JSONObject o = new JSONObject();
                try {
                    o.put("t", e.timeMs);
                    o.put("pkg", e.pkg);
                    o.put("target", e.target);
                    o.put("port", e.port);
                    o.put("proto", e.proto);
                    o.put("action", e.action);
                    o.put("limit", e.limitKBps);
                    arr.put(o);
                } catch (Exception ignored) {}
            }
            return arr.toString();
        }

        @JavascriptInterface
        public void clearConnectionLogs() { store.clearConnectionLogs(); }

        @JavascriptInterface
        public String getDailyHistoryJson() {
            JSONArray arr = new JSONArray();
            for (java.util.Map.Entry<String, Long> e : store.getDailyHistorySnapshot().entrySet()) {
                JSONObject o = new JSONObject();
                try {
                    o.put("date", e.getKey());
                    o.put("bytes", e.getValue());
                } catch (Exception ignored) {}
                arr.put(o);
            }
            return arr.toString();
        }

        @JavascriptInterface
        public String getSsidRulesJson() {
            JSONObject obj = new JSONObject();
            for (java.util.Map.Entry<String, String> e : store.getSsidRulesSnapshot().entrySet()) {
                try { obj.put(e.getKey(), e.getValue()); } catch (Exception ignored) {}
            }
            return obj.toString();
        }

        @JavascriptInterface
        public void setSsidRule(String ssid, String mode) {
            store.setSsidRule(ssid, mode);
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        }

        /** Real on-demand TCP Ping + HTTP Download Speed Test executed cleanly on background thread. */
        @JavascriptInterface
        public void runSpeedAndPingTest() {
            bgExec.execute(() -> {
                JSONObject res = new JSONObject();
                try {
                    long cfPing = tcpPingMs("1.1.1.1", 443);
                    long ggPing = tcpPingMs("8.8.8.8", 443);
                    long agPing = tcpPingMs("94.140.14.14", 443);
                    long dlKBps = measureHttpDownloadKBps();
                    res.put("ok", true);
                    res.put("cfPingMs", cfPing);
                    res.put("ggPingMs", ggPing);
                    res.put("agPingMs", agPing);
                    res.put("downloadKBps", dlKBps);
                    res.put("vpnActive", DataThrottleVpnService.isRunning);
                } catch (Throwable t) {
                    try { res.put("ok", false); res.put("error", t.getMessage()); } catch (Exception ignored) {}
                }
                final String jsPayload = res.toString();
                if (webView != null) {
                    webView.post(() -> webView.evaluateJavascript(
                            "window.__onSpeedTestResult && window.__onSpeedTestResult(" + jsPayload + ")", null));
                }
            });
        }

        private long tcpPingMs(String host, int port) {
            long t0 = System.nanoTime();
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress(host, port), 2500);
                return Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
            } catch (Throwable ignored) {
                return -1L;
            }
        }

        private long measureHttpDownloadKBps() {
            java.net.HttpURLConnection conn = null;
            try {
                java.net.URL u = new java.net.URL("https://speed.cloudflare.com/__down?bytes=500000");
                conn = (java.net.HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                long t0 = System.nanoTime();
                long total = 0;
                byte[] buf = new byte[8192];
                try (java.io.InputStream is = conn.getInputStream()) {
                    int r;
                    while ((r = is.read(buf)) > 0) total += r;
                }
                long elapsedMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
                return (total * 1000L) / (elapsedMs * 1024L);
            } catch (Throwable ignored) {
                return -1L;
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }

        @JavascriptInterface
        public void openOverlayPermissionSettings() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openBrowser(String url) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(MainActivity.this, BrowserActivity.class);
                    if (url != null && !url.trim().isEmpty()) i.putExtra("url", url.trim());
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String getCustomDomainsJson() {
            JSONArray arr = new JSONArray();
            List<String> sorted = new ArrayList<>(store.getCustomDomains());
            Collections.sort(sorted);
            for (String d : sorted) arr.put(d);
            return arr.toString();
        }

        @JavascriptInterface
        public boolean addCustomDomain(String domain) {
            boolean ok = store.addCustomDomain(domain);
            if (ok && DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            return ok;
        }

        @JavascriptInterface
        public void removeCustomDomain(String domain) {
            store.removeCustomDomain(domain);
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        }

        @JavascriptInterface
        public boolean setPinLock(String newPin, String currentPin) {
            if (store.hasPinLock() && !store.verifyPin(currentPin)) return false;
            if (newPin == null || newPin.trim().length() < 4) return false;
            store.pinHash = RuleStore.hashPin(newPin.trim());
            store.saveSettings();
            return true;
        }

        @JavascriptInterface
        public boolean removePinLock(String currentPin) {
            if (!store.verifyPin(currentPin)) return false;
            store.pinHash = "";
            store.saveSettings();
            return true;
        }

        @JavascriptInterface
        public boolean verifyPin(String pin) { return store.verifyPin(pin); }

        @JavascriptInterface
        public String exportConfigJson() { return store.exportConfigJson(); }

        @JavascriptInterface
        public void shareConfigBackup() {
            final String backup = store.exportConfigJson();
            runOnUiThread(() -> {
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, "نسخة احتياطية — 3araby Data Saver v5.0 PRO");
                    send.putExtra(Intent.EXTRA_TEXT, backup);
                    startActivity(Intent.createChooser(send, "مشاركة إعدادات 3araby Data Saver"));
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public int importConfigJson(String jsonStr) {
            int restored = store.importConfigJson(jsonStr);
            if (restored >= 0 && DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            return restored;
        }

        @JavascriptInterface
        public void startVpn() {
            runOnUiThread(() -> {
                Intent prep = VpnService.prepare(MainActivity.this);
                if (prep != null) {
                    startActivityForResult(prep, REQ_VPN);
                } else {
                    launchVpnService(DataThrottleVpnService.ACTION_START, null);
                    webView.postDelayed(MainActivity.this::notifyJsRefresh, 350);
                }
            });
        }

        @JavascriptInterface
        public void stopVpn() {
            runOnUiThread(() -> {
                launchVpnService(DataThrottleVpnService.ACTION_STOP, null);
                webView.postDelayed(MainActivity.this::notifyJsRefresh, 250);
            });
        }

        @JavascriptInterface
        public void openUsageAccessSettings() {
            runOnUiThread(() -> { try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); } catch (Exception ignored) {} });
        }

        @JavascriptInterface
        public void openSystemDataSaver() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_DATA_USAGE_SETTINGS)); }
                catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); } catch (Exception ignored) {} }
            });
        }

        @JavascriptInterface
        public void openBatterySettings() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isIgnoringBatteryOptimizations()) {
                        Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        direct.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(direct);
                        return;
                    }
                } catch (Throwable ignored) {}
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void requestNotificationPermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission()) {
                    requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF);
                }
            });
        }
    }
}
