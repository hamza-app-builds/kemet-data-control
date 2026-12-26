package com.hamza.kemet.datacontrol;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import java.util.Locale;

/**
 * High-legibility, full-bleed status-bar speed bitmap renderer (v4.0).
 * Uses a 96x96 canvas with edge-to-edge ultra-bold typography so the live KB/s & MB/s
 * digits sit harmoniously at the exact visual scale of the system clock & Wi-Fi speed meter!
 */
public final class SpeedIconRenderer {
    private SpeedIconRenderer() {}

    public static Icon createSpeedIcon(long bytesPerSec) {
        String num;
        String unit;
        if (bytesPerSec >= 1024L * 1024L) {
            double mb = bytesPerSec / (1024.0 * 1024.0);
            num = mb >= 10.0 ? String.format(Locale.US, "%.0f", mb) : String.format(Locale.US, "%.1f", mb);
            unit = "MB/s";
        } else {
            long kb = Math.max(0L, bytesPerSec / 1024L);
            num = String.valueOf(kb);
            unit = "KB/s";
        }

        int size = 96;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        Paint pNum = new Paint(Paint.ANTI_ALIAS_FLAG);
        pNum.setColor(Color.WHITE);
        pNum.setTextAlign(Paint.Align.CENTER);
        pNum.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        if (num.length() <= 2) {
            pNum.setTextSize(64f);
            pNum.setTextScaleX(0.95f);
        } else if (num.length() == 3) {
            pNum.setTextSize(54f);
            pNum.setTextScaleX(0.88f);
        } else {
            pNum.setTextSize(46f);
            pNum.setTextScaleX(0.84f);
        }

        Paint pUnit = new Paint(Paint.ANTI_ALIAS_FLAG);
        pUnit.setColor(Color.WHITE);
        pUnit.setTextAlign(Paint.Align.CENTER);
        pUnit.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        pUnit.setTextSize(32f);
        pUnit.setTextScaleX(0.90f);

        c.drawText(num, size / 2f, 58f, pNum);
        c.drawText(unit, size / 2f, 92f, pUnit);
        return Icon.createWithBitmap(bmp);
    }
}
