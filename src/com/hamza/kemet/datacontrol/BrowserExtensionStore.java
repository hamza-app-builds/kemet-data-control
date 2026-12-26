package com.hamza.kemet.datacontrol;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 3araby Browser Pro — Built-in Modular Extension Store & Userscript Injector (.user.js).
 * Provides 1-tap built-in extensions + custom Tampermonkey/GreasyFork-style Userscript injection:
 *  1. YouTube & Web Ad Shield (CSS cosmetic + YouTube ad-slot cleanup)
 *  2. Pop-up & Forced-Redirect Shield
 *  3. Encrypted DoH DNS Unblocker (linked directly to shared VPN DoH!)
 *  4. Background Audio Playback (keeps ANY video playing audio when screen locks or browser minimizes!)
 *  5. Snaptube Live Media Sniffer (hooks HTML5 <video>/<audio> on any website)
 *  6. Smart Dark Reader (dark theme for any website preserving media colors)
 *  7. Distraction-Free Reader Mode
 *  8. Batch Image & File Grabber
 *  9. Instant Arabic Page Translator
 *  + Custom User-Added .user.js Extensions!
 */
public final class BrowserExtensionStore {
    private BrowserExtensionStore() {}

    /** Returns catalog of built-in + user-added extensions for the Extensions Store UI. */
    public static String getExtensionsCatalogJson(BrowserPrefs prefs, RuleStore vpnStore) {
        JSONArray arr = new JSONArray();
        try {
            addExt(arr, "adblock", "🛡️ مانع إعلانات يوتيوب والإنترنت", "يحجب بانرات المواقع وإعلانات يوتيوب ويتخطاها تلقائيًا", prefs.adBlockEnabled, true);
            addExt(arr, "popup", "🚫 مانع النوافذ المنبثقة والتحويلات", "يمنع التبويبات المزعجة والنوافذ الإعلانية المنبثقة", prefs.popupBlockEnabled, true);
            addExt(arr, "doh", "🌐 تخطي المواقع المحجوبة بالـ DNS المشفر (DoH)", "يفعّل Cloudflare/AdGuard DoH المشفر عبر محرك 3araby VPN", vpnStore != null && vpnStore.dohEnabled, true);
            addExt(arr, "bgaudio", "🎧 تشغيل صوت أي فيديو والشاشة مقفولة", "يبقي صوت يوتيوب وفيسبوك وأي منصة شغال بعد إغلاق الشاشة أو تصغير المتصفح", prefs.backgroundAudioEnabled, true);
            addExt(arr, "sniffer", "🎬 قنّاص الفيديوهات والريلز (Snaptube Pro)", "يلتقط الفيديوهات والريلز من أي صفحة ويجهزها للتحميل من 4K حتى 180p", prefs.mediaSnifferEnabled, true);
            addExt(arr, "darkweb", "🌙 الوضع الليلي الذكي لأي موقع (Dark Reader)", "يحوّل المواقع الفاتحة لوضع ليلي مريح للعين مع الحفاظ على ألوان الصور", prefs.darkWebEnabled, true);
            addExt(arr, "datasaver", "💧 توفير بيانات المتصفح (حجب الصور والفيديو التلقائي)", "يوفر حتى 80% من باقة التصفح بضغطة زر", prefs.dataSaverEnabled, true);
            addExt(arr, "desktop", "💻 وضع الكمبيوتر الكامل (Desktop Mode)", "يفتح المواقع بنسخة الكمبيوتر الكاملة", prefs.desktopMode, true);

            JSONArray custom = new JSONArray(prefs.getCustomScriptsJson());
            for (int i = 0; i < custom.length(); i++) {
                JSONObject c = custom.optJSONObject(i);
                if (c != null) {
                    c.put("builtin", false);
                    arr.put(c);
                }
            }
        } catch (Exception ignored) {}
        return arr.toString();
    }

    private static void addExt(JSONArray arr, String id, String name, String desc, boolean enabled, boolean builtin) throws Exception {
        JSONObject j = new JSONObject();
        j.put("id", id);
        j.put("name", name);
        j.put("desc", desc);
        j.put("enabled", enabled);
        j.put("builtin", builtin);
        arr.put(j);
    }

    /** Builds combined JavaScript bundle injected cleanly into every loaded page based on active extensions. */
    public static String buildPageInjectionJs(BrowserPrefs prefs) {
        StringBuilder js = new StringBuilder("(function(){try{");

        // 1) Background Audio Playback — prevents HTML5 <video>/<audio> from pausing on screen lock or minimize!
        if (prefs.backgroundAudioEnabled) {
            js.append("Object.defineProperty(document,'hidden',{get:function(){return false;},configurable:true});")
              .append("Object.defineProperty(document,'visibilityState',{get:function(){return 'visible';},configurable:true});")
              .append("window.addEventListener('visibilitychange',function(e){e.stopImmediatePropagation();},true);")
              .append("document.addEventListener('visibilitychange',function(e){e.stopImmediatePropagation();},true);")
              .append("window.addEventListener('pagehide',function(e){e.stopImmediatePropagation();},true);")
              .append("window.addEventListener('blur',function(e){if(document.querySelector('video,audio')){e.stopImmediatePropagation();}},true);");
        }

        // 2) YouTube & Web Cosmetic Ad-Blocker
        if (prefs.adBlockEnabled) {
            js.append("if(!document.getElementById('araby_ad_css')){var s=document.createElement('style');s.id='araby_ad_css';")
              .append("s.textContent='ytm-promoted-sparkles-web-renderer,ytm-promoted-video-renderer,ytd-ad-slot-renderer,ytd-promoted-sparkles-web-renderer,.ytp-ad-overlay-container,.ytp-ad-message-container,ad-slot-renderer,[class*=\"ad-banner\"],[id*=\"google_ads\"],ins.adsbygoogle{display:none!important;height:0!important;visibility:hidden!important;}';")
              .append("(document.head||document.documentElement).appendChild(s);}")
              .append("if(!window.__arabyYtAdLoop){window.__arabyYtAdLoop=setInterval(function(){try{")
              .append("var skip=document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button');if(skip)skip.click();")
              .append("var adShowing=document.querySelector('.ad-showing,.ad-interrupting');")
              .append("if(adShowing){var v=document.querySelector('video');if(v&&v.duration&&isFinite(v.duration)){v.muted=true;v.currentTime=v.duration;}}")
              .append("}catch(_){}},600);}");
        }

        // 3) Pop-up Shield
        if (prefs.popupBlockEnabled) {
            js.append("window.open=function(u){if(u&&window.ArabyBrowserBridge){window.ArabyBrowserBridge.onPopupBlocked(String(u));}return null;};");
        }

        // 4) Snaptube-Style Live Media Sniffer (reports playing <video>/<audio> sources to Java!)
        if (prefs.mediaSnifferEnabled) {
            js.append("function __arabyScanMedia(){try{var found=[];")
              .append("document.querySelectorAll('video,audio,source').forEach(function(el){")
              .append("var u=el.currentSrc||el.src||el.getAttribute('src');")
              .append("if(u&&u.indexOf('http')===0&&found.indexOf(u)<0)found.push(u);});")
              .append("if(found.length&&window.ArabyBrowserBridge){window.ArabyBrowserBridge.onDomMediaFound(JSON.stringify(found));}")
              .append("}catch(_){}}")
              .append("__arabyScanMedia();if(!window.__arabyMediaInt){window.__arabyMediaInt=setInterval(__arabyScanMedia,2200);}");
        }

        // 5) Smart Dark Reader
        if (prefs.darkWebEnabled) {
            js.append("if(!document.getElementById('araby_dark_css')){var ds=document.createElement('style');ds.id='araby_dark_css';")
              .append("ds.textContent='html{filter:invert(92%) hue-rotate(180deg)!important;background:#111!important;}img,video,picture,canvas,svg,iframe{filter:invert(100%) hue-rotate(180deg)!important;}';")
              .append("(document.head||document.documentElement).appendChild(ds);}");
        }

        // 6) Data Saver — Disable video autoplay & mute background videos
        if (prefs.dataSaverEnabled) {
            js.append("document.querySelectorAll('video').forEach(function(v){v.autoplay=false;v.preload='none';});");
        }

        // 7) User-installed custom Userscripts (.user.js)
        try {
            JSONArray custom = new JSONArray(prefs.getCustomScriptsJson());
            for (int i = 0; i < custom.length(); i++) {
                JSONObject c = custom.optJSONObject(i);
                if (c != null && c.optBoolean("enabled", true)) {
                    String code = c.optString("code", "");
                    if (!code.isEmpty()) {
                        js.append("try{").append(code).append("}catch(_e){}");
                    }
                }
            }
        } catch (Exception ignored) {}

        js.append("}catch(_){}})();");
        return js.toString();
    }

    /** Reader Mode clean Arabic book-style overlay script. */
    public static String getReaderModeJs() {
        return "(function(){try{"
            + "var title=document.title||'وضع القراءة';"
            + "var art=document.querySelector('article,main,[role=\"main\"]')||document.body;"
            + "var ps=Array.from(art.querySelectorAll('h1,h2,h3,p,li')).map(function(e){return '<'+e.tagName.toLowerCase()+'>'+e.innerText+'</'+e.tagName.toLowerCase()+'>';}).join('');"
            + "if(!ps||ps.length<40)ps='<p>'+document.body.innerText.replace(/\\n+/g,'</p><p>')+'</p>';"
            + "var ov=document.getElementById('araby_reader_ov');if(ov){ov.remove();return;}"
            + "ov=document.createElement('div');ov.id='araby_reader_ov';"
            + "ov.style.cssText='position:fixed;inset:0;z-index:2147483647;background:#fbf7ef;color:#1e293b;overflow:auto;padding:22px 18px 80px;font-family:sans-serif;font-size:19px;line-height:1.9;direction:auto;';"
            + "ov.innerHTML='<div style=\"display:flex;justify-content:space-between;align-items:center;margin-bottom:14px;border-bottom:1px solid #e2d9c8;padding-bottom:10px\"><b>📖 وضع القراءة الصافي</b><button onclick=\"this.parentNode.parentNode.remove()\" style=\"background:#dc2626;color:#fff;border:none;border-radius:10px;padding:6px 14px;font-weight:bold\">✕ إغلاق</button></div><h1 style=\"font-size:24px;margin-bottom:14px\">'+title+'</h1>'+ps;"
            + "document.body.appendChild(ov);"
            + "}catch(_){}})();";
    }

    /** Extracts all images & downloadable links (PDF/MP4/ZIP/APK) for 1-tap Batch Grabber! */
    public static String getBatchGrabberJs() {
        return "(function(){try{var out=[];var seen={};"
            + "document.querySelectorAll('img').forEach(function(im){var u=im.currentSrc||im.src;if(u&&u.indexOf('http')===0&&!seen[u]&&(im.naturalWidth>=150||!im.naturalWidth)){seen[u]=1;out.push({type:'image',url:u,name:(u.split('/').pop()||'image.jpg').split('?')[0]});}});"
            + "document.querySelectorAll('a[href],video,source').forEach(function(el){var u=el.href||el.currentSrc||el.src;if(u&&/\\.(pdf|mp4|mp3|m4a|zip|rar|apk|webm|docx?)(\\?|$)/i.test(u)&&!seen[u]){seen[u]=1;out.push({type:'file',url:u,name:(u.split('/').pop()||'file').split('?')[0]});}});"
            + "if(window.ArabyBrowserBridge)window.ArabyBrowserBridge.onBatchItemsFound(JSON.stringify(out.slice(0,80)));"
            + "}catch(_){}})();";
    }
}
