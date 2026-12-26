package com.hamza.kemet.datacontrol;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/**
 * 3araby Browser Pro — Persistent Browser Preferences, Speed Dial, History, Trace Eraser & Extensions Config.
 */
public final class BrowserPrefs {
    private static final String PREFS = "araby_browser_pro_v1";
    private static volatile BrowserPrefs instance;

    private final SharedPreferences sp;

    // Appearance & Layout (8 themes: blue_light, royal_dark, amoled_black, emerald_light, violet_dark, opera_crimson, brave_orange, paper_sepia)
    public volatile String themeId = "blue_light";
    public volatile boolean bottomBarMode = true; // Edge/Opera ergonomic bottom bar
    public volatile String searchEngine = "google"; // google | duckduckgo | bing | brave

    // Core Browser Shields & Controls (all 1-tap toggleable!)
    public volatile boolean adBlockEnabled = true;          // Web & YouTube AdBlocker
    public volatile boolean dataSaverEnabled = false;       // 1-tap Data Saver (block images/autoplay/fonts)
    public volatile boolean dataSaverBlockImages = true;    // Block images when Data Saver is ON
    public volatile boolean backgroundAudioEnabled = true;  // Keep ANY video audio playing when screen locks / minimized
    public volatile boolean desktopMode = false;
    public volatile boolean popupBlockEnabled = true;
    public volatile boolean darkWebEnabled = false;         // Smart Dark Reader for websites
    public volatile boolean mediaSnifferEnabled = true;     // Snaptube-style live media detector

    // Smart Trace Eraser on Exit ("ask" | "auto" | "off")
    public volatile String traceEraseMode = "ask";
    public volatile boolean eraseHistory = true;
    public volatile boolean eraseCookies = true;
    public volatile boolean eraseCache = true;
    public volatile boolean eraseTabs = true;

    // IDM Download Manager Defaults
    public volatile int idmThreads = 8;                     // 4, 8, 12, or 16 parallel parts
    public volatile String defaultSaveTarget = "downloads"; // "downloads" | "vault" | custom subfolder
    public volatile String customSubfolder = "3arabyDownloads";

    // Vault PIN (SHA-256)
    public volatile String vaultPinHash = "";

    // Engine info (clean abstraction — WebView fast engine now, modular for optional GeckoView later)
    public volatile String engineType = "webview_fast";

    // Counters
    public volatile long browserAdsBlocked = 0L;
    public volatile long browserPopupsBlocked = 0L;
    public volatile long browserDataSavedKB = 0L;

    private BrowserPrefs(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    public static BrowserPrefs get(Context ctx) {
        if (instance == null) {
            synchronized (BrowserPrefs.class) {
                if (instance == null) instance = new BrowserPrefs(ctx);
            }
        }
        return instance;
    }

    private synchronized void load() {
        themeId = sp.getString("themeId", "blue_light");
        bottomBarMode = sp.getBoolean("bottomBarMode", true);
        searchEngine = sp.getString("searchEngine", "google");
        adBlockEnabled = sp.getBoolean("adBlockEnabled", true);
        dataSaverEnabled = sp.getBoolean("dataSaverEnabled", false);
        dataSaverBlockImages = sp.getBoolean("dataSaverBlockImages", true);
        backgroundAudioEnabled = sp.getBoolean("backgroundAudioEnabled", true);
        desktopMode = sp.getBoolean("desktopMode", false);
        popupBlockEnabled = sp.getBoolean("popupBlockEnabled", true);
        darkWebEnabled = sp.getBoolean("darkWebEnabled", false);
        mediaSnifferEnabled = sp.getBoolean("mediaSnifferEnabled", true);
        traceEraseMode = sp.getString("traceEraseMode", "ask");
        eraseHistory = sp.getBoolean("eraseHistory", true);
        eraseCookies = sp.getBoolean("eraseCookies", true);
        eraseCache = sp.getBoolean("eraseCache", true);
        eraseTabs = sp.getBoolean("eraseTabs", true);
        idmThreads = Math.max(1, Math.min(16, sp.getInt("idmThreads", 8)));
        defaultSaveTarget = sp.getString("defaultSaveTarget", "downloads");
        customSubfolder = sp.getString("customSubfolder", "3arabyDownloads");
        vaultPinHash = sp.getString("vaultPinHash", "");
        engineType = sp.getString("engineType", "webview_fast");
        browserAdsBlocked = sp.getLong("browserAdsBlocked", 0L);
        browserPopupsBlocked = sp.getLong("browserPopupsBlocked", 0L);
        browserDataSavedKB = sp.getLong("browserDataSavedKB", 0L);
    }

    public synchronized void save() {
        sp.edit()
            .putString("themeId", themeId)
            .putBoolean("bottomBarMode", bottomBarMode)
            .putString("searchEngine", searchEngine)
            .putBoolean("adBlockEnabled", adBlockEnabled)
            .putBoolean("dataSaverEnabled", dataSaverEnabled)
            .putBoolean("dataSaverBlockImages", dataSaverBlockImages)
            .putBoolean("backgroundAudioEnabled", backgroundAudioEnabled)
            .putBoolean("desktopMode", desktopMode)
            .putBoolean("popupBlockEnabled", popupBlockEnabled)
            .putBoolean("darkWebEnabled", darkWebEnabled)
            .putBoolean("mediaSnifferEnabled", mediaSnifferEnabled)
            .putString("traceEraseMode", traceEraseMode)
            .putBoolean("eraseHistory", eraseHistory)
            .putBoolean("eraseCookies", eraseCookies)
            .putBoolean("eraseCache", eraseCache)
            .putBoolean("eraseTabs", eraseTabs)
            .putInt("idmThreads", Math.max(1, Math.min(16, idmThreads)))
            .putString("defaultSaveTarget", defaultSaveTarget)
            .putString("customSubfolder", customSubfolder)
            .putString("vaultPinHash", vaultPinHash)
            .putString("engineType", engineType)
            .putLong("browserAdsBlocked", browserAdsBlocked)
            .putLong("browserPopupsBlocked", browserPopupsBlocked)
            .putLong("browserDataSavedKB", browserDataSavedKB)
            .apply();
    }

    public boolean hasVaultPin() { return vaultPinHash != null && !vaultPinHash.isEmpty(); }
    public boolean verifyVaultPin(String pin) { return !hasVaultPin() || RuleStore.hashPin(pin).equals(vaultPinHash); }

    public synchronized void addHistory(String title, String url) {
        if (url == null || url.isEmpty() || url.startsWith("about:") || url.startsWith("file:")) return;
        try {
            JSONArray arr = new JSONArray(sp.getString("history_json", "[]"));
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("title", title != null && !title.isEmpty() ? title : url);
            item.put("url", url);
            item.put("t", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < arr.length() && next.length() < 80; i++) {
                JSONObject prev = arr.optJSONObject(i);
                if (prev != null && !url.equals(prev.optString("url"))) next.put(prev);
            }
            sp.edit().putString("history_json", next.toString()).apply();
        } catch (Exception ignored) {}
    }

    public String getHistoryJson() {
        return sp.getString("history_json", "[]");
    }

    public synchronized void clearHistory() {
        sp.edit().putString("history_json", "[]").apply();
    }

    public String getBookmarksJson() {
        String raw = sp.getString("bookmarks_json", "");
        if (raw != null && raw.length() > 2) return raw;
        return "["
            + "{\"title\":\"يوتيوب\",\"url\":\"https://m.youtube.com\",\"icon\":\"▶️\"},"
            + "{\"title\":\"جوجل\",\"url\":\"https://www.google.com\",\"icon\":\"🔍\"},"
            + "{\"title\":\"فيسبوك\",\"url\":\"https://m.facebook.com\",\"icon\":\"📘\"},"
            + "{\"title\":\"إنستجرام\",\"url\":\"https://www.instagram.com\",\"icon\":\"📸\"},"
            + "{\"title\":\"تيك توك\",\"url\":\"https://www.tiktok.com\",\"icon\":\"🎵\"},"
            + "{\"title\":\"X / تويتر\",\"url\":\"https://x.com\",\"icon\":\"𝕏\"},"
            + "{\"title\":\"ويكيبيديا\",\"url\":\"https://ar.wikipedia.org\",\"icon\":\"📚\"},"
            + "{\"title\":\"أخبار اليوم\",\"url\":\"https://news.google.com/?hl=ar&gl=EG\",\"icon\":\"📰\"}"
            + "]";
    }

    public synchronized void addBookmark(String title, String url) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(getBookmarksJson());
            JSONObject obj = new JSONObject();
            obj.put("title", title != null && !title.trim().isEmpty() ? title.trim() : url);
            obj.put("url", url.trim());
            obj.put("icon", "⭐");
            arr.put(obj);
            sp.edit().putString("bookmarks_json", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    public synchronized void removeBookmark(String url) {
        try {
            JSONArray arr = new JSONArray(getBookmarksJson());
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !url.equals(o.optString("url"))) next.put(o);
            }
            sp.edit().putString("bookmarks_json", next.toString()).apply();
        } catch (Exception ignored) {}
    }

    public String getCustomScriptsJson() {
        return sp.getString("custom_scripts_json", "[]");
    }

    public synchronized void saveCustomScriptsJson(String json) {
        sp.edit().putString("custom_scripts_json", json != null ? json : "[]").apply();
    }

    public String buildSearchUrl(String input) {
        String q = input != null ? input.trim() : "";
        if (q.isEmpty()) return "about:blank";
        if (q.startsWith("http://") || q.startsWith("https://")) return q;
        if (!q.contains(" ") && q.contains(".") && !q.startsWith(".")) return "https://" + q;
        String enc;
        try { enc = java.net.URLEncoder.encode(q, "UTF-8"); } catch (Exception e) { enc = q; }
        switch (searchEngine != null ? searchEngine : "google") {
            case "duckduckgo": return "https://duckduckgo.com/?q=" + enc;
            case "bing":       return "https://www.bing.com/search?q=" + enc;
            case "brave":      return "https://search.brave.com/search?q=" + enc;
            default:           return "https://www.google.com/search?q=" + enc;
        }
    }

    public JSONObject toJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("themeId", themeId);
            j.put("bottomBarMode", bottomBarMode);
            j.put("searchEngine", searchEngine);
            j.put("adBlockEnabled", adBlockEnabled);
            j.put("dataSaverEnabled", dataSaverEnabled);
            j.put("dataSaverBlockImages", dataSaverBlockImages);
            j.put("backgroundAudioEnabled", backgroundAudioEnabled);
            j.put("desktopMode", desktopMode);
            j.put("popupBlockEnabled", popupBlockEnabled);
            j.put("darkWebEnabled", darkWebEnabled);
            j.put("mediaSnifferEnabled", mediaSnifferEnabled);
            j.put("traceEraseMode", traceEraseMode);
            j.put("eraseHistory", eraseHistory);
            j.put("eraseCookies", eraseCookies);
            j.put("eraseCache", eraseCache);
            j.put("eraseTabs", eraseTabs);
            j.put("idmThreads", idmThreads);
            j.put("defaultSaveTarget", defaultSaveTarget);
            j.put("customSubfolder", customSubfolder);
            j.put("hasVaultPin", hasVaultPin());
            j.put("engineType", engineType);
            j.put("browserAdsBlocked", browserAdsBlocked);
            j.put("browserPopupsBlocked", browserPopupsBlocked);
            j.put("browserDataSavedKB", browserDataSavedKB);
        } catch (Exception ignored) {}
        return j;
    }
}
