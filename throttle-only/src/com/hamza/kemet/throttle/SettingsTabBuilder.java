package com.hamza.kemet.throttle;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * Builds the pure-native Settings tab with clear Arabic explanations under every option,
 * live Floating Speed Meter preview (5 approved shapes),
 * Multi-DNS/DoH, AdBlock/OEM AdBlock, Per-SSID, Nightly Schedule, Monthly Budget,
 * Biometric+PIN Lock, Backup/Import, and Diagnostics Log.
 */
public final class SettingsTabBuilder {

    public interface Actions {
        void onThemeSelected(String themeId);
        void onSettingsChanged(boolean needVpnReconfigure);
        void onFloatingMeterChanged();
        void onOpenWizard();
        void onRequestOverlayPerm();
        void onRequestWifiSsidPermission();
        void onResetAllRules();
        void onRefreshUi();
    }

    private SettingsTabBuilder() {}

    public static ScrollView build(Activity act, RuleStore store, ThemePalette pal,
                                   ExecutorService bgExec, Actions actions) {
        ScrollView sv = new ScrollView(act);
        sv.setFillViewport(true);
        sv.setBackgroundColor(pal.bg);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(act, 10);
        root.setPadding(pad, pad, pad, ThemePalette.dp(act, 24));
        sv.addView(root);

        addThemesCard(act, root, store, pal, actions);
        addCompatibilityNotice(act, root, pal);
        addNetworksAndWhatsAppCard(act, root, store, pal, actions);
        addAutoWakeAndNotifCard(act, root, store, pal, actions);
        addFloatingMeterCard(act, root, store, pal, actions);
        addDnsAndAdBlockCard(act, root, store, pal, actions);
        addBackgroundAndProtectionCard(act, root, store, pal, actions);
        addPerSsidScheduleBudgetCard(act, root, store, pal, actions);
        addSecurityAndBackupCard(act, root, store, pal, actions);
        addDiagnosticsAndResetCard(act, root, store, pal, actions);

        return sv;
    }

    private static void addCompatibilityNotice(Activity act, LinearLayout root, ThemePalette pal) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "⚠️ ملاحظات التوافق المهمة"));
        card.addView(UiKit.mutedText(act, pal,
                "• تحديد التطبيق المالك لكل اتصال يعتمد على Android 10 أو أحدث ومعرّف UID غير مشترك. على Android 7–9 أو مع UID مشترك، تُطبّق السياسة العامة فقط؛ ولا يمكن ضمان قواعد التطبيق أو الحصة الفردية أو قفل الخلفية.\n"
                + "• كل IPv6 يدخل الـVPN عبر المسار الافتراضي ::/0؛ ويُسمح فقط بعناوين global-unicast (2000::/3) عبر TCP/UDP بعد التحقق. link-local وULA وICMPv6 والحزم المجزأة والبروتوكولات غير المدعومة تُسقط داخل TUN لمنع التسرب.\n"
                + "• لا تعتبر هذه النسخة اجتازت اختبار تشغيل شاملًا قبل نجاح بناء CI واختبارها على أجهزة فعلية."));
        root.addView(card);
    }

    /* ==================== 1B) WI-FI & MOBILE THROTTLING + WHATSAPP INDEPENDENT SPEED ==================== */
    private static void addNetworksAndWhatsAppCard(Activity act, LinearLayout root, RuleStore store,
                                                   ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "📶 تحديد السرعة (واي فاي + داتا) واستثناء واتساب"));

        UiKit.addSettingSwitch(card, act, pal,
                "تطبيق التحديد على الواي فاي (Wi-Fi)",
                "فتح: يطبق سقف السرعة وقواعد التطبيقات على شبكة الواي فاي. غلق: الواي فاي مفتوح بالكامل (مع بقاء المقطوع نهائيًا محجوبًا).",
                store.throttleOnWifi, (b, checked) -> {
                    store.throttleOnWifi = checked;
                    store.saveSettings();
                    actions.onSettingsChanged(false);
                });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "تطبيق التحديد على بيانات الهاتف (الداتا 4G/5G)",
                "فتح: يطبق سقف السرعة وقواعد التطبيقات على باقة الشريحة. غلق: الداتا مفتوحة بالكامل (مع بقاء المقطوع نهائيًا محجوبًا).",
                store.throttleOnMobile, (b, checked) -> {
                    store.throttleOnMobile = checked;
                    store.saveSettings();
                    actions.onSettingsChanged(false);
                });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "استثناء واتساب من التضييق العام وقفل الخلفية",
                "عند التفعيل: واتساب لا يتأثر بسقف السرعة العام ولا قفل الخلفية ولا حظر المكالمات، ويعمل بسرعته المستقلة الثابتة بالأسفل (افتراضيًا 180 KB/s).",
                store.waExemptFromThrottle, (b, checked) -> {
                    store.waExemptFromThrottle = checked;
                    store.saveSettings();
                    actions.onSettingsChanged(false);
                });

        LinearLayout waRow = new LinearLayout(act);
        waRow.setOrientation(LinearLayout.HORIZONTAL);
        waRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wLp.topMargin = ThemePalette.dp(act, 6);

        TextView waLbl = UiKit.mutedText(act, pal, "سرعة واتساب المستقلة (KB/s · 0=مفتوح): ");
        EditText etWa = UiKit.styledInput(act, pal, "180", InputType.TYPE_CLASS_NUMBER);
        etWa.setGravity(Gravity.CENTER);
        etWa.setText(String.valueOf(store.waBgSpeedKBps));
        Button btnWaSave = UiKit.solidBtn(act, pal, "حفظ", pal.primary, 0xFFFFFFFF);
        btnWaSave.setOnClickListener(v -> {
            String raw = etWa.getText().toString().trim();
            int spd = 180;
            try { spd = Integer.parseInt(raw); } catch (Exception ignored) {}
            store.waBgSpeedKBps = spd <= 0 ? 0 : Math.max(16, Math.min(20000, spd));
            store.waBgLiteMode = (store.waBgSpeedKBps > 0);
            store.waExemptFromThrottle = true;
            store.saveSettings();
            actions.onSettingsChanged(false);
            Toast.makeText(act,
                    store.waBgSpeedKBps <= 0
                            ? "💬 واتساب الآن مفتوح بدون أي حد سرعة"
                            : ("💬 تم تثبيت سرعة واتساب المستقلة على " + store.waBgSpeedKBps + " KB/s"),
                    Toast.LENGTH_SHORT).show();
            actions.onRefreshUi();
        });

        waRow.addView(waLbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f));
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(ThemePalette.dp(act, 76), ThemePalette.dp(act, 38));
        inpLp.setMarginEnd(ThemePalette.dp(act, 6));
        waRow.addView(etWa, inpLp);
        waRow.addView(btnWaSave, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ThemePalette.dp(act, 38)));
        card.addView(waRow, wLp);

        root.addView(card);
    }

    /* ==================== 1) 5 THEMES ==================== */
    private static void addThemesCard(Activity act, LinearLayout root, RuleStore store,
                                      ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "🎨 اختيار ثيم التطبيق (5 ثيمات + داكن وأموليد)"));
        card.addView(UiKit.mutedText(act, pal, "يغيّر ألوان الواجهة بالكامل وشريط الحالة فورًا."));

        String[][] themes = {
            { "blue_light", "أزرق أبيض" },
            { "royal_dark", "ملكي داكن" },
            { "emerald_light", "زمردي أبيض" },
            { "amoled_black", "أموليد بطارية" },
            { "violet_dark", "بنفسجي داكن" }
        };
        int[] dots = { 0xFF2563EB, 0xFFF5B430, 0xFF059669, 0xFF000000, 0xFF7C3AED };

        HorizontalScrollView hsv = new HorizontalScrollView(act);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, ThemePalette.dp(act, 8), 0, ThemePalette.dp(act, 2));

        for (int i = 0; i < themes.length; i++) {
            final String id = themes[i][0];
            boolean sel = id.equals(store.themeId);
            TextView ch = UiKit.chip(act, pal, "● " + themes[i][1], sel, dots[i],
                    "royal_dark".equals(id) ? 0xFF070D19 : 0xFFFFFFFF);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(ThemePalette.dp(act, 6));
            ch.setOnClickListener(v -> actions.onThemeSelected(id));
            row.addView(ch, lp);
        }
        hsv.addView(row);
        card.addView(hsv);
        root.addView(card);
    }

    /* ==================== 2) AUTO-WAKE + PERSISTENT NOTIF + STATUS METER ==================== */
    private static void addAutoWakeAndNotifCard(Activity act, LinearLayout root, RuleStore store,
                                                ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "🌙 الاستيقاظ التلقائي والإشعار الدائم"));

        UiKit.addSettingSwitch(card, act, pal,
                "الاستيقاظ التلقائي عند عودة النت (والنوم الكامل عند إغلاقه)",
                "عند قفل الداتا والواي فاي معًا: تتوقف الخدمة ويختفي الإشعار تمامًا لتوفير البطارية، ويعود تلقائيًا بنفس الإعدادات بمجرد فتح الداتا أو الواي فاي بدون فتح البرنامج.",
                store.autoWakeEnabled, (b, checked) -> {
                    store.autoWakeEnabled = checked;
                    store.saveSettingsSync();
                    if (!checked) WakeArmer.disarmSleepWatchers(act);
                    actions.onSettingsChanged(false);
                });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "الإشعار الدائم في شريط الإشعارات",
                "يعرض السرعة واستهلاك اليوم مع أزرار (إيقاف مؤقت/استئناف · إيقاف · إغلاق). عند إيقافه مع إغلاق عدّاد شريط النظام يختفي الإشعار تمامًا.",
                store.persistentNotificationEnabled, (b, checked) -> {
                    store.persistentNotificationEnabled = checked;
                    store.saveSettings();
                    actions.onFloatingMeterChanged();
                });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "عدّاد السرعة اللحظي في شريط النظام",
                "يعرض سرعة الإنترنت الحية بخط كبير وأرقام إنجليزية (123 KB/s) بجوار الشبكة والساعة أعلى الشاشة.",
                store.statusBarSpeedMeter, (b, checked) -> {
                    store.statusBarSpeedMeter = checked;
                    store.saveSettings();
                    actions.onFloatingMeterChanged();
                });

        root.addView(card);
    }

    /* ==================== 3) FLOATING SPEED METER WITH LIVE PREVIEW ==================== */
    private static void addFloatingMeterCard(Activity act, LinearLayout root, RuleStore store,
                                             ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "🫧 عدّاد السرعة العائم (مع معاينة مباشرة)"));

        // Live preview stage
        LinearLayout previewStage = new LinearLayout(act);
        previewStage.setGravity(Gravity.CENTER);
        previewStage.setBackground(pal.surface2Bg(act, 12));
        previewStage.setPadding(ThemePalette.dp(act, 12), ThemePalette.dp(act, 14),
                ThemePalette.dp(act, 12), ThemePalette.dp(act, 14));
        FloatingSpeedView preview = new FloatingSpeedView(act);
        preview.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
        preview.setSpeed(245L * 1024L, store.globalCustomSpeedKBps > 0 ? store.globalCustomSpeedKBps : 400);
        previewStage.addView(preview);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(act, 92));
        pLp.bottomMargin = ThemePalette.dp(act, 8);
        card.addView(previewStage, pLp);

        UiKit.addSettingSwitch(card, act, pal,
                "تشغيل العدّاد العائم فوق التطبيقات",
                "يمكن سحبه لأي مكان على الشاشة ويُحفظ مكانه تلقائيًا (يتطلب إذن الظهور فوق التطبيقات).",
                store.floatingMeterEnabled, (b, checked) -> {
                    if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(act)) {
                        b.setChecked(false);
                        Toast.makeText(act, "امنح إذن الظهور فوق التطبيقات أولًا", Toast.LENGTH_SHORT).show();
                        actions.onRequestOverlayPerm();
                        return;
                    }
                    store.floatingMeterEnabled = checked;
                    store.saveSettings();
                    actions.onFloatingMeterChanged();
                });

        // 5 Approved Shapes ONLY
        TextView shLbl = UiKit.mutedText(act, pal, "الشكل (5 أشكال معتمدة):");
        shLbl.setTypeface(Typeface.DEFAULT_BOLD);
        shLbl.setPadding(0, ThemePalette.dp(act, 6), 0, ThemePalette.dp(act, 4));
        card.addView(shLbl);

        String[][] shapes = {
            { RuleStore.SHAPE_CAPSULE, "كبسولة" },
            { RuleStore.SHAPE_RECT, "مستطيل" },
            { RuleStore.SHAPE_CIRCLE, "دائري" },
            { RuleStore.SHAPE_ARC, "قوس ملوّن" },
            { RuleStore.SHAPE_MINIMAL, "بسيط شفاف" }
        };
        HorizontalScrollView shScroll = new HorizontalScrollView(act);
        shScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout shRow = new LinearLayout(act);
        shRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] shapeChips = new TextView[shapes.length];
        for (int i = 0; i < shapes.length; i++) {
            final int idx = i;
            final String code = shapes[i][0];
            TextView c = UiKit.chip(act, pal, shapes[i][1], code.equals(store.floatingShape), pal.primary, 0xFFFFFFFF);
            shapeChips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(ThemePalette.dp(act, 6));
            c.setOnClickListener(v -> {
                store.floatingShape = code;
                store.saveSettings();
                for (int j = 0; j < shapeChips.length; j++) {
                    boolean sel = (j == idx);
                    shapeChips[j].setTextColor(sel ? 0xFFFFFFFF : pal.muted);
                    shapeChips[j].setBackground(pal.roundBg(act, sel ? pal.primary : pal.inputBg, sel ? pal.primary : pal.border, 18));
                }
                preview.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
                actions.onFloatingMeterChanged();
            });
            shRow.addView(c, lp);
        }
        shScroll.addView(shRow);
        card.addView(shScroll);

        // Color Themes
        TextView clLbl = UiKit.mutedText(act, pal, "لون وثيم العدّاد:");
        clLbl.setTypeface(Typeface.DEFAULT_BOLD);
        clLbl.setPadding(0, ThemePalette.dp(act, 8), 0, ThemePalette.dp(act, 4));
        card.addView(clLbl);

        String[][] colors = {
            { "blue", "أزرق" }, { "green", "أخضر" }, { "dark", "داكن" },
            { "red", "أحمر" }, { "gold", "ذهبي" }, { "glass", "زجاجي" }
        };
        int[] swatch = { 0xFF1D4ED8, 0xFF047857, 0xFF0B1324, 0xFFB91C1C, 0xFFB45309, 0xFF334155 };
        HorizontalScrollView clScroll = new HorizontalScrollView(act);
        clScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout clRow = new LinearLayout(act);
        clRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] colorChips = new TextView[colors.length];
        for (int i = 0; i < colors.length; i++) {
            final int idx = i;
            final String code = colors[i][0];
            TextView c = UiKit.chip(act, pal, colors[i][1], code.equals(store.floatingTheme), swatch[i], 0xFFFFFFFF);
            colorChips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(ThemePalette.dp(act, 6));
            c.setOnClickListener(v -> {
                store.floatingTheme = code;
                store.saveSettings();
                for (int j = 0; j < colorChips.length; j++) {
                    boolean sel = (j == idx);
                    colorChips[j].setTextColor(sel ? 0xFFFFFFFF : pal.muted);
                    colorChips[j].setBackground(pal.roundBg(act, sel ? swatch[j] : pal.inputBg, sel ? swatch[j] : pal.border, 18));
                }
                preview.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
                actions.onFloatingMeterChanged();
            });
            clRow.addView(c, lp);
        }
        clScroll.addView(clRow);
        card.addView(clScroll);

        // Size SeekBar (75..140)
        TextView szLbl = UiKit.mutedText(act, pal, "الحجم: " + store.floatingScale + "%");
        szLbl.setPadding(0, ThemePalette.dp(act, 8), 0, 0);
        card.addView(szLbl);
        SeekBar sbSize = new SeekBar(act);
        sbSize.setMax(65);
        sbSize.setProgress(Math.max(0, store.floatingScale - 75));
        sbSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                store.floatingScale = 75 + p;
                szLbl.setText("الحجم: " + store.floatingScale + "%");
                preview.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                store.saveSettings();
                actions.onFloatingMeterChanged();
            }
        });
        card.addView(sbSize);

        // Alpha SeekBar (30..100)
        TextView alLbl = UiKit.mutedText(act, pal, "الشفافية: " + store.floatingAlpha + "%");
        alLbl.setPadding(0, ThemePalette.dp(act, 4), 0, 0);
        card.addView(alLbl);
        SeekBar sbAlpha = new SeekBar(act);
        sbAlpha.setMax(70);
        sbAlpha.setProgress(Math.max(0, store.floatingAlpha - 30));
        sbAlpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                store.floatingAlpha = 30 + p;
                alLbl.setText("الشفافية: " + store.floatingAlpha + "%");
                preview.configure(store.floatingShape, store.floatingTheme, store.floatingScale, store.floatingAlpha);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                store.saveSettings();
                actions.onFloatingMeterChanged();
            }
        });
        card.addView(sbAlpha);

        root.addView(card);
    }

    /* ==================== 5) MULTI-DNS + DoH + AD BLOCKERS ==================== */
    private static void addDnsAndAdBlockCard(Activity act, LinearLayout root, RuleStore store,
                                             ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "⚡ محرك DNS متعدد + DoH + مانع الإعلانات"));
        card.addView(UiKit.mutedText(act, pal, "اختر سيرفر DNS الأسرع (مع كاش محلي فوري 0ms):"));

        String[][] dnsOpts = {
            { "cloudflare", "Cloudflare 1.1.1.1" },
            { "adguard", "AdGuard DNS" },
            { "google", "Google 8.8.8.8" },
            { "family", "Cloudflare Family" },
            { "quad9", "Quad9 Security" }
        };
        HorizontalScrollView hsv = new HorizontalScrollView(act);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, ThemePalette.dp(act, 8), 0, ThemePalette.dp(act, 6));
        for (String[] opt : dnsOpts) {
            boolean sel = opt[0].equals(store.dnsProvider);
            TextView ch = UiKit.chip(act, pal, opt[1], sel, pal.primary, 0xFFFFFFFF);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(ThemePalette.dp(act, 6));
            ch.setOnClickListener(v -> {
                store.dnsProvider = opt[0];
                store.saveSettings();
                actions.onSettingsChanged(true);
                actions.onRefreshUi();
            });
            row.addView(ch, lp);
        }
        hsv.addView(row);
        card.addView(hsv);

        UiKit.addSettingSwitch(card, act, pal,
                "تشفير DNS-over-HTTPS (DoH)",
                "يشفر استعلامات DNS لتخطي الحجب وتسريع التصفح مع رجوع تلقائي لـ UDP لو تعثّر الاتصال.",
                store.dohEnabled, (b, c) -> { store.dohEnabled = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "حظر إعلانات الإنترنت والتتبع",
                "يحجب شبكات الإعلانات والمتتبعات (Google Ads, DoubleClick, AppLovin, UnityAds, Taboola) محليًا بدون استهلاك باقة.",
                store.blockAdsDns, (b, c) -> { store.blockAdsDns = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "حظر إعلانات برامج التليفون الأساسية (Oppo / Samsung / Xiaomi)",
                "يحجب سيرفرات إعلانات ColorOS وHeyTap وسامسونج وشاومي وبرامج النظام بدون التأثير على واتساب أو يوتيوب.",
                store.systemOemAdBlock, (b, c) -> { store.systemOemAdBlock = c; store.saveSettings(); actions.onSettingsChanged(false); });

        root.addView(card);
    }

    /* ==================== 6) STRICT BG LOCK & CORE PROTECTION ==================== */
    private static void addBackgroundAndProtectionCard(Activity act, LinearLayout root, RuleStore store,
                                                       ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "🔒 القفل الصارم للخلفية والحماية"));

        UiKit.addSettingSwitch(card, act, pal,
                "منع تام لأي تطبيق يعمل أو يسحب نت في الخلفية",
                "الإنترنت يعمل فورًا للتطبيق المفتوح على الشاشة فقط، مع استعادة فورية بعد فتح قفل الشاشة.",
                store.strictBackgroundLock, (b, c) -> { store.strictBackgroundLock = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "استثناء واتساب في الخلفية بسرعة " + store.waBgSpeedKBps + " KB/s للإشعارات",
                "يسمح لوصول رسائل وإشعارات واتساب في الخلفية بسرعة محددة (180 KB/s) بينما باقي الخلفية مقفولة تمامًا.",
                store.waBgLiteMode, (b, c) -> { store.waBgLiteMode = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "قفل الخلفيات عند إطفاء الشاشة",
                "يقطع اتصالات الخلفية فور إغلاق الشاشة لتوفير أقصى قدر من الباقة والبطارية.",
                store.screenOffBlock, (b, c) -> { store.screenOffBlock = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "توفير بطارية عميق",
                "يدخل المحرك في سكون خامل (0% CPU) عند عدم وجود سحب بيانات ويوقف تحديث الإشعار وقت قفل الشاشة.",
                store.batterySaverMode, (b, c) -> { store.batterySaverMode = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "منع تحديثات جوجل بلاي والنظام على الباقة",
                "يمنع متجر جوجل وخدمات التحديثات من سحب ميجات ضخمة تلقائيًا على بيانات الهاتف.",
                store.blockAutoUpdatesMobile, (b, c) -> { store.blockAutoUpdatesMobile = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "إجبار جودة 180p (45 KB/s) لكل السوشيال والمتصفحات",
                "يضغط تلقائيًا سرعة يوتيوب وفيسبوك وتيك توك والمتصفحات لتقليل استهلاك الفيديو لأقل درجة.",
                store.force180pSocial, (b, c) -> { store.force180pSocial = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "رادار سرقة الباقة في الخلفية",
                "يرسل تنبيهًا فوريًا مع أزرار (100K / تجميد) لو أي تطبيق سحب أكثر من " + store.thiefThresholdMB + " MB في الخلفية.",
                store.thiefAlertEnabled, (b, c) -> { store.thiefAlertEnabled = c; store.saveSettings(); actions.onSettingsChanged(false); });
        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "تجميد تلقائي للسحب المفاجئ (MB/دقيقة)",
                "لو أي تطبيق خلفي سحب ميجات مفاجئة خلال دقيقة واحدة يتجمّد تلقائيًا فورًا.",
                store.autoFreezeBurstEnabled, (b, c) -> { store.autoFreezeBurstEnabled = c; store.saveSettings(); actions.onSettingsChanged(false); });

        LinearLayout burstRow = new LinearLayout(act);
        burstRow.setOrientation(LinearLayout.HORIZONTAL);
        burstRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView bLbl = UiKit.mutedText(act, pal, "حد السحب المفاجئ (MB/دقيقة): ");
        EditText etBurst = UiKit.styledInput(act, pal, "3", InputType.TYPE_CLASS_NUMBER);
        etBurst.setText(String.valueOf(store.burstLimitMB));
        Button btnBurst = UiKit.outlineBtn(act, pal, "حفظ", pal.inputBg, pal.border, pal.primaryText);
        btnBurst.setOnClickListener(v -> {
            try { store.burstLimitMB = Math.max(1, Math.min(50, Integer.parseInt(etBurst.getText().toString().trim()))); }
            catch (Exception ignored) {}
            store.saveSettings();
            Toast.makeText(act, "تم حفظ حد التجميد المفاجئ: " + store.burstLimitMB + " MB/دقيقة", Toast.LENGTH_SHORT).show();
        });
        burstRow.addView(bLbl);
        LinearLayout.LayoutParams ebLp = new LinearLayout.LayoutParams(ThemePalette.dp(act, 72), LinearLayout.LayoutParams.WRAP_CONTENT);
        ebLp.setMarginEnd(ThemePalette.dp(act, 6));
        burstRow.addView(etBurst, ebLp);
        burstRow.addView(btnBurst);
        card.addView(burstRow);

        card.addView(UiKit.divider(act, pal));
        UiKit.addSettingSwitch(card, act, pal,
                "تشغيل تلقائي عند فتح الجهاز (Boot)",
                "يعيد تفعيل المحبس أو يسلّح الاستيقاظ التلقائي فور إعادة تشغيل الهاتف.",
                store.autoStartBoot, (b, c) -> { store.autoStartBoot = c; store.saveSettings(); });

        root.addView(card);
    }

    /* ==================== 7) PER-SSID + NIGHTLY SCHEDULE + MONTHLY BUDGET ==================== */
    private static void addPerSsidScheduleBudgetCard(Activity act, LinearLayout root, RuleStore store,
                                                     ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "📅 الحصة الذكية للباقة · الجدولة الليلية · قواعد Wi-Fi"));

        UiKit.addSettingSwitch(card, act, pal,
                "حارس الباقة الشهرية + الحصة اليومية الذكية",
                store.monthlyBudgetEnabled
                        ? ("الحصة اليومية الحالية: " + store.getDailyBudgetAllowanceMB() + " MB — يعاد توزيع المتبقي تلقائيًا على الأيام الباقية من الدورة.")
                        : "يعيد حساب حصة اليوم حسب المتبقي من الجيجابايت وعدد أيام الدورة الباقية، ويخفّف السرعة عند تجاوزها.",
                store.monthlyBudgetEnabled, (b, c) -> { store.setMonthlyBudgetEnabled(c); actions.onRefreshUi(); });

        LinearLayout budRow = new LinearLayout(act);
        budRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText etGb = UiKit.styledInput(act, pal, "جيجا (15)", InputType.TYPE_CLASS_NUMBER);
        etGb.setText(String.valueOf(store.monthlyBudgetGB));
        EditText etDays = UiKit.styledInput(act, pal, "أيام (30)", InputType.TYPE_CLASS_NUMBER);
        etDays.setText(String.valueOf(store.monthlyCycleDays));
        Button btnBud = UiKit.outlineBtn(act, pal, "حفظ", pal.inputBg, pal.border, pal.primaryText);
        btnBud.setOnClickListener(v -> {
            try { store.monthlyBudgetGB = Math.max(1, Integer.parseInt(etGb.getText().toString().trim())); } catch (Exception ignored) {}
            try { store.monthlyCycleDays = Math.max(1, Integer.parseInt(etDays.getText().toString().trim())); } catch (Exception ignored) {}
            store.saveSettings();
            Toast.makeText(act, "الحصة اليومية: " + store.getDailyBudgetAllowanceMB() + " MB", Toast.LENGTH_SHORT).show();
            actions.onRefreshUi();
        });
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        fLp.setMarginEnd(ThemePalette.dp(act, 6));
        budRow.addView(etGb, fLp);
        budRow.addView(etDays, fLp);
        budRow.addView(btnBud);
        card.addView(budRow);

        if (store.monthlyBudgetEnabled) {
            RuleStore.SmartQuotaForecast forecast = store.getSmartQuotaForecast();
            String forecastText = "توقع الحارس الذكي: خطر النفاد " + forecast.riskPercent + "%"
                    + (forecast.projectedExhaustionDay > 0
                            ? " — النفاد المتوقع يوم " + forecast.projectedExhaustionDay + " من الدورة"
                            : " — لا نفاد متوقع داخل الدورة")
                    + (forecast.gradualCapKBps > 0
                            ? " — سقف تدريجي مطبق الآن: " + forecast.gradualCapKBps + " KB/s"
                            : " — لا سقف تدريجي مطبق الآن");
            TextView tvForecast = UiKit.mutedText(act, pal, forecastText);
            LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            fcLp.topMargin = ThemePalette.dp(act, 6);
            card.addView(tvForecast, fcLp);
        }

        Button btnWeeklyReport = UiKit.outlineBtn(act, pal, "📊 تقرير استهلاك آخر 7 أيام",
                pal.inputBg, pal.border, pal.primaryText);
        btnWeeklyReport.setOnClickListener(v -> {
            String report = RuleStore.formatWeeklyUsageReport(store.getDailyHistorySnapshot(), RuleStore.todayKey());
            new android.app.AlertDialog.Builder(act)
                    .setTitle("تقرير الباقة الأسبوعي")
                    .setMessage(report)
                    .setPositiveButton("نسخ التقرير", (dialog, which) -> {
                        ClipboardManager clipboard = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (clipboard != null) {
                            clipboard.setPrimaryClip(ClipData.newPlainText("Mahbas weekly usage report", report));
                            Toast.makeText(act, "تم نسخ التقرير", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNeutralButton("مشاركة كصورة", (dialog, which) -> shareWeeklyReportImage(act, store))
                    .setNegativeButton("إغلاق", null)
                    .show();
        });
        card.addView(btnWeeklyReport);

        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "الجدولة الليلية التلقائية",
                "تفعّل قفل الخلفيات و180p تلقائيًا خلال ساعات الليل المحددة (من ساعة " + store.scheduleStartHour + " إلى " + store.scheduleEndHour + ").",
                store.scheduleEnabled, (b, c) -> { store.scheduleEnabled = c; store.saveSettings(); });

        LinearLayout schRow = new LinearLayout(act);
        schRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText etFrom = UiKit.styledInput(act, pal, "من (0-23)", InputType.TYPE_CLASS_NUMBER);
        etFrom.setText(String.valueOf(store.scheduleStartHour));
        EditText etTo = UiKit.styledInput(act, pal, "إلى (0-23)", InputType.TYPE_CLASS_NUMBER);
        etTo.setText(String.valueOf(store.scheduleEndHour));
        Button btnSch = UiKit.outlineBtn(act, pal, "حفظ", pal.inputBg, pal.border, pal.primaryText);
        btnSch.setOnClickListener(v -> {
            try { store.scheduleStartHour = Math.max(0, Math.min(23, Integer.parseInt(etFrom.getText().toString().trim()))); } catch (Exception ignored) {}
            try { store.scheduleEndHour = Math.max(0, Math.min(23, Integer.parseInt(etTo.getText().toString().trim()))); } catch (Exception ignored) {}
            store.saveSettings();
            Toast.makeText(act, "تم حفظ الجدولة الليلية", Toast.LENGTH_SHORT).show();
        });
        schRow.addView(etFrom, fLp);
        schRow.addView(etTo, fLp);
        schRow.addView(btnSch);
        card.addView(schRow);

        card.addView(UiKit.divider(act, pal));

        UiKit.addSettingSwitch(card, act, pal,
                "قواعد تلقائية حسب شبكة الواي فاي (Per-SSID)",
                store.getLastKnownSsid().isEmpty()
                        ? "طبّق قاعدة مختلفة تلقائيًا لكل اسم شبكة واي فاي (مثل واي فاي البيت مفتوح وباقي الشبكات 100K)."
                        : ("الشبكة الحالية: " + store.getLastKnownSsid()),
                store.perSsidEnabled, (b, c) -> {
                    if (c) {
                        // Request the narrow Wi-Fi-nearby permission only when the
                        // user enables SSID-specific rules; do not request it at install.
                        actions.onRequestWifiSsidPermission();
                    } else {
                        store.perSsidEnabled = false;
                        store.saveSettings();
                        actions.onSettingsChanged(false);
                        actions.onRefreshUi();
                    }
                });

        LinearLayout ssidRow = new LinearLayout(act);
        ssidRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText etSsid = UiKit.styledInput(act, pal, "اسم الشبكة (SSID)", InputType.TYPE_CLASS_TEXT);
        if (!store.getLastKnownSsid().isEmpty()) etSsid.setText(store.getLastKnownSsid());
        Button btnAddSsid = UiKit.solidBtn(act, pal, "➕ قاعدة", pal.primary, 0xFFFFFFFF);
        btnAddSsid.setOnClickListener(v -> {
            String name = etSsid.getText().toString().trim();
            if (name.isEmpty()) { Toast.makeText(act, "اكتب اسم الشبكة أولًا", Toast.LENGTH_SHORT).show(); return; }
            String[] labels = { "مفتوح بدون حد", "حد 100 KB/s", "قفل خلفيات صارم", "فيديو 180p" };
            String[] vals = { "unlimited", "throttle_100", "strict_bg", "video_180p" };
            new android.app.AlertDialog.Builder(act)
                    .setTitle("اختر القاعدة لشبكة: " + name)
                    .setItems(labels, (d, which) -> {
                        store.setSsidRule(name, vals[which]);
                        actions.onRefreshUi();
                    }).show();
        });
        LinearLayout.LayoutParams ssLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        ssLp.setMarginEnd(ThemePalette.dp(act, 6));
        ssidRow.addView(etSsid, ssLp);
        ssidRow.addView(btnAddSsid);
        card.addView(ssidRow);

        for (Map.Entry<String, String> e : store.getSsidRulesSnapshot().entrySet()) {
            LinearLayout r = new LinearLayout(act);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, ThemePalette.dp(act, 4), 0, ThemePalette.dp(act, 2));
            TextView tv = UiKit.mutedText(act, pal, "📶 " + e.getKey() + " ← " + e.getValue());
            tv.setTextColor(pal.text);
            r.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView del = UiKit.chip(act, pal, "حذف", true, pal.redSoft, pal.red);
            del.setOnClickListener(v -> { store.setSsidRule(e.getKey(), "default"); actions.onRefreshUi(); });
            r.addView(del);
            card.addView(r);
        }

        root.addView(card);
    }

    /* ==================== 8) BIOMETRIC + PIN LOCK & BACKUP SYNC ==================== */
    private static void addSecurityAndBackupCard(Activity act, LinearLayout root, RuleStore store,
                                                 ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "🔐 قفل التطبيق (بصمة/وجه + PIN) والنسخ الاحتياطي"));
        card.addView(UiKit.mutedText(act, pal,
                store.hasPinLock()
                        ? "✅ قفل التطبيق مفعّل — يُفتح بالبصمة/الوجه والكود احتياطي."
                        : "أضف كود PIN لقفل التطبيق وتفعيل الفتح ببصمة الإصبع أو الوجه."));

        UiKit.addSettingSwitch(card, act, pal,
                "الفتح ببصمة الإصبع أو الوجه (مع PIN احتياطي)",
                AuthLockManager.isBiometricAvailable(act)
                        ? "البصمة/الوجه مدعومة وجاهزة على جهازك."
                        : "البصمة غير مسجلة حاليًا — سيعمل كود PIN مباشرة.",
                store.biometricEnabled, (b, c) -> { store.biometricEnabled = c; store.saveSettings(); });

        LinearLayout pinRow = new LinearLayout(act);
        pinRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText etPin = UiKit.styledInput(act, pal, "كود PIN جديد (4+ أرقام)",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        Button btnSavePin = UiKit.solidBtn(act, pal, "حفظ القفل", pal.primary, 0xFFFFFFFF);
        Button btnClearPin = UiKit.outlineBtn(act, pal, "إلغاء", pal.redSoft, pal.red, pal.red);

        btnSavePin.setOnClickListener(v -> {
            String p = etPin.getText().toString().trim();
            if (p.length() < 4) { Toast.makeText(act, "أدخل 4 أرقام على الأقل", Toast.LENGTH_SHORT).show(); return; }
            store.setPin(p);
            etPin.setText("");
            Toast.makeText(act, "✅ تم تفعيل قفل التطبيق (بصمة/وجه + PIN)", Toast.LENGTH_SHORT).show();
            actions.onRefreshUi();
        });
        btnClearPin.setOnClickListener(v -> {
            store.clearPin();
            Toast.makeText(act, "🔓 تم إلغاء قفل التطبيق", Toast.LENGTH_SHORT).show();
            actions.onRefreshUi();
        });

        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f);
        pLp.setMarginEnd(ThemePalette.dp(act, 6));
        pinRow.addView(etPin, pLp);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bLp.setMarginEnd(ThemePalette.dp(act, 6));
        pinRow.addView(btnSavePin, bLp);
        pinRow.addView(btnClearPin);
        card.addView(pinRow);

        card.addView(UiKit.divider(act, pal));

        LinearLayout bkRow = new LinearLayout(act);
        bkRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnShare = UiKit.outlineBtn(act, pal, "📤 مشاركة الإعدادات", pal.surface2, pal.primary, pal.primaryText);
        Button btnCopy = UiKit.outlineBtn(act, pal, "📋 نسخ الإعدادات", pal.inputBg, pal.border, pal.text);
        btnShare.setOnClickListener(v -> {
            Intent sh = new Intent(Intent.ACTION_SEND);
            sh.setType("text/plain");
            sh.putExtra(Intent.EXTRA_TEXT, store.exportConfigJson());
            act.startActivity(Intent.createChooser(sh, "مشاركة إعدادات محبس الداتا"));
        });
        btnCopy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("mahbas_backup", store.exportConfigJson()));
            Toast.makeText(act, "📋 تم نسخ كود الإعدادات", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        half.setMarginEnd(ThemePalette.dp(act, 6));
        bkRow.addView(btnShare, half);
        bkRow.addView(btnCopy, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(bkRow);

        Button btnProfileQr = UiKit.outlineBtn(act, pal, "▦ إنشاء QR لبروفايل الإعدادات",
                pal.surface2, pal.primary, pal.primaryText);
        btnProfileQr.setOnClickListener(v -> {
            try {
                Bitmap qrBitmap = SettingsProfileQrCode.render(store.exportConfigJson(), 720);
                ImageView qrView = new ImageView(act);
                qrView.setImageBitmap(qrBitmap);
                qrView.setAdjustViewBounds(true);
                qrView.setPadding(ThemePalette.dp(act, 12), ThemePalette.dp(act, 12),
                        ThemePalette.dp(act, 12), ThemePalette.dp(act, 12));
                new android.app.AlertDialog.Builder(act)
                        .setTitle("3araby Data Saver — QR بروفايل الإعدادات")
                        .setView(qrView).setPositiveButton("إغلاق", null).show();
            } catch (Exception error) {
                Toast.makeText(act, "تعذر إنشاء QR: الإعدادات أكبر من سعة الرمز؛ استخدم المشاركة أو النسخ.",
                        Toast.LENGTH_LONG).show();
            }
        });
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qrLp.topMargin = ThemePalette.dp(act, 8);
        card.addView(btnProfileQr, qrLp);

        EditText etImport = UiKit.styledInput(act, pal, "الصق كود النسخة الاحتياطية هنا للاستيراد...", InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams imLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        imLp.topMargin = ThemePalette.dp(act, 8);
        card.addView(etImport, imLp);

        Button btnImport = UiKit.outlineBtn(act, pal, "📥 استيراد الإعدادات", pal.inputBg, pal.border, pal.primaryText);
        btnImport.setOnClickListener(v -> {
            // K4: preview counts and confirm before anything is replaced;
            // the pre-import state is snapshotted for rollback.
            String importText = etImport.getText().toString().trim();
            int[] preview = store.previewImportConfigJson(importText);
            if (preview == null) {
                Toast.makeText(act, "❌ كود النسخة الاحتياطية غير صالح", Toast.LENGTH_SHORT).show();
                return;
            }
            new android.app.AlertDialog.Builder(act)
                    .setTitle("تأكيد الاستيراد")
                    .setMessage("الاستيراد هيستبدل إعداداتك الحالية بـ " + preview[0]
                            + " قاعدة تطبيق و" + preview[1] + " نطاق محظور و" + preview[2]
                            + " قاعدة شبكة. هنحتفظ بنسخة من حالتك الحالية تقدر ترجعلها.")
                    .setPositiveButton("استبدال", (dialog, which) -> {
                        int n = store.importConfigJson(importText);
                        if (n >= 0) {
                            Toast.makeText(act, "✅ تم الاستيراد بنجاح (" + n + " قاعدة)", Toast.LENGTH_SHORT).show();
                            actions.onSettingsChanged(true);
                            actions.onRefreshUi();
                        } else {
                            Toast.makeText(act, "❌ كود النسخة الاحتياطية غير صالح", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("إلغاء", null)
                    .show();
        });
        Button btnRollback = UiKit.outlineBtn(act, pal, "↩️ التراجع عن آخر استيراد", pal.inputBg, pal.border, pal.primaryText);
        btnRollback.setOnClickListener(v -> {
            if (!store.hasPreImportBackup()) {
                Toast.makeText(act, "مفيش نسخة قبل استيراد محفوظة", Toast.LENGTH_SHORT).show();
                return;
            }
            new android.app.AlertDialog.Builder(act)
                    .setTitle("التراجع عن الاستيراد")
                    .setMessage("هنرجع إعداداتك للي كانت عليه قبل آخر استيراد. تمام؟")
                    .setPositiveButton("ارجع", (dialog, which) -> {
                        int n = store.restorePreImportBackup();
                        if (n >= 0) {
                            Toast.makeText(act, "✅ رجعنا لما قبل الاستيراد (" + n + " قاعدة)", Toast.LENGTH_SHORT).show();
                            actions.onSettingsChanged(true);
                            actions.onRefreshUi();
                        } else {
                            Toast.makeText(act, "❌ تعذر التراجع", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("إلغاء", null)
                    .show();
        });
        LinearLayout.LayoutParams biLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        biLp.topMargin = ThemePalette.dp(act, 6);
        card.addView(btnImport, biLp);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rbLp.topMargin = ThemePalette.dp(act, 6);
        card.addView(btnRollback, rbLp);

        root.addView(card);
    }

    /** Renders the 7-day report as a 1080x1350 PNG and shares it read-only. */
    private static void shareWeeklyReportImage(Activity act, RuleStore store) {
        try {
            long[] days = RuleStore.weeklyUsageBytes(store.getDailyHistorySnapshot(), RuleStore.todayKey());
            Bitmap bitmap = Bitmap.createBitmap(1080, 1350, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.rgb(10, 25, 47));
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.WHITE);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(64f);
            canvas.drawText("3araby Data Saver", 540f, 130f, paint);
            paint.setTextSize(48f);
            canvas.drawText("تقرير استهلاك آخر 7 أيام", 540f, 220f, paint);
            long total = 0L, peak = 1L;
            for (long dayBytes : days) { total += dayBytes; peak = Math.max(peak, dayBytes); }
            paint.setTextSize(44f);
            canvas.drawText("الإجمالي: " + RuleStore.formatUsageBytes(total), 540f, 320f, paint);
            float chartLeft = 90f, chartRight = 990f, chartTop = 420f, chartBottom = 1080f;
            float slot = (chartRight - chartLeft) / Math.max(1, days.length);
            Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
            bar.setColor(Color.rgb(0, 191, 255));
            paint.setTextSize(34f);
            for (int i = 0; i < days.length; i++) {
                float height = (float) ((chartBottom - chartTop) * (days[i] / (double) peak));
                float left = chartLeft + i * slot + 14f;
                canvas.drawRect(left, chartBottom - height, left + slot - 28f, chartBottom, bar);
                canvas.drawText(RuleStore.formatUsageBytes(days[i]), left + (slot - 28f) / 2f,
                        chartBottom + 55f, paint);
            }
            paint.setTextSize(38f);
            canvas.drawText(RuleStore.todayKey(), 540f, 1260f, paint);
            File out = new File(act.getCacheDir(), ReportFileProvider.REPORT_FILE_NAME);
            try (FileOutputStream stream = new FileOutputStream(out)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw new IllegalStateException("PNG encode failed");
                }
            } finally {
                bitmap.recycle();
            }
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("image/png");
            share.putExtra(Intent.EXTRA_STREAM, ReportFileProvider.reportUri());
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivity(Intent.createChooser(share, "مشاركة تقرير الاستهلاك الأسبوعي"));
        } catch (Exception error) {
            Toast.makeText(act, "تعذر إنشاء صورة التقرير", Toast.LENGTH_LONG).show();
        }
    }

    /* ==================== 9) DIAGNOSTICS LOG + READINESS + RESET ==================== */
    private static void addDiagnosticsAndResetCard(Activity act, LinearLayout root, RuleStore store,
                                                   ThemePalette pal, Actions actions) {
        LinearLayout card = UiKit.card(act, pal);
        card.addView(UiKit.cardTitle(act, pal, "🩺 سجل التشخيص وجاهزية الاستيقاظ التلقائي"));

        boolean battOk = NetworkStateHelper.isIgnoringBatteryOptimizations(act);
        boolean usageOk = PermissionsWizardDialog.hasUsageStatsPerm(act);
        boolean notifOk = PermissionsWizardDialog.hasNotificationPerm(act);
        boolean ovOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(act);
        boolean vpnOk;
        try { vpnOk = android.net.VpnService.prepare(act) == null; } catch (Exception t) { vpnOk = false; }

        TextView tvReady = UiKit.mutedText(act, pal,
                (vpnOk ? "✅" : "❌") + " إذن VPN المحلي   |   "
                + (battOk ? "✅" : "❌") + " استثناء البطارية (ضروري للاستيقاظ)\n"
                + (notifOk ? "✅" : "❌") + " الإشعارات   |   "
                + (usageOk ? "✅" : "❌") + " التطبيق المفتوح   |   "
                + (ovOk ? "✅" : "⚪") + " العدّاد العائم\n"
                + "الحالة: " + (DataThrottleVpnService.isRunning ? "شغال الآن"
                   : (store.sleepingForNoNet && store.userWantedVpn ? "نائم — مسلّح للاستيقاظ فور عودة النت" : "متوقف"))
                + " · الشبكات: " + NetworkStateHelper.describeNetworks(act));
        tvReady.setTextColor(pal.text);
        tvReady.setBackground(pal.surface2Bg(act, 10));
        int rp = ThemePalette.dp(act, 10);
        tvReady.setPadding(rp, rp, rp, rp);
        card.addView(tvReady);

        LinearLayout permRow = new LinearLayout(act);
        permRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        prLp.topMargin = ThemePalette.dp(act, 8);
        Button btnWiz = UiKit.outlineBtn(act, pal, "🔑 معالج الصلاحيات", pal.surface2, pal.primary, pal.primaryText);
        Button btnOem = UiKit.outlineBtn(act, pal, "⚙️ تشغيل تلقائي (Samsung/Oppo)", pal.inputBg, pal.border, pal.text);
        btnWiz.setOnClickListener(v -> actions.onOpenWizard());
        btnOem.setOnClickListener(v -> PermissionsWizardDialog.openOemAutoStartSettings(act));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        half.setMarginEnd(ThemePalette.dp(act, 6));
        permRow.addView(btnWiz, half);
        permRow.addView(btnOem, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(permRow, prLp);

        // Diagnostics log viewer
        TextView tvDiag = new TextView(act);
        tvDiag.setText(DiagLog.readAll(act));
        tvDiag.setTextColor(pal.text);
        tvDiag.setTextSize(10.5f);
        tvDiag.setTypeface(Typeface.MONOSPACE);
        tvDiag.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        tvDiag.setTextDirection(View.TEXT_DIRECTION_LTR);
        tvDiag.setBackground(pal.inputBgDrawable(act));
        int dp8 = ThemePalette.dp(act, 8);
        tvDiag.setPadding(dp8, dp8, dp8, dp8);
        tvDiag.setMaxLines(14);
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlLp.topMargin = ThemePalette.dp(act, 8);
        card.addView(tvDiag, dlLp);

        LinearLayout diagBtns = new LinearLayout(act);
        diagBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dbLp.topMargin = ThemePalette.dp(act, 6);

        Button btnCopyLog = UiKit.outlineBtn(act, pal, "📋 نسخ", pal.inputBg, pal.border, pal.text);
        Button btnShareLog = UiKit.outlineBtn(act, pal, "📤 مشاركة", pal.inputBg, pal.border, pal.primaryText);
        Button btnClearLog = UiKit.outlineBtn(act, pal, "🗑️ مسح", pal.redSoft, pal.red, pal.red);

        btnCopyLog.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("mahbas_diag", DiagLog.readAll(act)));
            Toast.makeText(act, "📋 تم نسخ سجل التشخيص", Toast.LENGTH_SHORT).show();
        });
        btnShareLog.setOnClickListener(v -> {
            Intent sh = new Intent(Intent.ACTION_SEND);
            sh.setType("text/plain");
            sh.putExtra(Intent.EXTRA_TEXT, DiagLog.readAll(act));
            act.startActivity(Intent.createChooser(sh, "مشاركة سجل تشخيص محبس الداتا"));
        });
        btnClearLog.setOnClickListener(v -> {
            DiagLog.clear(act);
            tvDiag.setText(DiagLog.readAll(act));
            Toast.makeText(act, "تم مسح السجل", Toast.LENGTH_SHORT).show();
        });

        LinearLayout.LayoutParams third = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        third.setMarginEnd(ThemePalette.dp(act, 5));
        diagBtns.addView(btnCopyLog, third);
        diagBtns.addView(btnShareLog, third);
        diagBtns.addView(btnClearLog, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(diagBtns, dbLp);

        card.addView(UiKit.divider(act, pal));

        Button btnReset = UiKit.outlineBtn(act, pal, "♻️ إعادة ضبط كل القواعد", pal.redSoft, pal.red, pal.red);
        btnReset.setOnClickListener(v -> new android.app.AlertDialog.Builder(act)
                .setTitle("إعادة ضبط كل القواعد")
                .setMessage("هل تريد إزالة جميع قواعد التطبيقات وإعادة السرعة العامة لوضع تلقائي؟")
                .setPositiveButton("نعم، إعادة ضبط", (d, w) -> actions.onResetAllRules())
                .setNegativeButton("إلغاء", null)
                .show());
        card.addView(btnReset);

        root.addView(card);
    }

}
