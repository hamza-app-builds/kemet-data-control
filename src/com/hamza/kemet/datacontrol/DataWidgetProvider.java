package com.hamza.kemet.datacontrol;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.widget.RemoteViews;
import java.util.Locale;

/**
 * Native Home Screen Widget (#7) showing live speed, daily MB usage & 1-tap Toggle!
 */
public final class DataWidgetProvider extends AppWidgetProvider {
    public static final String ACTION_WIDGET_TOGGLE = "com.hamza.kemet.datacontrol.WIDGET_TOGGLE";

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, id);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (ACTION_WIDGET_TOGGLE.equals(intent.getAction())) {
            if (DataThrottleVpnService.isRunning) {
                Intent stop = new Intent(context, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_STOP);
                try { context.startService(stop); } catch (Exception ignored) {}
            } else {
                if (VpnService.prepare(context) != null) {
                    Intent open = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { context.startActivity(open); } catch (Exception ignored) {}
                } else {
                    Intent start = new Intent(context, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_START);
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(start);
                        else context.startService(start);
                    } catch (Exception ignored) {}
                }
            }
            updateAllWidgets(context);
        }
    }

    public static void updateAllWidgets(Context context) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            int[] ids = mgr.getAppWidgetIds(new ComponentName(context, DataWidgetProvider.class));
            for (int id : ids) updateSingleWidget(context, mgr, id);
        } catch (Throwable ignored) {}
    }

    private static void updateSingleWidget(Context context, AppWidgetManager mgr, int widgetId) {
        RuleStore store = RuleStore.get(context);
        boolean on = DataThrottleVpnService.isRunning;
        long kbps = Math.max(DataThrottleVpnService.deviceLiveBytesPerSec / 1024L, store.getTotalLiveKBps());
        double mb = store.getTotalTodayBytes() / (1024.0 * 1024.0);

        RemoteViews rv = new RemoteViews(context.getPackageName(), R.layout.widget_data);
        rv.setTextViewText(R.id.widget_title, on ? "🛡️ محبس الداتا (شغال)" : "⚪ محبس الداتا (متوقف)");
        rv.setTextViewText(R.id.widget_toggle_btn, on ? "⏹ إيقاف" : "▶ تشغيل");
        rv.setTextViewText(R.id.widget_stats, String.format(Locale.US, "⚡ %d KB/s  ·  اليوم: %.1f MB", kbps, mb));
        rv.setTextViewText(R.id.widget_sub, String.format(Locale.US, "مقطوع: %d · مجمّد: %d · إعلانات: %d",
                store.getBlockedCount(), store.getFrozenCount(), store.getBlockedAdsCount()));

        Intent open = new Intent(context, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(context, 31, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        rv.setOnClickPendingIntent(R.id.widget_root, openPi);

        Intent tog = new Intent(context, DataWidgetProvider.class).setAction(ACTION_WIDGET_TOGGLE);
        PendingIntent togPi = PendingIntent.getBroadcast(context, 32, tog,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        rv.setOnClickPendingIntent(R.id.widget_toggle_btn, togPi);

        mgr.updateAppWidget(widgetId, rv);
    }
}
