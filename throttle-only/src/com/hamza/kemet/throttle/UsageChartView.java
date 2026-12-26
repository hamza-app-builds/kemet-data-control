package com.hamza.kemet.throttle;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-native 14-day data consumption bar chart drawn cleanly on Android Canvas.
 */
public final class UsageChartView extends View {
    private final List<String> labels = new ArrayList<>();
    private final List<Double> valuesMb = new ArrayList<>();
    private int barColor = 0xFF2563EB;
    private int todayColor = 0xFF059669;
    private int textColor = 0xFF5B6B82;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lblPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rf = new RectF();

    public UsageChartView(Context ctx) {
        super(ctx);
        lblPaint.setTextAlign(Paint.Align.CENTER);
        lblPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    }

    public void setData(Map<String, Long> historyBytes, ThemePalette pal) {
        labels.clear();
        valuesMb.clear();
        if (historyBytes != null) {
            for (Map.Entry<String, Long> e : historyBytes.entrySet()) {
                String k = e.getKey();
                String shortLbl = (k != null && k.length() >= 5) ? k.substring(k.length() - 5) : (k != null ? k : "");
                labels.add(shortLbl);
                valuesMb.add((e.getValue() != null ? e.getValue() : 0L) / (1024.0 * 1024.0));
            }
        }
        if (pal != null) {
            barColor = pal.primary;
            todayColor = pal.green;
            textColor = pal.muted;
        }
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        float d = getResources().getDisplayMetrics().density;

        if (labels.isEmpty()) {
            lblPaint.setColor(textColor);
            lblPaint.setTextSize(12f * d);
            c.drawText("لا توجد بيانات كافية بعد", w / 2f, h / 2f, lblPaint);
            return;
        }

        double maxMb = 1.0;
        for (double v : valuesMb) if (v > maxMb) maxMb = v;

        int n = labels.size();
        float padBottom = 18f * d;
        float padTop = 16f * d;
        float chartH = Math.max(20f, h - padBottom - padTop);
        float slotW = w / Math.max(1, n);
        float barW = Math.min(22f * d, slotW * 0.62f);

        lblPaint.setColor(textColor);
        lblPaint.setTextSize(9f * d);

        for (int i = 0; i < n; i++) {
            double v = valuesMb.get(i);
            float ratio = (float) Math.max(0.05, v / maxMb);
            float bh = chartH * ratio;
            float cx = slotW * i + slotW / 2f;
            float top = padTop + (chartH - bh);
            float bottom = padTop + chartH;

            barPaint.setColor(i == n - 1 ? todayColor : barColor);
            rf.set(cx - barW / 2f, top, cx + barW / 2f, bottom);
            c.drawRoundRect(rf, 4f * d, 4f * d, barPaint);

            if (n <= 8 || i == n - 1 || i % 2 == 0) {
                String valStr = v >= 1024 ? String.format(Locale.US, "%.1fG", v / 1024.0)
                        : String.format(Locale.US, "%.0fM", v);
                c.drawText(valStr, cx, top - 3f * d, lblPaint);
                c.drawText(labels.get(i), cx, h - 4f * d, lblPaint);
            }
        }
    }
}
