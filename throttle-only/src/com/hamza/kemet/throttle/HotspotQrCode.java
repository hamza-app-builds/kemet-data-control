package com.hamza.kemet.throttle;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import io.nayuki.qrcodegen.QrCode;

/** Renders a locally generated QR bitmap; no network service or third-party endpoint is used. */
final class HotspotQrCode {
    private HotspotQrCode() {}

    static Bitmap render(String payload, int targetPixels) {
        if (payload == null || payload.isEmpty()) throw new IllegalArgumentException("QR payload is empty");
        QrCode qr = QrCode.encodeText(payload, QrCode.Ecc.MEDIUM);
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
