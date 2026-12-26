package com.hamza.kemet.datacontrol;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Message;
import android.speech.tts.TextToSpeech;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 3araby Browser Pro — Integrated Multi-Tab Browser Companion to 3araby Data Saver v5.0 PRO.
 * Features:
 *  - Independent 2nd Launcher Icon + seamless 1-tap switch with 3araby Data Saver
 *  - 8 Themes (Aloha / Edge / Brave / Opera inspired) + Switchable Bottom/Top Bar
 *  - Built-in YouTube & Web AdBlocker (1-tap toggle) + Pop-up Shield + Encrypted DoH link
 *  - True Background Audio Playback when screen turns OFF or browser minimizes (any platform!)
 *  - IDM Multi-Threaded Segmented Downloader (4–16 threads) + Snaptube 4K–180p Media Sniffer & Extractor
 *  - Private Hidden PIN-Locked Vault (invisible to Gallery!) + Built-in Range-Seeking Media Player
 *  - Smart Trace Eraser on Exit (Ask Every Time OR Auto-Wipe; NEVER deletes Private Vault!)
 *  - Built-in Extension Store + Custom .user.js Userscripts (modular WebView engine, ready for future GeckoView swap)
 *  - 1-Tap Data Saver Mode, Reader Mode, Batch Grabber, Listen-to-Page TTS, Panic Button, Desktop Mode
 */
public final class BrowserActivity extends Activity {
    private static final String MOBILE_UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final String VAULT_VIRTUAL_HOST = "araby.vault.local";

    private static WeakReference<BrowserActivity> activeInstance = new WeakReference<>(null);

    public static void dispatchBackgroundMediaControl(String cmd) {
        BrowserActivity act = activeInstance.get();
        if (act != null) act.runOnUiThread(() -> act.handleBgMediaCommand(cmd));
    }

    private static final class BrowserTab {
        final String id = UUID.randomUUID().toString().substring(0, 8);
        final boolean incognito;
        final BackgroundAwareWebView webView;
        final Set<String> sniffedMedia = Collections.synchronizedSet(new LinkedHashSet<>());
        String title = "صفحة البداية";
        String url = "about:home";
        boolean showingHome = true;

        BrowserTab(BackgroundAwareWebView wv, boolean incognito) {
            this.webView = wv;
            this.incognito = incognito;
        }
    }

    private BrowserPrefs prefs;
    private RuleStore vpnStore;
    private IdmDownloadManager idm;
    private PrivateVaultManager vault;
    private final ExecutorService bgExec = Executors.newFixedThreadPool(3);
    private TextToSpeech tts;
    private boolean ttsReady = false;

    private final List<BrowserTab> tabs = new ArrayList<>();
    private int currentTabIdx = -1;

    // Native Chrome UI
    private LinearLayout rootCol;
    private FrameLayout contentFrame;
    private FrameLayout webContainer;
    private WebView panelWebView;
    private FrameLayout fullscreenContainer;
    private View customFullscreenView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private LinearLayout addressBarWrap;
    private EditText urlInput;
    private TextView lockIcon;
    private TextView reloadBtn;
    private ProgressBar progressBar;
    private LinearLayout bottomNav;
    private TextView btnBack, btnFwd, btnHome, btnAdBlock, btnDataSaver, btnMediaFab, btnTabs, btnMenu;

    private boolean panelVisible = true;
    private String lastBatchJson = "[]";
    private boolean vaultUnlockedThisSession = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstance = new WeakReference<>(this);
        prefs = BrowserPrefs.get(this);
        vpnStore = RuleStore.get(this);
        idm = IdmDownloadManager.get(this);
        vault = PrivateVaultManager.get(this);
        idm.setListener(() -> runOnUiThread(this::notifyPanelDownloadsUpdated));

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, 5101);
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] { android.Manifest.permission.WRITE_EXTERNAL_STORAGE }, 5102);
            }
        }

        initTts();
        buildNativeLayout();
        applyBrowserTheme();
        createNewTab(false, null);

        String incoming = extractIncomingUrl(getIntent());
        if (incoming != null && !incoming.isEmpty()) {
            loadUrlInCurrentTab(incoming);
        } else {
            openPanelSection("home");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String incoming = extractIncomingUrl(intent);
        if (incoming != null && !incoming.isEmpty()) {
            loadUrlInCurrentTab(incoming);
        }
    }

    private String extractIncomingUrl(Intent i) {
        if (i == null) return null;
        String extra = i.getStringExtra("url");
        if (extra != null && !extra.trim().isEmpty()) return extra.trim();
        Uri data = i.getData();
        if (data != null) return data.toString();
        return null;
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(this, status -> {
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true;
                    try { tts.setLanguage(new Locale("ar", "EG")); } catch (Exception ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void buildNativeLayout() {
        rootCol = new LinearLayout(this);
        rootCol.setOrientation(LinearLayout.VERTICAL);
        rootCol.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1) Address Bar
        addressBarWrap = new LinearLayout(this);
        addressBarWrap.setOrientation(LinearLayout.HORIZONTAL);
        addressBarWrap.setGravity(Gravity.CENTER_VERTICAL);
        addressBarWrap.setPadding(dp(8), dp(6), dp(8), dp(6));

        lockIcon = makeToolbarIcon("🔒", 15, v -> openPanelSection("settings"));
        addressBarWrap.addView(lockIcon);

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setHint("ابحث أو اكتب رابط موقع أو يوتيوب...");
        urlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        urlInput.setPadding(dp(12), dp(7), dp(12), dp(7));
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        urlLp.setMargins(dp(4), 0, dp(4), 0);
        urlInput.setLayoutParams(urlLp);
        urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                hideKeyboard();
                loadUrlInCurrentTab(urlInput.getText().toString());
                return true;
            }
            return false;
        });
        addressBarWrap.addView(urlInput);

        reloadBtn = makeToolbarIcon("↻", 18, v -> {
            BrowserTab t = getCurrentTab();
            if (t != null && !t.showingHome) t.webView.reload();
            else openPanelSection("home");
        });
        addressBarWrap.addView(reloadBtn);

        TextView saverAppBtn = makeToolbarIcon("🛡️", 16, v -> {
            startActivity(new Intent(this, MainActivity.class));
        });
        addressBarWrap.addView(saverAppBtn);

        // 2) Thin ProgressBar
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        progressBar.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        // 3) Center Content Frame (Live WebViews + Rich Panel WebView + Fullscreen Video Layer)
        contentFrame = new FrameLayout(this);
        contentFrame.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        webContainer = new FrameLayout(this);
        webContainer.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        contentFrame.addView(webContainer);

        panelWebView = new WebView(this);
        panelWebView.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        WebSettings pws = panelWebView.getSettings();
        pws.setJavaScriptEnabled(true);
        pws.setDomStorageEnabled(true);
        pws.setAllowFileAccess(true);
        pws.setMediaPlaybackRequiresUserGesture(false);
        pws.setUseWideViewPort(false);
        pws.setLoadWithOverviewMode(false);
        panelWebView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (u != null && VAULT_VIRTUAL_HOST.equals(u.getHost())) {
                    return serveVaultMediaStream(u, request.getRequestHeaders());
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
        panelWebView.addJavascriptInterface(new BrowserUiBridge(), "ArabyBrowserUI");
        panelWebView.loadUrl("file:///android_asset/www/browser_panel.html");
        contentFrame.addView(panelWebView);

        fullscreenContainer = new FrameLayout(this);
        fullscreenContainer.setBackgroundColor(Color.BLACK);
        fullscreenContainer.setVisibility(View.GONE);
        fullscreenContainer.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        contentFrame.addView(fullscreenContainer);

        // 4) Bottom Action Toolbar
        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setGravity(Gravity.CENTER_VERTICAL);
        bottomNav.setPadding(dp(4), dp(4), dp(4), dp(4));
        bottomNav.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));

        btnBack = makeNavBtn("◀", v -> {
            if (panelVisible && getCurrentTab() != null && !getCurrentTab().showingHome) {
                hidePanel();
                return;
            }
            BrowserTab t = getCurrentTab();
            if (t != null && !t.showingHome && t.webView.canGoBack()) t.webView.goBack();
            else openPanelSection("home");
        });
        btnFwd = makeNavBtn("▶", v -> {
            BrowserTab t = getCurrentTab();
            if (t != null && !t.showingHome && t.webView.canGoForward()) t.webView.goForward();
        });
        btnHome = makeNavBtn("🏠", v -> openPanelSection("home"));
        btnAdBlock = makeNavBtn("🛡️", v -> {
            prefs.adBlockEnabled = !prefs.adBlockEnabled;
            prefs.save();
            updateChromeButtons();
            Toast.makeText(this, prefs.adBlockEnabled ? "🛡️ مانع إعلانات يوتيوب والويب: شغال ✅" : "🛡️ مانع الإعلانات: متوقف", Toast.LENGTH_SHORT).show();
            BrowserTab t = getCurrentTab();
            if (t != null && !t.showingHome) t.webView.reload();
        });
        btnDataSaver = makeNavBtn("💧", v -> {
            prefs.dataSaverEnabled = !prefs.dataSaverEnabled;
            prefs.save();
            applySettingsToAllTabs();
            updateChromeButtons();
            Toast.makeText(this, prefs.dataSaverEnabled ? "💧 وضع توفير البيانات: شغال (حجب صور وفيديو تلقائي)" : "💧 توفير البيانات: متوقف", Toast.LENGTH_SHORT).show();
            BrowserTab t = getCurrentTab();
            if (t != null && !t.showingHome) t.webView.reload();
        });
        btnMediaFab = makeNavBtn("⬇️", v -> openSnaptubeDownloaderForCurrentPage());
        btnTabs = makeNavBtn("1", v -> openPanelSection("tabs"));
        btnMenu = makeNavBtn("☰", v -> openPanelSection("menu"));

        for (View b : new View[] { btnBack, btnFwd, btnHome, btnAdBlock, btnDataSaver, btnMediaFab, btnTabs, btnMenu }) {
            bottomNav.addView(b);
        }

        assembleChromeOrder();
        setContentView(rootCol);
    }

    private void assembleChromeOrder() {
        rootCol.removeAllViews();
        if (prefs.bottomBarMode) {
            rootCol.addView(progressBar);
            rootCol.addView(contentFrame);
            rootCol.addView(addressBarWrap);
            rootCol.addView(bottomNav);
        } else {
            rootCol.addView(addressBarWrap);
            rootCol.addView(progressBar);
            rootCol.addView(contentFrame);
            rootCol.addView(bottomNav);
        }
    }

    private TextView makeToolbarIcon(String txt, float spSize, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, spSize);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(8), dp(6), dp(8), dp(6));
        tv.setOnClickListener(click);
        return tv;
    }

    private TextView makeNavBtn(String txt, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        tv.setOnClickListener(click);
        return tv;
    }

    /** Serves hidden Private Vault files to the in-app media player with HTTP Range seeking support (never exposes to Gallery!). */
    private WebResourceResponse serveVaultMediaStream(Uri u, Map<String, String> reqHeaders) {
        try {
            List<String> segs = u.getPathSegments();
            if (segs == null || segs.size() < 2) return null;
            String id = segs.get(1);
            File f = vault.getVaultFile(id);
            JSONObject meta = vault.getVaultMeta(id);
            if (f == null || !f.exists()) return null;
            String mime = meta != null ? meta.optString("mime", "video/mp4") : "video/mp4";
            long len = f.length();
            String range = reqHeaders != null ? reqHeaders.get("Range") : null;
            if (range == null && reqHeaders != null) range = reqHeaders.get("range");

            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            headers.put("Access-Control-Allow-Origin", "*");

            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring(6).trim();
                String[] parts = spec.split("-");
                long start = parts.length > 0 && !parts[0].isEmpty() ? Long.parseLong(parts[0]) : 0L;
                long end = (parts.length > 1 && !parts[1].isEmpty()) ? Long.parseLong(parts[1]) : (len - 1L);
                if (end >= len) end = len - 1L;
                long contentLen = Math.max(0L, end - start + 1L);
                FileInputStream fis = new FileInputStream(f);
                fis.skip(start);
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
                headers.put("Content-Length", String.valueOf(contentLen));
                return new WebResourceResponse(mime, "UTF-8", 206, "Partial Content", headers, fis);
            }
            headers.put("Content-Length", String.valueOf(len));
            return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, new FileInputStream(f));
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private BrowserTab createNewTab(boolean incognito, String initialUrl) {
        BackgroundAwareWebView wv = new BackgroundAwareWebView(this);
        wv.setKeepPlayingInBackground(prefs.backgroundAudioEnabled);
        wv.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(!incognito);
        ws.setDatabaseEnabled(!incognito);
        ws.setSupportMultipleWindows(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        applyTabSettings(wv, incognito);

        final BrowserTab tab = new BrowserTab(wv, incognito);
        wv.addJavascriptInterface(new PageBridge(tab), "ArabyBrowserBridge");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (u == null) return false;
                String scheme = u.getScheme() != null ? u.getScheme().toLowerCase(Locale.US) : "";
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    if (prefs.adBlockEnabled && AdBlockList.isBrowserAdUrl(u.toString())) {
                        prefs.browserAdsBlocked++;
                        return true;
                    }
                    return false;
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (u == null) return null;
                String urlStr = u.toString();

                // 1) AdBlock & YouTube Ad Shield
                if (prefs.adBlockEnabled && AdBlockList.isBrowserAdUrl(urlStr)) {
                    prefs.browserAdsBlocked++;
                    prefs.browserDataSavedKB += 35;
                    return new WebResourceResponse("text/plain", "UTF-8", 204, "No Content", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
                }

                // 2) Built-in Browser Data Saver (blocks heavy web fonts & tracking scripts)
                if (prefs.dataSaverEnabled) {
                    String low = urlStr.toLowerCase(Locale.US);
                    if (low.endsWith(".woff2") || low.endsWith(".woff") || low.endsWith(".ttf") || low.endsWith(".gif")) {
                        prefs.browserDataSavedKB += 80;
                        return new WebResourceResponse("text/plain", "UTF-8", 204, "Saved", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
                    }
                }

                // 3) Live Snaptube Media Sniffer
                if (prefs.mediaSnifferEnabled && MediaExtractorHelper.isLikelyMediaUrl(urlStr)) {
                    if (tab.sniffedMedia.add(urlStr)) {
                        runOnUiThread(() -> updateChromeButtons());
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                tab.url = url != null ? url : "";
                tab.showingHome = false;
                tab.sniffedMedia.clear();
                if (tab == getCurrentTab()) {
                    urlInput.setText(tab.url);
                    lockIcon.setText(tab.incognito ? "🕵️" : (tab.url.startsWith("https://") ? "🔒" : "⚠️"));
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(12);
                    updateChromeButtons();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                tab.url = url != null ? url : tab.url;
                tab.title = view.getTitle() != null && !view.getTitle().isEmpty() ? view.getTitle() : tab.url;
                if (!tab.incognito) prefs.addHistory(tab.title, tab.url);
                view.evaluateJavascript(BrowserExtensionStore.buildPageInjectionJs(prefs), null);
                if (tab == getCurrentTab()) {
                    urlInput.setText(tab.url);
                    progressBar.setVisibility(View.GONE);
                    updateChromeButtons();
                }
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (tab == getCurrentTab() && !panelVisible) {
                    progressBar.setProgress(newProgress);
                    progressBar.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
                }
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title != null && !title.isEmpty()) tab.title = title;
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (prefs.popupBlockEnabled && !isUserGesture) {
                    prefs.browserPopupsBlocked++;
                    runOnUiThread(() -> Toast.makeText(BrowserActivity.this, "🚫 تم منع نافذة منبثقة مزعجة!", Toast.LENGTH_SHORT).show());
                    return false;
                }
                WebView.HitTestResult hr = view.getHitTestResult();
                if (hr != null && hr.getExtra() != null && hr.getExtra().startsWith("http")) {
                    createNewTab(tab.incognito, hr.getExtra());
                }
                return false;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customFullscreenView != null) { callback.onCustomViewHidden(); return; }
                customFullscreenView = view;
                customViewCallback = callback;
                fullscreenContainer.addView(view);
                fullscreenContainer.setVisibility(View.VISIBLE);
            }

            @Override
            public void onHideCustomView() {
                if (customFullscreenView == null) return;
                fullscreenContainer.removeView(customFullscreenView);
                fullscreenContainer.setVisibility(View.GONE);
                customFullscreenView = null;
                if (customViewCallback != null) customViewCallback.onCustomViewHidden();
            }
        });

        wv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                String fname = URLUtil.guessFileName(url, contentDisposition, mimetype);
                openDownloadConfirmPanel(url, "", fname, mimetype, contentLength, "ملف مباشر");
            }
        });

        tabs.add(tab);
        switchToTab(tabs.size() - 1);
        if (initialUrl != null && !initialUrl.isEmpty()) {
            loadUrlInCurrentTab(initialUrl);
        }
        return tab;
    }

    private void applyTabSettings(BackgroundAwareWebView wv, boolean incognito) {
        WebSettings ws = wv.getSettings();
        ws.setUserAgentString(prefs.desktopMode ? DESKTOP_UA : MOBILE_UA);
        ws.setBlockNetworkImage(prefs.dataSaverEnabled && prefs.dataSaverBlockImages);
        ws.setCacheMode(incognito ? WebSettings.LOAD_NO_CACHE : WebSettings.LOAD_DEFAULT);
        wv.setKeepPlayingInBackground(prefs.backgroundAudioEnabled);
    }

    private void applySettingsToAllTabs() {
        for (BrowserTab t : tabs) applyTabSettings(t.webView, t.incognito);
    }

    private BrowserTab getCurrentTab() {
        if (currentTabIdx < 0 || currentTabIdx >= tabs.size()) return null;
        return tabs.get(currentTabIdx);
    }

    private void switchToTab(int idx) {
        if (idx < 0 || idx >= tabs.size()) return;
        currentTabIdx = idx;
        webContainer.removeAllViews();
        BrowserTab t = tabs.get(idx);
        webContainer.addView(t.webView);
        if (t.showingHome) {
            urlInput.setText("");
            lockIcon.setText(t.incognito ? "🕵️" : "🌐");
            openPanelSection("home");
        } else {
            urlInput.setText(t.url);
            lockIcon.setText(t.incognito ? "🕵️" : (t.url.startsWith("https://") ? "🔒" : "⚠️"));
            hidePanel();
        }
        updateChromeButtons();
    }

    private void closeTabAt(int idx) {
        if (idx < 0 || idx >= tabs.size()) return;
        BrowserTab removed = tabs.remove(idx);
        removed.webView.stopLoading();
        removed.webView.destroy();
        if (tabs.isEmpty()) {
            createNewTab(false, null);
        } else {
            switchToTab(Math.min(idx, tabs.size() - 1));
        }
        updateChromeButtons();
    }

    private void loadUrlInCurrentTab(String rawInput) {
        BrowserTab t = getCurrentTab();
        if (t == null) t = createNewTab(false, null);
        String url = prefs.buildSearchUrl(rawInput);
        if ("about:blank".equals(url)) return;
        t.showingHome = false;
        t.url = url;
        urlInput.setText(url);
        hidePanel();
        t.webView.loadUrl(url);
        updateChromeButtons();
    }

    private void openPanelSection(String section) {
        panelVisible = true;
        panelWebView.setVisibility(View.VISIBLE);
        progressBar.setVisibility(View.GONE);
        String safe = section.replace("'", "");
        panelWebView.evaluateJavascript("window.__openSection && window.__openSection('" + safe + "')", null);
        updateChromeButtons();
    }

    private void hidePanel() {
        panelVisible = false;
        panelWebView.setVisibility(View.GONE);
        updateChromeButtons();
    }

    private void openSnaptubeDownloaderForCurrentPage() {
        openPanelSection("snaptube");
        BrowserTab t = getCurrentTab();
        final String curUrl = (t != null && !t.showingHome) ? t.url : "";
        final String curTitle = (t != null) ? t.title : "3araby_video";
        final List<String> sniffed = (t != null) ? new ArrayList<>(t.sniffedMedia) : Collections.emptyList();
        if (!curUrl.isEmpty()) {
            triggerMediaExtractAsync(curUrl, curTitle, sniffed);
        }
    }

    private void triggerMediaExtractAsync(String url, String title, List<String> sniffed) {
        panelWebView.evaluateJavascript("window.__setSnaptubeLoading && window.__setSnaptubeLoading(" + JSONObject.quote(url) + ")", null);
        bgExec.execute(() -> {
            JSONObject res = MediaExtractorHelper.extractMediaOptions(url, title, sniffed);
            final String js = res.toString();
            runOnUiThread(() -> panelWebView.evaluateJavascript("window.__onSnaptubeExtracted && window.__onSnaptubeExtracted(" + js + ")", null));
        });
    }

    private void openDownloadConfirmPanel(String url, String audioUrl, String fileName, String mime, long size, String quality) {
        try {
            JSONObject j = new JSONObject();
            j.put("url", url);
            j.put("audioUrl", audioUrl != null ? audioUrl : "");
            j.put("fileName", fileName);
            j.put("mime", mime != null ? mime : "");
            j.put("size", size);
            j.put("quality", quality != null ? quality : "");
            openPanelSection("snaptube");
            panelWebView.evaluateJavascript("window.__openDirectDownloadPrompt && window.__openDirectDownloadPrompt(" + j.toString() + ")", null);
        } catch (Exception ignored) {}
    }

    private void notifyPanelDownloadsUpdated() {
        if (panelWebView != null) {
            panelWebView.evaluateJavascript("window.__onDownloadsUpdated && window.__onDownloadsUpdated()", null);
        }
    }

    private void updateChromeButtons() {
        BrowserTab t = getCurrentTab();
        btnTabs.setText("[" + tabs.size() + "]");
        int mediaCnt = t != null ? t.sniffedMedia.size() : 0;
        boolean hasYt = t != null && !t.showingHome && !MediaExtractorHelper.extractYouTubeId(t.url).isEmpty();
        if (mediaCnt > 0 || hasYt) {
            btnMediaFab.setText("⬇️" + Math.max(1, mediaCnt));
            btnMediaFab.setTextColor(0xFFEF4444);
        } else {
            btnMediaFab.setText("⬇️");
            btnMediaFab.setTextColor(getThemeTextColor());
        }
        btnAdBlock.setAlpha(prefs.adBlockEnabled ? 1.0f : 0.42f);
        btnDataSaver.setAlpha(prefs.dataSaverEnabled ? 1.0f : 0.42f);
        btnBack.setAlpha((t != null && !t.showingHome && t.webView.canGoBack()) || (panelVisible && t != null && !t.showingHome) ? 1.0f : 0.45f);
        btnFwd.setAlpha((t != null && !t.showingHome && t.webView.canGoForward()) ? 1.0f : 0.45f);
    }

    private int getThemeTextColor() {
        String th = prefs.themeId != null ? prefs.themeId : "blue_light";
        return ("blue_light".equals(th) || "emerald_light".equals(th) || "paper_sepia".equals(th)) ? 0xFF0F172A : 0xFFF8FAFC;
    }

    private void applyBrowserTheme() {
        String th = prefs.themeId != null ? prefs.themeId : "blue_light";
        int barBg = 0xFFFFFFFF, inputBg = 0xFFEFF6FF, statusBg = 0xFF1D4ED8, textCol = 0xFF0F172A;
        switch (th) {
            case "royal_dark":    barBg = 0xFF0D182D; inputBg = 0xFF1E293B; statusBg = 0xFF070D19; textCol = 0xFFF8FAFC; break;
            case "amoled_black":  barBg = 0xFF000000; inputBg = 0xFF141414; statusBg = 0xFF000000; textCol = 0xFFFFFFFF; break;
            case "emerald_light": barBg = 0xFFFFFFFF; inputBg = 0xFFECFDF5; statusBg = 0xFF047857; textCol = 0xFF064E3B; break;
            case "violet_dark":   barBg = 0xFF1E1145; inputBg = 0xFF2E1065; statusBg = 0xFF130B2E; textCol = 0xFFF5F3FF; break;
            case "opera_crimson": barBg = 0xFF1C0C14; inputBg = 0xFF311221; statusBg = 0xFFBE123C; textCol = 0xFFFFF1F2; break;
            case "brave_orange":  barBg = 0xFF1B1310; inputBg = 0xFF2C1E17; statusBg = 0xFFEA580C; textCol = 0xFFFFF7ED; break;
            case "paper_sepia":   barBg = 0xFFFBF6EA; inputBg = 0xFFF1E7D2; statusBg = 0xFF92400E; textCol = 0xFF292524; break;
            default:              barBg = 0xFFFFFFFF; inputBg = 0xFFEFF6FF; statusBg = 0xFF1D4ED8; textCol = 0xFF0F172A; break;
        }
        addressBarWrap.setBackgroundColor(barBg);
        bottomNav.setBackgroundColor(barBg);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(inputBg);
        gd.setCornerRadius(dp(20));
        urlInput.setBackground(gd);
        urlInput.setTextColor(textCol);
        urlInput.setHintTextColor(0xFF94A3B8);
        for (TextView tv : new TextView[] { lockIcon, reloadBtn, btnBack, btnFwd, btnHome, btnAdBlock, btnDataSaver, btnTabs, btnMenu }) {
            tv.setTextColor(textCol);
        }
        try {
            Window w = getWindow();
            w.setStatusBarColor(statusBg);
            w.setNavigationBarColor(barBg);
        } catch (Throwable ignored) {}
        if (panelWebView != null) {
            panelWebView.evaluateJavascript("window.__applyBrowserTheme && window.__applyBrowserTheme('" + th + "')", null);
        }
        updateChromeButtons();
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
        } catch (Exception ignored) {}
    }

    /** Keeps HTML5 video/audio alive in background when user locks screen or minimizes browser! */
    @Override
    protected void onPause() {
        super.onPause();
        BrowserTab t = getCurrentTab();
        if (prefs.backgroundAudioEnabled && t != null && !t.showingHome) {
            t.webView.evaluateJavascript(
                "(function(){var m=document.querySelectorAll('video,audio');for(var i=0;i<m.length;i++){if(!m[i].paused&&!m[i].ended)return 'PLAYING';}return 'IDLE';})()",
                val -> {
                    if (val != null && val.contains("PLAYING")) {
                        startBackgroundMediaService(t.title);
                    }
                });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (BackgroundMediaService.isPlayingBackground) {
            try { stopService(new Intent(this, BackgroundMediaService.class)); } catch (Exception ignored) {}
        }
        if (panelWebView != null) {
            panelWebView.post(() -> panelWebView.evaluateJavascript("window.refreshState && refreshState()", null));
        }
    }

    private void startBackgroundMediaService(String title) {
        try {
            Intent i = new Intent(this, BackgroundMediaService.class).setAction(BackgroundMediaService.ACTION_START);
            i.putExtra(BackgroundMediaService.EXTRA_TITLE, title != null ? title : "صوت الفيديو يعمل بالخلفية");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
    }

    private void handleBgMediaCommand(String cmd) {
        BrowserTab t = getCurrentTab();
        if (t == null) return;
        if ("pause".equals(cmd)) {
            t.webView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){m.pause();});", null);
        } else if ("toggle".equals(cmd)) {
            t.webView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){if(m.paused)m.play();else m.pause();});", null);
        }
    }

    /** Executes Smart Trace Eraser (history/cookies/cache/tabs) — NEVER touches Private Vault or saved Downloads! */
    private void executeTraceEraser(boolean hist, boolean cookies, boolean cache, boolean closeTabs, boolean finishAfter) {
        if (hist) prefs.clearHistory();
        if (cookies) {
            try { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
            try { WebStorage.getInstance().deleteAllData(); } catch (Throwable ignored) {}
        }
        if (cache) {
            for (BrowserTab t : tabs) {
                try { t.webView.clearCache(true); t.webView.clearFormData(); t.webView.clearHistory(); } catch (Throwable ignored) {}
            }
        }
        if (closeTabs) {
            for (BrowserTab t : new ArrayList<>(tabs)) {
                try { t.webView.stopLoading(); t.webView.destroy(); } catch (Throwable ignored) {}
            }
            tabs.clear();
            currentTabIdx = -1;
            if (!finishAfter) createNewTab(false, null);
        }
        vaultUnlockedThisSession = false;
        Toast.makeText(this, "🧹 تم مسح الأثر بالكامل (المجلد الآمن والتحميلات محفوظة بأمان 🔒)", Toast.LENGTH_SHORT).show();
        if (finishAfter) {
            try { stopService(new Intent(this, BackgroundMediaService.class)); } catch (Exception ignored) {}
            finish();
        }
    }

    @Override
    public void onBackPressed() {
        if (customFullscreenView != null) {
            BrowserTab t = getCurrentTab();
            if (t != null) t.webView.getWebChromeClient().onHideCustomView();
            return;
        }
        BrowserTab t = getCurrentTab();
        if (panelVisible && t != null && !t.showingHome) {
            hidePanel();
            return;
        }
        if (!panelVisible && t != null && t.webView.canGoBack()) {
            t.webView.goBack();
            return;
        }
        if (!panelVisible) {
            openPanelSection("home");
            return;
        }
        // Exiting Browser: honor Smart Trace Eraser!
        if ("auto".equals(prefs.traceEraseMode)) {
            executeTraceEraser(prefs.eraseHistory, prefs.eraseCookies, prefs.eraseCache, prefs.eraseTabs, true);
        } else if ("ask".equals(prefs.traceEraseMode)) {
            openPanelSection("exit_eraser");
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        prefs.save();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} }
        bgExec.shutdownNow();
        super.onDestroy();
    }

    /* ==================== PAGE-INJECTED JS BRIDGE ==================== */
    private final class PageBridge {
        final BrowserTab owner;
        PageBridge(BrowserTab t) { this.owner = t; }

        @JavascriptInterface
        public void onPopupBlocked(String url) {
            prefs.browserPopupsBlocked++;
        }

        @JavascriptInterface
        public void onDomMediaFound(String urlsJson) {
            try {
                JSONArray arr = new JSONArray(urlsJson);
                boolean added = false;
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i, "");
                    if (u.startsWith("http") && owner.sniffedMedia.add(u)) added = true;
                }
                if (added) runOnUiThread(BrowserActivity.this::updateChromeButtons);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void onBatchItemsFound(String itemsJson) {
            lastBatchJson = itemsJson != null ? itemsJson : "[]";
            runOnUiThread(() -> {
                openPanelSection("batch");
                panelWebView.evaluateJavascript("window.__onBatchReady && window.__onBatchReady(" + lastBatchJson + ")", null);
            });
        }
    }

    /* ==================== BROWSER PANEL HTML UI BRIDGE ==================== */
    private final class BrowserUiBridge {
        @JavascriptInterface
        public String getStateJson() {
            JSONObject root = new JSONObject();
            try {
                root.put("prefs", prefs.toJson());
                root.put("vpnRunning", DataThrottleVpnService.isRunning);
                root.put("dohEnabled", vpnStore.dohEnabled);
                root.put("vaultUnlocked", !prefs.hasVaultPin() || vaultUnlockedThisSession);
                boolean batEx = true;
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(android.content.Context.POWER_SERVICE);
                        batEx = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
                    }
                } catch (Throwable ignored) {}
                boolean notifOk = Build.VERSION.SDK_INT < 33
                        || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                root.put("isBatteryExempt", batEx);
                root.put("hasNotifPerm", notifOk);
                BrowserTab cur = getCurrentTab();
                root.put("currentUrl", cur != null && !cur.showingHome ? cur.url : "");
                root.put("currentTitle", cur != null ? cur.title : "");
                root.put("sniffedCount", cur != null ? cur.sniffedMedia.size() : 0);

                JSONArray tArr = new JSONArray();
                for (int i = 0; i < tabs.size(); i++) {
                    BrowserTab t = tabs.get(i);
                    JSONObject tj = new JSONObject();
                    tj.put("index", i);
                    tj.put("id", t.id);
                    tj.put("title", t.title);
                    tj.put("url", t.url);
                    tj.put("incognito", t.incognito);
                    tj.put("active", i == currentTabIdx);
                    tArr.put(tj);
                }
                root.put("tabs", tArr);
            } catch (Exception ignored) {}
            return root.toString();
        }

        @JavascriptInterface public String getBookmarksJson() { return prefs.getBookmarksJson(); }
        @JavascriptInterface public void addBookmark(String title, String url) { prefs.addBookmark(title, url); }
        @JavascriptInterface public void removeBookmark(String url) { prefs.removeBookmark(url); }
        @JavascriptInterface public String getHistoryJson() { return prefs.getHistoryJson(); }
        @JavascriptInterface public void clearHistoryNow() { prefs.clearHistory(); }

        @JavascriptInterface
        public void navigate(String input) {
            runOnUiThread(() -> loadUrlInCurrentTab(input));
        }

        @JavascriptInterface
        public void closePanel() {
            runOnUiThread(() -> {
                BrowserTab t = getCurrentTab();
                if (t != null && !t.showingHome) hidePanel();
            });
        }

        @JavascriptInterface
        public void newTab(boolean incognito, String url) {
            runOnUiThread(() -> createNewTab(incognito, url));
        }

        @JavascriptInterface
        public void selectTab(int idx) {
            runOnUiThread(() -> switchToTab(idx));
        }

        @JavascriptInterface
        public void closeTab(int idx) {
            runOnUiThread(() -> closeTabAt(idx));
        }

        @JavascriptInterface
        public void updatePrefs(String jsonStr) {
            try {
                JSONObject j = new JSONObject(jsonStr);
                boolean barChanged = false;
                if (j.has("themeId")) prefs.themeId = j.optString("themeId", "blue_light");
                if (j.has("bottomBarMode")) {
                    boolean next = j.optBoolean("bottomBarMode", true);
                    if (next != prefs.bottomBarMode) { prefs.bottomBarMode = next; barChanged = true; }
                }
                if (j.has("searchEngine")) prefs.searchEngine = j.optString("searchEngine", "google");
                if (j.has("adBlockEnabled")) prefs.adBlockEnabled = j.optBoolean("adBlockEnabled", true);
                if (j.has("dataSaverEnabled")) prefs.dataSaverEnabled = j.optBoolean("dataSaverEnabled", false);
                if (j.has("dataSaverBlockImages")) prefs.dataSaverBlockImages = j.optBoolean("dataSaverBlockImages", true);
                if (j.has("backgroundAudioEnabled")) prefs.backgroundAudioEnabled = j.optBoolean("backgroundAudioEnabled", true);
                if (j.has("desktopMode")) prefs.desktopMode = j.optBoolean("desktopMode", false);
                if (j.has("popupBlockEnabled")) prefs.popupBlockEnabled = j.optBoolean("popupBlockEnabled", true);
                if (j.has("darkWebEnabled")) prefs.darkWebEnabled = j.optBoolean("darkWebEnabled", false);
                if (j.has("mediaSnifferEnabled")) prefs.mediaSnifferEnabled = j.optBoolean("mediaSnifferEnabled", true);
                if (j.has("traceEraseMode")) prefs.traceEraseMode = j.optString("traceEraseMode", "ask");
                if (j.has("eraseHistory")) prefs.eraseHistory = j.optBoolean("eraseHistory", true);
                if (j.has("eraseCookies")) prefs.eraseCookies = j.optBoolean("eraseCookies", true);
                if (j.has("eraseCache")) prefs.eraseCache = j.optBoolean("eraseCache", true);
                if (j.has("eraseTabs")) prefs.eraseTabs = j.optBoolean("eraseTabs", true);
                if (j.has("idmThreads")) prefs.idmThreads = Math.max(1, Math.min(16, j.optInt("idmThreads", 8)));
                if (j.has("defaultSaveTarget")) prefs.defaultSaveTarget = j.optString("defaultSaveTarget", "downloads");
                if (j.has("customSubfolder")) prefs.customSubfolder = j.optString("customSubfolder", "3arabyDownloads");
                prefs.save();

                if (j.has("dohEnabled")) {
                    vpnStore.dohEnabled = j.optBoolean("dohEnabled", false);
                    vpnStore.saveSettings();
                    if (DataThrottleVpnService.isRunning) {
                        Intent ri = new Intent(BrowserActivity.this, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_RECONFIGURE);
                        try { startService(ri); } catch (Exception ignored) {}
                    }
                }
                final boolean reLayout = barChanged;
                runOnUiThread(() -> {
                    if (reLayout) assembleChromeOrder();
                    applySettingsToAllTabs();
                    applyBrowserTheme();
                });
            } catch (Exception ignored) {}
        }

        /* ----- Extensions Store ----- */
        @JavascriptInterface
        public String getExtensionsJson() {
            return BrowserExtensionStore.getExtensionsCatalogJson(prefs, vpnStore);
        }

        @JavascriptInterface
        public void toggleExtension(String id, boolean enabled) {
            try {
                if ("adblock".equals(id)) prefs.adBlockEnabled = enabled;
                else if ("popup".equals(id)) prefs.popupBlockEnabled = enabled;
                else if ("bgaudio".equals(id)) prefs.backgroundAudioEnabled = enabled;
                else if ("sniffer".equals(id)) prefs.mediaSnifferEnabled = enabled;
                else if ("darkweb".equals(id)) prefs.darkWebEnabled = enabled;
                else if ("datasaver".equals(id)) prefs.dataSaverEnabled = enabled;
                else if ("desktop".equals(id)) prefs.desktopMode = enabled;
                else if ("doh".equals(id)) {
                    vpnStore.dohEnabled = enabled;
                    vpnStore.saveSettings();
                    if (DataThrottleVpnService.isRunning) {
                        startService(new Intent(BrowserActivity.this, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_RECONFIGURE));
                    }
                } else {
                    JSONArray arr = new JSONArray(prefs.getCustomScriptsJson());
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null && id.equals(o.optString("id"))) o.put("enabled", enabled);
                    }
                    prefs.saveCustomScriptsJson(arr.toString());
                }
                prefs.save();
                runOnUiThread(() -> {
                    applySettingsToAllTabs();
                    updateChromeButtons();
                });
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public boolean addCustomExtension(String name, String code) {
            if (name == null || name.trim().isEmpty() || code == null || code.trim().isEmpty()) return false;
            try {
                JSONArray arr = new JSONArray(prefs.getCustomScriptsJson());
                JSONObject o = new JSONObject();
                o.put("id", "usr_" + System.currentTimeMillis());
                o.put("name", "🧩 " + name.trim());
                o.put("desc", "إضافة Userscript مخصصة (.user.js)");
                o.put("code", code.trim());
                o.put("enabled", true);
                arr.put(o);
                prefs.saveCustomScriptsJson(arr.toString());
                return true;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public void deleteCustomExtension(String id) {
            try {
                JSONArray arr = new JSONArray(prefs.getCustomScriptsJson());
                JSONArray next = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && !id.equals(o.optString("id"))) next.put(o);
                }
                prefs.saveCustomScriptsJson(next.toString());
            } catch (Exception ignored) {}
        }

        /* ----- Snaptube Extractor & IDM Multi-Thread Downloads ----- */
        @JavascriptInterface
        public void extractMediaUrl(String rawUrl) {
            runOnUiThread(() -> {
                BrowserTab t = getCurrentTab();
                List<String> sn = (t != null && rawUrl != null && rawUrl.equals(t.url)) ? new ArrayList<>(t.sniffedMedia) : Collections.emptyList();
                triggerMediaExtractAsync(rawUrl, t != null ? t.title : "3araby_video", sn);
            });
        }

        @JavascriptInterface
        public String startIdmDownload(String url, String audioUrl, String fileName, String mime, String target, String quality, int threads) {
            String realTarget = "custom".equals(target) ? prefs.customSubfolder : target;
            IdmDownloadManager.DownloadTask task = idm.enqueue(url, audioUrl, fileName, mime, realTarget, quality, threads > 0 ? threads : prefs.idmThreads);
            runOnUiThread(() -> Toast.makeText(BrowserActivity.this,
                    "vault".equals(realTarget) ? "🔒 بدأ التحميل المقسّم إلى المجلد الآمن!" : "⬇️ بدأ التحميل السريع IDM (" + task.threads + " أجزاء)!",
                    Toast.LENGTH_SHORT).show());
            return task.id;
        }

        @JavascriptInterface public String getDownloadsJson() { return idm.getTasksJson(); }
        @JavascriptInterface public void pauseDownload(String id) { idm.pause(id); }
        @JavascriptInterface public void resumeDownload(String id) { idm.resume(id); }
        @JavascriptInterface public void cancelDownload(String id) { idm.cancel(id); }
        @JavascriptInterface public void removeDownload(String id) { idm.removeTask(id); }

        /* ----- Private Hidden Vault ----- */
        @JavascriptInterface
        public boolean unlockVault(String pin) {
            if (prefs.verifyVaultPin(pin)) { vaultUnlockedThisSession = true; return true; }
            return false;
        }

        @JavascriptInterface
        public boolean setVaultPin(String newPin, String currentPin) {
            if (prefs.hasVaultPin() && !prefs.verifyVaultPin(currentPin)) return false;
            if (newPin == null || newPin.trim().length() < 4) return false;
            prefs.vaultPinHash = RuleStore.hashPin(newPin.trim());
            prefs.save();
            vaultUnlockedThisSession = true;
            return true;
        }

        @JavascriptInterface
        public boolean clearVaultPin(String currentPin) {
            if (!prefs.verifyVaultPin(currentPin)) return false;
            prefs.vaultPinHash = "";
            prefs.save();
            vaultUnlockedThisSession = true;
            return true;
        }

        @JavascriptInterface
        public String getVaultItemsJson() {
            if (prefs.hasVaultPin() && !vaultUnlockedThisSession) return "[]";
            return vault.listVaultItemsJson();
        }

        @JavascriptInterface
        public String getVaultMediaUrl(String id) {
            return "https://" + VAULT_VIRTUAL_HOST + "/file/" + id;
        }

        @JavascriptInterface
        public boolean deleteVaultItem(String id) {
            if (prefs.hasVaultPin() && !vaultUnlockedThisSession) return false;
            return vault.deleteVaultItem(id);
        }

        @JavascriptInterface
        public String exportVaultItem(String id) {
            if (prefs.hasVaultPin() && !vaultUnlockedThisSession) return "";
            return vault.exportToPublicDownloads(id);
        }

        /* ----- Extra Pro Tools (Reader, Batch Grabber, TTS, Translate, Trace Eraser, Panic, Data Saver App) ----- */
        @JavascriptInterface
        public void runReaderMode() {
            runOnUiThread(() -> {
                BrowserTab t = getCurrentTab();
                if (t != null && !t.showingHome) {
                    hidePanel();
                    t.webView.evaluateJavascript(BrowserExtensionStore.getReaderModeJs(), null);
                }
            });
        }

        @JavascriptInterface
        public void runBatchGrabber() {
            runOnUiThread(() -> {
                BrowserTab t = getCurrentTab();
                if (t != null && !t.showingHome) {
                    t.webView.evaluateJavascript(BrowserExtensionStore.getBatchGrabberJs(), null);
                } else {
                    Toast.makeText(BrowserActivity.this, "افتح صفحة موقع أولاً لسحب الصور والملفات", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void translateCurrentPage() {
            runOnUiThread(() -> {
                BrowserTab t = getCurrentTab();
                if (t != null && !t.showingHome && t.url.startsWith("http")) {
                    try {
                        String enc = java.net.URLEncoder.encode(t.url, "UTF-8");
                        loadUrlInCurrentTab("https://translate.google.com/translate?sl=auto&tl=ar&u=" + enc);
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void speakCurrentPage() {
            runOnUiThread(() -> {
                BrowserTab t = getCurrentTab();
                if (t == null || t.showingHome) return;
                if (tts != null && tts.isSpeaking()) {
                    tts.stop();
                    Toast.makeText(BrowserActivity.this, "🔇 تم إيقاف القراءة الصوتية", Toast.LENGTH_SHORT).show();
                    return;
                }
                t.webView.evaluateJavascript("(function(){return (document.body&&document.body.innerText||'').slice(0,2500);})()", val -> {
                    if (ttsReady && val != null && val.length() > 4) {
                        String clean = val.replace("\\n", " ").replace("\"", "").trim();
                        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "araby_tts");
                        Toast.makeText(BrowserActivity.this, "🔊 جاري قراءة الصفحة بصوت عربي...", Toast.LENGTH_SHORT).show();
                    }
                });
            });
        }

        @JavascriptInterface
        public void runTraceEraserNow(boolean hist, boolean cookies, boolean cache, boolean closeTabs, boolean exitApp) {
            runOnUiThread(() -> executeTraceEraser(hist, cookies, cache, closeTabs, exitApp));
        }

        @JavascriptInterface
        public void exitWithoutErase() {
            runOnUiThread(() -> finish());
        }

        @JavascriptInterface
        public void panicShred() {
            runOnUiThread(() -> {
                executeTraceEraser(true, true, true, true, false);
                loadUrlInCurrentTab("https://www.google.com");
            });
        }

        @JavascriptInterface
        public void openDataSaverApp() {
            runOnUiThread(() -> startActivity(new Intent(BrowserActivity.this, MainActivity.class)));
        }

        @JavascriptInterface
        public void requestBatteryExemption() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        Intent direct = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        direct.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(direct);
                        return;
                    }
                } catch (Throwable ignored) {}
                try { startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void requestNotifPerm() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, 5101);
                }
            });
        }
    }
}
