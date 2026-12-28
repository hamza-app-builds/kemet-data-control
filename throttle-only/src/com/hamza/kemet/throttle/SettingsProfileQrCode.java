package com.hamza.kemet.throttle;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import io.nayuki.qrcodegen.QrCode;

/** Offline QR transport for application settings profiles; unrelated to Wi-Fi or hotspot sharing. */
public final class SettingsProfileQrCode {
    public static final String PREFIX = "3ARABY-DATA-SAVER-PROFILE/1\n";
    private SettingsProfileQrCode() {}

    public static String encode(String configJson) {
        if (configJson == null) throw new IllegalArgumentException("Profile is null");
        String json = configJson.trim();
        if (json.length() < 2 || json.charAt(0) != '{' || json.charAt(json.length() - 1) != '}') {
            throw new IllegalArgumentException("Profile must be a JSON object");
        }
        return PREFIX + json;
    }

    /** Accepts a QR profile envelope or a legacy plain-JSON backup. */
    public static String decode(String payload) {
        if (payload == null) throw new IllegalArgumentException("Profile is null");
        String value = payload.trim();
        if (value.startsWith(PREFIX)) value = value.substring(PREFIX.length()).trim();
        if (value.length() < 2 || value.charAt(0) != '{' || value.charAt(value.length() - 1) != '}') {
            throw new IllegalArgumentException("Invalid settings profile");
        }
        return value;
    }

    public static Bitmap render(String configJson, int targetPixels) {
        QrCode qr = QrCode.encodeText(encode(configJson), QrCode.Ecc.MEDIUM);
        int quietZone = 4;
        int modules = qr.size + quietZone * 2;
        int scale = Math.max(1, targetPixels / modules);
        int pixels = modules * scale;
        Bitmap bitmap = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint();
        paint.setColor(Color.BLACK);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (qr.getModule(x, y)) {
                    float left = (x + quietZone) * scale;
                    float top = (y + quietZone) * scale;
                    canvas.drawRect(left, top, left + scale, top + scale, paint);
                }
            }
        }
        return bitmap;
    }
}
