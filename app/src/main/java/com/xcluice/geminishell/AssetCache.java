package com.xcluice.geminishell;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * Local disk cache for immutable static assets from www.gstatic.com and fonts.gstatic.com.
 * - Cache HIT: served from local storage in <1ms with zero network round-trips.
 * - Cache MISS: returns null so Chromium fetches natively at full HTTP/3 + Brotli speed,
 *   then queues the URL to be saved on a low-priority background thread after page load.
 */
final class AssetCache {

    private static final long MAX_CACHE_BYTES = 50L * 1024 * 1024; // 50 MB cap
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;     // 8 MB per asset
    private static final long TOUCH_INTERVAL_MS = 3600_000L;

    private final File dir;
    private final String userAgent;
    private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private volatile boolean backgroundAllowed;

    AssetCache(Context ctx, String userAgent) {
        this.dir = new File(ctx.getCacheDir(), "webassets");
        this.dir.mkdirs();
        this.userAgent = userAgent;
    }

    void allowBackgroundCaching() {
        backgroundAllowed = true;
        scheduleDrain();
    }

    WebResourceResponse tryServe(WebResourceRequest req) {
        if (!"GET".equals(req.getMethod())) return null;
        Uri u = req.getUrl();
        String host = u.getHost();
        if (!isCacheableHost(host)) return null;
        String path = u.getPath();
        if (!isCacheablePath(path)) return null;

        String urlStr = u.toString();
        String key = sha256(urlStr);
        if (key == null) return null;

        File file = new File(dir, key);
        if (file.isFile() && file.length() > 4) {
            try {
                BufferedInputStream bis = new BufferedInputStream(new FileInputStream(file), 16384);
                String mime = readHeaderLine(bis);
                if (mime == null || mime.isEmpty()) {
                    bis.close();
                    file.delete();
                    return null;
                }
                long now = System.currentTimeMillis();
                if (now - file.lastModified() > TOUCH_INTERVAL_MS) {
                    file.setLastModified(now);
                }
                Map<String, String> headers = new HashMap<>(4);
                Map<String, String> reqHeaders = req.getRequestHeaders();
                String origin = reqHeaders != null ? reqHeaders.get("Origin") : null;
                if (origin == null && reqHeaders != null) origin = reqHeaders.get("origin");
                if (origin != null && !origin.isEmpty()) {
                    headers.put("Access-Control-Allow-Origin", origin);
                    headers.put("Access-Control-Allow-Credentials", "true");
                    headers.put("Vary", "Origin");
                } else {
                    headers.put("Access-Control-Allow-Origin", "*");
                }
                headers.put("Cache-Control", "public, max-age=31536000, immutable");
                String encoding = isTextMime(mime) ? "utf-8" : null;
                return new WebResourceResponse(mime, encoding, 200, "OK", headers, bis);
            } catch (Throwable ignored) {
                return null;
            }
        }

        // Cache miss: let Chromium fetch natively, queue for background save after load
        if (seen.add(urlStr)) {
            queue.offer(urlStr);
            if (backgroundAllowed) scheduleDrain();
        }
        return null;
    }

    private void scheduleDrain() {
        if (queue.isEmpty() || !draining.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                String urlStr;
                while ((urlStr = queue.poll()) != null) {
                    downloadToCache(urlStr);
                }
            } finally {
                draining.set(false);
                if (!queue.isEmpty() && backgroundAllowed) scheduleDrain();
            }
        }, "asset-cache");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    private void downloadToCache(String urlStr) {
        String key = sha256(urlStr);
        if (key == null) return;
        File dst = new File(dir, key);
        if (dst.isFile() && dst.length() > 4) return;

        HttpURLConnection conn = null;
        File tmp = new File(dir, key + ".tmp");
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", userAgent);
            conn.setRequestProperty("Accept-Encoding", "gzip");
            if (conn.getResponseCode() != 200) return;

            String ct = conn.getContentType();
            String mime = cleanMime(ct, urlStr);
            InputStream raw = conn.getInputStream();
            InputStream in = "gzip".equalsIgnoreCase(conn.getContentEncoding())
                ? new GZIPInputStream(raw) : raw;

            try (InputStream src = in; FileOutputStream out = new FileOutputStream(tmp)) {
                out.write((mime + "\n").getBytes(StandardCharsets.UTF_8));
                byte[] buf = new byte[16384];
                int n, total = 0;
                while ((n = src.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_FILE_BYTES) {
                        tmp.delete();
                        return;
                    }
                    out.write(buf, 0, n);
                }
                if (total == 0) {
                    tmp.delete();
                    return;
                }
            }
            if (!tmp.renameTo(dst)) tmp.delete();
        } catch (Throwable ignored) {
            tmp.delete();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    void prune() {
        Thread t = new Thread(() -> {
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) return;
            long total = 0;
            for (File f : files) {
                if (f.getName().endsWith(".tmp")) {
                    f.delete();
                } else {
                    total += f.length();
                }
            }
            if (total <= MAX_CACHE_BYTES) return;
            Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            long target = (MAX_CACHE_BYTES * 3) / 4;
            for (File f : files) {
                if (total <= target) break;
                if (f.isFile()) {
                    long len = f.length();
                    if (f.delete()) total -= len;
                }
            }
        }, "asset-prune");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    private static boolean isCacheableHost(String host) {
        return "www.gstatic.com".equals(host) || "fonts.gstatic.com".equals(host);
    }

    private static boolean isCacheablePath(String path) {
        if (path == null || path.isEmpty()) return false;
        if (path.startsWith("/_/mss/") || path.startsWith("/_/boq")) return true;
        return path.endsWith(".js") || path.endsWith(".css")
            || path.endsWith(".woff2") || path.endsWith(".woff")
            || path.endsWith(".svg") || path.endsWith(".png") || path.endsWith(".webp");
    }

    private static String readHeaderLine(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return bos.toString("UTF-8");
            if (bos.size() > 128) return null;
            bos.write(b);
        }
        return null;
    }

    private static String cleanMime(String ct, String url) {
        if (ct != null && !ct.isEmpty()) {
            int semi = ct.indexOf(';');
            String m = (semi > 0 ? ct.substring(0, semi) : ct).trim();
            if (!m.isEmpty()) return m;
        }
        if (url.endsWith(".js")) return "application/javascript";
        if (url.endsWith(".css")) return "text/css";
        if (url.endsWith(".woff2")) return "font/woff2";
        if (url.endsWith(".woff")) return "font/woff";
        if (url.endsWith(".svg")) return "image/svg+xml";
        if (url.endsWith(".png")) return "image/png";
        if (url.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    private static boolean isTextMime(String mime) {
        return mime.startsWith("text/")
            || mime.contains("javascript")
            || mime.contains("json")
            || mime.contains("svg");
    }

    private static String sha256(String s) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[dig.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < dig.length; i++) {
                int v = dig[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (Throwable t) {
            return null;
        }
    }
}
