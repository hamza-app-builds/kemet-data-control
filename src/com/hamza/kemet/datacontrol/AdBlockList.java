package com.hamza.kemet.datacontrol;

/**
 * Lightweight curated DNS Ad, Tracker & Heavy Telemetry Blocker.
 * Blocks ad networks and heavy tracking beacons that silently waste 20-35% of mobile data,
 * while NEVER blocking core app login, video playback, or messaging domains.
 */
public final class AdBlockList {
    private static final String[] BLOCKED_SUFFIXES = new String[] {
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "app-measurement.com",
        "firebase-settings.crashlytics.com",
        "applovin.com",
        "applvn.com",
        "unityads.unity3d.com",
        "vungle.com",
        "ironsrc.com",
        "supersonicads.com",
        "chartboost.com",
        "inmobi.com",
        "mopub.com",
        "taboola.com",
        "outbrain.com",
        "criteo.com",
        "criteo.net",
        "adnxs.com",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "adsrvr.org",
        "scorecardresearch.com",
        "quantserve.com",
        "branch.io",
        "adjust.com",
        "appsflyer.com",
        "flurry.com",
        "mixpanel.com",
        "amplitude.com",
        "an.facebook.com",
        "pixel.facebook.com",
        "ads.tiktok.com",
        "analytics.tiktok.com",
        "mon.tiktokv.com",
        "log-va.tiktokv.com",
        "ads.twitter.com",
        "ads-api.twitter.com",
        "analytics.twitter.com",
        "ads.snapchat.com",
        "sc-analytics.appspot.com",
        "ads.pinterest.com",
        "trk.pinterest.com",
        "ad.doubleclick.net",
        "stats.g.doubleclick.net",
        "adcolony.com",
        "mintegral.com",
        "pangle.io",
        "pangolin-sdk-toutiao.com",
        "startappservice.com",
        "yandexadexchange.net"
    };

    private AdBlockList() {}

    public static boolean isBlocked(String domain) {
        if (domain == null || domain.isEmpty()) return false;
        String d = domain.toLowerCase();
        if (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        for (String s : BLOCKED_SUFFIXES) {
            if (d.equals(s) || d.endsWith("." + s)) return true;
        }
        return false;
    }
}
