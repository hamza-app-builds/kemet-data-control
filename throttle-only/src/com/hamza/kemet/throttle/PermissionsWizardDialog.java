package com.hamza.kemet.throttle;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.AppOpsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;

/**
 * Stateful Sequential First-Launch Permissions Wizard.
 * Persists its exact step across Android Settings visits so returning from Battery /
 * Usage / Overlay / Notifications / VPN ALWAYS resumes on the exact same wizard page
 * without closing or skipping remaining permissions!
 */
public final class PermissionsWizardDialog {
    public static final int TOTAL_STEPS = 6;

    public interface Host {
        void onWizardRequestNotificationPerm();
        void onWizardRequestVpnConsent();
        void onWizardCompleted();
    }

    private final Activity act;
    private final RuleStore store;
    private final Host host;
    private AlertDialog dialog;

    private TextView tvStepBadge;
    private TextView tvTitle;
    private TextView tvDesc;
    private TextView tvStatus;
    private Button btnGrant;
    private Button btnNext;
    private Button btnPrev;

    public PermissionsWizardDialog(Activity act, RuleStore store, Host host) {
        this.act = act;
        this.store = store;
        this.host = host;
    }

    public boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    public void show() {
        if (isShowing()) {
            refreshStepUi();
            return;
        }
        ThemePalette pal = ThemePalette.of(store.themeId);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = ThemePalette.dp(act, 18);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(pal.surface);

        tvStepBadge = new TextView(act);
        tvStepBadge.setTextSize(12f);
        tvStepBadge.setTypeface(Typeface.DEFAULT_BOLD);
        tvStepBadge.setTextColor(pal.primaryText);
        root.addView(tvStepBadge);

        tvTitle = new TextView(act);
        tvTitle.setTextSize(18f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(pal.text);
        tvTitle.setPadding(0, ThemePalette.dp(act, 6), 0, ThemePalette.dp(act, 6));
        root.addView(tvTitle);

        tvDesc = new TextView(act);
        tvDesc.setTextSize(13.5f);
        tvDesc.setTextColor(pal.muted);
        tvDesc.setLineSpacing(0f, 1.25f);
        root.addView(tvDesc);

        tvStatus = new TextView(act);
        tvStatus.setTextSize(13.5f);
        tvStatus.setTypeface(Typeface.DEFAULT_BOLD);
        tvStatus.setGravity(Gravity.CENTER);
        tvStatus.setPadding(ThemePalette.dp(act, 10), ThemePalette.dp(act, 10), ThemePalette.dp(act, 10), ThemePalette.dp(act, 10));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = ThemePalette.dp(act, 12);
        stLp.bottomMargin = ThemePalette.dp(act, 12);
        root.addView(tvStatus, stLp);

        btnGrant = new Button(act);
        btnGrant.setAllCaps(false);
        btnGrant.setTextColor(0xFFFFFFFF);
        btnGrant.setTextSize(14f);
        btnGrant.setTypeface(Typeface.DEFAULT_BOLD);
        btnGrant.setBackground(pal.roundBg(act, pal.primary, 0, 12));
        btnGrant.setOnClickListener(v -> triggerCurrentStepAction());
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ThemePalette.dp(act, 46));
        root.addView(btnGrant, gLp);

        LinearLayout navRow = new LinearLayout(act);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nLp.topMargin = ThemePalette.dp(act, 12);

        btnPrev = new Button(act);
        btnPrev.setAllCaps(false);
        btnPrev.setText("السابق");
        btnPrev.setTextColor(pal.text);
        btnPrev.setBackground(pal.roundBg(act, pal.inputBg, pal.border, 10));
        btnPrev.setOnClickListener(v -> {
            if (store.wizardStep > 0) {
                store.saveWizardState(store.wizardStep - 1, false);
                refreshStepUi();
            }
        });
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ThemePalette.dp(act, 42), 1f);
        pLp.setMarginEnd(ThemePalette.dp(act, 8));
        navRow.addView(btnPrev, pLp);

        btnNext = new Button(act);
        btnNext.setAllCaps(false);
        btnNext.setTextColor(0xFFFFFFFF);
        btnNext.setTypeface(Typeface.DEFAULT_BOLD);
        btnNext.setBackground(pal.roundBg(act, pal.green, 0, 10));
        btnNext.setOnClickListener(v -> {
            if (store.wizardStep + 1 < TOTAL_STEPS) {
                store.saveWizardState(store.wizardStep + 1, false);
                refreshStepUi();
            } else {
                store.saveWizardState(TOTAL_STEPS, true);
                dismiss();
                if (host != null) host.onWizardCompleted();
            }
        });
        LinearLayout.LayoutParams nxLp = new LinearLayout.LayoutParams(0, ThemePalette.dp(act, 42), 1.4f);
        navRow.addView(btnNext, nxLp);

        root.addView(navRow, nLp);

        dialog = new AlertDialog.Builder(act)
                .setView(root)
                .setCancelable(false)
                .create();
        dialog.show();
        refreshStepUi();
    }

    public void dismiss() {
        try { if (dialog != null && dialog.isShowing()) dialog.dismiss(); } catch (Throwable ignored) {}
    }

    public void refreshStepUi() {
        if (!isShowing()) return;
        ThemePalette pal = ThemePalette.of(store.themeId);
        int step = Math.max(0, Math.min(TOTAL_STEPS - 1, store.wizardStep));
        tvStepBadge.setText("إعداد الصلاحيات مرة واحدة · خطوة " + (step + 1) + " من " + TOTAL_STEPS);
        btnPrev.setVisibility(step > 0 ? View.VISIBLE : View.INVISIBLE);

        boolean granted = isStepGranted(step);
        switch (step) {
            case 0:
                tvTitle.setText("1) إذن الإشعارات وعداد السرعة");
                tvDesc.setText("ضروري لعرض عداد السرعة الحي في شريط النظام وأزرار الإيقاف المؤقت والإيقاف في الإشعار الدائم.");
                btnGrant.setText(granted ? "✅ تم منح إذن الإشعارات" : "🔔 منح إذن الإشعارات");
                break;
            case 1:
                tvTitle.setText("2) استثناء توفير البطارية (الأهم للاستيقاظ التلقائي)");
                tvDesc.setText("يسمح لمحبس الداتا بالنوم الكامل عند إغلاق الإنترنت والاستيقاظ تلقائيًا بدون توقف فور فتح الداتا أو الواي فاي على أندرويد 12–15.");
                btnGrant.setText(granted ? "✅ مستثنى من تقييد البطارية" : "🔋 استثناء من توفير البطارية");
                break;
            case 2:
                tvTitle.setText("3) إذن التطبيق المفتوح (Usage Access)");
                tvDesc.setText("مهم جدًا لتمييز التطبيق المفتوح على الشاشة ومنع جميع تطبيقات الخلفية من سحب الباقة (ما عدا واتساب).");
                btnGrant.setText(granted ? "✅ تم منح إذن التطبيق المفتوح" : "👁️ فتح إذن التطبيق المفتوح");
                break;
            case 3:
                tvTitle.setText("4) إذن الظهور فوق التطبيقات (اختياري)");
                tvDesc.setText("يُستخدم فقط لعرض عدّاد السرعة العائم القابل للسحب فوق التطبيقات. يمكنك تخطيه وتفعيله لاحقًا.");
                btnGrant.setText(granted ? "✅ تم منح إذن الظهور العائم" : "🫧 منح إذن العدّاد العائم");
                break;
            case 4:
                tvTitle.setText("5) إذن VPN المحلي (بدون إنترنت خارجي)");
                tvDesc.setText("يعمل محليًا 100% على جهازك للتحكم في سرعة كل تطبيق ومنع الإعلانات والخلفيات دون إرسال بياناتك لأي سيرفر.");
                btnGrant.setText(granted ? "✅ تم تأكيد إذن VPN المحلي" : "🛡️ تأكيد إذن VPN الآن");
                break;
            default:
                tvTitle.setText("6) نصيحة سامسونج / أوبو للاستيقاظ التلقائي");
                String mfg = Build.MANUFACTURER != null ? Build.MANUFACTURER : "جهازك";
                tvDesc.setText("على أجهزة " + mfg + " (OneUI / ColorOS): تأكد أن البطارية على وضع «غير مقيد / Unrestricted» وتفعيل «التشغيل التلقائي / Auto-launch» إن وُجد لضمان استيقاظ المحبس فور عودة الداتا.");
                btnGrant.setText("⚙️ فتح إعدادات التشغيل التلقائي للجهاز");
                granted = true;
                break;
        }

        if (step < 5) {
            tvStatus.setText(granted ? "✅ هذه الخطوة جاهزة — اضغط «التالي»" : "⏳ بانتظار منح الإذن (ستعود تلقائيًا لنفس الصفحة)");
            tvStatus.setTextColor(granted ? pal.green : pal.amber);
            tvStatus.setBackground(pal.roundBg(act, granted ? pal.greenSoft : pal.surface2, granted ? pal.green : pal.border, 10));
        } else {
            tvStatus.setText("✅ كل الصلاحيات الأساسية مكتملة وجاهزة للعمل!");
            tvStatus.setTextColor(pal.green);
            tvStatus.setBackground(pal.roundBg(act, pal.greenSoft, pal.green, 10));
        }
        btnNext.setText(step == TOTAL_STEPS - 1 ? "🚀 دخول للتطبيق" : (granted ? "التالي ◀" : "تخطي / التالي"));
    }

    private boolean isStepGranted(int step) {
        switch (step) {
            case 0: return hasNotificationPerm(act);
            case 1: return NetworkStateHelper.isIgnoringBatteryOptimizations(act);
            case 2: return hasUsageStatsPerm(act);
            case 3: return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(act);
            case 4:
                try { return VpnService.prepare(act) == null; } catch (Throwable t) { return false; }
            default: return true;
        }
    }

    private void triggerCurrentStepAction() {
        int step = store.wizardStep;
        try {
            switch (step) {
                case 0:
                    if (host != null) host.onWizardRequestNotificationPerm();
                    break;
                case 1:
                    openBatteryExemptionSafely(act);
                    break;
                case 2:
                    Intent u = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                    u.setData(Uri.parse("package:" + act.getPackageName()));
                    try { act.startActivity(u); }
                    catch (Throwable t) { act.startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); }
                    break;
                case 3:
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        act.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + act.getPackageName())));
                    }
                    break;
                case 4:
                    if (host != null) host.onWizardRequestVpnConsent();
                    break;
                default:
                    openOemAutoStartSettings(act);
                    break;
            }
        } catch (Throwable t) {
            DiagLog.log(act, "WIZARD_ERR", "Step " + step + ": " + t.getMessage());
            Toast.makeText(act, "تعذّر فتح الإعداد مباشرة، افتح إعدادات التطبيق يدويًا", Toast.LENGTH_SHORT).show();
        }
    }

    public static boolean hasNotificationPerm(Context ctx) {
        if (Build.VERSION.SDK_INT < 33) return true;
        return ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasUsageStatsPerm(Context ctx) {
        try {
            AppOpsManager appOps = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            int mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void openBatteryExemptionSafely(Activity act) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (!NetworkStateHelper.isIgnoringBatteryOptimizations(act)) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + act.getPackageName()));
                    act.startActivity(i);
                    return;
                }
                act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return;
            }
        } catch (Throwable t) {
            DiagLog.log(act, "BATT_REQ_FALLBACK", t.getMessage());
        }
        openAppDetailsSettings(act);
    }

    public static void openOemAutoStartSettings(Activity act) {
        String mfg = (Build.MANUFACTURER != null ? Build.MANUFACTURER : "").toLowerCase(Locale.US);
        ComponentName[] candidates;
        if (mfg.contains("oppo") || mfg.contains("realme") || mfg.contains("oneplus")) {
            candidates = new ComponentName[] {
                new ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                new ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
                new ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                new ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")
            };
        } else if (mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco")) {
            candidates = new ComponentName[] {
                new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            };
        } else if (mfg.contains("samsung")) {
            candidates = new ComponentName[] {
                new ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                new ComponentName("com.samsung.android.sm_cn", "com.samsung.android.sm.battery.ui.BatteryActivity")
            };
        } else {
            candidates = new ComponentName[0];
        }
        for (ComponentName cn : candidates) {
            try {
                Intent i = new Intent().setComponent(cn);
                act.startActivity(i);
                return;
            } catch (Throwable ignored) {}
        }
        openAppDetailsSettings(act);
    }

    public static void openAppDetailsSettings(Activity act) {
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + act.getPackageName())));
        } catch (Throwable ignored) {}
    }
}
