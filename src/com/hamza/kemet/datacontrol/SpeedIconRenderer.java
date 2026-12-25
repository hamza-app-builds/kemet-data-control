package com.hamza.kemet.datacontrol;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import java.util.Locale;

/**
 * Generates crisp white monochrome status-bar speed bitmaps (e.g. "98\nKB/s" or "1.4\nMB/s")
 * displayed directly in Android's top status bar beside the Clock & Wi-Fi icons!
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

        int size = 64;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        Paint pNum = new Paint(Paint.ANTI_ALIAS_FLAG);
        pNum.setColor(Color.WHITE);
        pNum.setTextAlign(Paint.Align.CENTER);
        pNum.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        pNum.setTextSize(num.length() >= 3 ? 30f : 36f);

        Paint pUnit = new Paint(Paint.ANTI_ALIAS_FLAG);
        pUnit.setColor(Color.WHITE);
        pUnit.setTextAlign(Paint.Align.CENTER);
        pUnit.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        pUnit.setTextSize(18f);

        c.drawText(num, size / 2f, 34f, pNum);
        c.drawText(unit, size / 2f, 58f, pUnit);
        return Icon.createWithBitmap(bmp);
    }
}
