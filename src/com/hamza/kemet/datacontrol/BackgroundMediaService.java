package com.hamza.kemet.datacontrol;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Lightweight Foreground Media Service that keeps 3araby Browser Pro audio playing
 * cleanly while the screen is OFF or the browser is minimized (YouTube, Facebook, any platform!).
 */
public final class BackgroundMediaService extends Service {
    public static final String ACTION_START = "com.hamza.kemet.datacontrol.BG_MEDIA_START";
    public static final String ACTION_STOP = "com.hamza.kemet.datacontrol.BG_MEDIA_STOP";
    public static final String ACTION_TOGGLE_PLAY = "com.hamza.kemet.datacontrol.BG_MEDIA_TOGGLE";
    public static final String EXTRA_TITLE = "title";

    private static final String CH_MEDIA = "araby_browser_bg_media";
    private static final int NOTIF_ID = 7744;

    public static volatile boolean isPlayingBackground = false;
    private PowerManager.WakeLock wakeLock;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CH_MEDIA, "3araby Browser · صوت بالخلفية", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(act)) {
            isPlayingBackground = false;
            BrowserActivity.dispatchBackgroundMediaControl("pause");
            releaseWakeLock();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_PLAY.equals(act)) {
            BrowserActivity.dispatchBackgroundMediaControl("toggle");
            return START_STICKY;
        }

        String title = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        if (title == null || title.trim().isEmpty()) title = "صوت الفيديو يعمل بالخلفية";
        isPlayingBackground = true;
        acquireWakeLock();

        Notification n = buildNotification(title);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
        return START_STICKY;
    }

    private Notification buildNotification(String title) {
        Intent open = new Intent(this, BrowserActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent openPi = PendingIntent.getActivity(this, 10, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent toggle = new Intent(this, BackgroundMediaService.class).setAction(ACTION_TOGGLE_PLAY);
        PendingIntent togglePi = PendingIntent.getService(this, 11, toggle, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, BackgroundMediaService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 12, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_MEDIA)
                : new Notification.Builder(this);

        return nb.setSmallIcon(R.mipmap.ic_browser_launcher)
                .setContentTitle("🎧 3araby Browser · صوت بالخلفية")
                .setContentText(title)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(0, "⏯ تشغيل/إيقاف", togglePi)
                .addAction(0, "⏹ إيقاف", stopPi)
                .build();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "araby:BgMediaAudio");
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(3 * 60 * 60 * 1000L);
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        isPlayingBackground = false;
        releaseWakeLock();
        super.onDestroy();
    }
}
