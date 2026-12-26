package com.hamza.kemet.throttle;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;

/**
 * 5 Professional Themes matching the clean v5.1 visual design (Bright Blue Light default).
 */
public final class ThemePalette {
    public final String id;
    public final boolean isLight;
    public final int bg;
    public final int surface;
    public final int surface2;
    public final int appBarStart;
    public final int appBarEnd;
    public final int appBarText;
    public final int border;
    public final int primary;
    public final int primarySoft;
    public final int primaryText;
    public final int green;
    public final int greenSoft;
    public final int red;
    public final int redSoft;
    public final int amber;
    public final int text;
    public final int muted;
    public final int navBg;
    public final int inputBg;

    private ThemePalette(String id, boolean isLight, int bg, int surface, int surface2,
                         int appBarStart, int appBarEnd, int appBarText, int border,
                         int primary, int primarySoft, int primaryText,
                         int green, int greenSoft, int red, int redSoft, int amber,
                         int text, int muted, int navBg, int inputBg) {
        this.id = id;
        this.isLight = isLight;
        this.bg = bg;
        this.surface = surface;
        this.surface2 = surface2;
        this.appBarStart = appBarStart;
        this.appBarEnd = appBarEnd;
        this.appBarText = appBarText;
        this.border = border;
        this.primary = primary;
        this.primarySoft = primarySoft;
        this.primaryText = primaryText;
        this.green = green;
        this.greenSoft = greenSoft;
        this.red = red;
        this.redSoft = redSoft;
        this.amber = amber;
        this.text = text;
        this.muted = muted;
        this.navBg = navBg;
        this.inputBg = inputBg;
    }

    public static ThemePalette of(String id) {
        if ("royal_dark".equals(id)) {
            return new ThemePalette("royal_dark", false,
                    0xFF070D19, 0xFF101B30, 0xFF172642,
                    0xFF0D182D, 0xFF1A2D52, 0xFFFFD978, 0xFF223557,
                    0xFFF5B430, 0x2AF5B430, 0xFFFFD978,
                    0xFF10B981, 0x2E10B981, 0xFFEF4444, 0x2EEF4444, 0xFFF59E0B,
                    0xFFF1F5F9, 0xFF94A3B8, 0xFF0B1324, 0xFF081020);
        }
        if ("emerald_light".equals(id)) {
            return new ThemePalette("emerald_light", true,
                    0xFFEEF7F3, 0xFFFFFFFF, 0xFFDEF4EA,
                    0xFF047857, 0xFF0D9488, 0xFFFFFFFF, 0xFFCDE7DB,
                    0xFF059669, 0x22059669, 0xFF047857,
                    0xFF059669, 0x24059669, 0xFFDC2626, 0x1FDC2626, 0xFFD97706,
                    0xFF06281E, 0xFF4B6E61, 0xFFFFFFFF, 0xFFF6FBF9);
        }
        if ("amoled_black".equals(id)) {
            return new ThemePalette("amoled_black", false,
                    0xFF000000, 0xFF0E0E11, 0xFF17171C,
                    0xFF000000, 0xFF121218, 0xFF38BDF8, 0xFF23232B,
                    0xFF38BDF8, 0x2A38BDF8, 0xFF7DD3FC,
                    0xFF10B981, 0x2E10B981, 0xFFEF4444, 0x33EF4444, 0xFFF59E0B,
                    0xFFF8FAFC, 0xFF9CA3AF, 0xFF000000, 0xFF070709);
        }
        if ("violet_dark".equals(id)) {
            return new ThemePalette("violet_dark", false,
                    0xFF100926, 0xFF1A113A, 0xFF24194F,
                    0xFF4C1D95, 0xFF7C3AED, 0xFFFFFFFF, 0xFF332466,
                    0xFFA78BFA, 0x2EA78BFA, 0xFFDDD6FE,
                    0xFF34D399, 0x2E34D399, 0xFFF87171, 0x33F87171, 0xFFFBBF24,
                    0xFFF5F3FF, 0xFFB4A9D6, 0xFF130B2E, 0xFF120B2A);
        }
        // Default: blue_light (matches v5.1 blue header + crisp white cards)
        return new ThemePalette("blue_light", true,
                0xFFF1F5FB, 0xFFFFFFFF, 0xFFE8F0FE,
                0xFF1D4ED8, 0xFF0284C7, 0xFFFFFFFF, 0xFFDBE4F3,
                0xFF2563EB, 0x1F2563EB, 0xFF1D4ED8,
                0xFF059669, 0x21059669, 0xFFDC2626, 0x1FDC2626, 0xFFD97706,
                0xFF0F172A, 0xFF5B6B82, 0xFFFFFFFF, 0xFFF8FAFC);
    }

    public static int dp(Context ctx, float dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }

    public GradientDrawable appBarBg() {
        GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] { appBarStart, appBarEnd });
        return gd;
    }

    public GradientDrawable cardBg(Context ctx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(surface);
        gd.setCornerRadius(dp(ctx, 15));
        gd.setStroke(dp(ctx, 1), border);
        return gd;
    }

    public GradientDrawable surface2Bg(Context ctx, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(surface2);
        gd.setCornerRadius(dp(ctx, radiusDp));
        return gd;
    }

    public GradientDrawable roundBg(Context ctx, int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) gd.setStroke(dp(ctx, 1), strokeColor);
        return gd;
    }

    public GradientDrawable inputBgDrawable(Context ctx) {
        return roundBg(ctx, inputBg, border, 11);
    }

    public void applySystemBars(Activity act) {
        try {
            Window w = act.getWindow();
            w.setStatusBarColor(appBarStart);
            w.setNavigationBarColor(navBg);
            if (Build.VERSION.SDK_INT >= 26) {
                View dec = w.getDecorView();
                int flags = dec.getSystemUiVisibility();
                if (isLight) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                dec.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {}
    }
}
