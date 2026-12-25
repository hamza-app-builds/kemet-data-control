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
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.provider.Settings;
import android.util.Base64;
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

/**
 * Main Activity hosting the offline RTL Egyptian Arabic dashboard + native KemetDataBridge (v2.0).
 * Supports Samsung tablets (landscape/portrait) and Oppo phones (Android 7-15).
 */
public final class MainActivity extends Activity {
    private static final int REQ_VPN = 4101;
    private static final int REQ_NOTIF = 4102;

    private WebView webView;
    private RuleStore store;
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

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF070D19);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new DataBridge(), "KemetDataBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/www/index.html");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                launchVpnService(DataThrottleVpnService.ACTION_START, null);
            }
            notifyJsRefresh();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        notifyJsRefresh();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void notifyJsRefresh() {
        if (webView != null) {
            webView.post(() -> webView.evaluateJavascript("window.__onNativeRefresh && window.__onNativeRefresh()", null));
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
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String getAppIconBase64(PackageManager pm, ApplicationInfo ai) {
        String cached = iconCache.get(ai.packageName);
        if (cached != null) return cached;
        try {
            Drawable d = pm.getApplicationIcon(ai);
            Bitmap bmp;
            if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
                bmp = Bitmap.createScaledBitmap(((BitmapDrawable) d).getBitmap(), 48, 48, true);
            } else {
                bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                d.setBounds(0, 0, 48, 48);
                d.draw(c);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 85, baos);
            String b64 = "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            iconCache.put(ai.packageName, b64);
            return b64;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private Set<String> collectAllPackages(boolean includeSystem) {
        Set<String> set = new HashSet<>();
        PackageManager pm = getPackageManager();
        for (ApplicationInfo ai : pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
            if (ai.packageName.equals(getPackageName())) continue;
            boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean isUpdatedSys = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
            if (includeSystem || !isSys || isUpdatedSys || pm.getLaunchIntentForPackage(ai.packageName) != null) {
                set.add(ai.packageName);
            }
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
                j.put("blockedQuic", store.getBlockedQuicCount());
                j.put("blockedBg", store.getBlockedBgCount());
                j.put("mobileDataOnly", !store.throttleOnWifi);
                j.put("throttleOnWifi", store.throttleOnWifi);
                j.put("throttleOnMobile", store.throttleOnMobile);
                j.put("screenOffBlock", store.screenOffBlock);
                j.put("strictBackgroundLock", store.strictBackgroundLock);
                j.put("force180pSocial", store.force180pSocial);
                j.put("fullDeviceMode", store.fullDeviceMode);
                j.put("statusBarSpeedMeter", store.statusBarSpeedMeter);
                j.put("thiefAlertEnabled", store.thiefAlertEnabled);
                j.put("thiefThresholdMB", store.thiefThresholdMB);
                j.put("blockQuic", store.blockQuic);
                j.put("blockAdsDns", store.blockAdsDns);
                j.put("autoStartBoot", store.autoStartBoot);
                j.put("defaultThrottleKBps", store.defaultThrottleKBps);
                j.put("activeProfile", store.activeProfile);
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
                j.put("customDomainsCount", store.getCustomDomains().size());
                j.put("hasUsagePerm", hasUsageStatsPermission());
                j.put("androidSdk", Build.VERSION.SDK_INT);
            } catch (Exception ignored) {}
            return j.toString();
        }

        @JavascriptInterface
        public String getInstalledAppsJson(boolean includeSystem) {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> all = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            List<JSONObject> list = new ArrayList<>();

            for (ApplicationInfo ai : all) {
                String pkg = ai.packageName;
                if (pkg.equals(getPackageName())) continue;
                boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean launchable = pm.getLaunchIntentForPackage(pkg) != null;
                RuleStore.AppRule rule = store.getRule(pkg);
                if (!includeSystem && isSys && !launchable && rule == null) continue;

                boolean hasNet = pm.checkPermission(Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED;
                if (!hasNet && rule == null && !includeSystem) continue;

                String name = pm.getApplicationLabel(ai).toString();
                JSONObject o = new JSONObject();
                try {
                    o.put("pkg", pkg);
                    o.put("name", name);
                    o.put("isSystem", isSys);
                    o.put("launchable", launchable);
                    o.put("isSocial", RuleStore.isSocialOrBrowserPkg(pkg));
                    o.put("icon", getAppIconBase64(pm, ai));
                    o.put("mode", rule != null ? rule.mode : RuleStore.MODE_UNLIMITED);
                    o.put("limitKBps", rule != null ? rule.limitKBps : store.defaultThrottleKBps);
                    o.put("dailyCapMB", rule != null ? rule.dailyCapMB : 0);
                    o.put("onCapAction", rule != null ? rule.onCapAction : RuleStore.CAP_ACTION_THROTTLE_100);
                    o.put("exemptBgLock", rule != null && rule.exemptBgLock);
                    o.put("todayBytes", store.getTodayBytes(pkg));
                    o.put("bgBytes", store.getBackgroundBytes(pkg));
                    o.put("liveKBps", store.getLiveKBps(pkg));
                    o.put("managed", rule != null && rule.isManaged());
                    list.add(o);
                } catch (Exception ignored) {}
            }

            Collections.sort(list, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    boolean fa = RuleStore.MODE_FROZEN.equals(a.optString("mode"));
                    boolean fb = RuleStore.MODE_FROZEN.equals(b.optString("mode"));
                    if (fa != fb) return fa ? -1 : 1;
                    boolean ma = a.optBoolean("managed", false);
                    boolean mb = b.optBoolean("managed", false);
                    if (ma != mb) return ma ? -1 : 1;
                    long ba = a.optLong("todayBytes", 0);
                    long bb = b.optLong("todayBytes", 0);
                    if (ba != bb) return Long.compare(bb, ba);
                    return a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
                }
            });

            JSONArray arr = new JSONArray();
            for (JSONObject o : list) arr.put(o);
            return arr.toString();
        }

        @JavascriptInterface
        public String setAppRule(String pkg, String mode, int limitKBps, int dailyCapMB, String onCapAction, boolean exemptBgLock) {
            store.setRule(pkg, mode, limitKBps, Math.max(0, dailyCapMB), onCapAction, exemptBgLock);
            if (RuleStore.MODE_FROZEN.equals(mode) || RuleStore.MODE_BLOCK.equals(mode)) {
                if (DataThrottleVpnService.isRunning) {
                    launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
                }
                try {
                    ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) am.killBackgroundProcesses(pkg);
                } catch (Throwable ignored) {}
            }
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
            return getStatusJson();
        }

        /** Stop app immediately: kill its VPN sockets + kill background process + optionally open Android Force Stop screen. */
        @JavascriptInterface
        public void forceStopApp(String pkg, boolean openSystemDetails) {
            if (pkg == null || pkg.isEmpty()) return;
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
            }
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) am.killBackgroundProcesses(pkg);
            } catch (Throwable ignored) {}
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

        /** Unfreeze an app manually and optionally launch it right away! */
        @JavascriptInterface
        public void unfreezeAndLaunch(String pkg, boolean launchNow) {
            if (pkg == null || pkg.isEmpty()) return;
            store.setRule(pkg, RuleStore.MODE_UNLIMITED, store.defaultThrottleKBps, 0, RuleStore.CAP_ACTION_THROTTLE_100, false);
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
            if (launchNow) {
                runOnUiThread(() -> {
                    try {
                        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                        if (launch != null) startActivity(launch);
                    } catch (Exception ignored) {}
                });
            }
        }

        /** Kill all background app sockets & background processes across device in 1 tap! */
        @JavascriptInterface
        public int killAllBackgroundNow() {
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_KILL_ALL_BG, null);
            }
            int killed = 0;
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    for (String pkg : collectAllPackages(false)) {
                        am.killBackgroundProcesses(pkg);
                        killed++;
                    }
                }
            } catch (Throwable ignored) {}
            return killed;
        }

        /** 1-tap Full-Device Auto Protection (enables fullDeviceMode on BOTH Wi-Fi & 4G/5G + starts VPN immediately). */
        @JavascriptInterface
        public void enableFullDeviceAuto() {
            store.throttleOnWifi = true;
            store.throttleOnMobile = true;
            store.fullDeviceMode = true;
            store.strictBackgroundLock = true;
            store.screenOffBlock = true;
            store.blockAdsDns = true;
            store.blockQuic = true;
            store.saveSettings();
            startVpn();
        }

        @JavascriptInterface
        public String applyProfile(String profileId) {
            int count = store.applyProfile(profileId, collectAllPackages(false));
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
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
                if (j.has("strictBackgroundLock")) store.strictBackgroundLock = j.optBoolean("strictBackgroundLock", false);
                if (j.has("force180pSocial")) store.force180pSocial = j.optBoolean("force180pSocial", false);
                if (j.has("fullDeviceMode")) store.fullDeviceMode = j.optBoolean("fullDeviceMode", false);
                if (j.has("statusBarSpeedMeter")) store.statusBarSpeedMeter = j.optBoolean("statusBarSpeedMeter", true);
                if (j.has("thiefAlertEnabled")) store.thiefAlertEnabled = j.optBoolean("thiefAlertEnabled", true);
                if (j.has("thiefThresholdMB")) store.thiefThresholdMB = Math.max(2, j.optInt("thiefThresholdMB", 10));
                if (j.has("blockQuic")) store.blockQuic = j.optBoolean("blockQuic", true);
                if (j.has("blockAdsDns")) store.blockAdsDns = j.optBoolean("blockAdsDns", true);
                if (j.has("autoStartBoot")) store.autoStartBoot = j.optBoolean("autoStartBoot", false);
                if (j.has("defaultThrottleKBps")) store.defaultThrottleKBps = Math.max(100, j.optInt("defaultThrottleKBps", 100));
                if (j.has("monthlyBudgetEnabled")) store.monthlyBudgetEnabled = j.optBoolean("monthlyBudgetEnabled", false);
                if (j.has("monthlyBudgetGB")) store.monthlyBudgetGB = Math.max(1, j.optInt("monthlyBudgetGB", 15));
                if (j.has("monthlyCycleDays")) store.monthlyCycleDays = Math.max(1, j.optInt("monthlyCycleDays", 30));
                if (j.has("scheduleEnabled")) store.scheduleEnabled = j.optBoolean("scheduleEnabled", false);
                if (j.has("scheduleStartHour")) store.scheduleStartHour = Math.max(0, Math.min(23, j.optInt("scheduleStartHour", 0)));
                if (j.has("scheduleEndHour")) store.scheduleEndHour = Math.max(0, Math.min(23, j.optInt("scheduleEndHour", 7)));
                if (j.has("blockAutoUpdatesMobile")) store.blockAutoUpdatesMobile = j.optBoolean("blockAutoUpdatesMobile", true);
                store.saveSettings();
                if (DataThrottleVpnService.isRunning) {
                    launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
                }
            } catch (Exception ignored) {}
            return getStatusJson();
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
            if (ok && DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
            return ok;
        }

        @JavascriptInterface
        public void removeCustomDomain(String domain) {
            store.removeCustomDomain(domain);
            if (DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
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
        public boolean verifyPin(String pin) {
            return store.verifyPin(pin);
        }

        @JavascriptInterface
        public String exportConfigJson() {
            return store.exportConfigJson();
        }

        @JavascriptInterface
        public void shareConfigBackup() {
            final String backup = store.exportConfigJson();
            runOnUiThread(() -> {
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, "نسخة احتياطية — محبس الداتا v3.0");
                    send.putExtra(Intent.EXTRA_TEXT, backup);
                    startActivity(Intent.createChooser(send, "مشاركة إعدادات محبس الداتا لجهاز تاني"));
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public int importConfigJson(String jsonStr) {
            int restored = store.importConfigJson(jsonStr);
            if (restored >= 0 && DataThrottleVpnService.isRunning) {
                launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            }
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
                    webView.postDelayed(MainActivity.this::notifyJsRefresh, 400);
                }
            });
        }

        @JavascriptInterface
        public void stopVpn() {
            runOnUiThread(() -> {
                launchVpnService(DataThrottleVpnService.ACTION_STOP, null);
                webView.postDelayed(MainActivity.this::notifyJsRefresh, 300);
            });
        }

        @JavascriptInterface
        public void openUsageAccessSettings() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openSystemDataSaver() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_DATA_USAGE_SETTINGS)); }
                catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); } catch (Exception ignored) {} }
            });
        }
    }
}
