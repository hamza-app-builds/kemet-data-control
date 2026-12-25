package com.hamza.kemet.datacontrol;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Curated DNS Ad/Tracker Blocker + User Custom Domain Blocker (v3.0).
 * Blocks ads/trackers AND any user-added custom domain (e.g. distracting or kids-unsafe sites)
 * locally with instant NXDOMAIN — zero external server, zero latency.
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

    private static final Set<String> CUSTOM_DOMAINS = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private AdBlockList() {}

    public static void setCustomDomains(Set<String> domains) {
        CUSTOM_DOMAINS.clear();
        if (domains == null) return;
        for (String raw : domains) {
            String clean = normalizeDomain(raw);
            if (!clean.isEmpty()) CUSTOM_DOMAINS.add(clean);
        }
    }

    public static String normalizeDomain(String raw) {
        if (raw == null) return "";
        String d = raw.trim().toLowerCase(Locale.US);
        if (d.startsWith("http://")) d = d.substring(7);
        if (d.startsWith("https://")) d = d.substring(8);
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        if (d.startsWith("www.")) d = d.substring(4);
        while (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        return d;
    }

    public static Set<String> getCustomDomainsSnapshot() {
        return new HashSet<>(CUSTOM_DOMAINS);
    }

    public static boolean isCustomBlocked(String domain) {
        if (domain == null || domain.isEmpty() || CUSTOM_DOMAINS.isEmpty()) return false;
        String d = normalizeDomain(domain);
        for (String s : CUSTOM_DOMAINS) {
            if (d.equals(s) || d.endsWith("." + s)) return true;
        }
        return false;
    }

    public static boolean isBlocked(String domain) {
        if (domain == null || domain.isEmpty()) return false;
        String d = normalizeDomain(domain);
        for (String s : BLOCKED_SUFFIXES) {
            if (d.equals(s) || d.endsWith("." + s)) return true;
        }
        return false;
    }
}
