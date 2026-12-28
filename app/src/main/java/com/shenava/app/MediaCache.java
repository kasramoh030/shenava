package com.shenava.app;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * On-disk media cache for the native app: artwork images and streamed
 * episode audio are downloaded once and then served from cacheDir, so
 * replaying costs no extra data. Explicit offline downloads live in
 * IndexedDB and are NOT managed here. All failures degrade gracefully
 * (return null -> the WebView loads the resource itself).
 */
final class MediaCache {

    private MediaCache() {}

    private static final Set<String> IMAGE_EXTS = new HashSet<>(Arrays.asList(
        "jpg", "jpeg", "png", "webp", "gif", "svg", "ico", "avif"));
    private static final Set<String> AUDIO_EXTS = new HashSet<>(Arrays.asList(
        "mp3", "m4a", "ogg", "oga", "aac", "wav", "opus", "flac"));
    private static final long MAX_IMAGE_BYTES = 25L * 1024 * 1024;
    private static final String UA_FALLBACK =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36";

    private static File imagesDir(Context ctx) {
        File d = new File(ctx.getCacheDir(), "media-images");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File audioDir(Context ctx) {
        File d = new File(ctx.getCacheDir(), "media-audio");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static String extOf(String url) {
        try {
            String path = new URL(url).getPath();
            int slash = path.lastIndexOf('/');
            int dot = path.lastIndexOf('.');
            if (dot > slash && dot >= 0 && dot < path.length() - 1) {
                String ext = path.substring(dot + 1).toLowerCase(Locale.US);
                if (ext.matches("[a-z0-9]{1,5}")) return ext;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static String mimeForExt(String ext) {
        switch (ext == null ? "" : ext) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "svg": return "image/svg+xml";
            case "ico": return "image/x-icon";
            case "avif": return "image/avif";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "ogg": case "oga": return "audio/ogg";
            case "aac": return "audio/aac";
            case "wav": return "audio/wav";
            case "opus": return "audio/opus";
            case "flac": return "audio/flac";
            default: return "application/octet-stream";
        }
    }

    private static String mimeFromContentType(String ct, String ext) {
        if (ct != null) {
            int semi = ct.indexOf(';');
            String m = (semi >= 0 ? ct.substring(0, semi) : ct).trim();
            if (!m.isEmpty()) return m;
        }
        return mimeForExt(ext);
    }

    private static String headerOf(WebResourceRequest req, String name) {
        Map<String, String> h = req.getRequestHeaders();
        return headerFromMap(h, name);
    }

    private static String headerFromMap(Map<String, String> h, String name) {
        if (h == null) return null;
        String v = h.get(name);
        if (v != null) return v;
        for (Map.Entry<String, String> e : h.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    static boolean isImageRequest(WebResourceRequest req, Uri uri) {
        String accept = headerOf(req, "Accept");
        if (accept != null && accept.toLowerCase(Locale.US).contains("image/")) return true;
        return IMAGE_EXTS.contains(extOf(uri.toString()));
    }

    static boolean isAudioRequest(WebResourceRequest req, Uri uri) {
        String accept = headerOf(req, "Accept");
        if (accept != null && accept.toLowerCase(Locale.US).contains("audio/")) return true;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.US);
        if (path.contains("/mediaselector/")) return true; // BBC enclosure URLs have no extension
        return AUDIO_EXTS.contains(extOf(uri.toString()));
    }

    /* ------------------------------ images ------------------------------ */

    static WebResourceResponse serveImage(Context ctx, WebResourceRequest req, String ua) {
        String url = req.getUrl().toString();
        String ext = extOf(url);
        if (ext.isEmpty()) ext = "img";
        File dir = imagesDir(ctx);
        File dest = new File(dir, sha256(url) + "." + ext);
        try {
            if (dest.isFile() && dest.length() > 0) {
                return new WebResourceResponse(mimeForExt(ext), "svg".equals(ext) ? "UTF-8" : null,
                    200, "OK", new HashMap<String, String>(), new FileInputStream(dest));
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", (ua == null || ua.isEmpty()) ? UA_FALLBACK : ua);
            String accept = headerOf(req, "Accept");
            if (accept != null) conn.setRequestProperty("Accept", accept);
            int status = conn.getResponseCode();
            if (status != 200) { conn.disconnect(); return null; }
            long len = conn.getContentLengthLong();
            if (len > MAX_IMAGE_BYTES) { conn.disconnect(); return null; }
            String mime = mimeFromContentType(conn.getContentType(), ext);
            File tmp = new File(dir, dest.getName() + ".tmp" + System.nanoTime());
            InputStream in = conn.getInputStream();
            OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp));
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                total += n;
                if (total > MAX_IMAGE_BYTES) break;
            }
            out.flush(); out.close(); in.close();
            conn.disconnect();
            if (total > MAX_IMAGE_BYTES) { tmp.delete(); return null; }
            if (dest.exists()) dest.delete();
            File serve = tmp.renameTo(dest) ? dest : tmp;
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "public, max-age=86400");
            return new WebResourceResponse(mime, "svg".equals(ext) ? "UTF-8" : null,
                200, "OK", h, new FileInputStream(serve));
        } catch (Exception e) {
            return null;
        }
    }

    /* ------------------------------ audio ------------------------------ */

    private static final class Range {
        long start = 0, end = Long.MAX_VALUE;
        boolean suffix = false, valid = true;
    }

    private static Range parseRange(String header, long total) {
        if (header == null) return null;
        Range r = new Range();
        String v = header.trim();
        if (!v.toLowerCase(Locale.US).startsWith("bytes=")) { r.valid = false; return r; }
        String spec = v.substring(6).split(",")[0].trim();
        try {
            if (spec.startsWith("-")) {
                r.suffix = true;
                long suffixLen = Long.parseLong(spec.substring(1).trim());
                if (total > 0) {
                    r.start = Math.max(0, total - suffixLen);
                    r.end = total - 1;
                } else {
                    r.start = 0;
                }
                return r;
            }
            int dash = spec.indexOf('-');
            if (dash < 0) { r.valid = false; return r; }
            r.start = Long.parseLong(spec.substring(0, dash).trim());
            String endPart = spec.substring(dash + 1).trim();
            if (endPart.isEmpty()) {
                r.end = total > 0 ? total - 1 : Long.MAX_VALUE;
            } else {
                r.end = Long.parseLong(endPart);
            }
            return r;
        } catch (Exception e) {
            r.valid = false;
            return r;
        }
    }

    private static long rangeStart(String header) {
        if (header == null) return 0;
        String v = header.trim();
        if (!v.toLowerCase(Locale.US).startsWith("bytes=")) return -2;
        String spec = v.substring(6).split(",")[0].trim();
        if (spec.startsWith("-")) return -1; // suffix range
        int dash = spec.indexOf('-');
        if (dash < 0) return -2;
        try { return Long.parseLong(spec.substring(0, dash).trim()); }
        catch (Exception e) { return -2; }
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private long remaining;
        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.remaining = limit;
        }
        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = super.read();
            if (b >= 0) remaining--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = super.read(b, off, (int) Math.min((long) len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }
    }

    /** Writes through to a temp file; on complete EOF the file becomes the cache entry. */
    private static final class TeeInputStream extends FilterInputStream {
        private final OutputStream out;
        private final File tmp, dest;
        private final long expected;
        private long written = 0;
        private boolean completed = false, failed = false;

        TeeInputStream(InputStream in, File tmp, File dest, long expected) throws IOException {
            super(in);
            this.tmp = tmp;
            this.dest = dest;
            this.expected = expected;
            this.out = new BufferedOutputStream(new FileOutputStream(tmp));
        }

        private synchronized void finish(boolean eof) {
            if (completed) return;
            completed = true;
            try { out.flush(); out.close(); } catch (Exception ignored) {}
            boolean ok = eof && !failed && (expected <= 0 || written == expected);
            try {
                if (ok) {
                    if (dest.exists()) tmp.delete();
                    else tmp.renameTo(dest);
                } else {
                    tmp.delete();
                }
            } catch (Exception ignored) {}
        }

        @Override public synchronized int read() throws IOException {
            try {
                int b = super.read();
                if (b == -1) { finish(true); return -1; }
                out.write(b);
                written++;
                return b;
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override public synchronized int read(byte[] b, int off, int len) throws IOException {
            try {
                int n = super.read(b, off, len);
                if (n == -1) { finish(true); return -1; }
                if (n > 0) { out.write(b, off, n); written += n; }
                return n;
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override public synchronized void close() throws IOException {
            finish(false);
            super.close();
        }
    }

    private static String reasonFor(int s) {
        switch (s) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "OK";
        }
    }

    private static WebResourceResponse serveFileRange(File f, String rangeHeader, String mime) {
        try {
            long total = f.length();
            Map<String, String> h = new HashMap<>();
            h.put("Accept-Ranges", "bytes");
            h.put("Cache-Control", "public, max-age=86400");
            Range r = parseRange(rangeHeader, total);
            if (r == null || !r.valid) {
                h.put("Content-Length", String.valueOf(total));
                return new WebResourceResponse(mime, null, 200, "OK", h, new FileInputStream(f));
            }
            if (r.start >= total) {
                h.put("Content-Range", "bytes */" + total);
                return new WebResourceResponse(mime, null, 416, "Range Not Satisfiable", h,
                    new java.io.ByteArrayInputStream(new byte[0]));
            }
            long end = Math.min(r.end, total - 1);
            long len = end - r.start + 1;
            h.put("Content-Range", "bytes " + r.start + "-" + end + "/" + total);
            h.put("Content-Length", String.valueOf(len));
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            raf.seek(r.start);
            InputStream in = new LimitedInputStream(new FileInputStream(raf.getFD()), len);
            return new WebResourceResponse(mime, null, 206, "Partial Content", h, in);
        } catch (Exception e) {
            return null;
        }
    }

    static WebResourceResponse serveAudio(Context ctx, String url, Map<String, String> reqHeaders, String ua) {
        if (url == null || url.isEmpty()) return null;
        String ext = extOf(url);
        if (ext.isEmpty()) ext = "mp3";
        File dir = audioDir(ctx);
        File dest = new File(dir, sha256(url) + "." + ext);
        String rangeHeader = headerFromMap(reqHeaders, "Range");
        try {
            if (dest.isFile() && dest.length() > 0) {
                return serveFileRange(dest, rangeHeader, mimeForExt(ext));
            }
            long start = rangeStart(rangeHeader);
            boolean fullEligible = (rangeHeader == null) || start == 0;
            if (!fullEligible) return null; // let the WebView fetch partials itself

            URL current = new URL(url);
            HttpURLConnection conn = null;
            int status = -1;
            for (int red = 0; red <= 10; red++) {
                conn = (HttpURLConnection) current.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(180000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", (ua == null || ua.isEmpty()) ? UA_FALLBACK : ua);
                conn.setRequestProperty("Accept", "audio/*, */*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (rangeHeader != null) conn.setRequestProperty("Range", rangeHeader);
                status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || red == 10) return null;
                    current = new URL(current, loc);
                    continue;
                }
                break;
            }
            if (conn == null || (status != 200 && status != 206)) {
                if (conn != null) conn.disconnect();
                return null;
            }
            String mime = mimeFromContentType(conn.getContentType(), ext);
            long expected = conn.getContentLengthLong();
            Map<String, String> h = new HashMap<>();
            for (String hn : new String[]{"Content-Length", "Content-Range", "Accept-Ranges",
                    "Cache-Control", "ETag", "Last-Modified"}) {
                String v = conn.getHeaderField(hn);
                if (v != null) h.put(hn, v);
            }
            InputStream body = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (body == null) body = new java.io.ByteArrayInputStream(new byte[0]);
            InputStream stream = body;
            if (status == 200) {
                File tmp = new File(dir, dest.getName() + ".tmp" + System.nanoTime());
                stream = new TeeInputStream(body, tmp, dest, expected);
            }
            return new WebResourceResponse(mime, null, status, reasonFor(status), h, stream);
        } catch (Exception e) {
            return null;
        }
    }

    /* ------------------------------ sizes / clear ------------------------------ */

    private static long[] dirStats(File dir) {
        long bytes = 0, count = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && !f.getName().contains(".tmp")) {
                    bytes += f.length();
                    count++;
                }
            }
        }
        return new long[]{bytes, count};
    }

    static String sizesJson(Context ctx) {
        long[] im = dirStats(imagesDir(ctx));
        long[] au = dirStats(audioDir(ctx));
        return "{\"images\":" + im[0] + ",\"audio\":" + au[0]
            + ",\"imagesCount\":" + im[1] + ",\"audioCount\":" + au[1] + "}";
    }

    static boolean clear(Context ctx, String kind) {
        boolean ok = true;
        if ("images".equals(kind) || "all".equals(kind)) ok &= deleteFiles(imagesDir(ctx));
        if ("audio".equals(kind) || "all".equals(kind)) ok &= deleteFiles(audioDir(ctx));
        return ok;
    }

    private static boolean deleteFiles(File dir) {
        boolean ok = true;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && !f.delete()) ok = false;
            }
        }
        return ok;
    }
}
