package com.hamza.kemet.throttle;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.util.Locale;

/**
 * Clean native UI component builders ensuring consistent spacing, RTL alignment,
 * crisp typography, and zero squished buttons across all 5 themes.
 */
public final class UiKit {
    private UiKit() {}

    public static LinearLayout card(Context ctx, ThemePalette pal) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        ll.setBackground(pal.cardBg(ctx));
        int p = ThemePalette.dp(ctx, 12);
        ll.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ThemePalette.dp(ctx, 10);
        ll.setLayoutParams(lp);
        return ll;
    }

    public static TextView cardTitle(Context ctx, ThemePalette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(pal.primaryText);
        tv.setTextSize(14.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, ThemePalette.dp(ctx, 6));
        return tv;
    }

    public static TextView mutedText(Context ctx, ThemePalette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(pal.muted);
        tv.setTextSize(12f);
        tv.setLineSpacing(0f, 1.2f);
        return tv;
    }

    public static View divider(Context ctx, ThemePalette pal) {
        View v = new View(ctx);
        v.setBackgroundColor(pal.border);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, ThemePalette.dp(ctx, 0.7f)));
        lp.topMargin = ThemePalette.dp(ctx, 6);
        lp.bottomMargin = ThemePalette.dp(ctx, 6);
        v.setLayoutParams(lp);
        return v;
    }

    /** Setting row with clear title + Arabic explanation subtitle underneath + clean Switch. */
    public static Switch addSettingSwitch(LinearLayout parent, Context ctx, ThemePalette pal,
                                          String title, String subtitle, boolean checked,
                                          CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ThemePalette.dp(ctx, 6), 0, ThemePalette.dp(ctx, 6));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tLp.setMarginEnd(ThemePalette.dp(ctx, 10));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(pal.text);
        tvTitle.setTextSize(13.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(tvTitle);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(ctx);
            tvSub.setText(subtitle);
            tvSub.setTextColor(pal.muted);
            tvSub.setTextSize(11.5f);
            tvSub.setLineSpacing(0f, 1.18f);
            tvSub.setPadding(0, ThemePalette.dp(ctx, 2), 0, 0);
            texts.addView(tvSub);
        }
        row.addView(texts, tLp);

        Switch sw = new Switch(ctx);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);

        parent.addView(row);
        return sw;
    }

    public static Button solidBtn(Context ctx, ThemePalette pal, String text, int bgColor, int textColor) {
        Button b = new Button(ctx);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(textColor);
        b.setTextSize(12.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setBackground(pal.roundBg(ctx, bgColor, 0, 11));
        int hPad = ThemePalette.dp(ctx, 10);
        b.setPadding(hPad, 0, hPad, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(ThemePalette.dp(ctx, 38));
        return b;
    }

    public static Button outlineBtn(Context ctx, ThemePalette pal, String text, int fillColor, int borderColor, int textColor) {
        Button b = new Button(ctx);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(textColor);
        b.setTextSize(12f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setBackground(pal.roundBg(ctx, fillColor, borderColor, 10));
        int hPad = ThemePalette.dp(ctx, 8);
        b.setPadding(hPad, 0, hPad, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(ThemePalette.dp(ctx, 36));
        return b;
    }

    public static TextView chip(Context ctx, ThemePalette pal, String text, boolean selected, int selBg, int selText) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        int hp = ThemePalette.dp(ctx, 10);
        int vp = ThemePalette.dp(ctx, 6);
        tv.setPadding(hp, vp, hp, vp);
        if (selected) {
            tv.setTextColor(selText);
            tv.setBackground(pal.roundBg(ctx, selBg, selBg, 18));
        } else {
            tv.setTextColor(pal.muted);
            tv.setBackground(pal.roundBg(ctx, pal.inputBg, pal.border, 18));
        }
        return tv;
    }

    public static EditText styledInput(Context ctx, ThemePalette pal, String hint, int inputType) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setHintTextColor(pal.muted);
        et.setTextColor(pal.text);
        et.setTextSize(14f);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setBackground(pal.inputBgDrawable(ctx));
        int p = ThemePalette.dp(ctx, 10);
        et.setPadding(p, ThemePalette.dp(ctx, 8), p, ThemePalette.dp(ctx, 8));
        return et;
    }

    public static String fmtBytes(long bytes) {
        if (bytes <= 0) return "0 KB";
        double mb = bytes / (1024.0 * 1024.0);
        if (mb >= 1024.0) return String.format(Locale.US, "%.2f GB", mb / 1024.0);
        if (mb >= 1.0) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%d KB", Math.max(1L, bytes / 1024L));
    }

    public static String fmtSpeedPreset(int kbps) {
        if (kbps <= 0) return "تلقائي";
        if (kbps == 1024) return "1M";
        if (kbps == 1536) return "1.5M";
        if (kbps == 2048) return "2M";
        if (kbps == 3072) return "3M";
        if (kbps == 4096) return "4M";
        if (kbps >= 1024 && kbps % 1024 == 0) return (kbps / 1024) + "M";
        return kbps + "K";
    }
}
