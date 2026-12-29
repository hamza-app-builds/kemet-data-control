package com.hamza.kemet.throttle;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Crisp custom Canvas vector icon for the 5 bottom navigation tabs (zero PNG/XML bloat).
 */
public final class TabIconView extends View {
    public static final int ICON_HOME = 0;
    public static final int ICON_APPS = 1;
    public static final int ICON_FREEZE = 2;
    public static final int ICON_STATS = 3;
    public static final int ICON_SETTINGS = 4;
    public static final int ICON_BACKGROUND = 5;

    private final int iconType;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();

    public TabIconView(Context ctx, int iconType) {
        super(ctx);
        this.iconType = iconType;
        paint.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setIconColor(int color) {
        paint.setColor(color);
        stroke.setColor(color);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        float s = Math.min(w, h);
        float cx = w / 2f;
        float cy = h / 2f;
        stroke.setStrokeWidth(s * 0.11f);

        switch (iconType) {
            case ICON_HOME: {
                path.reset();
                path.moveTo(cx, cy - s * 0.36f);
                path.lineTo(cx + s * 0.38f, cy - s * 0.04f);
                path.lineTo(cx + s * 0.28f, cy - s * 0.04f);
                path.lineTo(cx + s * 0.28f, cy + s * 0.34f);
                path.lineTo(cx + s * 0.08f, cy + s * 0.34f);
                path.lineTo(cx + s * 0.08f, cy + s * 0.12f);
                path.lineTo(cx - s * 0.08f, cy + s * 0.12f);
                path.lineTo(cx - s * 0.08f, cy + s * 0.34f);
                path.lineTo(cx - s * 0.28f, cy + s * 0.34f);
                path.lineTo(cx - s * 0.28f, cy - s * 0.04f);
                path.lineTo(cx - s * 0.38f, cy - s * 0.04f);
                path.close();
                c.drawPath(path, paint);
                break;
            }
            case ICON_APPS: {
                float cell = s * 0.17f;
                float gap = s * 0.08f;
                float start = -cell - gap;
                for (int r = 0; r < 3; r++) {
                    for (int col = 0; col < 3; col++) {
                        float left = cx + start + col * (cell + gap) - cell * 0.5f;
                        float top = cy + start + r * (cell + gap) - cell * 0.5f;
                        rf.set(left, top, left + cell, top + cell);
                        c.drawRoundRect(rf, cell * 0.25f, cell * 0.25f, paint);
                    }
                }
                break;
            }
            case ICON_FREEZE: {
                float rad = s * 0.34f;
                c.drawCircle(cx, cy, rad, stroke);
                float d = rad * 0.7f;
                c.drawLine(cx - d, cy - d, cx + d, cy + d, stroke);
                break;
            }
            case ICON_BACKGROUND: {
                float left = cx - s * 0.34f;
                float right = cx + s * 0.34f;
                c.drawLine(left, cy - s * 0.20f, right, cy - s * 0.20f, stroke);
                c.drawLine(left, cy + s * 0.22f, right, cy + s * 0.22f, stroke);
                c.drawLine(cx, cy - s * 0.34f, cx, cy + s * 0.10f, stroke);
                path.reset();
                path.moveTo(cx - s * 0.16f, cy - s * 0.02f);
                path.lineTo(cx, cy + s * 0.16f);
                path.lineTo(cx + s * 0.16f, cy - s * 0.02f);
                c.drawPath(path, stroke);
                break;
            }
            case ICON_STATS: {
                float bw = s * 0.18f;
                float base = cy + s * 0.34f;
                rf.set(cx - s * 0.34f, base - s * 0.38f, cx - s * 0.34f + bw, base);
                c.drawRoundRect(rf, bw * 0.25f, bw * 0.25f, paint);
                rf.set(cx - bw / 2f, base - s * 0.66f, cx + bw / 2f, base);
                c.drawRoundRect(rf, bw * 0.25f, bw * 0.25f, paint);
                rf.set(cx + s * 0.34f - bw, base - s * 0.50f, cx + s * 0.34f, base);
                c.drawRoundRect(rf, bw * 0.25f, bw * 0.25f, paint);
                break;
            }
            case ICON_SETTINGS: {
                float outer = s * 0.34f;
                float inner = s * 0.14f;
                for (int i = 0; i < 8; i++) {
                    double a = i * Math.PI / 4.0;
                    float x1 = cx + (float) Math.cos(a) * (outer * 0.65f);
                    float y1 = cy + (float) Math.sin(a) * (outer * 0.65f);
                    float x2 = cx + (float) Math.cos(a) * outer;
                    float y2 = cy + (float) Math.sin(a) * outer;
                    c.drawLine(x1, y1, x2, y2, stroke);
                }
                c.drawCircle(cx, cy, outer * 0.62f, stroke);
                c.drawCircle(cx, cy, inner * 0.5f, paint);
                break;
            }
        }
    }
}
