package com.hamza.kemet.datacontrol;

import android.content.Context;
import android.view.View;
import android.webkit.WebView;

/**
 * Custom WebView that keeps HTML5 <video>/<audio> playing smoothly in background
 * even when the user turns OFF the screen or minimizes 3araby Browser Pro!
 */
public final class BackgroundAwareWebView extends WebView {
    private volatile boolean keepPlayingInBackground = true;

    public BackgroundAwareWebView(Context context) {
        super(context);
    }

    public void setKeepPlayingInBackground(boolean keep) {
        this.keepPlayingInBackground = keep;
    }

    public boolean isKeepPlayingInBackground() {
        return keepPlayingInBackground;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        if (keepPlayingInBackground && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE);
        } else {
            super.onWindowVisibilityChanged(visibility);
        }
    }
}
