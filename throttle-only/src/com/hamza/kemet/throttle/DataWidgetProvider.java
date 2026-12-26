package com.hamza.kemet.throttle;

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
 * Home Screen Widget — shows live speed, today's usage, sleep status, and 1-tap toggle.
 */
public final class DataWidgetProvider extends AppWidgetProvider {
    public static final String ACTION_WIDGET_TOGGLE = "com.hamza.kemet.throttle.WIDGET_TOGGLE";

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        try {
            RuleStore store = RuleStore.get(context);
            if (store.autoWakeEnabled && store.sleepingForNoNet && store.userWantedVpn
                    && !DataThrottleVpnService.isRunning && NetworkStateHelper.hasRealInternet(context)) {
                WakeArmer.attemptWakeFromBackground(context, "L3_Widget", false);
            }
        } catch (Throwable ignored) {}
        for (int id : appWidgetIds) {
            updateOne(context, appWidgetManager, id);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (intent != null && ACTION_WIDGET_TOGGLE.equals(intent.getAction())) {
            if (DataThrottleVpnService.isRunning) {
                Intent stop = new Intent(context, DataThrottleVpnService.class)
                        .setAction(DataThrottleVpnService.ACTION_STOP);
                try { context.startService(stop); } catch (Throwable ignored) {}
            } else {
                Intent prep = VpnService.prepare(context);
                if (prep == null) {
                    Intent start = new Intent(context, DataThrottleVpnService.class)
                            .setAction(DataThrottleVpnService.ACTION_START);
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(start);
                        else context.startService(start);
                    } catch (Throwable t) {
                        Intent tr = new Intent(context, WakeTrampolineActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        context.startActivity(tr);
                    }
                } else {
                    Intent main = new Intent(context, MainActivity.class)
                            .putExtra("request_vpn_now", true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(main);
                }
            }
            updateAllWidgets(context);
        }
    }

    public static void updateAllWidgets(Context context) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            int[] ids = mgr.getAppWidgetIds(new ComponentName(context, DataWidgetProvider.class));
            if (ids != null) {
                for (int id : ids) updateOne(context, mgr, id);
            }
        } catch (Throwable ignored) {}
    }

    private static void updateOne(Context context, AppWidgetManager mgr, int id) {
        try {
            RuleStore store = RuleStore.get(context);
            RemoteViews rv = new RemoteViews(context.getPackageName(), R.layout.widget_data);

            long kbps = DataThrottleVpnService.isRunning
                    ? Math.max(store.getTotalLiveKBps(), DataThrottleVpnService.deviceLiveBytesPerSec / 2048L)
                    : 0L;
            double mb = store.getTotalTodayBytes() / (1024.0 * 1024.0);
            rv.setTextViewText(R.id.widget_title, "🛡️ محبس الداتا");
            rv.setTextViewText(R.id.widget_stats, String.format(Locale.US, "%d KB/s · اليوم: %.1f MB", kbps, mb));

            if (DataThrottleVpnService.isRunning) {
                rv.setTextViewText(R.id.widget_toggle_btn, "⏹ إيقاف");
                String sub = store.globalCustomSpeedKBps > 0
                        ? ("شغال · سقف " + store.globalCustomSpeedKBps + "K")
                        : "شغال · قفل الخلفية نشط";
                rv.setTextViewText(R.id.widget_sub, sub);
            } else if (store.sleepingForNoNet && store.userWantedVpn) {
                rv.setTextViewText(R.id.widget_toggle_btn, "▶ تشغيل");
                rv.setTextViewText(R.id.widget_sub, "نائم لتوفير البطارية — سيعود تلقائيًا مع النت");
            } else {
                rv.setTextViewText(R.id.widget_toggle_btn, "▶ تشغيل");
                rv.setTextViewText(R.id.widget_sub, "متوقف — اضغط للتشغيل");
            }

            Intent toggleIntent = new Intent(context, DataWidgetProvider.class).setAction(ACTION_WIDGET_TOGGLE);
            PendingIntent togglePi = PendingIntent.getBroadcast(context, 7101, toggleIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            rv.setOnClickPendingIntent(R.id.widget_toggle_btn, togglePi);

            Intent openIntent = new Intent(context, MainActivity.class);
            PendingIntent openPi = PendingIntent.getActivity(context, 7102, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            rv.setOnClickPendingIntent(R.id.widget_root, openPi);

            mgr.updateAppWidget(id, rv);
        } catch (Throwable ignored) {}
    }
}
