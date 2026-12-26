package com.hamza.kemet.datacontrol;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 3araby Browser Pro — Snaptube-Style Video & Reels Media Extractor (4K down to 180p + Audio M4A/MP3).
 *  - Extracts YouTube qualities via InnerTube player JSON (progressive + adaptive paired with audio for native MediaMuxer!)
 *  - Extracts Facebook Reels, Instagram, TikTok, X/Twitter & general web video streams from page metadata & live sniffed streams.
 */
public final class MediaExtractorHelper {
    private static final Pattern YT_ID_PATTERN = Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?.*?v=|shorts/|embed/|live/)|youtu\\.be/)([A-Za-z0-9_-]{11})");
    private static final Pattern MP4_URL_PATTERN = Pattern.compile(
            "https?://[^\"'\\s<>\\\\]+?\\.(?:mp4|webm|m4a|mp3)(?:\\?[^\"'\\s<>\\\\]*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern FB_HD_PATTERN = Pattern.compile("\"playable_url_quality_hd\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern FB_SD_PATTERN = Pattern.compile("\"playable_url\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern OG_VIDEO_PATTERN = Pattern.compile("<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);

    private MediaExtractorHelper() {}

    public static String extractYouTubeId(String rawUrl) {
        if (rawUrl == null) return "";
        Matcher m = YT_ID_PATTERN.matcher(rawUrl);
        return m.find() ? m.group(1) : "";
    }

    public static boolean isLikelyMediaUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String low = url.toLowerCase(Locale.US);
        if (low.contains("doubleclick") || low.contains("pagead")) return false;
        return low.contains(".mp4") || low.contains(".webm") || low.contains(".m4a") || low.contains(".mp3")
                || low.contains(".m3u8") || low.contains("videoplayback")
                || (low.contains("fbcdn.net") && (low.contains("/v/") || low.contains("video")))
                || (low.contains("cdninstagram.com") && low.contains(".mp4"))
                || (low.contains("tiktokcdn") && (low.contains("video") || low.contains("play")))
                || (low.contains("video.twimg.com") && low.contains(".mp4"));
    }

    /** Extracts downloadable video & audio options for any URL (YouTube, Social Reels, or direct/sniffed media). */
    public static JSONObject extractMediaOptions(String pageUrl, String pageTitle, List<String> sniffedUrls) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        Set<String> seen = new HashSet<>();
        String title = (pageTitle != null && !pageTitle.trim().isEmpty()) ? pageTitle.trim() : "3araby_video";

        try {
            String ytId = extractYouTubeId(pageUrl);
            if (!ytId.isEmpty()) {
                JSONObject yt = queryYouTubeInnerTube(ytId);
                if (yt != null) {
                    String ytTitle = yt.optString("title", title);
                    if (!ytTitle.isEmpty()) title = ytTitle;
                    JSONArray formats = yt.optJSONArray("formats");
                    if (formats != null) {
                        for (int i = 0; i < formats.length(); i++) {
                            JSONObject f = formats.optJSONObject(i);
                            if (f != null && seen.add(f.optString("url"))) items.put(f);
                        }
                    }
                }
            } else if (pageUrl != null && (pageUrl.startsWith("http://") || pageUrl.startsWith("https://"))) {
                // Direct video file URL?
                if (isLikelyMediaUrl(pageUrl) && !pageUrl.contains("facebook.com/") && !pageUrl.contains("instagram.com/")) {
                    addFormat(items, seen, "فيديو مباشر (أصلي)", 720, pageUrl, "", "video/mp4", -1L, false);
                } else {
                    extractSocialPageHtml(pageUrl, items, seen);
                }
            }

            // Always include any live streams sniffed directly inside 3araby Browser Pro!
            if (sniffedUrls != null) {
                int idx = 1;
                for (String u : sniffedUrls) {
                    if (u == null || u.isEmpty() || !seen.add(u)) continue;
                    String low = u.toLowerCase(Locale.US);
                    boolean isAudio = low.contains(".m4a") || low.contains(".mp3") || low.contains("mime=audio");
                    String label = isAudio ? ("صوت مباشر #" + idx) : ("فيديو ملتقط #" + idx + (low.contains("hd") ? " (HD)" : ""));
                    String mime = isAudio ? "audio/mp4" : "video/mp4";
                    addFormat(items, seen, label, isAudio ? 0 : 480, u, "", mime, -1L, isAudio);
                    idx++;
                }
            }

            out.put("ok", true);
            out.put("title", title);
            out.put("pageUrl", pageUrl != null ? pageUrl : "");
            out.put("items", items);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getMessage());
                out.put("title", title);
                out.put("items", items);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static JSONObject queryYouTubeInnerTube(String videoId) {
        String[][] clients = new String[][] {
            { "ANDROID", "19.44.38", "com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip" },
            { "IOS",     "19.45.4",  "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1 like Mac OS X;)" }
        };
        for (String[] c : clients) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("User-Agent", c[2]);

                JSONObject body = new JSONObject();
                body.put("videoId", videoId);
                JSONObject ctx = new JSONObject();
                JSONObject cli = new JSONObject();
                cli.put("clientName", c[0]);
                cli.put("clientVersion", c[1]);
                cli.put("hl", "ar");
                cli.put("gl", "EG");
                ctx.put("client", cli);
                body.put("context", ctx);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (conn.getResponseCode() != 200) continue;
                String resp = readAll(conn.getInputStream(), 2_000_000);
                JSONObject root = new JSONObject(resp);
                JSONObject sd = root.optJSONObject("streamingData");
                if (sd == null) continue;

                String title = root.optJSONObject("videoDetails") != null
                        ? root.optJSONObject("videoDetails").optString("title", "YouTube_" + videoId)
                        : ("YouTube_" + videoId);

                List<JSONObject> list = new ArrayList<>();
                String bestAudioUrl = "";
                long bestAudioBitrate = 0L;

                JSONArray adaptive = sd.optJSONArray("adaptiveFormats");
                if (adaptive != null) {
                    for (int i = 0; i < adaptive.length(); i++) {
                        JSONObject f = adaptive.optJSONObject(i);
                        if (f == null) continue;
                        String u = f.optString("url", "");
                        String mime = f.optString("mimeType", "");
                        if (u.isEmpty()) continue;
                        if (mime.startsWith("audio/mp4")) {
                            long br = f.optLong("bitrate", 0L);
                            if (br > bestAudioBitrate) {
                                bestAudioBitrate = br;
                                bestAudioUrl = u;
                            }
                        }
                    }
                }

                // 1) Progressive formats (video + audio together: 360p / 720p)
                JSONArray prog = sd.optJSONArray("formats");
                if (prog != null) {
                    for (int i = 0; i < prog.length(); i++) {
                        JSONObject f = prog.optJSONObject(i);
                        if (f == null) continue;
                        String u = f.optString("url", "");
                        if (u.isEmpty()) continue;
                        int h = f.optInt("height", 360);
                        String qLbl = f.optString("qualityLabel", h + "p");
                        long size = parseLongSafe(f.optString("contentLength", "-1"));
                        list.add(makeItem("🎬 " + qLbl + " MP4 (جاهز)", h, u, "", "video/mp4", size, false));
                    }
                }

                // 2) Adaptive video formats (4K 2160p, 2K 1440p, 1080p, 720p, 480p, 240p, 144p/180p — paired with audio!)
                Set<Integer> seenHeights = new HashSet<>();
                if (adaptive != null) {
                    for (int i = 0; i < adaptive.length(); i++) {
                        JSONObject f = adaptive.optJSONObject(i);
                        if (f == null) continue;
                        String u = f.optString("url", "");
                        String mime = f.optString("mimeType", "");
                        if (u.isEmpty() || !mime.startsWith("video/mp4")) continue;
                        int h = f.optInt("height", 0);
                        if (h <= 0 || !seenHeights.add(h)) continue;
                        String qLbl = h >= 2160 ? "4K (2160p)" : (h >= 1440 ? "2K (1440p)" : (h <= 180 ? "180p/144p (توفير)" : (h + "p")));
                        long size = parseLongSafe(f.optString("contentLength", "-1"));
                        list.add(makeItem("🎬 " + qLbl + " MP4" + (!bestAudioUrl.isEmpty() ? " + صوت" : ""),
                                h, u, bestAudioUrl, "video/mp4", size, false));
                    }
                }

                // 3) Audio-Only M4A option (Snaptube Music mode!)
                if (!bestAudioUrl.isEmpty()) {
                    list.add(makeItem("🎵 صوت فقط M4A (عالي الجودة)", 0, bestAudioUrl, "", "audio/mp4", -1L, true));
                }

                if (!list.isEmpty()) {
                    Collections.sort(list, Comparator.comparingInt((JSONObject a) -> a.optInt("height", 0)).reversed());
                    JSONArray arr = new JSONArray();
                    for (JSONObject o : list) arr.put(o);
                    JSONObject res = new JSONObject();
                    res.put("title", title);
                    res.put("formats", arr);
                    return res;
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private static void extractSocialPageHtml(String pageUrl, JSONArray items, Set<String> seen) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(pageUrl).openConnection();
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(9000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36");
            String html = readAll(conn.getInputStream(), 1_200_000);

            Matcher mHd = FB_HD_PATTERN.matcher(html);
            if (mHd.find()) addFormat(items, seen, "🎬 فيديو HD (720p/1080p)", 1080, unescapeJsonUrl(mHd.group(1)), "", "video/mp4", -1L, false);

            Matcher mSd = FB_SD_PATTERN.matcher(html);
            if (mSd.find()) addFormat(items, seen, "🎬 فيديو SD (360p/480p توفير)", 360, unescapeJsonUrl(mSd.group(1)), "", "video/mp4", -1L, false);

            Matcher mOg = OG_VIDEO_PATTERN.matcher(html);
            while (mOg.find()) {
                String u = mOg.group(1).replace("&amp;", "&");
                addFormat(items, seen, "🎬 فيديو مباشر (OG)", 720, u, "", "video/mp4", -1L, false);
            }

            Matcher mMp4 = MP4_URL_PATTERN.matcher(html);
            int count = 0;
            while (mMp4.find() && count < 6) {
                String u = unescapeJsonUrl(mMp4.group());
                if (u.contains("doubleclick") || u.contains("ads")) continue;
                boolean isAud = u.toLowerCase(Locale.US).contains(".m4a") || u.toLowerCase(Locale.US).contains(".mp3");
                addFormat(items, seen, isAud ? "🎵 صوت مباشر" : ("🎬 فيديو MP4 #" + (count + 1)), isAud ? 0 : 480, u, "", isAud ? "audio/mp4" : "video/mp4", -1L, isAud);
                count++;
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private static void addFormat(JSONArray items, Set<String> seen, String label, int height, String url, String audioUrl, String mime, long size, boolean isAudio) {
        if (url == null || url.isEmpty() || !seen.add(url)) return;
        items.put(makeItem(label, height, url, audioUrl, mime, size, isAudio));
    }

    private static JSONObject makeItem(String label, int height, String url, String audioUrl, String mime, long size, boolean isAudio) {
        JSONObject j = new JSONObject();
        try {
            j.put("label", label);
            j.put("height", height);
            j.put("url", url);
            j.put("audioUrl", audioUrl != null ? audioUrl : "");
            j.put("mime", mime);
            j.put("size", size);
            j.put("isAudio", isAudio);
        } catch (Exception ignored) {}
        return j;
    }

    private static String unescapeJsonUrl(String s) {
        return s.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&");
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return -1L; }
    }

    private static String readAll(InputStream is, int maxBytes) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = is.read(buf)) > 0 && baos.size() < maxBytes) {
            baos.write(buf, 0, r);
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }
}
