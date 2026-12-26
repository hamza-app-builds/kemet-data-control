package com.hamza.kemet.throttle;

import android.app.Application;
import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * Custom Application class that installs a persistent crash recorder into DiagLog
 * so any unexpected error (including background wake or OEM restrictions) is captured
 * cleanly before process exit.
 */
public final class ThrottleApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                StringWriter sw = new StringWriter();
                throwable.printStackTrace(new PrintWriter(sw));
                String trace = sw.toString();
                if (trace.length() > 1400) trace = trace.substring(0, 1400) + "...";
                DiagLog.log(getApplicationContext(), "CRASH",
                        "Thread=" + thread.getName() + " | " + throwable.getClass().getSimpleName()
                                + ": " + throwable.getMessage() + "\n" + trace);
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(thread, throwable);
        });
    }
}
