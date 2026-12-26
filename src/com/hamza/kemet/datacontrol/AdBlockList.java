package com.hamza.kemet.datacontrol;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 3araby Data Saver v5.0 — Dual-Layer DNS Ad/Tracker Blocker + OEM System AdBlocker + Custom Domains.
 * Layer 1 (blockAdsDns): Standard web & in-app ad networks (Google Ads, Meta Pixel, TikTok/Snap/Unity/AppLovin/etc.)
 * Layer 2 (systemOemAdBlock): Phone OEM stock app ads (Oppo/ColorOS/HeyTap, Realme, Samsung, Xiaomi/MIUI, Transsion, Huawei, etc.)
 * Layer 3 (customBlockedDomains): User-added blocked domains.
 * Blocks locally with instant NXDOMAIN — 0ms latency, never breaks login/WhatsApp/YouTube playback/Play Store installs.
 */
public final class AdBlockList {
    private static final String[] WEB_AD_SUFFIXES = new String[] {
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "ad.doubleclick.net",
        "stats.g.doubleclick.net",
        "googleads.g.doubleclick.net",
        "tpc.googlesyndication.com",
        "pubads.g.doubleclick.net",
        "securepubads.g.doubleclick.net",
        "applovin.com",
        "applvn.com",
        "unityads.unity3d.com",
        "vungle.com",
        "ironsrc.com",
        "is.com",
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
        "adcolony.com",
        "mintegral.com",
        "rayjump.com",
        "pangle.io",
        "pangle-global.com",
        "pangolin-sdk-toutiao.com",
        "startappservice.com",
        "startappexchange.com",
        "yandexadexchange.net",
        "smaato.net",
        "fyber.com",
        "inner-active.mobi",
        "liftoff.io",
        "bidmachine.io",
        "appodeal.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "exoclick.com",
        "juicyads.com",
        "adsterra.com",
        "mgid.com",
        "revcontent.com",
        "zedo.com",
        "admob.com",
        "amazon-adsystem.com",
        "media.net",
        "2mdn.net",
        "moatads.com",
        "doubleverify.com",
        "adsafeprotected.com",
        "smartadserver.com",
        "casalemedia.com",
        "yieldmo.com",
        "sharethrough.com",
        "triplelift.com",
        "bidswitch.net",
        "tapjoy.com",
        "tapjoyads.com",
        "bigo.sg",
        "bigoad.com",
        "kwai-ad.com"
    };

    /** Phone OEM / Stock System App Ad Servers (Oppo/ColorOS, Realme, Samsung, Xiaomi/MIUI, Huawei, Tecno/Infinix) */
    private static final String[] OEM_SYSTEM_AD_SUFFIXES = new String[] {
        // Oppo / ColorOS / Realme / HeyTap / Oplus stock app ads
        "adx.ads.oppomobile.com",
        "ads.oppomobile.com",
        "data.ads.oppomobile.com",
        "ck.ads.oppomobile.com",
        "uapi.ads.oppomobile.com",
        "adx-os.ads.heytapmobi.com",
        "ads.heytapmobi.com",
        "ads.heytapmobile.com",
        "adsfs.oppomobile.com",
        "ad.heytap.com",
        "ads.heytap.com",
        "bdapi-ads.realmemobile.com",
        "bdapi-in-ads.realmemobile.com",
        "ads.realme.com",
        "ads.coloros.com",
        "ad.coloros.com",
        "adx.ads.heytapmobile.com",
        "api.ad.heytap.com",
        "ad.nearme.com.cn",
        "ads.nearme.com.cn",
        "open.oppomobile.com",
        "stat.heytapmobile.com",
        "dc.heytapmobile.com",
        // Samsung OneUI / Galaxy Store / Samsung Browser / Weather ads
        "samsungads.com",
        "ads.samsung.com",
        "smetrics.samsung.com",
        "nmetrics.samsung.com",
        "gpm.samsungqbe.com",
        "log-ingestion.samsungacr.com",
        "samsungacr.com",
        "ad.samsungadhub.com",
        "samsungadhub.com",
        "config.samsungads.com",
        "events.samsungads.com",
        // Xiaomi / MIUI / HyperOS stock app ads
        "ad.xiaomi.com",
        "ad.mi.com",
        "ad1.xiaomi.com",
        "adinfo.ra1.xlmc.sec.miui.com",
        "api.ad.xiaomi.com",
        "api.ad.intl.xiaomi.com",
        "sdkconfig.ad.xiaomi.com",
        "sdkconfig.ad.intl.xiaomi.com",
        "globalapi.ad.xiaomi.com",
        "new.api.ad.xiaomi.com",
        "data.mistat.xiaomi.com",
        "data.mistat.intl.xiaomi.com",
        "tracking.miui.com",
        "tracking.intl.miui.com",
        // Huawei / Honor / Transsion (Infinix / Tecno / Itel) stock ads
        "ads.hicloud.com",
        "adx.hicloud.com",
        "grs.hicloud.com",
        "metrics.data.hicloud.com",
        "ad.transsion.com",
        "ads.transsion.com",
        "adapi.shalltry.com",
        "ad.shalltry.com",
        "ads.infinixmobility.com",
        "ads.tecno-mobile.com",
        // General telemetry & preinstalled SDK ad loaders
        "app-measurement.com",
        "firebase-settings.crashlytics.com",
        "crashlyticsreports-pa.googleapis.com",
        "ad.umeng.com",
        "alog.umeng.com",
        "plbslog.umeng.com",
        "pangolin.snssdk.com",
        "ad.toutiao.com",
        "tnc3-aliec2.snssdk.com",
        "metrics.icloud.com"
    };

    /** Safe allowlist so core user services never break even under strict ad-blocking. */
    private static final String[] SAFE_WHITELIST = new String[] {
        "whatsapp.com", "whatsapp.net", "youtube.com", "youtu.be", "googlevideo.com",
        "ytimg.com", "ggpht.com", "facebook.com", "fbcdn.net", "messenger.com",
        "instagram.com", "cdninstagram.com", "accounts.google.com", "play.googleapis.com",
        "clients.google.com", "lh3.googleusercontent.com"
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
        int colon = d.indexOf(':');
        if (colon >= 0) d = d.substring(0, colon);
        if (d.startsWith("www.")) d = d.substring(4);
        while (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        return d;
    }

    public static Set<String> getCustomDomainsSnapshot() {
        return new HashSet<>(CUSTOM_DOMAINS);
    }

    public static boolean isWhitelisted(String domain) {
        String d = normalizeDomain(domain);
        for (String w : SAFE_WHITELIST) {
            if (d.equals(w) || d.endsWith("." + w)) return true;
        }
        return false;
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
        if (isWhitelisted(d)) return false;
        for (String s : WEB_AD_SUFFIXES) {
            if (d.equals(s) || d.endsWith("." + s)) return true;
        }
        return false;
    }

    public static boolean isOemSystemAdBlocked(String domain) {
        if (domain == null || domain.isEmpty()) return false;
        String d = normalizeDomain(domain);
        if (isWhitelisted(d)) return false;
        for (String s : OEM_SYSTEM_AD_SUFFIXES) {
            if (d.equals(s) || d.endsWith("." + s)) return true;
        }
        return isBlocked(d);
    }

    /** Fast URL-level ad filter for 3araby Browser Pro (catches YouTube/Web ad endpoints too). */
    public static boolean isBrowserAdUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        String low = rawUrl.toLowerCase(Locale.US);
        String host = normalizeDomain(low);
        if (isCustomBlocked(host) || isBlocked(host)) return true;
        // YouTube & web ad paths (never blocks main video playback or googlevideo streams!)
        if (host.contains("youtube.com") || host.contains("youtu.be")) {
            if (low.contains("/pagead/") || low.contains("/api/stats/ads") || low.contains("/ptracking")
                    || low.contains("/get_midroll_info") || low.contains("/youtubei/v1/log_event")
                    || low.contains("&adformat=") || low.contains("ad_type=")) {
                return true;
            }
            return false;
        }
        return low.contains("/pagead/") || low.contains("/adserver/") || low.contains("popunder")
                || low.contains("/ads/banner") || low.contains("doubleclick.net");
    }

    public static int getTotalRuleCount() {
        return WEB_AD_SUFFIXES.length + OEM_SYSTEM_AD_SUFFIXES.length;
    }
}
