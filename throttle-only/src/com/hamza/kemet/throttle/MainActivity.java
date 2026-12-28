package com.hamza.kemet.throttle;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * محبس الداتا v2.0 — Pure Native Zero-WebView MainActivity.
 * Ultra-lightweight, 5 professional themes (Blue Light default), 5 bottom tabs,
 * stateful first-launch permissions wizard, and Biometric + PIN app lock.
 */
public final class MainActivity extends Activity implements PermissionsWizardDialog.Host, SettingsTabBuilder.Actions {
    private static final int REQ_VPN = 4101;
    private static final int REQ_NOTIF = 4102;
    private static final int REQ_SHIZUKU = 4103;
    private static final int REQ_WIFI_SSID = 4104;

    private static final int TAB_HOME = 0;
    private static final int TAB_APPS = 1;
    private static final int TAB_FREEZE = 2;
    private static final int TAB_BACKGROUND = 3;
    private static final int TAB_STATS = 4;
    private static final int TAB_SETTINGS = 5;

    private static final int[] READY_SPEEDS_KBPS = {
        16, 32, 64, 100, 128, 150, 200, 250, 300, 350, 400, 600, 800, 1024, 1536, 2048, 3072, 4096
    };
    private static final String[] READY_SPEED_LABELS = {
        "16 KB/s", "32 KB/s", "64 KB/s", "100 KB/s", "128 KB/s", "150 KB/s",
        "200 KB/s", "250 KB/s", "300 KB/s", "350 KB/s", "400 KB/s", "600 KB/s",
        "800 KB/s", "1M (1024 KB/s)", "1.5M (1536 KB/s)", "2M (2048 KB/s)",
        "3M (3072 KB/s)", "4M (4096 KB/s)"
    };

    private static final class AppEntry {
        final String pkg;
        final String name;
        final boolean isSystem;
        final boolean launchable;
        final boolean isSocial;

        AppEntry(String pkg, String name, boolean isSystem, boolean launchable) {
            this.pkg = pkg;
            this.name = name;
            this.isSystem = isSystem;
            this.launchable = launchable;
            this.isSocial = RuleStore.isSocialOrBrowserPkg(pkg);
        }
    }

    private RuleStore store;
    private ThemePalette pal;
    private final ExecutorService bgExec = Executors.newFixedThreadPool(2);
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile List<AppEntry> allApps = Collections.emptyList();
    private final ConcurrentHashMap<String, Drawable> iconCache = new ConcurrentHashMap<>();

    private int activeTab = TAB_HOME;
    private String appFilter = "all"; // all | blocked | managed | social
    private boolean includeSystemApps = false;
    private String searchQuery = "";
    private boolean unlockedThisSession = false;
    private boolean activityResumed = false;
    private PermissionsWizardDialog wizard;

    // Root views
    private LinearLayout rootLayout;
    private FrameLayout contentHost;
    private Button btnPower;
    private TabIconView[] tabIcons = new TabIconView[6];
    private TextView[] tabLabels = new TextView[6];

    // Live Home references for zero-flicker 1.5s ticker
    private TextView tvHomeSpeed;
    private TextView tvHomeStatus;
    private TextView tvHomeToday;
    private TextView tvKpiBg, tvKpiAds, tvKpiDns, tvKpiCut;
    private TextView tvGlobalBadge;
    private EditText etGlobalSpeed;

    // Apps tab references
    private AppsAdapter appsAdapter;
    private TextView chipBlockedRef;

    private final Runnable liveTicker = new Runnable() {
        @Override
        public void run() {
            if (!activityResumed) return;
            updateLiveHeaderAndHome();
            uiHandler.postDelayed(this, 1500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = RuleStore.get(this);
        pal = ThemePalette.of(store.themeId);
        pal.applySystemBars(this);

        buildScaffold();
        loadInstalledAppsAsync();

        if (getIntent() != null && getIntent().getBooleanExtra("request_vpn_now", false)) {
            requestVpnAndStart();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;

        // Biometric / PIN gate
        if (store.hasPinLock() && !unlockedThisSession) {
            AuthLockManager.authenticate(this, store, new AuthLockManager.Callback() {
                @Override public void onUnlocked() {
                    unlockedThisSession = true;
                    onSessionReady();
                }
                @Override public void onCancelled() {
                    finish();
                }
            });
        } else {
            onSessionReady();
        }
    }

    private void onSessionReady() {
        if (!store.wizardDone) {
            if (wizard == null) wizard = new PermissionsWizardDialog(this, store, this);
            wizard.show();
        } else if (wizard != null && wizard.isShowing()) {
            wizard.refreshStepUi();
        } else if (store.userWantedVpn && store.sleepingForNoNet
                && !DataThrottleVpnService.isRunning && NetworkStateHelper.hasRealInternet(this)) {
            if (VpnService.prepare(this) == null) {
                launchVpnService(DataThrottleVpnService.ACTION_WAKE_START, null);
            }
        }
        updateLiveHeaderAndHome();
        if (activeTab == TAB_SETTINGS || activeTab == TAB_FREEZE || activeTab == TAB_STATS) {
            renderActiveTab();
        }
        uiHandler.removeCallbacks(liveTicker);
        uiHandler.postDelayed(liveTicker, 800L);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        uiHandler.removeCallbacks(liveTicker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(liveTicker);
        if (wizard != null) wizard.dismiss();
        bgExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                launchVpnService(DataThrottleVpnService.ACTION_START, null);
            }
            if (wizard != null && wizard.isShowing()) wizard.refreshStepUi();
            updateLiveHeaderAndHome();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WIFI_SSID) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            setPerSsidEnabled(granted);
            Toast.makeText(this, granted
                    ? "تم تفعيل قواعد شبكات الواي فاي"
                    : "لم يتم منح إذن اسم الشبكة؛ قواعد Per-SSID متوقفة",
                    Toast.LENGTH_LONG).show();
        }
        if (wizard != null && wizard.isShowing()) wizard.refreshStepUi();
    }

    /* ==================== SCAFFOLD: BLUE APPBAR + CONTENT + 6 BOTTOM TABS ==================== */
    private void buildScaffold() {
        pal = ThemePalette.of(store.themeId);
        pal.applySystemBars(this);

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        rootLayout.setBackgroundColor(pal.bg);

        // 1) Top AppBar (Blue Gradient default matching v5.1)
        LinearLayout appBar = new LinearLayout(this);
        appBar.setOrientation(LinearLayout.HORIZONTAL);
        appBar.setGravity(Gravity.CENTER_VERTICAL);
        appBar.setBackground(pal.appBarBg());
        int hp = ThemePalette.dp(this, 12);
        appBar.setPadding(hp, ThemePalette.dp(this, 8), hp, ThemePalette.dp(this, 8));
        appBar.setElevation(ThemePalette.dp(this, 4));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(ThemePalette.dp(this, 34), ThemePalette.dp(this, 34));
        logoLp.setMarginEnd(ThemePalette.dp(this, 9));
        appBar.addView(logo, logoLp);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView tvAppTitle = new TextView(this);
        tvAppTitle.setText("3araby Data Saver");
        tvAppTitle.setTextColor(pal.appBarText);
        tvAppTitle.setTextSize(16f);
        tvAppTitle.setSingleLine(true);
        tvAppTitle.setTypeface(Typeface.DEFAULT_BOLD);
        TextView tvAppSub = new TextView(this);
        tvAppSub.setText("تحكم فردي وعام في سرعة الإنترنت");
        tvAppSub.setTextColor(pal.appBarText);
        tvAppSub.setAlpha(0.85f);
        tvAppSub.setTextSize(10f);
        tvAppSub.setSingleLine(true);
        tvAppSub.setEllipsize(TextUtils.TruncateAt.END);
        titleBox.addView(tvAppTitle);
        titleBox.addView(tvAppSub);
        appBar.addView(titleBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnTheme = UiKit.outlineBtn(this, pal, "🎨", 0x26FFFFFF, 0x4DFFFFFF, 0xFFFFFFFF);
        btnTheme.setTextSize(15f);
        btnTheme.setOnClickListener(v -> showQuickThemeDialog());
        LinearLayout.LayoutParams thLp = new LinearLayout.LayoutParams(ThemePalette.dp(this, 38), ThemePalette.dp(this, 36));
        thLp.setMarginEnd(ThemePalette.dp(this, 6));
        appBar.addView(btnTheme, thLp);

        btnPower = UiKit.solidBtn(this, pal, "▶ تشغيل", 0xFF10B981, 0xFFFFFFFF);
        btnPower.setOnClickListener(v -> toggleVpnPower());
        appBar.addView(btnPower, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ThemePalette.dp(this, 36)));

        rootLayout.addView(appBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 58)));

        // 2) Middle Content Area
        contentHost = new FrameLayout(this);
        rootLayout.addView(contentHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 3) Bottom 6-Tab Navigation Bar
        View navTopLine = new View(this);
        navTopLine.setBackgroundColor(pal.border);
        rootLayout.addView(navTopLine, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, ThemePalette.dp(this, 1))));

        LinearLayout bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(pal.navBg);
        bottomNav.setGravity(Gravity.CENTER_VERTICAL);
        bottomNav.setPadding(0, ThemePalette.dp(this, 4), 0, ThemePalette.dp(this, 4));

        String[] names = { "الرئيسية", "التطبيقات", "القطع", "الخلفية", "الاستهلاك", "الإعدادات" };
        int[] iconIds = { TabIconView.ICON_HOME, TabIconView.ICON_APPS, TabIconView.ICON_FREEZE,
                          TabIconView.ICON_BACKGROUND, TabIconView.ICON_STATS, TabIconView.ICON_SETTINGS };

        for (int i = 0; i < 6; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, ThemePalette.dp(this, 3), 0, ThemePalette.dp(this, 3));

            TabIconView ic = new TabIconView(this, iconIds[i]);
            tabIcons[i] = ic;
            item.addView(ic, new LinearLayout.LayoutParams(ThemePalette.dp(this, 22), ThemePalette.dp(this, 22)));

            TextView lbl = new TextView(this);
            lbl.setText(names[i]);
            lbl.setTextSize(10f);
            lbl.setTypeface(Typeface.DEFAULT_BOLD);
            lbl.setSingleLine(true);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            lbl.setPadding(0, ThemePalette.dp(this, 2), 0, 0);
            tabLabels[i] = lbl;
            item.addView(lbl);

            item.setOnClickListener(v -> switchTab(idx));
            bottomNav.addView(item, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }

        rootLayout.addView(bottomNav, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 58)));

        setContentView(rootLayout);
        switchTab(activeTab);
    }

    private void switchTab(int tab) {
        activeTab = tab;
        for (int i = 0; i < 5; i++) {
            int col = (i == activeTab) ? pal.primaryText : pal.muted;
            if (tabIcons[i] != null) tabIcons[i].setIconColor(col);
            if (tabLabels[i] != null) tabLabels[i].setTextColor(col);
        }
        renderActiveTab();
    }

    private void renderActiveTab() {
        contentHost.removeAllViews();
        tvHomeSpeed = null;
        appsAdapter = null;
        chipBlockedRef = null;

        View view;
        switch (activeTab) {
            case TAB_APPS:     view = buildAppsTab(); break;
            case TAB_FREEZE:   view = buildFreezeTab(); break;
            case TAB_BACKGROUND: view = buildBackgroundTab(); break;
            case TAB_STATS:    view = buildStatsTab(); break;
            case TAB_SETTINGS: view = SettingsTabBuilder.build(this, store, pal, bgExec, this); break;
            default:           view = buildHomeTab(); break;
        }
        contentHost.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        updateLiveHeaderAndHome();
    }

    /* ==================== TAB 0: HOME (الرئيسية) ==================== */
    private View buildHomeTab() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(this, 10);
        root.setPadding(pad, pad, pad, ThemePalette.dp(this, 20));
        sv.addView(root);

        // Missing UsageStats banner
        if (store.strictBackgroundLock && !PermissionsWizardDialog.hasUsageStatsPerm(this)) {
            LinearLayout warn = new LinearLayout(this);
            warn.setOrientation(LinearLayout.HORIZONTAL);
            warn.setGravity(Gravity.CENTER_VERTICAL);
            warn.setBackground(pal.roundBg(this, 0x24D97706, pal.amber, 12));
            int wp = ThemePalette.dp(this, 10);
            warn.setPadding(wp, wp, wp, wp);
            TextView wt = new TextView(this);
            wt.setText("⚠️ فعّل إذن «الوصول إلى بيانات الاستخدام» لتحديد التطبيق المفتوح بدقة");
            wt.setTextColor(pal.amber);
            wt.setTextSize(12f);
            wt.setTypeface(Typeface.DEFAULT_BOLD);
            warn.addView(wt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button wb = UiKit.solidBtn(this, pal, "تفعيل", pal.amber, 0xFFFFFFFF);
            wb.setOnClickListener(v -> {
                try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); } catch (Exception ignored) {}
            });
            warn.addView(wb);
            LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wLp.bottomMargin = ThemePalette.dp(this, 10);
            root.addView(warn, wLp);
        }

        // 1) Live Dashboard Card
        LinearLayout dashCard = UiKit.card(this, pal);
        LinearLayout topBox = new LinearLayout(this);
        topBox.setOrientation(LinearLayout.HORIZONTAL);
        topBox.setGravity(Gravity.CENTER_VERTICAL);
        topBox.setBackground(pal.surface2Bg(this, 12));
        int tp = ThemePalette.dp(this, 10);
        topBox.setPadding(tp, tp, tp, tp);

        LinearLayout leftBox = new LinearLayout(this);
        leftBox.setOrientation(LinearLayout.VERTICAL);
        tvHomeSpeed = new TextView(this);
        tvHomeSpeed.setText("0 KB/s");
        tvHomeSpeed.setTextColor(pal.primaryText);
        tvHomeSpeed.setTextSize(22f);
        tvHomeSpeed.setTypeface(Typeface.DEFAULT_BOLD);

        tvHomeStatus = new TextView(this);
        tvHomeStatus.setText("متوقف — اضغط تشغيل");
        tvHomeStatus.setTextColor(pal.muted);
        tvHomeStatus.setTextSize(11.5f);
        tvHomeStatus.setTypeface(Typeface.DEFAULT_BOLD);
        leftBox.addView(tvHomeSpeed);
        leftBox.addView(tvHomeStatus);
        topBox.addView(leftBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout rightBox = new LinearLayout(this);
        rightBox.setOrientation(LinearLayout.VERTICAL);
        rightBox.setGravity(Gravity.END);
        tvHomeToday = new TextView(this);
        tvHomeToday.setText("0.0 MB");
        tvHomeToday.setTextColor(pal.green);
        tvHomeToday.setTextSize(16f);
        tvHomeToday.setTypeface(Typeface.DEFAULT_BOLD);
        TextView tvTodayLbl = UiKit.mutedText(this, pal, "استهلاك اليوم");
        rightBox.addView(tvHomeToday);
        rightBox.addView(tvTodayLbl);
        topBox.addView(rightBox);

        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        topLp.bottomMargin = ThemePalette.dp(this, 10);
        dashCard.addView(topBox, topLp);

        // 4 KPIs
        LinearLayout kpiRow = new LinearLayout(this);
        kpiRow.setOrientation(LinearLayout.HORIZONTAL);
        tvKpiBg = addKpiBox(kpiRow, "خلفيات مقفولة");
        tvKpiAds = addKpiBox(kpiRow, "إعلانات محجوبة");
        tvKpiDns = addKpiBox(kpiRow, "كاش DNS");
        tvKpiCut = addKpiBox(kpiRow, "مقطوع/مجمّد");
        dashCard.addView(kpiRow);
        root.addView(dashCard);

        // 2) Global Speed Input + Apply + Ready Speeds Drawer (EXACT 13 speeds!)
        LinearLayout speedCard = UiKit.card(this, pal);
        LinearLayout spHd = new LinearLayout(this);
        spHd.setOrientation(LinearLayout.HORIZONTAL);
        spHd.setGravity(Gravity.CENTER_VERTICAL);
        TextView spTitle = UiKit.cardTitle(this, pal, "🎚️ سقف سرعة الإنترنت للهاتف كله");
        spHd.addView(spTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        tvGlobalBadge = new TextView(this);
        tvGlobalBadge.setTextSize(12f);
        tvGlobalBadge.setTypeface(Typeface.DEFAULT_BOLD);
        tvGlobalBadge.setTextColor(pal.green);
        spHd.addView(tvGlobalBadge);
        speedCard.addView(spHd);

        LinearLayout spRow = new LinearLayout(this);
        spRow.setOrientation(LinearLayout.HORIZONTAL);
        spRow.setGravity(Gravity.CENTER_VERTICAL);

        etGlobalSpeed = UiKit.styledInput(this, pal, "اكتب السرعة KB/s", InputType.TYPE_CLASS_NUMBER);
        etGlobalSpeed.setGravity(Gravity.CENTER);
        if (store.globalCustomSpeedKBps > 0) etGlobalSpeed.setText(String.valueOf(store.globalCustomSpeedKBps));
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(0, ThemePalette.dp(this, 42), 1.15f);
        inpLp.setMarginEnd(ThemePalette.dp(this, 6));
        spRow.addView(etGlobalSpeed, inpLp);

        Button btnApplySpd = UiKit.solidBtn(this, pal, "تطبيق", pal.primary, 0xFFFFFFFF);
        btnApplySpd.setOnClickListener(v -> {
            String raw = etGlobalSpeed.getText().toString().trim();
            if (raw.isEmpty()) {
                applyGlobalSpeed(0);
                return;
            }
            try {
                int val = Integer.parseInt(raw);
                if (val <= 0) applyGlobalSpeed(0);
                else applyGlobalSpeed(Math.max(16, Math.min(20000, val)));
            } catch (Exception e) {
                Toast.makeText(this, "أدخل رقم سرعة صحيح (KB/s)", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ThemePalette.dp(this, 42));
        apLp.setMarginEnd(ThemePalette.dp(this, 6));
        spRow.addView(btnApplySpd, apLp);

        Button btnDrawer = UiKit.outlineBtn(this, pal, "السرعات ▾", pal.surface2, pal.primary, pal.primaryText);
        btnDrawer.setOnClickListener(v -> showReadySpeedsMenu(btnDrawer));
        spRow.addView(btnDrawer, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ThemePalette.dp(this, 42)));

        speedCard.addView(spRow);
        TextView spNote = UiKit.mutedText(this, pal,
                "اختر سرعة من 16 KB/s حتى 4 MB/s أو اكتب رقمًا مخصصًا. القطع والتجميد المحفوظان لكل تطبيق يظلان ساريين حتى بعد فصل الإنترنت وإعادته.");
        spNote.setPadding(0, ThemePalette.dp(this, 6), 0, 0);
        speedCard.addView(spNote);
        root.addView(speedCard);

        // 3) Quick 2-Column Switches Card
        LinearLayout swCard = UiKit.card(this, pal);
        swCard.addView(UiKit.cardTitle(this, pal, "⚡ تحكم سريع بضغطة زر"));

        // One-touch network scope: Wi-Fi only, mobile data only, or both.
        LinearLayout netModeRow = new LinearLayout(this);
        netModeRow.setOrientation(LinearLayout.HORIZONTAL);
        netModeRow.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        netModeRow.setGravity(Gravity.CENTER_VERTICAL);
        String netMode = store.throttleOnWifi && store.throttleOnMobile ? "both"
                : (store.throttleOnWifi ? "wifi" : (store.throttleOnMobile ? "mobile" : "off"));
        Button btnWifiOnly = UiKit.outlineBtn(this, pal, "واي فاي فقط",
                "wifi".equals(netMode) ? pal.primary : pal.surface2,
                "wifi".equals(netMode) ? 0xFFFFFFFF : pal.primaryText, pal.primary);
        Button btnMobileOnly = UiKit.outlineBtn(this, pal, "داتا فقط",
                "mobile".equals(netMode) ? pal.primary : pal.surface2,
                "mobile".equals(netMode) ? 0xFFFFFFFF : pal.primaryText, pal.primary);
        Button btnBoth = UiKit.outlineBtn(this, pal, "الاتنين معًا",
                "both".equals(netMode) ? pal.primary : pal.surface2,
                "both".equals(netMode) ? 0xFFFFFFFF : pal.primaryText, pal.primary);
        LinearLayout.LayoutParams netLp = new LinearLayout.LayoutParams(0,
                ThemePalette.dp(this, 42), 1f);
        netLp.setMarginEnd(ThemePalette.dp(this, 4));
        btnWifiOnly.setOnClickListener(v -> {
            store.throttleOnWifi = true; store.throttleOnMobile = false;
            store.saveSettingsSync(); onSettingsChanged(false); renderActiveTab();
        });
        btnMobileOnly.setOnClickListener(v -> {
            store.throttleOnWifi = false; store.throttleOnMobile = true;
            store.saveSettingsSync(); onSettingsChanged(false); renderActiveTab();
        });
        btnBoth.setOnClickListener(v -> {
            store.throttleOnWifi = true; store.throttleOnMobile = true;
            store.saveSettingsSync(); onSettingsChanged(false); renderActiveTab();
        });
        netModeRow.addView(btnWifiOnly, new LinearLayout.LayoutParams(netLp));
        netModeRow.addView(btnMobileOnly, new LinearLayout.LayoutParams(netLp));
        netModeRow.addView(btnBoth, new LinearLayout.LayoutParams(netLp));
        swCard.addView(netModeRow);
        swCard.addView(UiKit.mutedText(this, pal,
                "اختيار النطاق يحدد الشبكة التي يطبق عليها التحكم؛ الشبكة الأخرى تظل دون تحديد سرعة، مع استمرار قواعد الحظر والتجميد اليدوية."));

        addTwoButtonRow(swCard,
                store.strictBackgroundLock ? "🔒 قفل الخلفية (واتساب فقط مستثنى): شغال ✅" : "🔒 قفل الخلفية (واتساب فقط مستثنى): متوقف ⚪",
                store.strictBackgroundLock, v -> {
                    store.strictBackgroundLock = !store.strictBackgroundLock;
                    store.saveSettings();
                    onSettingsChanged(false);
                    renderActiveTab();
                },
                store.systemOemAdBlock ? "🛡️ إعلانات الهاتف: شغال ✅" : "🛡️ إعلانات الهاتف: متوقف ⚪",
                store.systemOemAdBlock, v -> {
                    store.systemOemAdBlock = !store.systemOemAdBlock;
                    store.saveSettings();
                    onSettingsChanged(false);
                    renderActiveTab();
                });

        TextView wakeInfo = new TextView(this);
        wakeInfo.setText("🌙 السكون والاستيقاظ تلقائيان: عند انقطاع الواي فاي والداتا معًا تتوقف خدمة الحماية والعداد، وتعود الحماية عند رجوع أي اتصال إنترنت ما دمت لم توقفها يدويًا.");
        wakeInfo.setTextSize(12f);
        wakeInfo.setPadding(ThemePalette.dp(this, 4), ThemePalette.dp(this, 8),
                ThemePalette.dp(this, 4), ThemePalette.dp(this, 8));
        swCard.addView(wakeInfo, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Button btnFloatingMeter = UiKit.outlineBtn(this, pal,
                store.floatingMeterEnabled ? "🫧 العدّاد العائم: شغال ✅" : "🫧 العدّاد العائم: متوقف ⚪",
                store.floatingMeterEnabled ? pal.primary : pal.surface2,
                store.floatingMeterEnabled ? 0xFFFFFFFF : pal.primaryText, pal.primary);
        btnFloatingMeter.setOnClickListener(v -> {
            if (!store.floatingMeterEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                onRequestOverlayPerm();
                return;
            }
            store.floatingMeterEnabled = !store.floatingMeterEnabled;
            store.saveSettings();
            onFloatingMeterChanged();
            renderActiveTab();
        });
        swCard.addView(btnFloatingMeter, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 42)));

        Button btnKillBg = UiKit.outlineBtn(this, pal, "⏹ إيقاف كل اتصالات الخلفية الآن", pal.redSoft, pal.red, pal.red);
        btnKillBg.setOnClickListener(v -> {
            launchVpnService(DataThrottleVpnService.ACTION_KILL_ALL_BG, null);
            Toast.makeText(this, "تم قطع اتصالات الخلفية فورًا", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams kbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 38));
        kbLp.topMargin = ThemePalette.dp(this, 6);
        swCard.addView(btnKillBg, kbLp);
        root.addView(swCard);

        // 4) Hotspot Guard Quick Summary Card
        LinearLayout hsCard = UiKit.card(this, pal);
        LinearLayout hsHd = new LinearLayout(this);
        hsHd.setOrientation(LinearLayout.HORIZONTAL);
        hsHd.setGravity(Gravity.CENTER_VERTICAL);
        hsHd.addView(UiKit.cardTitle(this, pal, "📡 حارس الهوت سبوت"),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button btnHsOpen = UiKit.outlineBtn(this, pal, "إعدادات الهوت سبوت ◀", pal.surface2, pal.primary, pal.primaryText);
        btnHsOpen.setOnClickListener(v -> switchTab(TAB_SETTINGS));
        hsHd.addView(btnHsOpen);
        hsCard.addView(hsHd);
        hsCard.addView(UiKit.mutedText(this, pal,
                (HotspotProxyServer.isRunning
                        ? ("🟢 بروكسي 8899 شغال · سقف " + store.hotspotCapKBps + " KB/s · العنوان: " + HotspotProxyServer.detectHotspotIp() + ":8899")
                        : ("⚪ بروكسي الهوت سبوت متوقف · السقف المحفوظ: " + store.hotspotCapKBps + " KB/s"))
                + "\nالاستهلاك: " + UiKit.fmtBytes(store.getHotspotUsedBytes())
                + (store.hotspotQuotaGB > 0 ? String.format(Locale.US, " / %.2f GB", store.hotspotQuotaGB) : "")));
        root.addView(hsCard);

        return sv;
    }

    private TextView addKpiBox(LinearLayout row, String label) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackground(pal.inputBgDrawable(this));
        int p = ThemePalette.dp(this, 6);
        box.setPadding(p, p, p, p);

        TextView val = new TextView(this);
        val.setText("0");
        val.setTextColor(pal.text);
        val.setTextSize(14f);
        val.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(val);

        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(pal.muted);
        lbl.setTextSize(10f);
        lbl.setTypeface(Typeface.DEFAULT_BOLD);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(lbl);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginEnd(ThemePalette.dp(this, 4));
        row.addView(box, lp);
        return val;
    }

    private void addTwoButtonRow(LinearLayout parent, String t1, boolean on1, View.OnClickListener l1,
                                 String t2, boolean on2, View.OnClickListener l2) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.bottomMargin = ThemePalette.dp(this, 6);

        Button b1 = UiKit.outlineBtn(this, pal, t1,
                on1 ? pal.greenSoft : pal.inputBg, on1 ? pal.green : pal.border, on1 ? pal.green : pal.text);
        b1.setOnClickListener(l1);
        Button b2 = UiKit.outlineBtn(this, pal, t2,
                on2 ? pal.greenSoft : pal.inputBg, on2 ? pal.green : pal.border, on2 ? pal.green : pal.text);
        b2.setOnClickListener(l2);

        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ThemePalette.dp(this, 38), 1f);
        half.setMarginEnd(ThemePalette.dp(this, 6));
        row.addView(b1, half);
        row.addView(b2, new LinearLayout.LayoutParams(0, ThemePalette.dp(this, 38), 1f));
        parent.addView(row, rLp);
    }

    private void showReadySpeedsMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        for (int i = 0; i < READY_SPEEDS_KBPS.length; i++) {
            pm.getMenu().add(0, READY_SPEEDS_KBPS[i], i, READY_SPEED_LABELS[i]);
        }
        pm.getMenu().add(0, 0, READY_SPEEDS_KBPS.length, "♻️ إلغاء التوحيد (تلقائي)");
        pm.setOnMenuItemClickListener(item -> {
            int spd = item.getItemId();
            applyGlobalSpeed(spd);
            return true;
        });
        pm.show();
    }

    private void applyGlobalSpeed(int kbps) {
        store.globalCustomSpeedKBps = Math.max(0, kbps);
        store.saveSettings();
        if (etGlobalSpeed != null) {
            etGlobalSpeed.setText(kbps > 0 ? String.valueOf(kbps) : "");
        }
        if (DataThrottleVpnService.isRunning) {
            launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        }
        updateLiveHeaderAndHome();
        Toast.makeText(this,
                kbps > 0 ? ("⚡ تم تطبيق سرعة " + UiKit.fmtSpeedPreset(kbps) + " فورًا على الجهاز كله")
                         : "♻️ تم إلغاء السرعة الموحدة (وضع تلقائي)",
                Toast.LENGTH_SHORT).show();
    }

    /* ==================== TAB 1: APPS (التطبيقات) ==================== */
    private View buildAppsTab() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(this, 10);
        root.setPadding(pad, pad, pad, 0);

        EditText etSearch = UiKit.styledInput(this, pal, "🔍 ابحث عن أي تطبيق (واتساب، فيسبوك، يوتيوب...)", InputType.TYPE_CLASS_TEXT);
        etSearch.setText(searchQuery);
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                if (appsAdapter != null) appsAdapter.rebuildFiltered();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 42));
        sLp.bottomMargin = ThemePalette.dp(this, 8);
        root.addView(etSearch, sLp);

        // 5 Filter chips: الكل / مقطوع بعدّاد / المحكومة / سوشيال ومتصفح / تطبيقات النظام
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout fRow = new LinearLayout(this);
        fRow.setOrientation(LinearLayout.HORIZONTAL);
        fRow.setPadding(0, 0, 0, ThemePalette.dp(this, 8));

        addFilterChip(fRow, "الكل", "all", false);
        chipBlockedRef = addFilterChip(fRow, "🚫 مقطوع (" + store.getBlockedCount() + ")", "blocked", false);
        addFilterChip(fRow, "المحكومة", "managed", false);
        addFilterChip(fRow, "سوشيال ومتصفح", "social", false);
        addFilterChip(fRow, includeSystemApps ? "⚙️ النظام: ظاهر" : "⚙️ تطبيقات النظام", "sys", true);

        hsv.addView(fRow);
        root.addView(hsv);

        ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setDividerHeight(ThemePalette.dp(this, 8));
        lv.setClipToPadding(false);
        lv.setPadding(0, 0, 0, ThemePalette.dp(this, 16));
        appsAdapter = new AppsAdapter();
        lv.setAdapter(appsAdapter);
        root.addView(lv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    private TextView addFilterChip(LinearLayout row, String label, String key, boolean isSysToggle) {
        boolean sel = isSysToggle ? includeSystemApps : key.equals(appFilter);
        TextView ch = UiKit.chip(this, pal, label, sel, pal.primary, 0xFFFFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(ThemePalette.dp(this, 6));
        ch.setOnClickListener(v -> {
            if (isSysToggle) includeSystemApps = !includeSystemApps;
            else appFilter = key;
            renderActiveTab();
        });
        row.addView(ch, lp);
        return ch;
    }

    private final class AppsAdapter extends BaseAdapter {
        private final List<AppEntry> visible = new ArrayList<>();

        AppsAdapter() { rebuildFiltered(); }

        void rebuildFiltered() {
            visible.clear();
            for (AppEntry a : allApps) {
                if (!includeSystemApps && a.isSystem && !a.launchable) continue;
                if (!searchQuery.isEmpty()) {
                    String n = a.name.toLowerCase(Locale.US);
                    String p = a.pkg.toLowerCase(Locale.US);
                    if (!n.contains(searchQuery) && !p.contains(searchQuery)) continue;
                }
                RuleStore.AppRule r = store.getRule(a.pkg);
                if ("blocked".equals(appFilter)) {
                    if (r == null || !RuleStore.MODE_BLOCK.equals(r.mode)) continue;
                } else if ("managed".equals(appFilter)) {
                    if (r == null || !r.isManaged()) continue;
                } else if ("social".equals(appFilter)) {
                    if (!a.isSocial) continue;
                }
                visible.add(a);
            }
            Collections.sort(visible, (a, b) -> {
                boolean aw = RuleStore.isWhatsAppPkg(a.pkg);
                boolean bw = RuleStore.isWhatsAppPkg(b.pkg);
                if (aw != bw) return aw ? -1 : 1;
                boolean am = store.getRule(a.pkg) != null;
                boolean bm = store.getRule(b.pkg) != null;
                if (am != bm) return am ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            });
            notifyDataSetChanged();
            if (chipBlockedRef != null) {
                chipBlockedRef.setText("🚫 مقطوع (" + store.getBlockedCount() + ")");
            }
        }

        @Override public int getCount() { return visible.size(); }
        @Override public AppEntry getItem(int pos) { return visible.get(pos); }
        @Override public long getItemId(int pos) { return pos; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            AppEntry item = visible.get(pos);
            boolean isWa = RuleStore.isWhatsAppPkg(item.pkg);
            RuleStore.AppRule rule = store.getRule(item.pkg);
            String mode = rule != null ? rule.mode : RuleStore.MODE_UNLIMITED;
            int lim = rule != null ? rule.limitKBps : 150;
            boolean waIndependent = isWa && store.waExemptFromThrottle
                    && !RuleStore.MODE_BLOCK.equals(mode)
                    && !RuleStore.MODE_FROZEN.equals(mode)
                    && !RuleStore.MODE_THROTTLE.equals(mode)
                    && !RuleStore.MODE_VIDEO_180P.equals(mode);

            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            card.setBackground(pal.cardBg(MainActivity.this));
            int p = ThemePalette.dp(MainActivity.this, 10);
            card.setPadding(p, p, p, p);

            // Row 1: Icon + Name + Inline Independent Speed Selector Box
            LinearLayout top = new LinearLayout(MainActivity.this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            ImageView iv = new ImageView(MainActivity.this);
            Drawable ic = iconCache.get(item.pkg);
            if (ic != null) iv.setImageDrawable(ic);
            else {
                iv.setImageResource(R.mipmap.ic_launcher);
                loadIconAsync(item.pkg, iv);
            }
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(
                    ThemePalette.dp(MainActivity.this, 36), ThemePalette.dp(MainActivity.this, 36));
            icLp.setMarginEnd(ThemePalette.dp(MainActivity.this, 9));
            top.addView(iv, icLp);

            LinearLayout info = new LinearLayout(MainActivity.this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView tvName = new TextView(MainActivity.this);
            tvName.setText(item.name);
            tvName.setTextColor(pal.text);
            tvName.setTextSize(13.5f);
            tvName.setTypeface(Typeface.DEFAULT_BOLD);
            tvName.setSingleLine(true);
            tvName.setEllipsize(TextUtils.TruncateAt.END);

            long todayB = store.getTodayBytes(item.pkg);
            long liveK = store.getLiveKBps(item.pkg);
            TextView tvMeta = new TextView(MainActivity.this);
            tvMeta.setText(UiKit.fmtBytes(todayB) + (liveK > 0 ? (" · " + liveK + " KB/s") : "")
                    + (waIndependent ? " · مستقل عن التضييق" : "")
                    + (rule != null && rule.dailyCapMB > 0 ? (" · حصة " + rule.dailyCapMB + "M") : ""));
            tvMeta.setTextColor(pal.muted);
            tvMeta.setTextSize(11f);
            info.addView(tvName);
            info.addView(tvMeta);
            top.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            // Tappable Speed Box right beside the app name (select fixed speed or custom number!)
            TextView speedBox = new TextView(MainActivity.this);
            speedBox.setTextSize(11.5f);
            speedBox.setTypeface(Typeface.DEFAULT_BOLD);
            speedBox.setPadding(ThemePalette.dp(MainActivity.this, 9), ThemePalette.dp(MainActivity.this, 5),
                    ThemePalette.dp(MainActivity.this, 9), ThemePalette.dp(MainActivity.this, 5));
            if (RuleStore.MODE_BLOCK.equals(mode)) {
                speedBox.setText("🚫 مقطوع");
                speedBox.setTextColor(pal.red);
                speedBox.setBackground(pal.roundBg(MainActivity.this, pal.redSoft, pal.red, 12));
            } else if (RuleStore.MODE_FROZEN.equals(mode)) {
                speedBox.setText("🧊 مجمّد");
                speedBox.setTextColor(pal.amber);
                speedBox.setBackground(pal.roundBg(MainActivity.this, 0x24D97706, pal.amber, 12));
            } else if (waIndependent) {
                String waLbl = (!store.waBgLiteMode || store.waBgSpeedKBps <= 0)
                        ? "💬 مفتوح ▾" : ("💬 " + UiKit.fmtSpeedPreset(store.waBgSpeedKBps) + " ▾");
                speedBox.setText(waLbl);
                speedBox.setTextColor(pal.green);
                speedBox.setBackground(pal.roundBg(MainActivity.this, pal.greenSoft, pal.green, 12));
            } else if (RuleStore.MODE_VIDEO_180P.equals(mode)) {
                speedBox.setText("🎬 180p ▾");
                speedBox.setTextColor(pal.primaryText);
                speedBox.setBackground(pal.roundBg(MainActivity.this, pal.primarySoft, pal.primary, 12));
            } else if (RuleStore.MODE_THROTTLE.equals(mode)) {
                speedBox.setText("🎚️ " + UiKit.fmtSpeedPreset(lim) + " ▾");
                speedBox.setTextColor(pal.primaryText);
                speedBox.setBackground(pal.roundBg(MainActivity.this, pal.primarySoft, pal.primary, 12));
            } else if (RuleStore.MODE_FOREGROUND_ONLY.equals(mode)) {
                speedBox.setText("🌙 وقت الفتح ▾");
                speedBox.setTextColor(pal.primaryText);
                speedBox.setBackground(pal.roundBg(MainActivity.this, pal.primarySoft, pal.primary, 12));
            } else {
                speedBox.setText("🟢 سرعة ▾");
                speedBox.setTextColor(pal.green);
                speedBox.setBackground(pal.roundBg(MainActivity.this, pal.greenSoft, pal.border, 12));
            }
            speedBox.setOnClickListener(v -> showInlineAppSpeedPicker(speedBox, item, isWa));
            top.addView(speedBox);
            card.addView(top);

            // Row 2: Horizontal quick preset chips (NEVER wraps/squishes vertically!)
            HorizontalScrollView presetScroll = new HorizontalScrollView(MainActivity.this);
            presetScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout pRow = new LinearLayout(MainActivity.this);
            pRow.setOrientation(LinearLayout.HORIZONTAL);
            pRow.setPadding(0, ThemePalette.dp(MainActivity.this, 8), 0, ThemePalette.dp(MainActivity.this, 6));

            addAppPresetChip(pRow, "مفتوح", RuleStore.MODE_UNLIMITED.equals(mode), () -> applyAppQuickRule(item.pkg, RuleStore.MODE_UNLIMITED, 0));
            addAppPresetChip(pRow, "180p", RuleStore.MODE_VIDEO_180P.equals(mode), () -> applyAppQuickRule(item.pkg, RuleStore.MODE_VIDEO_180P, 45));
            addAppPresetChip(pRow, "100K", RuleStore.MODE_THROTTLE.equals(mode) && lim == 100, () -> applyAppQuickRule(item.pkg, RuleStore.MODE_THROTTLE, 100));
            addAppPresetChip(pRow, "150K", RuleStore.MODE_THROTTLE.equals(mode) && lim == 150, () -> applyAppQuickRule(item.pkg, RuleStore.MODE_THROTTLE, 150));
            addAppPresetChip(pRow, "250K", RuleStore.MODE_THROTTLE.equals(mode) && lim == 250, () -> applyAppQuickRule(item.pkg, RuleStore.MODE_THROTTLE, 250));
            addAppPresetChip(pRow, "🧊 تجميد", RuleStore.MODE_FROZEN.equals(mode), () -> toggleFreezeApp(item.pkg, !RuleStore.MODE_FROZEN.equals(mode)));
            presetScroll.addView(pRow);
            card.addView(presetScroll);

            // Row 3: 3 crisp single-line action buttons: قطع النت · إيقاف · ترس التخصيص
            LinearLayout actRow = new LinearLayout(MainActivity.this);
            actRow.setOrientation(LinearLayout.HORIZONTAL);
            boolean isBlocked = RuleStore.MODE_BLOCK.equals(mode);

            Button btnCut = UiKit.outlineBtn(MainActivity.this, pal,
                    isBlocked ? "🔓 فك القطع" : "🚫 قطع النت",
                    isBlocked ? pal.red : pal.redSoft, pal.red, isBlocked ? 0xFFFFFFFF : pal.red);
            btnCut.setOnClickListener(v -> {
                if (isBlocked) applyAppQuickRule(item.pkg, RuleStore.MODE_UNLIMITED, 0);
                else {
                    applyAppQuickRule(item.pkg, RuleStore.MODE_BLOCK, 0);
                    launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, item.pkg);
                }
            });

            Button btnStop = UiKit.outlineBtn(MainActivity.this, pal, "⏹ إيقاف", pal.inputBg, pal.border, pal.text);
            btnStop.setOnClickListener(v -> forceStopApp(item.pkg, item.name));

            Button btnGear = UiKit.outlineBtn(MainActivity.this, pal, "⚙️ تخصيص", pal.surface2, pal.primary, pal.primaryText);
            btnGear.setOnClickListener(v -> showAppGearDialog(item));

            LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ThemePalette.dp(MainActivity.this, 34), 1.15f);
            b1.setMarginEnd(ThemePalette.dp(MainActivity.this, 6));
            LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ThemePalette.dp(MainActivity.this, 34), 0.9f);
            b2.setMarginEnd(ThemePalette.dp(MainActivity.this, 6));
            actRow.addView(btnCut, b1);
            actRow.addView(btnStop, b2);
            actRow.addView(btnGear, new LinearLayout.LayoutParams(0, ThemePalette.dp(MainActivity.this, 34), 1f));
            card.addView(actRow);

            return card;
        }
    }

    private void addAppPresetChip(LinearLayout row, String label, boolean sel, Runnable onClick) {
        TextView ch = UiKit.chip(this, pal, label, sel, pal.primary, 0xFFFFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(ThemePalette.dp(this, 5));
        ch.setOnClickListener(v -> onClick.run());
        row.addView(ch, lp);
    }

    private void showInlineAppSpeedPicker(View anchor, AppEntry item, boolean isWa) {
        PopupMenu pm = new PopupMenu(this, anchor);
        if (isWa) {
            pm.getMenu().add(0, -100, 0, "💬 مفتوح بالكامل (مستقل بدون حد)");
            pm.getMenu().add(0, 180, 1, "💬 180 KB/s (ثابت مستقل - الافتراضي)");
            pm.getMenu().add(0, 250, 2, "💬 250 KB/s (مستقل)");
            pm.getMenu().add(0, 350, 3, "💬 350 KB/s (مستقل)");
            pm.getMenu().add(0, 500, 4, "💬 500 KB/s (مستقل)");
            pm.getMenu().add(0, 1024, 5, "💬 1M / 1024 KB/s (مستقل)");
            pm.getMenu().add(0, -2, 6, "✏️ إدخال سرعة مخصصة لواتساب...");
        } else {
            pm.getMenu().add(0, 0, 0, "🟢 مفتوح / حسب السرعة العامة");
            pm.getMenu().add(0, 16, 1, "🎚️ 16 KB/s");
            pm.getMenu().add(0, 32, 2, "🎚️ 32 KB/s");
            pm.getMenu().add(0, 45, 3, "🎬 180p (45 KB/s)");
            pm.getMenu().add(0, 64, 4, "🎚️ 64 KB/s");
            pm.getMenu().add(0, 100, 5, "🎚️ 100 KB/s");
            pm.getMenu().add(0, 128, 6, "🎚️ 128 KB/s");
            pm.getMenu().add(0, 150, 7, "🎚️ 150 KB/s");
            pm.getMenu().add(0, 180, 4, "🎚️ 180 KB/s");
            pm.getMenu().add(0, 200, 5, "🎚️ 200 KB/s");
            pm.getMenu().add(0, 250, 6, "🎚️ 250 KB/s");
            pm.getMenu().add(0, 400, 7, "🎚️ 400 KB/s");
            pm.getMenu().add(0, 800, 8, "🎚️ 800 KB/s");
            pm.getMenu().add(0, 1024, 9, "🎚️ 1M (1024 KB/s)");
            pm.getMenu().add(0, -2, 10, "✏️ إدخال رقم سرعة مخصص...");
        }
        pm.setOnMenuItemClickListener(mi -> {
            int id = mi.getItemId();
            if (id == -2) {
                showCustomSingleSpeedDialog(item, isWa);
                return true;
            }
            if (isWa) {
                store.waExemptFromThrottle = true;
                if (id == -100) {
                    store.waBgSpeedKBps = 0;
                    store.waBgLiteMode = false;
                } else {
                    store.waBgSpeedKBps = id;
                    store.waBgLiteMode = true;
                }
                store.saveSettings();
                applyAppQuickRule(item.pkg, RuleStore.MODE_UNLIMITED, 0);
                Toast.makeText(this,
                        id == -100 ? "💬 واتساب مفتوح بالكامل (مستقل عن التضييق)"
                                   : ("💬 تم تثبيت سرعة واتساب المستقلة على " + id + " KB/s"),
                        Toast.LENGTH_SHORT).show();
            } else {
                if (id == 0) applyAppQuickRule(item.pkg, RuleStore.MODE_UNLIMITED, 0);
                else if (id == 45) applyAppQuickRule(item.pkg, RuleStore.MODE_VIDEO_180P, 45);
                else applyAppQuickRule(item.pkg, RuleStore.MODE_THROTTLE, id);
            }
            return true;
        });
        pm.show();
    }

    private void showCustomSingleSpeedDialog(AppEntry item, boolean isWa) {
        EditText et = UiKit.styledInput(this, pal, isWa ? "مثال: 180 (أو 0 لمفتوح)" : "مثال: 200", InputType.TYPE_CLASS_NUMBER);
        et.setGravity(Gravity.CENTER);
        if (isWa) et.setText(String.valueOf(store.waBgSpeedKBps));
        LinearLayout box = new LinearLayout(this);
        box.setPadding(ThemePalette.dp(this, 18), ThemePalette.dp(this, 12), ThemePalette.dp(this, 18), ThemePalette.dp(this, 4));
        box.addView(et, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle(isWa ? "💬 سرعة واتساب المستقلة (KB/s)" : ("🎚️ سرعة مخصصة لـ " + item.name))
                .setView(box)
                .setPositiveButton("تطبيق", (d, w) -> {
                    int val = 0;
                    try { val = Integer.parseInt(et.getText().toString().trim()); } catch (Exception ignored) {}
                    if (isWa) {
                        store.waExemptFromThrottle = true;
                        store.waBgSpeedKBps = val <= 0 ? 0 : Math.max(16, Math.min(20000, val));
                        store.waBgLiteMode = (store.waBgSpeedKBps > 0);
                        store.saveSettings();
                        applyAppQuickRule(item.pkg, RuleStore.MODE_UNLIMITED, 0);
                    } else if (val <= 0) {
                        applyAppQuickRule(item.pkg, RuleStore.MODE_UNLIMITED, 0);
                    } else {
                        applyAppQuickRule(item.pkg, RuleStore.MODE_THROTTLE, Math.max(16, Math.min(20000, val)));
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void applyAppQuickRule(String pkg, String mode, int limitKBps) {
        RuleStore.AppRule prev = store.getRule(pkg);
        int cap = prev != null ? prev.dailyCapMB : 0;
        String capAct = prev != null ? prev.onCapAction : RuleStore.CAP_ACTION_THROTTLE_100;
        boolean exempt = prev != null && prev.exemptBgLock;
        if (prev != null && prev.frozenViaShizuku && !RuleStore.MODE_FROZEN.equals(mode)) {
            bgExec.execute(() -> ShizukuHelper.unfreezePackage(this, pkg));
        }
        store.setRule(pkg, mode, limitKBps, cap, capAct, exempt, false);
        if (DataThrottleVpnService.isRunning) {
            if (RuleStore.MODE_BLOCK.equals(mode) || RuleStore.MODE_FROZEN.equals(mode)) {
                launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
            }
            launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        }
        if (appsAdapter != null) appsAdapter.rebuildFiltered();
        else if (activeTab == TAB_FREEZE) renderActiveTab();
    }

    private void toggleFreezeApp(String pkg, boolean freeze) {
        if (!freeze) {
            RuleStore.AppRule prev = store.getRule(pkg);
            boolean wasShizuku = prev != null && prev.frozenViaShizuku;
            store.setRule(pkg, RuleStore.MODE_UNLIMITED, 0, 0, RuleStore.CAP_ACTION_THROTTLE_100, false, false);
            if (wasShizuku) {
                bgExec.execute(() -> {
                    ShizukuHelper.ExecResult r = ShizukuHelper.unfreezePackage(this, pkg);
                    runOnUiThread(() -> Toast.makeText(this,
                            r.ok ? "🔓 تم فك التجميد الحقيقي عبر Shizuku" : "🔓 تم فك تجميد الشبكة", Toast.LENGTH_SHORT).show());
                });
            }
            if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
            if (appsAdapter != null) appsAdapter.rebuildFiltered();
            else renderActiveTab();
            return;
        }

        // A second explicit confirmation is required before invoking Shizuku shell
        // commands that disable a package or terminate its processes.
        new AlertDialog.Builder(this)
                .setTitle("تأكيد تجميد التطبيق")
                .setMessage("قد يؤدي التجميد الحقيقي عبر Shizuku إلى تعطيل التطبيق وخدماته حتى فك التجميد. هل تريد المتابعة؟")
                .setPositiveButton("تأكيد التجميد", (dialog, which) -> bgExec.execute(() -> {
                    boolean shizukuOk = false;
                    if (ShizukuHelper.isRunning(this) && ShizukuHelper.hasPermission(this)) {
                        ShizukuHelper.ExecResult result = ShizukuHelper.freezePackage(this, pkg);
                        shizukuOk = result.ok;
                    }
                    final boolean realFrozen = shizukuOk;
                    runOnUiThread(() -> {
                        store.setRule(pkg, RuleStore.MODE_FROZEN, 100, 0, RuleStore.CAP_ACTION_BLOCK, false, realFrozen);
                        if (DataThrottleVpnService.isRunning) {
                            launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
                            launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
                        }
                        Toast.makeText(this,
                                realFrozen ? "🧊 تم التجميد الحقيقي عبر Shizuku (pm disable-user)"
                                           : "🧊 تم التجميد الشبكي (قطع نت تام؛ الإيقاف الإجباري من Shizuku أو إعدادات النظام)",
                                Toast.LENGTH_SHORT).show();
                        if (appsAdapter != null) appsAdapter.rebuildFiltered();
                        else renderActiveTab();
                    });
                }))
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void forceStopApp(String pkg, String name) {
        new AlertDialog.Builder(this)
                .setTitle("تأكيد الإيقاف الإجباري")
                .setMessage("سيتم إيقاف اتصالات التطبيق، وقد يُنفذ Shizuku أمر force-stop. هل تريد المتابعة؟")
                .setPositiveButton("تأكيد الإيقاف", (dialog, which) -> {
                    if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, pkg);
                    bgExec.execute(() -> {
                        if (ShizukuHelper.isRunning(this) && ShizukuHelper.hasPermission(this)) {
                            ShizukuHelper.ExecResult result = ShizukuHelper.forceStopPackage(this, pkg);
                            if (result.ok) {
                                runOnUiThread(() -> Toast.makeText(this, "⏹ تم إيقاف «" + name + "» إجباريًا عبر Shizuku", Toast.LENGTH_SHORT).show());
                                return;
                            }
                        }
                        runOnUiThread(() -> {
                            Toast.makeText(this, "تم قطع اتصالات «" + name + "» — يمكنك تأكيد الإيقاف الإجباري من النظام", Toast.LENGTH_SHORT).show();
                            try {
                                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
                            } catch (Exception ignored) {}
                        });
                    });
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void showAppGearDialog(AppEntry item) {
        RuleStore.AppRule cur = store.getRule(item.pkg);
        String curMode = cur != null ? cur.mode : RuleStore.MODE_UNLIMITED;
        int curSpd = cur != null ? cur.limitKBps : 150;
        int curCap = cur != null ? cur.dailyCapMB : 0;
        String curCapAct = cur != null ? cur.onCapAction : RuleStore.CAP_ACTION_THROTTLE_100;
        boolean curExempt = cur != null && cur.exemptBgLock;

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(this, 16);
        box.setPadding(pad, pad, pad, pad);
        sv.addView(box);

        final String[] selMode = { curMode };
        final String[] selCapAct = { curCapAct };

        TextView mLbl = UiKit.mutedText(this, pal, "وضع التحكم:");
        box.addView(mLbl);

        String[][] modes = {
            { RuleStore.MODE_THROTTLE, "🎚️ سرعة مخصصة" },
            { RuleStore.MODE_FOREGROUND_ONLY, "🌙 وقت الفتح فقط" },
            { RuleStore.MODE_VIDEO_180P, "🎬 180p (45K)" },
            { RuleStore.MODE_BLOCK, "🚫 قطع نت نهائي" },
            { RuleStore.MODE_FROZEN, "🧊 تجميد" },
            { RuleStore.MODE_UNLIMITED, "🟢 مفتوح" }
        };
        HorizontalScrollView mh = new HorizontalScrollView(this);
        mh.setHorizontalScrollBarEnabled(false);
        LinearLayout mr = new LinearLayout(this);
        mr.setOrientation(LinearLayout.HORIZONTAL);
        mr.setPadding(0, ThemePalette.dp(this, 6), 0, ThemePalette.dp(this, 8));
        TextView[] mChips = new TextView[modes.length];
        for (int i = 0; i < modes.length; i++) {
            final int idx = i;
            final String k = modes[i][0];
            TextView ch = UiKit.chip(this, pal, modes[i][1], k.equals(selMode[0]), pal.primary, 0xFFFFFFFF);
            mChips[i] = ch;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(ThemePalette.dp(this, 5));
            ch.setOnClickListener(v -> {
                selMode[0] = k;
                for (int j = 0; j < mChips.length; j++) {
                    boolean s = (j == idx);
                    mChips[j].setTextColor(s ? 0xFFFFFFFF : pal.muted);
                    mChips[j].setBackground(pal.roundBg(this, s ? pal.primary : pal.inputBg, s ? pal.primary : pal.border, 18));
                }
            });
            mr.addView(ch, lp);
        }
        mh.addView(mr);
        box.addView(mh);

        box.addView(UiKit.mutedText(this, pal, "سرعة مخصصة (KB/s — من 16 إلى 10000):"));
        EditText etSpd = UiKit.styledInput(this, pal, "150", InputType.TYPE_CLASS_NUMBER);
        etSpd.setText(String.valueOf(curSpd));
        box.addView(etSpd);

        TextView capLbl = UiKit.mutedText(this, pal, "حصة يومية (MB — 0 = بدون حد):");
        capLbl.setPadding(0, ThemePalette.dp(this, 8), 0, 0);
        box.addView(capLbl);
        EditText etCap = UiKit.styledInput(this, pal, "0", InputType.TYPE_CLASS_NUMBER);
        etCap.setText(String.valueOf(curCap));
        box.addView(etCap);

        LinearLayout caRow = new LinearLayout(this);
        caRow.setOrientation(LinearLayout.HORIZONTAL);
        caRow.setGravity(Gravity.CENTER_VERTICAL);
        caRow.setPadding(0, ThemePalette.dp(this, 8), 0, ThemePalette.dp(this, 6));
        caRow.addView(UiKit.mutedText(this, pal, "عند انتهاء الحصة: "));
        TextView ca100 = UiKit.chip(this, pal, "تخفيف 100K", !RuleStore.CAP_ACTION_BLOCK.equals(selCapAct[0]), pal.primary, 0xFFFFFFFF);
        TextView caBlk = UiKit.chip(this, pal, "قطع النت", RuleStore.CAP_ACTION_BLOCK.equals(selCapAct[0]), pal.red, 0xFFFFFFFF);
        ca100.setOnClickListener(v -> {
            selCapAct[0] = RuleStore.CAP_ACTION_THROTTLE_100;
            ca100.setTextColor(0xFFFFFFFF); ca100.setBackground(pal.roundBg(this, pal.primary, pal.primary, 18));
            caBlk.setTextColor(pal.muted); caBlk.setBackground(pal.roundBg(this, pal.inputBg, pal.border, 18));
        });
        caBlk.setOnClickListener(v -> {
            selCapAct[0] = RuleStore.CAP_ACTION_BLOCK;
            caBlk.setTextColor(0xFFFFFFFF); caBlk.setBackground(pal.roundBg(this, pal.red, pal.red, 18));
            ca100.setTextColor(pal.muted); ca100.setBackground(pal.roundBg(this, pal.inputBg, pal.border, 18));
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cLp.setMarginEnd(ThemePalette.dp(this, 6));
        caRow.addView(ca100, cLp);
        caRow.addView(caBlk);
        box.addView(caRow);

        Switch swExempt = UiKit.addSettingSwitch(box, this, pal,
                "مستثنى من قفل الخلفية الصارم",
                "يسمح لهذا التطبيق بالعمل في الخلفية حتى عند تفعيل القفل الصارم.",
                curExempt, null);

        Button btnForce = UiKit.outlineBtn(this, pal, "⏹ إيقاف إجباري الآن", pal.redSoft, pal.red, pal.red);
        btnForce.setOnClickListener(v -> forceStopApp(item.pkg, item.name));
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 38));
        fLp.topMargin = ThemePalette.dp(this, 8);
        box.addView(btnForce, fLp);

        new AlertDialog.Builder(this)
                .setTitle("⚙️ تخصيص: " + item.name)
                .setView(sv)
                .setPositiveButton("💾 حفظ وتطبيق", (d, w) -> {
                    int spd = 150;
                    int cap = 0;
                    try { spd = Math.max(16, Math.min(10000, Integer.parseInt(etSpd.getText().toString().trim()))); } catch (Exception ignored) {}
                    try { cap = Math.max(0, Integer.parseInt(etCap.getText().toString().trim())); } catch (Exception ignored) {}
                    if (RuleStore.MODE_FROZEN.equals(selMode[0])) {
                        toggleFreezeApp(item.pkg, true);
                    } else {
                        store.setRule(item.pkg, selMode[0], spd, cap, selCapAct[0], swExempt.isChecked(), false);
                        if (DataThrottleVpnService.isRunning) {
                            if (RuleStore.MODE_BLOCK.equals(selMode[0])) launchVpnService(DataThrottleVpnService.ACTION_KILL_PKG, item.pkg);
                            launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
                        }
                        if (appsAdapter != null) appsAdapter.rebuildFiltered();
                    }
                    Toast.makeText(this, "✅ تم حفظ قاعدة " + item.name, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }


    /* ==================== TAB 3: BACKGROUND APP POLICIES ==================== */
    private View buildBackgroundTab() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(this, 12);
        root.setPadding(pad, pad, pad, ThemePalette.dp(this, 24));
        sv.addView(root);

        root.addView(UiKit.cardTitle(this, pal, "🌙 إدارة تطبيقات الخلفية"));
        root.addView(UiKit.mutedText(this, pal,
                "قائمة مستقلة عن التطبيقات الرئيسية. لكل تطبيق سرعة خلفية وسياسة مستقلة، مع بقاء الحظر اليدوي الصريح أعلى أولوية."));

        if (!PermissionsWizardDialog.hasUsageStatsPerm(this)) {
            TextView warning = UiKit.mutedText(this, pal,
                    "⚠️ دقة معرفة التطبيق الموجود بالخلفية تحتاج إذن بيانات الاستخدام. على بعض إصدارات Android قد تكون نسبة الإسناد أقل دقة.");
            warning.setTextColor(pal.amber);
            root.addView(warning);
            Button grant = UiKit.outlineBtn(this, pal, "تفعيل إذن بيانات الاستخدام", pal.surface2, pal.amber, pal.text);
            grant.setOnClickListener(v -> {
                try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); } catch (Exception ignored) {}
            });
            root.addView(grant);
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            TextView legacyWarning = UiKit.mutedText(this, pal,
                    "ℹ️ جهازك أقدم من Android 10؛ قد لا يستطيع النظام إسناد كل اتصال إلى التطبيق بدقة، لذلك قد تكون السرعة الفردية لبعض التطبيقات تقريبية.");
            legacyWarning.setTextColor(pal.amber);
            LinearLayout.LayoutParams warningLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            warningLp.topMargin = ThemePalette.dp(this, 8);
            root.addView(legacyWarning, warningLp);
        }

        Button add = UiKit.solidBtn(this, pal, "＋ إضافة تطبيقات إلى قائمة الخلفية", pal.primary, 0xFFFFFFFF);
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 44));
        addLp.topMargin = ThemePalette.dp(this, 10);
        addLp.bottomMargin = ThemePalette.dp(this, 12);
        root.addView(add, addLp);
        add.setOnClickListener(v -> showBackgroundAppPicker());

        Set<String> selected = store.getBackgroundManagedPackages();
        root.addView(UiKit.mutedText(this, pal, "التطبيقات المحددة: " + selected.size()));

        List<AppEntry> rows = new ArrayList<>();
        for (AppEntry app : allApps) if (selected.contains(app.pkg)) rows.add(app);
        Collections.sort(rows, (a, b) -> a.name.compareToIgnoreCase(b.name));
        for (String pkg : selected) {
            boolean found = false;
            for (AppEntry a : rows) if (a.pkg.equals(pkg)) { found = true; break; }
            if (!found) rows.add(new AppEntry(pkg, resolveLabel(pkg), false, false));
        }

        if (rows.isEmpty()) {
            root.addView(UiKit.mutedText(this, pal,
                    "لم تضف تطبيقات بعد. اضغط «إضافة تطبيقات» لاختيار التطبيقات التي تريد التحكم في اتصالها بالخلفية."));
        } else {
            for (AppEntry app : rows) {
                RuleStore.AppRule rule = store.getRule(app.pkg);
                if (rule == null || !rule.backgroundManaged) continue;
                LinearLayout card = UiKit.card(this, pal);
                LinearLayout line = new LinearLayout(this);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.CENTER_VERTICAL);

                ImageView icon = new ImageView(this);
                Drawable drawable = iconCache.get(app.pkg);
                if (drawable != null) icon.setImageDrawable(drawable);
                else { icon.setImageResource(R.mipmap.ic_launcher); loadIconAsync(app.pkg, icon); }
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                        ThemePalette.dp(this, 38), ThemePalette.dp(this, 38));
                iconLp.setMarginEnd(ThemePalette.dp(this, 8));
                line.addView(icon, iconLp);

                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);
                TextView name = new TextView(this);
                name.setText(app.name);
                name.setTextColor(pal.text);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                name.setTextSize(13f);
                TextView detail = UiKit.mutedText(this, pal,
                        "سرعة الخلفية: " + (rule.backgroundLimitKBps <= 0 ? "بدون حد إضافي" : UiKit.fmtSpeedPreset(rule.backgroundLimitKBps))
                        + " · " + backgroundPolicyLabel(rule.backgroundPolicy));
                info.addView(name);
                info.addView(detail);
                line.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                card.addView(line);

                LinearLayout actions = new LinearLayout(this);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                Button edit = UiKit.outlineBtn(this, pal, "تعديل السياسة والسرعة", pal.surface2, pal.primary, pal.primaryText);
                edit.setOnClickListener(v -> showBackgroundRuleDialog(app));
                Button remove = UiKit.outlineBtn(this, pal, "إزالة", pal.surface2, pal.red, pal.red);
                remove.setOnClickListener(v -> {
                    store.setBackgroundRule(app.pkg, false, 0, RuleStore.BG_POLICY_INHERIT);
                    if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
                    renderActiveTab();
                });
                LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(0, ThemePalette.dp(this, 36), 1f);
                editLp.setMarginEnd(ThemePalette.dp(this, 6));
                actions.addView(edit, editLp);
                actions.addView(remove, new LinearLayout.LayoutParams(ThemePalette.dp(this, 74), ThemePalette.dp(this, 36)));
                LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                actionsLp.topMargin = ThemePalette.dp(this, 8);
                card.addView(actions, actionsLp);
                root.addView(card);
            }
        }
        return sv;
    }

    private String backgroundPolicyLabel(String policy) {
        if (RuleStore.BG_POLICY_EXEMPT.equals(policy)) return "استثناء من المنع العام";
        if (RuleStore.BG_POLICY_BLOCK.equals(policy)) return "منع دائم بالخلفية";
        return "يتبع المنع العام";
    }

    private void showBackgroundAppPicker() {
        if (allApps == null || allApps.isEmpty()) {
            Toast.makeText(this, "قائمة التطبيقات ما زالت تُحمّل، حاول بعد لحظات.", Toast.LENGTH_SHORT).show();
            return;
        }
        List<AppEntry> sorted = new ArrayList<>(allApps);
        Collections.sort(sorted, (a, b) -> a.name.compareToIgnoreCase(b.name));
        String[] labels = new String[sorted.size()];
        boolean[] checked = new boolean[sorted.size()];
        Set<String> existing = store.getBackgroundManagedPackages();
        for (int i = 0; i < sorted.size(); i++) {
            AppEntry a = sorted.get(i);
            labels[i] = a.name + " · " + a.pkg;
            checked[i] = existing.contains(a.pkg);
        }
        new AlertDialog.Builder(this)
                .setTitle("اختيار تطبيقات الخلفية")
                .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("حفظ القائمة", (dialog, which) -> {
                    for (int i = 0; i < sorted.size(); i++) {
                        AppEntry a = sorted.get(i);
                        RuleStore.AppRule previous = store.getRule(a.pkg);
                        int speed = previous != null && previous.backgroundManaged ? previous.backgroundLimitKBps : 64;
                        String policy = previous != null && previous.backgroundManaged
                                ? previous.backgroundPolicy : RuleStore.BG_POLICY_INHERIT;
                        store.setBackgroundRule(a.pkg, checked[i], speed, policy);
                    }
                    if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
                    renderActiveTab();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void showBackgroundRuleDialog(AppEntry app) {
        RuleStore.AppRule current = store.getRule(app.pkg);
        int currentSpeed = current != null ? current.backgroundLimitKBps : 64;
        String currentPolicy = current != null ? current.backgroundPolicy : RuleStore.BG_POLICY_INHERIT;
        EditText speed = UiKit.styledInput(this, pal, "السرعة بـ KB/s (0 = بدون حد إضافي)", InputType.TYPE_CLASS_NUMBER);
        speed.setGravity(Gravity.CENTER);
        speed.setText(String.valueOf(currentSpeed));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ThemePalette.dp(this, 16), ThemePalette.dp(this, 12),
                ThemePalette.dp(this, 16), ThemePalette.dp(this, 8));
        box.addView(UiKit.mutedText(this, pal, "حدد سرعة هذا التطبيق عندما يكون في الخلفية:"));
        box.addView(speed);
        box.addView(UiKit.mutedText(this, pal, "سياسة المنع:"));
        final String[] policy = { currentPolicy };
        String[] options = { "يتبع المنع العام", "استثناء من المنع العام", "منع دائم بالخلفية" };
        String[] values = { RuleStore.BG_POLICY_INHERIT, RuleStore.BG_POLICY_EXEMPT, RuleStore.BG_POLICY_BLOCK };
        TextView[] choices = new TextView[options.length];
        for (int i = 0; i < options.length; i++) {
            final String value = values[i];
            TextView choice = UiKit.chip(this, pal, options[i], value.equals(policy[0]), pal.primary, 0xFFFFFFFF);
            choices[i] = choice;
            LinearLayout.LayoutParams choiceLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            choiceLp.topMargin = ThemePalette.dp(this, 5);
            box.addView(choice, choiceLp);
            choice.setOnClickListener(v -> {
                policy[0] = value;
                for (int j = 0; j < choices.length; j++) choices[j].setAlpha(values[j].equals(value) ? 1f : 0.65f);
            });
            choice.setAlpha(value.equals(policy[0]) ? 1f : 0.65f);
        }

        new AlertDialog.Builder(this)
                .setTitle("إعداد خلفية " + app.name)
                .setView(box)
                .setPositiveButton("حفظ", (dialog, which) -> {
                    int kbps;
                    try { kbps = Integer.parseInt(speed.getText().toString().trim()); }
                    catch (Exception ignored) { kbps = 64; }
                    kbps = Math.max(0, Math.min(20000, kbps));
                    store.setBackgroundRule(app.pkg, true, kbps, policy[0]);
                    if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
                    renderActiveTab();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    /* ==================== TAB 2: CUT & FREEZE (القطع والتجميد) ==================== */
    private View buildFreezeTab() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(this, 10);
        root.setPadding(pad, pad, pad, ThemePalette.dp(this, 24));
        sv.addView(root);

        // Shizuku Real Freeze Card
        LinearLayout shCard = UiKit.card(this, pal);
        shCard.addView(UiKit.cardTitle(this, pal, "⚡ التجميد الحقيقي عبر Shizuku"));
        boolean installed = ShizukuHelper.isInstalled(this);
        boolean running = installed && ShizukuHelper.isRunning(this);
        boolean perm = running && ShizukuHelper.hasPermission(this);
        String shText;
        if (perm) {
            shText = "✅ Shizuku متصل ومصرّح به (UID=" + ShizukuHelper.getServerUid(this)
                    + ") — التجميد يستخدم التعطيل الحقيقي (pm disable-user) وإعادة التشغيل (pm enable).";
        } else if (running) {
            shText = "⚠️ Shizuku يعمل لكنه يحتاج منح الإذن لمحبس الداتا لتفعيل التجميد الحقيقي.";
        } else if (installed) {
            shText = "⚪ Shizuku مثبّت لكنه غير مشغّل — التجميد الحالي يعمل بدون روت (قطع نت تام + إيقاف عمليات الخلفية).";
        } else {
            shText = "⚪ Shizuku غير مثبّت — التجميد يعمل بدون روت (قطع نت تام + إيقاف الخلفية). عند تثبيت Shizuku يُفعّل التجميد الحقيقي تلقائيًا.";
        }
        shCard.addView(UiKit.mutedText(this, pal, shText));
        if (running && !perm) {
            Button btnGrantSh = UiKit.solidBtn(this, pal, "🔑 منح إذن Shizuku الآن", pal.primary, 0xFFFFFFFF);
            btnGrantSh.setOnClickListener(v -> {
                ShizukuHelper.requestPermission(this, REQ_SHIZUKU);
                uiHandler.postDelayed(this::renderActiveTab, 1200L);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 38));
            lp.topMargin = ThemePalette.dp(this, 8);
            shCard.addView(btnGrantSh, lp);
        }
        root.addView(shCard);

        // Permanent Cut-Net List
        LinearLayout blkCard = UiKit.card(this, pal);
        blkCard.addView(UiKit.cardTitle(this, pal, "🚫 تطبيقات مقطوع عنها النت نهائيًا (" + store.getBlockedCount() + ")"));
        int blkCount = 0;
        for (Map.Entry<String, RuleStore.AppRule> e : store.getAllRulesSnapshot().entrySet()) {
            if (!RuleStore.MODE_BLOCK.equals(e.getValue().mode)) continue;
            blkCount++;
            addManagedQuickRow(blkCard, e.getKey(), "مقطوع نهائيًا", "🔓 فك القطع",
                    () -> applyAppQuickRule(e.getKey(), RuleStore.MODE_UNLIMITED, 0));
        }
        if (blkCount == 0) blkCard.addView(UiKit.mutedText(this, pal, "لا توجد تطبيقات مقطوع عنها الإنترنت حاليًا."));
        root.addView(blkCard);

        // Frozen Apps List
        LinearLayout frzCard = UiKit.card(this, pal);
        frzCard.addView(UiKit.cardTitle(this, pal, "🧊 التطبيقات المجمّدة (" + store.getFrozenCount() + ")"));
        int frzCount = 0;
        for (Map.Entry<String, RuleStore.AppRule> e : store.getAllRulesSnapshot().entrySet()) {
            if (!RuleStore.MODE_FROZEN.equals(e.getValue().mode)) continue;
            frzCount++;
            String sub = e.getValue().frozenViaShizuku ? "مجمّد حقيقي (Shizuku)" : "مجمّد (قطع نت + إيقاف خلفية)";
            addManagedQuickRow(frzCard, e.getKey(), sub, "☀️ فك التجميد",
                    () -> toggleFreezeApp(e.getKey(), false));
        }
        if (frzCount == 0) frzCard.addView(UiKit.mutedText(this, pal, "لا توجد تطبيقات مجمّدة حاليًا."));
        root.addView(frzCard);

        // Custom Blocked Domains
        LinearLayout domCard = UiKit.card(this, pal);
        domCard.addView(UiKit.cardTitle(this, pal, "🌐 حظر نطاقات ومواقع مخصصة"));
        LinearLayout domRow = new LinearLayout(this);
        domRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText etDom = UiKit.styledInput(this, pal, "مثال: tiktok.com", InputType.TYPE_CLASS_TEXT);
        etDom.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        Button btnAddDom = UiKit.solidBtn(this, pal, "➕ حظر", pal.red, 0xFFFFFFFF);
        btnAddDom.setOnClickListener(v -> {
            String d = etDom.getText().toString().trim();
            if (store.addCustomDomain(d)) {
                Toast.makeText(this, "🚫 تم حظر النطاق: " + d, Toast.LENGTH_SHORT).show();
                renderActiveTab();
            } else {
                Toast.makeText(this, "أدخل نطاقًا صحيحًا مثل example.com", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, ThemePalette.dp(this, 40), 1f);
        dlp.setMarginEnd(ThemePalette.dp(this, 6));
        domRow.addView(etDom, dlp);
        domRow.addView(btnAddDom, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ThemePalette.dp(this, 40)));
        domCard.addView(domRow);

        Set<String> doms = store.getCustomDomains();
        if (doms.isEmpty()) {
            TextView empty = UiKit.mutedText(this, pal, "لا توجد نطاقات محظورة يدويًا.");
            empty.setPadding(0, ThemePalette.dp(this, 8), 0, 0);
            domCard.addView(empty);
        } else {
            for (String d : doms) {
                LinearLayout r = new LinearLayout(this);
                r.setOrientation(LinearLayout.HORIZONTAL);
                r.setGravity(Gravity.CENTER_VERTICAL);
                r.setPadding(0, ThemePalette.dp(this, 6), 0, ThemePalette.dp(this, 2));
                TextView tv = UiKit.mutedText(this, pal, "🚫 " + d);
                tv.setTextColor(pal.text);
                r.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView del = UiKit.chip(this, pal, "إزالة", true, pal.redSoft, pal.red);
                del.setOnClickListener(v -> { store.removeCustomDomain(d); renderActiveTab(); });
                r.addView(del);
                domCard.addView(r);
            }
        }
        root.addView(domCard);

        return sv;
    }

    private void addManagedQuickRow(LinearLayout parent, String pkg, String sub, String btnLbl, Runnable onClick) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, ThemePalette.dp(this, 6), 0, ThemePalette.dp(this, 6));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView tvName = new TextView(this);
        tvName.setText(resolveLabel(pkg));
        tvName.setTextColor(pal.text);
        tvName.setTextSize(13.5f);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        info.addView(tvName);
        info.addView(UiKit.mutedText(this, pal, sub));
        r.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btn = UiKit.outlineBtn(this, pal, btnLbl, pal.greenSoft, pal.green, pal.green);
        btn.setOnClickListener(v -> onClick.run());
        r.addView(btn);
        parent.addView(r);
        parent.addView(UiKit.divider(this, pal));
    }

    /* ==================== TAB 3: USAGE & STATS (الاستهلاك) ==================== */
    private View buildStatsTab() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(this, 10);
        root.setPadding(pad, pad, pad, ThemePalette.dp(this, 24));
        sv.addView(root);

        // Monthly budget daily bar
        if (store.monthlyBudgetEnabled) {
            LinearLayout bCard = UiKit.card(this, pal);
            int allow = store.getDailyBudgetAllowanceMB();
            double usedMb = store.getTotalTodayBytes() / (1024.0 * 1024.0);
            bCard.addView(UiKit.cardTitle(this, pal, "💰 حصة اليوم من الباقة الشهرية"));
            TextView tvB = new TextView(this);
            tvB.setText(String.format(Locale.US, "%.1f MB من %d MB (%d%%)",
                    usedMb, allow, Math.min(100, (int) ((usedMb * 100.0) / Math.max(1, allow)))));
            tvB.setTextColor(store.isOverDailyGlobalBudget() ? pal.red : pal.primaryText);
            tvB.setTypeface(Typeface.DEFAULT_BOLD);
            bCard.addView(tvB);
            root.addView(bCard);
        }

        // 14-Day Chart + EGP Savings Calculator
        LinearLayout chCard = UiKit.card(this, pal);
        Map<String, Long> hist = store.getDailyHistorySnapshot();
        long sumBytes = 0L;
        for (Long v : hist.values()) sumBytes += (v != null ? v : 0L);
        double totalGb = sumBytes / (1024.0 * 1024.0 * 1024.0);
        // Estimated saved data from throttling + blocked ads & background (~40% savings + 35KB/blocked item)
        double savedGb = (totalGb * 0.42) + ((store.getBlockedAdsCount() + store.getBlockedBgCount()) * 35.0 / (1024.0 * 1024.0));
        double savedEgp = savedGb * store.egpPerGb;

        LinearLayout chHd = new LinearLayout(this);
        chHd.setOrientation(LinearLayout.HORIZONTAL);
        chHd.setGravity(Gravity.CENTER_VERTICAL);
        chHd.addView(UiKit.cardTitle(this, pal, "📈 إحصائيات 14 يوم + التوفير بالجنيه"),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView tvEgp = new TextView(this);
        tvEgp.setText(String.format(Locale.US, "~%.1f ج.م موفّرة", savedEgp));
        tvEgp.setTextColor(pal.green);
        tvEgp.setTypeface(Typeface.DEFAULT_BOLD);
        chHd.addView(tvEgp);
        chCard.addView(chHd);

        LinearLayout egpRow = new LinearLayout(this);
        egpRow.setOrientation(LinearLayout.HORIZONTAL);
        egpRow.setGravity(Gravity.CENTER_VERTICAL);
        egpRow.addView(UiKit.mutedText(this, pal, "سعر الجيجا (ج.م): "));
        EditText etEgp = UiKit.styledInput(this, pal, "15", InputType.TYPE_CLASS_NUMBER);
        etEgp.setText(String.valueOf(store.egpPerGb));
        Button btnEgp = UiKit.outlineBtn(this, pal, "تحديث", pal.inputBg, pal.border, pal.primaryText);
        btnEgp.setOnClickListener(v -> {
            try { store.egpPerGb = Math.max(1, Integer.parseInt(etEgp.getText().toString().trim())); } catch (Exception ignored) {}
            store.saveSettings();
            renderActiveTab();
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ThemePalette.dp(this, 72), LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.setMarginEnd(ThemePalette.dp(this, 6));
        egpRow.addView(etEgp, elp);
        egpRow.addView(btnEgp);
        chCard.addView(egpRow);

        UsageChartView chart = new UsageChartView(this);
        chart.setData(hist, pal);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(this, 130));
        chLp.topMargin = ThemePalette.dp(this, 8);
        chCard.addView(chart, chLp);
        root.addView(chCard);

        // Real Speed & Ping Test
        LinearLayout stCard = UiKit.card(this, pal);
        LinearLayout stHd = new LinearLayout(this);
        stHd.setOrientation(LinearLayout.HORIZONTAL);
        stHd.setGravity(Gravity.CENTER_VERTICAL);
        stHd.addView(UiKit.cardTitle(this, pal, "⚡ اختبار السرعة والبنج الحقيقي"),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView tvTestOut = UiKit.mutedText(this, pal, "اضغط «ابدأ الاختبار» لقياس البنج الحقيقي وسرعة التحميل الفعلية.");
        Button btnTest = UiKit.solidBtn(this, pal, "▶ ابدأ الاختبار", pal.primary, 0xFFFFFFFF);
        btnTest.setOnClickListener(v -> {
            btnTest.setEnabled(false);
            tvTestOut.setText("⏳ جاري قياس البنج وسرعة التحميل الفعلية...");
            bgExec.execute(() -> {
                SpeedTester.Result r = SpeedTester.runNow();
                runOnUiThread(() -> {
                    btnTest.setEnabled(true);
                    tvTestOut.setTextColor(pal.text);
                    tvTestOut.setText(r.summary);
                });
            });
        });
        stHd.addView(btnTest);
        stCard.addView(stHd);
        stCard.addView(tvTestOut);
        root.addView(stCard);

        // Live Firewall Connection Log with 1-tap domain block
        LinearLayout fwCard = UiKit.card(this, pal);
        LinearLayout fwHd = new LinearLayout(this);
        fwHd.setOrientation(LinearLayout.HORIZONTAL);
        fwHd.setGravity(Gravity.CENTER_VERTICAL);
        fwHd.addView(UiKit.cardTitle(this, pal, "🔥 سجل الاتصالات الحي (Firewall Log)"),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Switch swFw = new Switch(this);
        swFw.setChecked(store.liveFirewallLogEnabled);
        swFw.setOnCheckedChangeListener((b, c) -> {
            store.liveFirewallLogEnabled = c;
            store.saveSettings();
            onSettingsChanged(false);
        });
        fwHd.addView(swFw);
        Button btnFwClear = UiKit.outlineBtn(this, pal, "🗑️", pal.inputBg, pal.border, pal.red);
        btnFwClear.setOnClickListener(v -> { store.clearConnectionLogs(); renderActiveTab(); });
        fwHd.addView(btnFwClear);
        fwCard.addView(fwHd);

        List<RuleStore.ConnectionLogEntry> logs = store.getConnectionLogsSnapshot();
        if (logs.isEmpty()) {
            fwCard.addView(UiKit.mutedText(this, pal, "فعّل السجل لمراقبة كل اتصال ودومين لحظة بلحظة وحظر أي دومين بضغطة."));
        } else {
            int max = Math.min(25, logs.size());
            for (int i = 0; i < max; i++) {
                RuleStore.ConnectionLogEntry e = logs.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, ThemePalette.dp(this, 4), 0, ThemePalette.dp(this, 4));
                TextView tv = UiKit.mutedText(this, pal,
                        "[" + e.action + "] " + e.target + ":" + e.port + " (" + resolveLabel(e.pkg) + ")");
                tv.setTextColor("BLOCKED".equals(e.action) || "AD_BLOCKED".equals(e.action) ? pal.red : pal.text);
                row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                if (e.target.contains(".") && !Character.isDigit(e.target.charAt(0))) {
                    TextView blk = UiKit.chip(this, pal, "حظر", true, pal.redSoft, pal.red);
                    blk.setOnClickListener(v -> {
                        store.addCustomDomain(e.target);
                        Toast.makeText(this, "🚫 تم حظر " + e.target, Toast.LENGTH_SHORT).show();
                    });
                    row.addView(blk);
                }
                fwCard.addView(row);
            }
        }
        root.addView(fwCard);

        // Top Data Consumers Today
        LinearLayout topCard = UiKit.card(this, pal);
        topCard.addView(UiKit.cardTitle(this, pal, "📊 أكثر التطبيقات سحبًا للداتا اليوم"));
        List<Map.Entry<String, Long>> topList = new ArrayList<>(store.getTodayBytesSnapshot().entrySet());
        Collections.sort(topList, (a, b) -> Long.compare(b.getValue(), a.getValue()));
        if (topList.isEmpty()) {
            topCard.addView(UiKit.mutedText(this, pal, "لا يوجد استهلاك مسجّل اليوم بعد."));
        } else {
            int max = Math.min(10, topList.size());
            for (int i = 0; i < max; i++) {
                Map.Entry<String, Long> e = topList.get(i);
                LinearLayout r = new LinearLayout(this);
                r.setOrientation(LinearLayout.HORIZONTAL);
                r.setPadding(0, ThemePalette.dp(this, 4), 0, ThemePalette.dp(this, 4));
                TextView n = new TextView(this);
                n.setText((i + 1) + ". " + resolveLabel(e.getKey()));
                n.setTextColor(pal.text);
                n.setTextSize(13f);
                r.addView(n, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView v = new TextView(this);
                v.setText(UiKit.fmtBytes(e.getValue()));
                v.setTextColor(pal.primaryText);
                v.setTypeface(Typeface.DEFAULT_BOLD);
                r.addView(v);
                topCard.addView(r);
            }
        }
        root.addView(topCard);

        // Background Thief Radar
        LinearLayout bgCard = UiKit.card(this, pal);
        bgCard.addView(UiKit.cardTitle(this, pal, "🚨 رادار سرقة الخلفية"));
        List<Map.Entry<String, Long>> bgList = new ArrayList<>(store.getBgBytesSnapshot().entrySet());
        Collections.sort(bgList, (a, b) -> Long.compare(b.getValue(), a.getValue()));
        if (bgList.isEmpty()) {
            bgCard.addView(UiKit.mutedText(this, pal, "ممتاز — لا يوجد سحب خلفي مشبوه اليوم."));
        } else {
            int max = Math.min(8, bgList.size());
            for (int i = 0; i < max; i++) {
                Map.Entry<String, Long> e = bgList.get(i);
                addManagedQuickRow(bgCard, e.getKey(), "سحب خلفي: " + UiKit.fmtBytes(e.getValue()),
                        "🧊 تجميد", () -> toggleFreezeApp(e.getKey(), true));
            }
        }
        root.addView(bgCard);

        return sv;
    }

    /* ==================== LIVE UPDATE & SERVICE LAUNCH ==================== */
    private void updateLiveHeaderAndHome() {
        boolean running = DataThrottleVpnService.isRunning;
        if (btnPower != null) {
            if (running) {
                btnPower.setText("⏹ إيقاف");
                btnPower.setBackground(pal.roundBg(this, 0xFFEF4444, 0, 18));
            } else {
                btnPower.setText("▶ تشغيل");
                btnPower.setBackground(pal.roundBg(this, 0xFF10B981, 0, 18));
            }
        }
        if (tvHomeSpeed != null) {
            long vpnK = store.getTotalLiveKBps();
            long mobK = DataThrottleVpnService.mobileHardwareBytesPerSec / 1024L;
            long devK = DataThrottleVpnService.deviceLiveBytesPerSec / 1024L;
            boolean onWifi = NetworkStateHelper.isOnWifi(this);
            long liveK = (!onWifi && running && mobK > 0)
                    ? mobK
                    : ((running && !DataThrottleVpnService.isPausedOnWifi && vpnK > 0)
                        ? vpnK : (running ? devK / 2L : 0L));
            tvHomeSpeed.setText(liveK >= 1024
                    ? String.format(Locale.US, "%.2f MB/s", liveK / 1024.0)
                    : String.format(Locale.US, "%d KB/s", liveK));

            if (running) {
                if (store.pausedByUser) {
                    tvHomeStatus.setText("⏸ شغال (متوقف مؤقتًا من الإشعار)");
                } else if (DataThrottleVpnService.isPausedOnWifi) {
                    tvHomeStatus.setText("📶 شغال · تحديد الواي فاي مغلق (المقطوع والمجمّد محجوب 100%)");
                } else if (DataThrottleVpnService.isPausedOnMobile) {
                    tvHomeStatus.setText("📡 شغال · تحديد الداتا مغلق (المقطوع والمجمّد محجوب 100%)");
                } else {
                    String tag = store.globalCustomSpeedKBps > 0
                            ? (" · سقف " + UiKit.fmtSpeedPreset(store.globalCustomSpeedKBps)) : "";
                    String hwTag = !onWifi ? String.format(Locale.US, " · سحب الشريحة الفعلي: %dK", mobK) : " · واي فاي";
                    tvHomeStatus.setText("🟢 شغال الآن" + tag + hwTag);
                }
            } else if (store.sleepingForNoNet && store.userWantedVpn) {
                tvHomeStatus.setText("🌙 نائم لتوفير البطارية — سيستيقظ تلقائيًا فور فتح الداتا/الواي فاي");
            } else {
                tvHomeStatus.setText("⚪ متوقف — اضغط تشغيل لحماية باقتك");
            }

            tvHomeToday.setText(UiKit.fmtBytes(store.getTotalTodayBytes()));
            tvKpiBg.setText(String.valueOf(store.getBlockedBgCount()));
            tvKpiAds.setText(String.valueOf(store.getBlockedAdsCount()));
            tvKpiDns.setText(String.valueOf(store.getDnsCacheHits()));
            tvKpiCut.setText(String.valueOf(store.getBlockedCount() + store.getFrozenCount()));
            tvGlobalBadge.setText(store.globalCustomSpeedKBps > 0
                    ? ("سقف: " + UiKit.fmtSpeedPreset(store.globalCustomSpeedKBps)) : "تلقائي");
        }
    }

    private void toggleVpnPower() {
        if (DataThrottleVpnService.isRunning || (store.sleepingForNoNet && store.userWantedVpn)) {
            store.userWantedVpn = false;
            store.sleepingForNoNet = false;
            store.saveSettingsSync();
            WakeArmer.disarmSleepWatchers(this);
            launchVpnService(DataThrottleVpnService.ACTION_STOP, null);
            Toast.makeText(this, "⏹ تم إيقاف محبس الداتا", Toast.LENGTH_SHORT).show();
            uiHandler.postDelayed(this::updateLiveHeaderAndHome, 250L);
        } else {
            requestVpnAndStart();
        }
    }

    private void requestVpnAndStart() {
        try {
            Intent prep = VpnService.prepare(this);
            if (prep != null) {
                startActivityForResult(prep, REQ_VPN);
                return;
            }
            launchVpnService(DataThrottleVpnService.ACTION_START, null);
            uiHandler.postDelayed(this::updateLiveHeaderAndHome, 350L);
        } catch (Exception t) {
            Toast.makeText(this, "تعذّر طلب إذن VPN: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void launchVpnService(String action, String extraPkg) {
        Intent i = new Intent(this, DataThrottleVpnService.class).setAction(action);
        if (extraPkg != null) i.putExtra(DataThrottleVpnService.EXTRA_PKG, extraPkg);
        try {
            boolean needFgs = DataThrottleVpnService.ACTION_START.equals(action)
                    || DataThrottleVpnService.ACTION_WAKE_START.equals(action)
                    || DataThrottleVpnService.ACTION_RECONFIGURE.equals(action)
                    || DataThrottleVpnService.ACTION_TOGGLE_PAUSE.equals(action);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && needFgs) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception t) {
            DiagLog.log(this, "UI_SVC_ERR", action + ": " + t.getMessage());
        }
    }

    private void showQuickThemeDialog() {
        String[] labels = { "🔵 أزرق أبيض (الافتراضي)", "👑 ملكي داكن", "🟢 زمردي أبيض", "⚫ أموليد بطارية", "🟣 بنفسجي داكن" };
        String[] ids = { "blue_light", "royal_dark", "emerald_light", "amoled_black", "violet_dark" };
        new AlertDialog.Builder(this)
                .setTitle("🎨 اختر مظهر محبس الداتا")
                .setItems(labels, (d, which) -> onThemeSelected(ids[which]))
                .show();
    }

    /* ==================== APP INDEXING & ICONS ==================== */
    private void loadInstalledAppsAsync() {
        bgExec.execute(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            List<AppEntry> list = new ArrayList<>(installed.size());
            String self = getPackageName();
            for (ApplicationInfo ai : installed) {
                if (self.equals(ai.packageName)) continue;
                boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean launch = pm.getLaunchIntentForPackage(ai.packageName) != null;
                String label;
                try { label = pm.getApplicationLabel(ai).toString(); } catch (Exception e) { label = ai.packageName; }
                list.add(new AppEntry(ai.packageName, label, isSys, launch));
            }
            allApps = list;
            runOnUiThread(() -> {
                if (appsAdapter != null) appsAdapter.rebuildFiltered();
                if (activeTab == TAB_BACKGROUND) renderActiveTab();
            });
        });
    }

    private void loadIconAsync(String pkg, ImageView target) {
        target.setTag(pkg);
        bgExec.execute(() -> {
            try {
                Drawable d = getPackageManager().getApplicationIcon(pkg);
                if (d != null) {
                    iconCache.put(pkg, d);
                    runOnUiThread(() -> {
                        if (pkg.equals(target.getTag())) target.setImageDrawable(d);
                    });
                }
            } catch (Exception ignored) {}
        });
    }

    private String resolveLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "النظام";
        try { return getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString(); }
        catch (Exception ignored) { return pkg; }
    }

    /* ==================== WIZARD & SETTINGS CALLBACKS ==================== */
    @Override
    public void onWizardRequestNotificationPerm() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF);
        }
    }

    @Override
    public void onWizardRequestVpnConsent() {
        Intent prep = VpnService.prepare(this);
        if (prep != null) startActivityForResult(prep, REQ_VPN);
        else if (wizard != null) wizard.refreshStepUi();
    }

    @Override
    public void onWizardCompleted() {
        Toast.makeText(this, "✅ تم إعداد الصلاحيات بنجاح — اضغط تشغيل للبدء!", Toast.LENGTH_SHORT).show();
        renderActiveTab();
    }

    @Override
    public void onThemeSelected(String themeId) {
        store.themeId = themeId;
        store.saveSettings();
        buildScaffold();
    }

    @Override
    public void onSettingsChanged(boolean needVpnReconfigure) {
        if (DataThrottleVpnService.isRunning) {
            launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        }
    }

    @Override
    public void onFloatingMeterChanged() {
        if (DataThrottleVpnService.isRunning) {
            launchVpnService(DataThrottleVpnService.ACTION_REFRESH_OVERLAY, null);
        }
    }

    @Override
    public void onHotspotChanged() {
        if (DataThrottleVpnService.isRunning) {
            launchVpnService(DataThrottleVpnService.ACTION_SYNC_HOTSPOT, null);
        } else if (store.hotspotGuardEnabled) {
            // Allow Hotspot Proxy :8899 to run even before VPN is toggled ON if user enables it
            if (DataThrottleVpnService.activeHotspotServer == null) {
                DataThrottleVpnService.activeHotspotServer = new HotspotProxyServer(this, store);
            }
            DataThrottleVpnService.activeHotspotServer.start();
            DataThrottleVpnService.activeHotspotServer.refreshCap();
        } else if (DataThrottleVpnService.activeHotspotServer != null) {
            DataThrottleVpnService.activeHotspotServer.stop();
            DataThrottleVpnService.activeHotspotServer = null;
        }
    }

    @Override
    public void onStartLocalHotspot(HotspotProxyServer.LocalHotspotCallback cb) {
        if (DataThrottleVpnService.activeHotspotServer == null) {
            DataThrottleVpnService.activeHotspotServer = new HotspotProxyServer(this, store);
        }
        DataThrottleVpnService.activeHotspotServer.start();
        DataThrottleVpnService.activeHotspotServer.startLocalHotspot(cb);
    }

    @Override
    public void onStopLocalHotspot() {
        if (DataThrottleVpnService.activeHotspotServer != null) {
            DataThrottleVpnService.activeHotspotServer.stopLocalHotspot();
        }
    }

    @Override
    public void onOpenWizard() {
        store.saveWizardState(0, false);
        if (wizard == null) wizard = new PermissionsWizardDialog(this, store, this);
        wizard.show();
    }

    @Override
    public void onRequestOverlayPerm() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onRequestWifiSsidPermission() {
        String permission = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            setPerSsidEnabled(true);
            return;
        }
        requestPermissions(new String[] { permission }, REQ_WIFI_SSID);
    }

    private void setPerSsidEnabled(boolean enabled) {
        store.perSsidEnabled = enabled;
        store.saveSettings();
        if (DataThrottleVpnService.isRunning) {
            launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        }
        renderActiveTab();
    }

    @Override
    public void onResetAllRules() {
        store.resetAllRules();
        if (DataThrottleVpnService.isRunning) launchVpnService(DataThrottleVpnService.ACTION_RECONFIGURE, null);
        Toast.makeText(this, "♻️ تم إعادة ضبط كل القواعد", Toast.LENGTH_SHORT).show();
        renderActiveTab();
    }

    @Override
    public void onRefreshUi() {
        renderActiveTab();
    }
}
