package com.hamza.kemet.throttle;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;
import java.util.Locale;

/**
 * Elegant customizable Floating Speed Meter View — used both as live system overlay
 * and as live interactive preview inside Settings.
 *
 * Strictly implements the 5 approved shapes ONLY:
 *   1. capsule  (كبسولة)
 *   2. rect     (مستطيل)
 *   3. circle   (دائري)
 *   4. arc      (عدّاد بقوس ملوّن أخضر/أصفر/أحمر)
 *   5. minimal  (بسيط بدون خلفية)
 */
public final class FloatingSpeedView extends View {
    private String shape = RuleStore.SHAPE_CAPSULE;
    private String colorTheme = "blue";
    private int scalePct = 100;
    private int alphaPct = 92;
    private long bytesPerSec = 0L;
    private int limitKBps = 0;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final RectF arcRect = new RectF();

    public FloatingSpeedView(Context ctx) {
        super(ctx);
        strokePaint.setStyle(Paint.Style.STROKE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        subPaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        arcTrackPaint.setStyle(Paint.Style.STROKE);
        arcTrackPaint.setStrokeCap(Paint.Cap.ROUND);
        arcFillPaint.setStyle(Paint.Style.STROKE);
        arcFillPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void configure(String shape, String theme, int scalePct, int alphaPct) {
        this.shape = shape != null ? shape : RuleStore.SHAPE_CAPSULE;
        this.colorTheme = theme != null ? theme : "blue";
        this.scalePct = Math.max(75, Math.min(140, scalePct));
        this.alphaPct = Math.max(30, Math.min(100, alphaPct));
        setAlpha(this.alphaPct / 100f);
        requestLayout();
        invalidate();
    }

    public void setSpeed(long bytesPerSec, int limitKBps) {
        this.bytesPerSec = Math.max(0L, bytesPerSec);
        this.limitKBps = Math.max(0, limitKBps);
        invalidate();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density * (scalePct / 100f);
    }

    private int getBgColor() {
        switch (colorTheme) {
            case "green": return 0xE6047857;
            case "dark":  return 0xE80B1324;
            case "red":   return 0xE6B91C1C;
            case "gold":  return 0xE6B45309;
            case "glass": return 0x99111827;
            default:      return 0xE61D4ED8; // blue
        }
    }

    private int getBorderColor() {
        switch (colorTheme) {
            case "gold":  return 0xFFFDE68A;
            case "green": return 0xFFA7F3D0;
            case "red":   return 0xFFFECACA;
            case "glass": return 0x88FFFFFF;
            default:      return 0xBBFFFFFF;
        }
    }

    private String formatNumber() {
        if (bytesPerSec >= 1024L * 1024L) {
            double mb = bytesPerSec / (1024.0 * 1024.0);
            return mb >= 10.0 ? String.format(Locale.US, "%.0f", mb) : String.format(Locale.US, "%.1f", mb);
        }
        return String.format(Locale.US, "%d", bytesPerSec / 1024L);
    }

    private String formatUnit() {
        return bytesPerSec >= 1024L * 1024L ? "MB/s" : "KB/s";
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w, h;
        switch (shape) {
            case RuleStore.SHAPE_CIRCLE:
                w = (int) dp(64);
                h = (int) dp(64);
                break;
            case RuleStore.SHAPE_ARC:
                w = (int) dp(84);
                h = (int) dp(66);
                break;
            case RuleStore.SHAPE_RECT:
                w = (int) dp(98);
                h = (int) dp(38);
                break;
            case RuleStore.SHAPE_MINIMAL:
                w = (int) dp(86);
                h = (int) dp(30);
                break;
            default: // capsule
                w = (int) dp(104);
                h = (int) dp(36);
                break;
        }
        setMeasuredDimension(Math.max(40, w), Math.max(28, h));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float pad = dp(2.5f);
        String num = formatNumber();
        String unit = formatUnit();
        String full = num + " " + unit;

        if (RuleStore.SHAPE_MINIMAL.equals(shape)) {
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(dp(14f));
            textPaint.setShadowLayer(dp(3.5f), 0f, dp(1f), 0xEE000000);
            float y = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f;
            canvas.drawText(full, w / 2f, y, textPaint);
            textPaint.clearShadowLayer();
            return;
        }

        textPaint.clearShadowLayer();
        bgPaint.setColor(getBgColor());
        strokePaint.setColor(getBorderColor());
        strokePaint.setStrokeWidth(dp(1.5f));

        if (RuleStore.SHAPE_CIRCLE.equals(shape)) {
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f - pad;
            canvas.drawCircle(cx, cy, r, bgPaint);
            canvas.drawCircle(cx, cy, r, strokePaint);

            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(dp(num.length() >= 4 ? 14f : 16f));
            canvas.drawText(num, cx, cy + dp(2f), textPaint);

            subPaint.setColor(0xE0FFFFFF);
            subPaint.setTextSize(dp(9.5f));
            canvas.drawText(unit, cx, cy + dp(14f), subPaint);
            return;
        }

        if (RuleStore.SHAPE_ARC.equals(shape)) {
            box.set(pad, pad, w - pad, h - pad);
            float rad = dp(14f);
            canvas.drawRoundRect(box, rad, rad, bgPaint);
            canvas.drawRoundRect(box, rad, rad, strokePaint);

            float arcW = dp(6f);
            arcTrackPaint.setStrokeWidth(arcW);
            arcTrackPaint.setColor(0x44FFFFFF);
            arcFillPaint.setStrokeWidth(arcW);

            float margin = dp(10f);
            float dia = Math.min(w - margin * 2f, (h - dp(8f)) * 1.45f);
            float left = (w - dia) / 2f;
            float top = dp(7f);
            arcRect.set(left, top, left + dia, top + dia);

            // Background 180-degree track
            canvas.drawArc(arcRect, 180f, 180f, false, arcTrackPaint);

            // Dynamic green -> yellow -> red arc based on speed vs limit (or 1024 KB/s scale)
            long kbps = bytesPerSec / 1024L;
            float maxScale = limitKBps > 0 ? (float) limitKBps : 1024f;
            float ratio = Math.max(0.06f, Math.min(1f, kbps / Math.max(1f, maxScale)));
            int arcColor;
            if (ratio < 0.45f) arcColor = 0xFF10B981;      // Green
            else if (ratio < 0.78f) arcColor = 0xFFFACC15; // Yellow
            else arcColor = 0xFFEF4444;                    // Red
            arcFillPaint.setColor(arcColor);
            canvas.drawArc(arcRect, 180f, 180f * ratio, false, arcFillPaint);

            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(dp(num.length() >= 4 ? 13f : 15f));
            canvas.drawText(num, w / 2f, h - dp(18f), textPaint);

            subPaint.setColor(0xDDFFFFFF);
            subPaint.setTextSize(dp(8.5f));
            canvas.drawText(unit, w / 2f, h - dp(7f), subPaint);
            return;
        }

        // Capsule or Rect
        box.set(pad, pad, w - pad, h - pad);
        float radius = RuleStore.SHAPE_RECT.equals(shape) ? dp(8f) : h / 2f;
        canvas.drawRoundRect(box, radius, radius, bgPaint);
        canvas.drawRoundRect(box, radius, radius, strokePaint);

        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(dp(12.5f));
        String label = limitKBps > 0 ? (num + unit.charAt(0) + "/" + limitKBps + "K") : full;
        float y = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f;
        canvas.drawText(label, w / 2f, y, textPaint);
    }
}
