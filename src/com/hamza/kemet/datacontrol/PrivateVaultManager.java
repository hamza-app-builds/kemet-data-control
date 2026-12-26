package com.hamza.kemet.datacontrol;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 3araby Browser Pro — Private Hidden Vault (المجلد الآمن المخفي).
 *  - Stored inside app-private directory with `.nomedia` + opaque `.avlt` filenames so NO photo/video ever appears in Gallery/Studio!
 *  - Protected by SHA-256 PIN lock.
 *  - NEVER deleted by Smart Trace Eraser on Exit!
 *  - Supports exporting any chosen file to Public Downloads/Gallery on demand.
 */
public final class PrivateVaultManager {
    private static volatile PrivateVaultManager instance;
    private final Context ctx;
    private final File vaultDir;
    private final File indexFile;

    private PrivateVaultManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.vaultDir = new File(this.ctx.getFilesDir(), "araby_private_vault");
        this.indexFile = new File(vaultDir, "vault_index.json");
        ensureReady();
    }

    public static PrivateVaultManager get(Context ctx) {
        if (instance == null) {
            synchronized (PrivateVaultManager.class) {
                if (instance == null) instance = new PrivateVaultManager(ctx);
            }
        }
        return instance;
    }

    private void ensureReady() {
        try {
            if (!vaultDir.exists()) vaultDir.mkdirs();
            File nm = new File(vaultDir, ".nomedia");
            if (!nm.exists()) nm.createNewFile();
        } catch (Exception ignored) {}
    }

    public File createTempVaultTarget(String id) {
        ensureReady();
        return new File(vaultDir, id + ".avlt");
    }

    public synchronized JSONObject registerVaultFile(String id, File vaultFile, String displayName, String mimeType) {
        ensureReady();
        JSONObject item = new JSONObject();
        try {
            String safeId = (id != null && !id.isEmpty()) ? id : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            File target = new File(vaultDir, safeId + ".avlt");
            if (!vaultFile.equals(target)) {
                if (!vaultFile.renameTo(target)) {
                    copyFile(vaultFile, target);
                    vaultFile.delete();
                }
            }
            item.put("id", safeId);
            item.put("name", displayName != null && !displayName.isEmpty() ? displayName : ("file_" + safeId));
            item.put("mime", mimeType != null && !mimeType.isEmpty() ? mimeType : guessMime(displayName));
            item.put("size", target.length());
            item.put("createdAt", System.currentTimeMillis());

            JSONArray arr = readIndex();
            JSONArray next = new JSONArray();
            next.put(item);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !safeId.equals(o.optString("id"))) next.put(o);
            }
            writeIndex(next);
        } catch (Exception ignored) {}
        return item;
    }

    public synchronized String listVaultItemsJson() {
        JSONArray arr = readIndex();
        JSONArray clean = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            File f = new File(vaultDir, o.optString("id") + ".avlt");
            if (f.exists()) {
                try { o.put("size", f.length()); } catch (Exception ignored) {}
                clean.put(o);
            }
        }
        return clean.toString();
    }

    public File getVaultFile(String id) {
        if (id == null || id.contains("/") || id.contains("..")) return null;
        File f = new File(vaultDir, id + ".avlt");
        return f.exists() ? f : null;
    }

    public synchronized JSONObject getVaultMeta(String id) {
        JSONArray arr = readIndex();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) return o;
        }
        return null;
    }

    public synchronized boolean deleteVaultItem(String id) {
        File f = getVaultFile(id);
        if (f != null) f.delete();
        JSONArray arr = readIndex();
        JSONArray next = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) { removed = true; continue; }
            if (o != null) next.put(o);
        }
        writeIndex(next);
        return removed;
    }

    /** Exports a selected Vault file back to public Downloads so it becomes visible in Gallery if user wants. */
    public synchronized String exportToPublicDownloads(String id) {
        File src = getVaultFile(id);
        JSONObject meta = getVaultMeta(id);
        if (src == null || meta == null) return "";
        String name = meta.optString("name", "export_" + id);
        String mime = meta.optString("mime", guessMime(name));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/3arabyExports");
                Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (FileInputStream fis = new FileInputStream(src);
                         OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = fis.read(buf)) > 0) os.write(buf, 0, r);
                    }
                    return "Downloads/3arabyExports/" + name;
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "3arabyExports");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, name);
                copyFile(src, out);
                return out.getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private JSONArray readIndex() {
        if (!indexFile.exists()) return new JSONArray();
        try (FileInputStream fis = new FileInputStream(indexFile)) {
            byte[] b = new byte[(int) Math.min(2_000_000L, indexFile.length())];
            int n = fis.read(b);
            if (n > 0) return new JSONArray(new String(b, 0, n, StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
        return new JSONArray();
    }

    private void writeIndex(JSONArray arr) {
        try (FileOutputStream fos = new FileOutputStream(indexFile)) {
            fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public static String guessMime(String name) {
        if (name == null) return "application/octet-stream";
        String low = name.toLowerCase();
        if (low.endsWith(".mp4") || low.endsWith(".m4v")) return "video/mp4";
        if (low.endsWith(".webm")) return "video/webm";
        if (low.endsWith(".mkv")) return "video/x-matroska";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".m4a")) return "audio/mp4";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".pdf")) return "application/pdf";
        if (low.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        }
    }
}
