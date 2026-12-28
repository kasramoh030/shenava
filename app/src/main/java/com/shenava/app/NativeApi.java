package com.shenava.app;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * On-device replacement for server.js: implements the same /api/* JSON
 * contracts by calling the same public upstreams directly (Apple iTunes,
 * gPodder, Archive.org, LibriVox, Wikimedia Commons, Shenoto, Castbox,
 * Tatoeba, dictionaries and raw RSS feeds). No hosting required.
 * Only /api/transcribe* still goes to the optional remote server
 * (MainActivity keeps that fallback), because Whisper cannot run
 * inside a WebView.
 */
final class NativeApi {

    private NativeApi() {}

    private static final int CACHE_TTL_MS = 10 * 60 * 1000;
    private static final String UA_DEFAULT = "NavaPodcastPlayer/1.0";
    private static final String UA_BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";
    private static final String WC_UA = "NavaPodcast/1.0 (https://nava-podcast.example.org; contact: team@nava-podcast.example.org)";
    private static final String SHENOTO_SITE = "https://shenoto.com";
    private static final String SHENOTO_API = SHENOTO_SITE + "/service/api/mss";

    private static final class ApiEx extends Exception {
        final int status;
        ApiEx(int status, String msg) { super(msg); this.status = status; }
    }

    private static final class FetchRes {
        int status; String text = ""; String contentType = "";
    }

    private static final class ApiResult {
        int status = 200; String mime = "application/json";
        byte[] body; InputStream stream; Map<String, String> headers;
        boolean cacheable = true;
    }

    private static final class CacheEntry {
        long t; byte[] body; String mime; int status;
    }

    private static final ConcurrentHashMap<String, CacheEntry> CACHE = new ConcurrentHashMap<>();

    /* ============================ dispatch ============================ */

    static WebResourceResponse handle(Uri uri, Map<String, String> reqHeaders, Context ctx) {
        String path = uri.getPath() == null ? "" : uri.getPath();
        try {
            if (path.equals("/api/audio")) {
                return toResponse(audio(uri, reqHeaders));
            }
            String cacheKey = uri.toString();
            CacheEntry hit = CACHE.get(cacheKey);
            if (hit != null && System.currentTimeMillis() - hit.t < CACHE_TTL_MS) {
                ApiResult r = new ApiResult();
                r.status = hit.status; r.mime = hit.mime; r.body = hit.body;
                return toResponse(r);
            }
            ApiResult r = route(uri, path, ctx);
            if (r == null) return null; // unknown route: remote fallback / 404
            if (r.cacheable && r.status == 200 && r.body != null) {
                CacheEntry e = new CacheEntry();
                e.t = System.currentTimeMillis(); e.body = r.body; e.mime = r.mime; e.status = r.status;
                CACHE.put(cacheKey, e);
            }
            return toResponse(r);
        } catch (ApiEx e) {
            return toResponse(errorResult(e.status, e.getMessage()));
        } catch (Exception e) {
            String m = e.getMessage() == null ? "upstream error" : e.getMessage();
            return toResponse(errorResult(502, "Upstream error: " + m));
        }
    }

    private static ApiResult route(Uri uri, String path, Context ctx) throws Exception {
        if (path.equals("/api/health")) {
            JSONObject o = new JSONObject();
            o.put("ok", true); o.put("ts", System.currentTimeMillis());
            return jsonResult(o);
        }
        if (path.equals("/api/genres")) return genresResult();
        if (path.equals("/api/search")) return searchResult(uri);
        if (path.equals("/api/top")) return topResult(uri);
        if (path.matches("/api/podcast/\\d+")) return podcastResult(path.substring("/api/podcast/".length()));
        if (path.equals("/api/fa-podcasts")) return faListResult(uri, ctx);
        if (path.startsWith("/api/fa-podcast/")) return faPodcastResult(path.substring("/api/fa-podcast/".length()), ctx);
        if (path.startsWith("/api/shenoto/")) return shenotoResult(uri, path.substring("/api/shenoto/".length()));
        if (path.startsWith("/api/gpodder/")) return gpodderResult(uri, path.substring("/api/gpodder/".length()));
        if (path.equals("/api/archive/search")) return archiveSearchResult(uri);
        if (path.startsWith("/api/archive/item/")) return archiveItemResult(path.substring("/api/archive/item/".length()));
        if (path.startsWith("/api/librivox/")) return librivoxResult(uri, path.substring("/api/librivox/".length()));
        if (path.startsWith("/api/commons/")) return commonsResult(uri, path.substring("/api/commons/".length()));
        if (path.equals("/api/castbox/search")) return castboxResult(uri);
        if (path.equals("/api/transcript")) return transcriptResult(uri);
        if (path.equals("/api/dict")) return dictResult(uri);
        if (path.equals("/api/translate")) return translateResult(uri);
        if (path.equals("/api/tatoeba")) return tatoebaResult(uri);
        if (path.startsWith("/api/feedpodcast/")) return feedPodcastResult(path.substring("/api/feedpodcast/".length()));
        return null;
    }

    private static WebResourceResponse toResponse(ApiResult r) {
        InputStream in = r.stream != null ? r.stream
            : new ByteArrayInputStream(r.body == null ? new byte[0] : r.body);
        String enc = (r.mime.startsWith("audio/") || r.mime.startsWith("video/") || r.mime.startsWith("image/")) ? null : "UTF-8";
        return new WebResourceResponse(r.mime, enc, r.status, reasonFor(r.status), r.headers, in);
    }

    private static String reasonFor(int s) {
        switch (s) {
            case 200: return "OK"; case 201: return "Created"; case 206: return "Partial Content";
            case 400: return "Bad Request"; case 404: return "Not Found"; case 405: return "Method Not Allowed";
            case 429: return "Too Many Requests"; case 500: return "Internal Server Error";
            case 502: return "Bad Gateway"; case 503: return "Service Unavailable"; case 504: return "Gateway Timeout";
            default: return "OK";
        }
    }

    private static ApiResult jsonResult(JSONObject o) {
        ApiResult r = new ApiResult();
        r.mime = "application/json";
        r.body = o.toString().getBytes(StandardCharsets.UTF_8);
        return r;
    }

    private static ApiResult errorResult(int status, String msg) {
        ApiResult r = new ApiResult();
        r.status = status; r.mime = "application/json"; r.cacheable = false;
        try {
            JSONObject o = new JSONObject();
            o.put("error", msg == null ? "error" : msg);
            r.body = o.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            r.body = ("{\"error\":\"" + (msg == null ? "error" : msg.replace("\"", "'")) + "\"}").getBytes(StandardCharsets.UTF_8);
        }
        return r;
    }

    /* ============================ http helpers ============================ */

    private static FetchRes fetchText(String url, int timeoutMs, int maxBytes, Map<String, String> headers) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) conn.setRequestProperty(h.getKey(), h.getValue());
        }
        if (conn.getRequestProperty("User-Agent") == null) conn.setRequestProperty("User-Agent", UA_DEFAULT);
        if (conn.getRequestProperty("Accept") == null) conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        FetchRes fr = new FetchRes();
        try {
            fr.status = conn.getResponseCode();
            fr.contentType = conn.getContentType() == null ? "" : conn.getContentType();
            InputStream in = fr.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0, n;
                while ((n = in.read(buf)) != -1) {
                    if (total + n > maxBytes) { bos.write(buf, 0, Math.max(0, maxBytes - total)); break; }
                    bos.write(buf, 0, n); total += n;
                }
                in.close();
                fr.text = new String(bos.toByteArray(), charsetOf(fr.contentType));
            }
            return fr;
        } finally {
            conn.disconnect();
        }
    }

    private static String charsetOf(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String p = part.trim().toLowerCase(Locale.US);
                if (p.startsWith("charset=")) {
                    String cs = p.substring("charset=".length()).trim().replace("\"", "");
                    if (!cs.isEmpty()) return cs;
                }
            }
        }
        return "UTF-8";
    }

    private static JSONObject fetchJsonObj(String url, int timeoutMs, int maxBytes, Map<String, String> headers) throws Exception {
        FetchRes fr = fetchText(url, timeoutMs, maxBytes, headers);
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Upstream error: HTTP " + fr.status);
        return new JSONObject(fr.text);
    }

    private static JSONArray fetchJsonArr(String url, int timeoutMs, int maxBytes, Map<String, String> headers) throws Exception {
        FetchRes fr = fetchText(url, timeoutMs, maxBytes, headers);
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Upstream error: HTTP " + fr.status);
        return new JSONArray(fr.text);
    }

    private static Map<String, String> hdr(String k, String v) {
        Map<String, String> m = new HashMap<>();
        m.put(k, v);
        return m;
    }

    private static Map<String, String> hdr2(String k1, String v1, String k2, String v2) {
        Map<String, String> m = hdr(k1, v1);
        m.put(k2, v2);
        return m;
    }

    /* ============================ json helpers ============================ */

    private static Object raw(JSONObject o, String k) {
        if (o == null || !o.has(k) || o.isNull(k)) return null;
        return o.opt(k);
    }

    private static String s(JSONObject o, String k) {
        Object v = raw(o, k);
        if (v == null) return "";
        if (v instanceof String) return (String) v;
        return String.valueOf(v);
    }

    private static String pick(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = s(o, k);
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static JSONObject obj(JSONObject o, String k) {
        Object v = raw(o, k);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    private static JSONArray arr(JSONObject o, String k) {
        Object v = raw(o, k);
        return v instanceof JSONArray ? (JSONArray) v : null;
    }

    private static long lng(JSONObject o, String k, long def) {
        Object v = raw(o, k);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong(((String) v).trim()); } catch (Exception ignored) {}
            try { return (long) Double.parseDouble(((String) v).trim()); } catch (Exception ignored) {}
        }
        return def;
    }

    private static int itg(JSONObject o, String k, int def) {
        long v = lng(o, k, def);
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v));
    }

    private static double dbl(JSONObject o, String k, double def) {
        Object v = raw(o, k);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble(((String) v).trim()); } catch (Exception ignored) {}
        }
        return def;
    }

    private static String enc(String v) {
        try { return URLEncoder.encode(v == null ? "" : v, "UTF-8").replace("+", "%20"); }
        catch (Exception e) { return v == null ? "" : v; }
    }

    private static String q(Uri uri, String name) {
        String v = uri.getQueryParameter(name);
        return v == null ? "" : v;
    }

    private static int qInt(Uri uri, String name, int def) {
        String v = uri.getQueryParameter(name);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return def; }
    }

    private static String strVal(Object v) {
        if (v == null) return "";
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.floor(d) && !Double.isInfinite(d)) return String.valueOf(((Number) v).longValue());
            return String.valueOf(v);
        }
        return String.valueOf(v);
    }

    private static String stripHtml(String html) { return RssParser.stripHtml(html); }

    private static String slugOf(String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.substring(0, 10);
        } catch (Exception e) {
            return String.valueOf(Math.abs(key.hashCode()));
        }
    }

    private static String b64UrlDecode(String v) throws Exception {
        String s = v.replaceAll("\\s", "");
        String padded = s;
        while (padded.length() % 4 != 0) padded += "=";
        try {
            return new String(Base64.decode(padded, Base64.URL_SAFE), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new String(Base64.decode(s, Base64.URL_SAFE), StandardCharsets.UTF_8);
        }
    }

    private static String b64UrlEncode(String v) {
        String s = Base64.encodeToString(v.getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP);
        while (s.endsWith("=")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /* ============================ iTunes (port) ============================ */

    private static JSONObject cleanPodcast(JSONObject r) throws Exception {
        JSONObject o = new JSONObject();
        long id = lng(r, "collectionId", 0);
        if (id == 0) id = lng(r, "trackId", 0);
        o.put("id", id);
        o.put("name", pick(r, "collectionName", "trackName"));
        o.put("author", s(r, "artistName"));
        o.put("artwork", pick(r, "artworkUrl600", "artworkUrl100", "artworkUrl60"));
        o.put("feedUrl", s(r, "feedUrl"));
        o.put("genre", s(r, "primaryGenreName"));
        JSONArray genres = new JSONArray();
        JSONArray rg = arr(r, "genres");
        if (rg != null) for (int i = 0; i < rg.length(); i++) {
            Object g = rg.opt(i);
            if (g instanceof String) genres.put(g);
        }
        o.put("genres", genres);
        o.put("episodeCount", itg(r, "trackCount", 0));
        o.put("url", pick(r, "collectionViewUrl", "trackViewUrl"));
        String country = s(r, "country");
        o.put("country", country.isEmpty() ? "USA" : country);
        return o;
    }

    private static JSONObject cleanEpisode(JSONObject r, String podcastArtwork) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", lng(r, "trackId", 0));
        o.put("podcastId", lng(r, "collectionId", 0));
        o.put("title", pick(r, "trackName", "collectionName"));
        o.put("description", stripHtml(s(r, "description")));
        o.put("url", s(r, "episodeUrl"));
        o.put("artwork", pick(r, "artworkUrl600", "artworkUrl100").isEmpty() ? (podcastArtwork == null ? "" : podcastArtwork)
            : pick(r, "artworkUrl600", "artworkUrl100"));
        o.put("date", s(r, "releaseDate"));
        o.put("duration", lng(r, "trackTimeMillis", 0));
        o.put("explicit", pick(r, "contentAdvisoryRating", "trackExplicitness"));
        return o;
    }

    private static ApiResult searchResult(Uri uri) throws Exception {
        String term = q(uri, "term").trim();
        if (term.isEmpty()) throw new ApiEx(400, "term is required");
        int limit = Math.min(qInt(uri, "limit", 30), 60);
        if (limit < 1) limit = 1;
        String url = "https://itunes.apple.com/search?media=podcast&entity=podcast&country=US&limit=" + limit + "&term=" + enc(term);
        JSONObject data = fetchJsonObj(url, 15000, 5 * 1024 * 1024, null);
        JSONArray results = new JSONArray();
        JSONArray rows = arr(data, "results");
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                if ("track".equals(s(r, "wrapperType")) && "podcast".equals(s(r, "kind"))) {
                    results.put(cleanPodcast(r));
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("results", results);
        out.put("count", results.length());
        return jsonResult(out);
    }

    private static ApiResult topResult(Uri uri) throws Exception {
        String genre = q(uri, "genre").trim().toLowerCase(Locale.US);
        if (genre.isEmpty()) genre = "all";
        int limit = Math.min(qInt(uri, "limit", 50), 100);
        if (limit < 1) limit = 1;
        String upstream = (genre != null && !genre.equals("all"))
            ? "https://itunes.apple.com/us/rss/toppodcasts/limit=" + limit + "/genre=" + enc(genre) + "/json"
            : "https://itunes.apple.com/us/rss/toppodcasts/limit=" + limit + "/json";
        JSONObject feed = fetchJsonObj(upstream, 15000, 5 * 1024 * 1024, null);
        JSONArray entries = new JSONArray();
        JSONObject feedObj = obj(feed, "feed");
        if (feedObj != null) {
            JSONArray e = arr(feedObj, "entry");
            if (e != null) entries = e;
        }
        List<JSONObject> basic = new ArrayList<>();
        List<Long> basicIds = new ArrayList<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            JSONObject idObj = obj(e, "id");
            String idLabel = idObj == null ? "" : s(idObj, "label");
            long pid = 0;
            Matcher m = Pattern.compile("id(\\d+)").matcher(idLabel);
            if (m.find()) { try { pid = Long.parseLong(m.group(1)); } catch (Exception ignored) {} }
            JSONArray images = arr(e, "im:image");
            String best = "";
            long bestH = -1;
            if (images != null) {
                for (int j = 0; j < images.length(); j++) {
                    JSONObject im = images.optJSONObject(j);
                    if (im == null) continue;
                    JSONObject at = obj(im, "attributes");
                    long h = at == null ? 0 : lng(at, "height", 0);
                    if (h > bestH) { bestH = h; best = s(im, "label"); }
                }
            }
            JSONObject nameObj = obj(e, "im:name");
            JSONObject artistObj = obj(e, "im:artist");
            JSONObject p = new JSONObject();
            p.put("rank", i + 1);
            p.put("id", pid);
            p.put("name", nameObj == null ? "" : s(nameObj, "label"));
            p.put("author", artistObj == null ? "" : s(artistObj, "label"));
            p.put("artwork", best);
            p.put("feedUrl", "");
            p.put("genre", "");
            p.put("episodeCount", 0);
            p.put("url", idLabel);
            if (pid != 0) { basic.add(p); basicIds.add(pid); }
        }
        Map<Long, JSONObject> byId = new HashMap<>();
        try {
            StringBuilder ids = new StringBuilder();
            for (Long pid : basicIds) { if (ids.length() > 0) ids.append(','); ids.append(pid); }
            if (ids.length() > 0) {
                JSONObject lookup = fetchJsonObj("https://itunes.apple.com/lookup?id=" + ids + "&media=podcast&country=US&limit=200", 15000, 8 * 1024 * 1024, null);
                JSONArray rows = arr(lookup, "results");
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject r = rows.optJSONObject(i);
                        if (r == null) continue;
                        if ("podcast".equals(s(r, "kind"))) {
                            long cid = lng(r, "collectionId", 0);
                            if (cid == 0) cid = lng(r, "trackId", 0);
                            byId.put(cid, cleanPodcast(r));
                        }
                    }
                }
            }
        } catch (Exception ignored) { /* enrichment optional */ }
        JSONArray results = new JSONArray();
        for (JSONObject p : basic) {
            JSONObject full = byId.get(lng(p, "id", 0));
            if (full != null) {
                JSONObject merged = new JSONObject(full.toString());
                merged.put("rank", p.optInt("rank", 0));
                results.put(merged);
            } else {
                results.put(p);
            }
        }
        JSONObject out = new JSONObject();
        out.put("results", results);
        out.put("genre", genre);
        out.put("count", results.length());
        return jsonResult(out);
    }

    private static JSONArray rssEpisodesNative(RssParser.ParsedFeed pf, JSONObject meta, String idPrefix) throws Exception {
        JSONArray eps = new JSONArray();
        for (int i = 0; i < pf.episodes.length(); i++) {
            JSONObject ep = pf.episodes.optJSONObject(i);
            if (ep == null) continue;
            ep.put("id", idPrefix + ep.optString("id", "0"));
            Object mid = raw(meta, "id");
            ep.put("podcastId", mid == null ? JSONObject.NULL : mid);
            ep.put("podcastName", s(meta, "name"));
            if (s(ep, "artwork").isEmpty()) ep.put("artwork", s(meta, "artwork"));
            eps.put(ep);
        }
        return eps;
    }

    private static RssParser.ParsedFeed fetchRssEpisodesNative(String feedUrl) throws Exception {
        FetchRes fr = fetchText(feedUrl, 20000, 32 * 1024 * 1024, null);
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Feed upstream " + fr.status);
        return RssParser.parseRssFeed(fr.text, "", feedUrl, "");
    }

    private static ApiResult podcastResult(String id) throws Exception {
        String url = "https://itunes.apple.com/lookup?id=" + enc(id) + "&media=podcast&entity=podcastEpisode&country=US&limit=300";
        JSONObject data = fetchJsonObj(url, 15000, 8 * 1024 * 1024, null);
        JSONArray rows = arr(data, "results");
        JSONObject metaRow = null;
        JSONArray episodes = new JSONArray();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r != null && "podcast".equals(s(r, "kind"))) { metaRow = r; break; }
            }
            String metaArt = metaRow == null ? "" : s(metaRow, "artworkUrl600");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null || !"podcast-episode".equals(s(r, "kind"))) continue;
                JSONObject ep = cleanEpisode(r, metaArt);
                if (!s(ep, "title").isEmpty()) episodes.put(ep);
            }
        }
        sortJsonByDateDesc(episodes);
        if (metaRow == null && episodes.length() == 0) throw new ApiEx(404, "Podcast not found");
        JSONObject podcast;
        if (metaRow != null) {
            podcast = cleanPodcast(metaRow);
        } else {
            podcast = new JSONObject();
            long nid = 0;
            try { nid = Long.parseLong(id); } catch (Exception ignored) {}
            podcast.put("id", nid);
            podcast.put("name", episodes.length() > 0 ? s(episodes.optJSONObject(0), "title") : "");
            podcast.put("author", "");
            podcast.put("artwork", episodes.length() > 0 ? s(episodes.optJSONObject(0), "artwork") : "");
            podcast.put("feedUrl", "");
            podcast.put("genre", "");
            podcast.put("episodeCount", episodes.length());
            podcast.put("url", "");
            podcast.put("country", "USA");
        }
        // iTunes lookup caps at ~200 episodes; for long-running podcasts
        // serve the complete list from the publisher RSS feed instead.
        if (episodes.length() >= 180 && !s(podcast, "feedUrl").isEmpty()) {
            try {
                RssParser.ParsedFeed pf = fetchRssEpisodesNative(s(podcast, "feedUrl"));
                if (pf.episodes.length() > episodes.length()) {
                    episodes = rssEpisodesNative(pf, podcast, lng(podcast, "id", 0) + ":");
                }
            } catch (Exception ignored) { /* keep the iTunes list */ }
        }
        if (episodes.length() > 0 || itg(podcast, "episodeCount", 0) == 0) {
            podcast.put("episodeCount", episodes.length() > 0 ? episodes.length() : itg(podcast, "episodeCount", 0));
        }
        JSONObject out = new JSONObject();
        out.put("podcast", podcast);
        out.put("episodes", episodes);
        return jsonResult(out);
    }

    private static void sortJsonByDateDesc(JSONArray a) throws Exception {
        for (int i = 1; i < a.length(); i++) {
            JSONObject cur = a.optJSONObject(i);
            if (cur == null) continue;
            String curDate = s(cur, "date");
            int j = i - 1;
            while (j >= 0) {
                JSONObject prev = a.optJSONObject(j);
                String prevDate = prev == null ? "" : s(prev, "date");
                if (prevDate.compareTo(curDate) >= 0) break;
                a.put(j + 1, prev);
                j--;
            }
            a.put(j + 1, cur);
        }
    }

    /* ============================ genres ============================ */

    private static ApiResult genresResult() throws Exception {
        String[][] g = {
            {"all", "All", "همه"},
            {"1323", "True Crime", "جنایی"},
            {"1303", "Comedy", "کمدی"},
            {"1309", "News", "خبری"},
            {"1318", "Technology", "فناوری"},
            {"1301", "Arts", "هنر"},
            {"1304", "Education", "آموزشی"},
            {"1305", "Kids & Family", "کودک و خانواده"},
            {"1311", "Sports", "ورزشی"},
            {"1314", "Society & Culture", "جامعه و فرهنگ"},
            {"1315", "Science", "علمی"},
            {"1316", "Health & Fitness", "سلامت و تناسب اندام"},
            {"1321", "Music", "موسیقی"},
            {"1324", "History", "تاریخ"},
            {"1325", "Religion & Spirituality", "مذهبی و معنویت"},
            {"1319", "Business", "کسب‌وکار"},
            {"1310", "TV & Film", "تلویزیون و سینما"}
        };
        JSONArray list = new JSONArray();
        for (String[] row : g) {
            JSONObject o = new JSONObject();
            o.put("id", row[0]); o.put("en", row[1]); o.put("fa", row[2]);
            list.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("genres", list);
        return jsonResult(out);
    }

    /* ============================ Persian podcasts (bundled snapshot) ============================ */

    private static JSONArray faEntries;
    private static boolean faLoaded;

    private static synchronized JSONArray loadFa(Context ctx) throws Exception {
        if (faLoaded) return faEntries == null ? new JSONArray() : faEntries;
        faLoaded = true;
        InputStream in = ctx.getAssets().open("www/fa-podcasts.json");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        in.close();
        JSONObject root = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        JSONArray arr = root.optJSONArray("podcasts");
        faEntries = arr == null ? new JSONArray() : arr;
        return faEntries;
    }

    private static ApiResult faListResult(Uri uri, Context ctx) throws Exception {
        String category = q(uri, "category");
        String query = q(uri, "q").trim().toLowerCase(Locale.US);
        int limit = qInt(uri, "limit", 60);
        if (limit < 1) limit = 60;
        if (limit > 200) limit = 200;
        JSONArray list = loadFa(ctx);
        Map<String, Integer> catCounts = new LinkedHashMap<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e == null) continue;
            String c = s(e, "category");
            Integer cur = catCounts.get(c);
            catCounts.put(c, cur == null ? 1 : cur + 1);
        }
        JSONArray categories = new JSONArray();
        for (Map.Entry<String, Integer> en : catCounts.entrySet()) {
            JSONObject o = new JSONObject();
            o.put("name", en.getKey());
            o.put("count", en.getValue());
            categories.put(o);
        }
        List<JSONObject> filtered = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e == null) continue;
            if (!category.isEmpty() && !category.equals("all") && !category.equals(s(e, "category"))) continue;
            if (!query.isEmpty()) {
                String hay = (s(e, "name") + " " + s(e, "description") + " " + s(e, "category")).toLowerCase(Locale.US);
                if (!hay.contains(query)) continue;
            }
            filtered.add(e);
        }
        List<JSONObject> slice = filtered.subList(0, Math.min(limit, filtered.size()));
        Map<String, String> artByApple = new HashMap<>();
        StringBuilder ids = new StringBuilder();
        for (JSONObject e : slice) {
            String aid = s(e, "appleId");
            if (!aid.isEmpty()) { if (ids.length() > 0) ids.append(','); ids.append(aid); }
        }
        if (ids.length() > 0) {
            try {
                JSONObject lookup = fetchJsonObj("https://itunes.apple.com/lookup?id=" + ids + "&media=podcast&country=US&limit=200", 15000, 8 * 1024 * 1024, null);
                JSONArray rows = arr(lookup, "results");
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject r = rows.optJSONObject(i);
                        if (r == null || !"podcast".equals(s(r, "kind"))) continue;
                        long cid = lng(r, "collectionId", 0);
                        if (cid == 0) cid = lng(r, "trackId", 0);
                        artByApple.put(String.valueOf(cid), pick(r, "artworkUrl600", "artworkUrl100"));
                    }
                }
            } catch (Exception ignored) { /* artwork optional */ }
        }
        JSONArray results = new JSONArray();
        for (JSONObject e : slice) {
            String slug = s(e, "slug");
            JSONObject o = new JSONObject();
            o.put("id", "fa:" + slug);
            o.put("slug", slug);
            o.put("name", s(e, "name"));
            o.put("author", "");
            o.put("description", s(e, "description"));
            String art = artByApple.get(s(e, "appleId"));
            o.put("artwork", art == null ? "" : art);
            o.put("feedUrl", s(e, "feed"));
            o.put("appleId", s(e, "appleId"));
            o.put("genre", s(e, "category"));
            o.put("category", s(e, "category"));
            o.put("episodeCount", 0);
            o.put("url", s(e, "link"));
            o.put("country", "IR");
            o.put("source", "fa");
            results.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("results", results);
        out.put("categories", categories);
        out.put("total", filtered.size());
        out.put("count", results.length());
        return jsonResult(out);
    }

    private static JSONObject getFaPodcastData(JSONObject entry) throws Exception {
        String slug = s(entry, "slug");
        String entryName = s(entry, "name");
        String feed = s(entry, "feed");
        String link = s(entry, "link");
        String appleId = s(entry, "appleId");
        String category = s(entry, "category");
        String entryDesc = s(entry, "description");
        JSONObject data = new JSONObject();
        if (!feed.isEmpty()) {
            FetchRes fr = fetchText(feed, 20000, 32 * 1024 * 1024, null);
            if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Feed upstream " + fr.status);
            RssParser.ParsedFeed pf = RssParser.parseRssFeed(fr.text, entryName, feed, link);
            JSONObject meta = new JSONObject();
            String metaId = "fa:" + slug;
            String metaName = !pf.name.isEmpty() ? pf.name : entryName;
            meta.put("id", metaId);
            meta.put("slug", slug);
            meta.put("name", metaName);
            meta.put("author", pf.author);
            meta.put("artwork", pf.artwork);
            meta.put("feedUrl", feed);
            meta.put("genre", category);
            JSONArray cats = new JSONArray(); cats.put(category);
            meta.put("categories", cats);
            meta.put("episodeCount", pf.episodes.length());
            meta.put("url", !pf.link.isEmpty() ? pf.link : link);
            meta.put("description", !pf.description.isEmpty() ? pf.description : entryDesc);
            meta.put("country", "IR");
            meta.put("source", "fa");
            JSONArray eps = new JSONArray();
            for (int i = 0; i < pf.episodes.length(); i++) {
                JSONObject ep = pf.episodes.optJSONObject(i);
                if (ep == null) continue;
                ep.put("id", slug + ":" + ep.optString("id", "0"));
                ep.put("podcastId", metaId);
                ep.put("podcastName", metaName);
                if (s(ep, "artwork").isEmpty()) ep.put("artwork", pf.artwork);
                eps.put(ep);
            }
            data.put("podcast", meta);
            data.put("episodes", eps);
            return data;
        }
        if (!appleId.isEmpty()) {
            JSONObject rawObj = fetchJsonObj("https://itunes.apple.com/lookup?id=" + enc(appleId) + "&media=podcast&entity=podcastEpisode&country=US&limit=300", 15000, 8 * 1024 * 1024, null);
            JSONArray rows = arr(rawObj, "results");
            JSONObject metaRow = null;
            JSONArray eps = new JSONArray();
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject r = rows.optJSONObject(i);
                    if (r != null && "podcast".equals(s(r, "kind"))) { metaRow = r; break; }
                }
                String metaArt = metaRow == null ? "" : s(metaRow, "artworkUrl600");
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject r = rows.optJSONObject(i);
                        if (r == null || !"podcast-episode".equals(s(r, "kind"))) continue;
                        JSONObject ep = cleanEpisode(r, metaArt);
                        if (!s(ep, "title").isEmpty() && !s(ep, "url").isEmpty()) eps.put(ep);
                    }
                }
            }
            JSONObject base;
            if (metaRow != null) base = cleanPodcast(metaRow);
            else {
                base = new JSONObject();
                base.put("name", entryName); base.put("author", ""); base.put("artwork", "");
                base.put("genres", new JSONArray()); base.put("episodeCount", 0); base.put("url", link);
            }
            JSONObject meta = new JSONObject(base.toString());
            String metaId = "fa:" + slug;
            String metaName = s(base, "name");
            meta.put("id", metaId);
            meta.put("slug", slug);
            meta.put("genre", category);
            JSONArray cats = new JSONArray(); cats.put(category);
            JSONArray bg = arr(base, "genres");
            if (bg != null) for (int i = 0; i < bg.length(); i++) cats.put(bg.opt(i));
            meta.put("categories", cats);
            int ec = eps.length() > 0 ? eps.length() : itg(base, "episodeCount", 0);
            meta.put("episodeCount", ec);
            String desc = metaRow != null ? s(metaRow, "description") : "";
            meta.put("description", stripHtml(!desc.isEmpty() ? desc : entryDesc));
            meta.put("source", "fa");
            meta.put("country", "IR");
            for (int i = 0; i < eps.length(); i++) {
                JSONObject ep = eps.optJSONObject(i);
                ep.put("podcastId", metaId);
                ep.put("podcastName", metaName);
            }
            if (eps.length() >= 180 && !s(meta, "feedUrl").isEmpty()) {
                try {
                    RssParser.ParsedFeed pf = fetchRssEpisodesNative(s(meta, "feedUrl"));
                    if (pf.episodes.length() > eps.length()) {
                        eps = rssEpisodesNative(pf, meta, slug + ":");
                        meta.put("episodeCount", eps.length());
                    }
                } catch (Exception ignored) { /* keep the iTunes list */ }
            }
            data.put("podcast", meta);
            data.put("episodes", eps);
            return data;
        }
        throw new ApiEx(404, "No playable source for this podcast");
    }

    private static ApiResult faPodcastResult(String slug, Context ctx) throws Exception {
        JSONArray list = loadFa(ctx);
        JSONObject entry = null;
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e != null && slug.equals(s(e, "slug"))) { entry = e; break; }
        }
        if (entry == null) throw new ApiEx(404, "Persian podcast not found");
        return jsonResult(getFaPodcastData(entry));
    }

    /* ============================ Shenoto (port) ============================ */

    private static JSONObject fetchShenoto(String apiPath, Map<String, String> params) throws Exception {
        StringBuilder u = new StringBuilder(SHENOTO_API + apiPath);
        if (params != null) {
            boolean first = true;
            for (Map.Entry<String, String> en : params.entrySet()) {
                if (en.getValue() == null || en.getValue().isEmpty()) continue;
                u.append(first ? "?" : "&").append(enc(en.getKey())).append('=').append(enc(en.getValue()));
                first = false;
            }
        }
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", UA_BROWSER);
        h.put("Accept", "application/json");
        h.put("Accept-Language", "fa-IR,fa;q=0.9,en;q=0.8");
        FetchRes fr = fetchText(u.toString(), 8000, 5 * 1024 * 1024, h);
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Shenoto upstream " + fr.status);
        return new JSONObject(fr.text);
    }

    private static Map<String, String> pageParams(int page, int limit) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("page", String.valueOf(page));
        m.put("per_page", String.valueOf(limit));
        return m;
    }

    private static boolean shnValidSlug(String slug) {
        if (slug == null || slug.length() < 1 || slug.length() > 250) return false;
        if (slug.equals(".") || slug.equals("..")) return false;
        for (int i = 0; i < slug.length(); i++) {
            char c = slug.charAt(i);
            if (c == '/' || c == '\\' || c == '?' || c == '#' || c == '%' || c < 0x20) return false;
        }
        return true;
    }

    private static long shnDurationMs(String detail) {
        if (detail == null || detail.isEmpty()) return 0;
        long sec = 0;
        for (String p : detail.split(":")) {
            try { sec = sec * 60 + (long) Double.parseDouble(p.trim()); }
            catch (Exception e) { return 0; }
        }
        return sec * 1000L;
    }

    private static JSONObject shnNormalizeChannels(JSONObject data) throws Exception {
        JSONArray results = new JSONArray();
        JSONArray rows = arr(data, "data");
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                JSONObject o = new JSONObject();
                Object slugRaw = raw(r, "slug");
                o.put("slug", slugRaw == null ? JSONObject.NULL : slugRaw);
                Object titleRaw = raw(r, "title");
                o.put("name", titleRaw == null ? JSONObject.NULL : titleRaw);
                o.put("episodeCount", itg(r, "album_count", 0));
                o.put("artwork", pick(r, "image", "cover", "thumbnail"));
                o.put("url", SHENOTO_SITE + "/channel/podcast/" + enc(s(r, "slug")));
                o.put("source", "shenoto");
                results.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("results", results);
        out.put("total", itg(data, "total", 0));
        out.put("page", itg(data, "current_page", 1));
        out.put("lastPage", itg(data, "last_page", 1));
        return out;
    }

    private static JSONObject shnNormalizeAlbums(JSONObject data, String kind) throws Exception {
        JSONArray results = new JSONArray();
        JSONArray rows = arr(data, "data");
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                JSONObject o = new JSONObject();
                long rid = lng(r, "id", 0);
                o.put("albumId", rid);
                o.put("kind", kind);
                o.put("id", rid);
                Object titleRaw = raw(r, "title");
                o.put("title", titleRaw == null ? JSONObject.NULL : titleRaw);
                o.put("podcastName", s(r, "channel_title"));
                o.put("channel", s(r, "channel_title"));
                Object slugRaw = raw(r, "slug");
                o.put("slug", slugRaw == null ? "" : slugRaw);
                double dur = dbl(r, "duration", 0);
                o.put("duration", dur != 0 ? Math.round(dur * 1000) : shnDurationMs(s(r, "duration_detail")));
                o.put("durationDetail", s(r, "duration_detail"));
                o.put("artwork", pick(r, "image", "cover", "thumbnail"));
                o.put("date", s(r, "created_at"));
                o.put("description", "");
                o.put("url", "");
                o.put("source", "shenoto");
                results.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("results", results);
        out.put("total", itg(data, "total", 0));
        out.put("page", itg(data, "current_page", 1));
        out.put("lastPage", itg(data, "last_page", 1));
        return out;
    }

    private static ApiResult shenotoResult(Uri uri, String sub) throws Exception {
        int page = Math.max(1, qInt(uri, "page", 1));
        int limit = qInt(uri, "limit", 20);
        if (limit < 1) limit = 20;
        if (limit > 50) limit = 50;

        if (sub.equals("categories")) {
            JSONObject rawObj = fetchShenoto("/categories", hdr2("agent", "shenoto-web", "", ""));
            // build params manually (hdr2 with empty key placeholder removed below)
            JSONArray cats = new JSONArray();
            JSONArray prow = arr(rawObj, "podcast");
            if (prow != null) {
                for (int i = 0; i < prow.length(); i++) {
                    JSONObject x = prow.optJSONObject(i);
                    if (x == null) continue;
                    JSONObject o = new JSONObject();
                    Object idRaw = raw(x, "id");
                    o.put("id", idRaw == null ? JSONObject.NULL : idRaw);
                    Object tRaw = raw(x, "title");
                    o.put("title", tRaw == null ? JSONObject.NULL : tRaw);
                    JSONArray children = new JSONArray();
                    JSONArray ch = arr(x, "children");
                    if (ch != null) {
                        for (int j = 0; j < ch.length(); j++) {
                            JSONObject c = ch.optJSONObject(j);
                            if (c == null) continue;
                            JSONObject co = new JSONObject();
                            Object cid = raw(c, "id");
                            co.put("id", cid == null ? JSONObject.NULL : cid);
                            Object ct = raw(c, "title");
                            co.put("title", ct == null ? JSONObject.NULL : ct);
                            children.put(co);
                        }
                    }
                    o.put("children", children);
                    cats.put(o);
                }
            }
            JSONObject out = new JSONObject();
            out.put("categories", cats);
            return jsonResult(out);
        }
        if (sub.equals("browse")) {
            long cid = 0;
            try { cid = Long.parseLong(q(uri, "category_id").trim()); } catch (Exception ignored) {}
            if (cid < 1 || cid > 1000000) throw new ApiEx(400, "Invalid category_id");
            JSONObject data = fetchShenoto("/podcast/channel/category/" + cid, pageParams(page, limit));
            return jsonResult(shnNormalizeChannels(data));
        }
        if (sub.equals("search")) {
            String queryText = q(uri, "q").trim();
            if (queryText.isEmpty()) throw new ApiEx(400, "q is required");
            String kind = q(uri, "kind");
            if (!kind.equals("channel") && !kind.equals("episode") && !kind.equals("book")) kind = "channel";
            String route = kind.equals("episode") ? "podcast_episodes" : kind.equals("book") ? "audio_book_albums" : "podcast_channels";
            Map<String, String> params = pageParams(page, limit);
            params.put("keyword", queryText);
            JSONObject rawe = fetchShenoto("/search/" + route, params);
            return jsonResult(kind.equals("channel") ? shnNormalizeChannels(rawe) : shnNormalizeAlbums(rawe, kind));
        }
        if (sub.equals("channel")) {
            String slug = q(uri, "slug");
            if (!shnValidSlug(slug)) throw new ApiEx(400, "Invalid slug");
            String seg = enc(slug);
            JSONObject profile = fetchShenoto("/podcast/channel/slug/" + seg, null);
            JSONObject detail = new JSONObject();
            try { detail = fetchShenoto("/podcast/channel/detail/" + seg, null); } catch (Exception ignored) {}
            JSONObject o = new JSONObject();
            o.put("slug", slug);
            o.put("title", !s(profile, "title").isEmpty() ? s(profile, "title") : slug);
            String desc = !s(detail, "description").isEmpty() ? s(detail, "description") : s(profile, "description");
            o.put("description", stripHtml(desc));
            Object subs = raw(profile, "subscriber_count");
            o.put("subscribers", subs == null ? JSONObject.NULL : subs);
            Object listens = raw(profile, "listen_count");
            o.put("listens", listens == null ? JSONObject.NULL : listens);
            JSONArray cats = new JSONArray();
            JSONArray dc = arr(detail, "categories");
            if (dc != null) for (int i = 0; i < dc.length(); i++) {
                JSONObject c = dc.optJSONObject(i);
                if (c != null && !s(c, "title").isEmpty()) cats.put(s(c, "title"));
            }
            o.put("categories", cats);
            o.put("artwork", pick(profile, "image", "cover", "avatar").isEmpty() ? s(detail, "image") : pick(profile, "image", "cover", "avatar"));
            o.put("url", !s(profile, "canonical_link").isEmpty() ? s(profile, "canonical_link") : SHENOTO_SITE + "/channel/podcast/" + seg);
            o.put("source", "shenoto");
            return jsonResult(o);
        }
        if (sub.equals("episodes")) {
            String slug = q(uri, "slug");
            if (!shnValidSlug(slug)) throw new ApiEx(400, "Invalid slug");
            JSONObject data = fetchShenoto("/podcast/channel/slug/" + enc(slug), pageParams(page, limit));
            return jsonResult(shnNormalizeAlbums(data, "episode"));
        }
        if (sub.equals("feed")) {
            String slug = q(uri, "slug");
            if (!shnValidSlug(slug)) throw new ApiEx(400, "Invalid slug");
            String feedUrl = SHENOTO_SITE + "/service/api/feed/" + enc(slug);
            FetchRes fr = fetchText(feedUrl, 20000, 32 * 1024 * 1024, hdr("User-Agent", UA_BROWSER));
            if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Shenoto feed upstream " + fr.status);
            RssParser.ParsedFeed pf = RssParser.parseRssFeed(fr.text, slug, feedUrl, "");
            JSONObject meta = new JSONObject();
            String metaId = "sh:" + slug;
            String metaName = !pf.name.isEmpty() ? pf.name : slug;
            meta.put("id", metaId);
            meta.put("slug", slug);
            meta.put("name", metaName);
            meta.put("author", pf.author);
            meta.put("artwork", pf.artwork);
            meta.put("feedUrl", feedUrl);
            meta.put("genre", "شنوتو");
            JSONArray cats = new JSONArray(); cats.put("شنوتو");
            meta.put("categories", cats);
            meta.put("episodeCount", pf.episodes.length());
            meta.put("url", !pf.link.isEmpty() ? pf.link : SHENOTO_SITE + "/channel/podcast/" + enc(slug));
            meta.put("description", pf.description);
            meta.put("country", "IR");
            meta.put("source", "shenoto");
            JSONArray eps = new JSONArray();
            for (int i = 0; i < pf.episodes.length(); i++) {
                JSONObject ep = pf.episodes.optJSONObject(i);
                if (ep == null) continue;
                ep.put("id", slug + ":" + ep.optString("id", "0"));
                ep.put("podcastId", metaId);
                ep.put("podcastName", metaName);
                if (s(ep, "artwork").isEmpty()) ep.put("artwork", pf.artwork);
                eps.put(ep);
            }
            JSONObject out = new JSONObject();
            out.put("podcast", meta);
            out.put("episodes", eps);
            return jsonResult(out);
        }
        if (sub.equals("album")) {
            long id = 0;
            try { id = Long.parseLong(q(uri, "id").trim()); } catch (Exception ignored) {}
            String kind = q(uri, "kind").equals("book") ? "book" : "episode";
            if (id < 1) throw new ApiEx(400, "Invalid id");
            String entity = kind.equals("book") ? "audio_book" : "podcast";
            JSONObject row = fetchShenoto("/" + entity + "/album/" + id, null);
            String audioUrl = "";
            String[] candidates = {"file_url", "file", "voice", "audio_url", "stream_url", "mp3", "url_file", "download_url"};
            for (String c : candidates) {
                Object v = raw(row, c);
                if (v instanceof String && (((String) v).startsWith("http://") || ((String) v).startsWith("https://"))) { audioUrl = (String) v; break; }
                if (v instanceof JSONObject) {
                    JSONObject inner = (JSONObject) v;
                    String iv = pick(inner, "url", "file", "src");
                    if (iv.startsWith("http://") || iv.startsWith("https://")) { audioUrl = iv; break; }
                }
            }
            if (audioUrl.isEmpty()) {
                Iterator<String> keys = row.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    Object v = row.opt(k);
                    if (v instanceof String && (((String) v).startsWith("http://") || ((String) v).startsWith("https://"))
                        && Pattern.compile("(file|audio|voice|stream|mp3|m4a)", Pattern.CASE_INSENSITIVE).matcher(k).find()) {
                        audioUrl = (String) v; break;
                    }
                }
            }
            JSONObject o = new JSONObject();
            o.put("albumId", id);
            o.put("kind", kind);
            o.put("title", s(row, "title"));
            o.put("channel", s(row, "channel_title"));
            double dur = dbl(row, "duration", 0);
            o.put("duration", dur != 0 ? Math.round(dur * 1000) : shnDurationMs(s(row, "duration_detail")));
            o.put("durationDetail", s(row, "duration_detail"));
            o.put("description", stripHtml(pick(row, "content", "description")));
            o.put("createdAt", s(row, "created_at"));
            o.put("writer", s(row, "writer"));
            o.put("translator", s(row, "translator"));
            o.put("narrator", s(row, "narrator"));
            JSONArray cats = new JSONArray();
            JSONArray rc = arr(row, "categories");
            if (rc != null) for (int i = 0; i < rc.length(); i++) {
                JSONObject c = rc.optJSONObject(i);
                if (c != null && !s(c, "title").isEmpty()) cats.put(s(c, "title"));
            }
            o.put("categories", cats);
            o.put("artwork", pick(row, "image", "cover", "thumbnail"));
            o.put("url", !s(row, "canonical_link").isEmpty() ? s(row, "canonical_link") : SHENOTO_SITE + "/album/" + entity + "/" + id);
            o.put("audioUrl", audioUrl);
            o.put("source", "shenoto");
            return jsonResult(o);
        }
        throw new ApiEx(404, "Unknown Shenoto route");
    }

    /* ============================ gPodder (port) ============================ */

    private static JSONArray gpNormalize(JSONArray rows) throws Exception {
        JSONArray out = new JSONArray();
        if (rows == null) return out;
        int count = 0;
        for (int i = 0; i < rows.length() && count < 60; i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null || s(r, "url").isEmpty()) continue;
            JSONObject o = new JSONObject();
            o.put("id", "gp:" + b64UrlEncode(s(r, "url")));
            o.put("name", !s(r, "title").isEmpty() ? s(r, "title") : s(r, "url"));
            o.put("author", s(r, "subtitle"));
            o.put("artwork", pick(r, "scaled_logo_url", "logo_url"));
            o.put("description", s(r, "description"));
            o.put("feedUrl", s(r, "url"));
            o.put("url", s(r, "website"));
            o.put("source", "gpodder");
            out.put(o);
            count++;
        }
        return out;
    }

    private static JSONArray fetchGpodder(String apiPath) throws Exception {
        Map<String, String> h = hdr2("User-Agent", "NavaPodcastPlayer/1.0 (+https://nava.local)", "Accept", "application/json");
        return fetchJsonArr("https://gpodder.net" + apiPath, 12000, 5 * 1024 * 1024, h);
    }

    private static ApiResult gpodderResult(Uri uri, String rest) throws Exception {
        if (rest.equals("search")) {
            String queryText = q(uri, "q").trim();
            if (queryText.isEmpty()) throw new ApiEx(400, "q is required");
            JSONArray data = fetchGpodder("/search.json?q=" + enc(queryText) + "&scale_logo=100");
            JSONObject out = new JSONObject();
            out.put("results", gpNormalize(data));
            return jsonResult(out);
        }
        if (rest.equals("toplist")) {
            int limit = qInt(uri, "limit", 30);
            if (limit < 1) limit = 1;
            if (limit > 100) limit = 100;
            JSONArray data = fetchGpodder("/toplist/" + limit + ".json?scale_logo=100");
            JSONObject out = new JSONObject();
            out.put("results", gpNormalize(data));
            return jsonResult(out);
        }
        if (rest.startsWith("podcast/")) {
            String id = rest.substring("podcast/".length());
            if (!id.startsWith("gp:")) throw new ApiEx(400, "Invalid id");
            String feedUrl = b64UrlDecode(id.substring(3));
            if (!feedUrl.startsWith("http://") && !feedUrl.startsWith("https://")) throw new ApiEx(400, "Invalid feed");
            FetchRes fr = fetchText(feedUrl, 20000, 32 * 1024 * 1024, null);
            if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Feed upstream " + fr.status);
            RssParser.ParsedFeed pf = RssParser.parseRssFeed(fr.text, feedUrl, feedUrl, "");
            JSONObject meta = new JSONObject();
            String metaName = !pf.name.isEmpty() ? pf.name : feedUrl;
            meta.put("id", id);
            meta.put("name", metaName);
            meta.put("author", pf.author);
            meta.put("artwork", pf.artwork);
            meta.put("feedUrl", feedUrl);
            meta.put("genre", "");
            meta.put("categories", new JSONArray());
            meta.put("episodeCount", pf.episodes.length());
            meta.put("url", pf.link);
            meta.put("description", pf.description);
            meta.put("source", "gpodder");
            String pre = "gp" + slugOf(feedUrl) + ":";
            JSONArray eps = new JSONArray();
            for (int i = 0; i < pf.episodes.length(); i++) {
                JSONObject ep = pf.episodes.optJSONObject(i);
                if (ep == null) continue;
                ep.put("id", pre + ep.optString("id", "0"));
                ep.put("podcastId", id);
                ep.put("podcastName", metaName);
                if (s(ep, "artwork").isEmpty()) ep.put("artwork", pf.artwork);
                eps.put(ep);
            }
            JSONObject out = new JSONObject();
            out.put("podcast", meta);
            out.put("episodes", eps);
            return jsonResult(out);
        }
        throw new ApiEx(404, "Unknown gPodder route");
    }

    /* ============================ Archive.org (port) ============================ */

    private static String iaSanitizeQuery(String queryText) {
        String v = queryText == null ? "" : queryText;
        v = v.replaceAll("[\"\\\\]", " ");
        v = v.replaceAll("[(){}[\\]^~*?:]", " ");
        return v.replaceAll("\\s+", " ").trim();
    }

    private static ApiResult archiveSearchResult(Uri uri) throws Exception {
        String queryText = iaSanitizeQuery(q(uri, "q"));
        String lang = q(uri, "lang").equals("en") ? "en" : "fa";
        String kind = q(uri, "kind").equals("book") ? "book" : "podcast";
        int limit = qInt(uri, "limit", 24);
        if (limit < 1) limit = 1;
        if (limit > 50) limit = 50;
        int page = Math.max(1, qInt(uri, "page", 1));
        String query;
        if (kind.equals("book")) {
            List<String> parts = new ArrayList<>();
            parts.add("mediatype:audio");
            parts.add("subject:(audiobook)");
            if (!queryText.isEmpty()) parts.add("(" + queryText + ")");
            if (lang.equals("fa") && (queryText.isEmpty() || Pattern.compile("[\\u0600-\\u06FF]").matcher(queryText).find())) {
                parts.add("language:(per OR fas)");
            }
            query = joinStr(parts, " AND ");
        } else if (!queryText.isEmpty()) {
            query = "mediatype:audio AND (" + queryText + ")";
        } else {
            query = lang.equals("fa") ? "mediatype:audio AND (پادکست)" : "mediatype:audio AND subject:(podcast)";
        }
        StringBuilder u = new StringBuilder("https://archive.org/advancedsearch.php?q=" + enc(query)
            + "&output=json&rows=" + limit + "&page=" + page);
        for (String f : new String[]{"identifier", "title", "creator", "date", "downloads", "language"}) {
            u.append("&fl%5B%5D=").append(enc(f));
        }
        u.append("&sort%5B%5D=").append(enc("downloads desc"));
        FetchRes fr = fetchText(u.toString(), 15000, 5 * 1024 * 1024, hdr("User-Agent", UA_DEFAULT));
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Archive.org upstream " + fr.status);
        JSONObject rawObj = new JSONObject(fr.text);
        JSONObject resp = obj(rawObj, "response");
        JSONArray results = new JSONArray();
        int hits = 0;
        if (resp != null) {
            JSONArray docs = arr(resp, "docs");
            if (docs != null) {
                for (int i = 0; i < docs.length(); i++) {
                    JSONObject d = docs.optJSONObject(i);
                    if (d == null) continue;
                    JSONObject o = new JSONObject();
                    String ident = s(d, "identifier");
                    o.put("id", ident);
                    o.put("title", !s(d, "title").isEmpty() ? s(d, "title") : ident);
                    o.put("creator", s(d, "creator"));
                    Object langVal = raw(d, "language");
                    String langStr = "";
                    if (langVal instanceof JSONArray) {
                        JSONArray la = (JSONArray) langVal;
                        langStr = la.length() > 0 ? strVal(la.opt(0)) : "";
                    } else if (langVal != null) langStr = String.valueOf(langVal);
                    o.put("language", langStr);
                    o.put("date", s(d, "date"));
                    o.put("downloads", lng(d, "downloads", 0));
                    o.put("artwork", ident.isEmpty() ? "" : "https://archive.org/services/img/" + ident);
                    o.put("source", "archive");
                    results.put(o);
                }
            }
            hits = itg(resp, "numFound", 0);
            if (hits == 0) {
                JSONArray header = arr(resp, "header");
                if (header != null) {
                    for (int i = 0; i < header.length(); i++) {
                        JSONObject h = header.optJSONObject(i);
                        if (h != null && "hits".equals(s(h, "name"))) { hits = itg(h, "value", 0); break; }
                    }
                }
            }
            if (hits == 0) hits = results.length();
        }
        JSONObject out = new JSONObject();
        out.put("results", results);
        out.put("hits", hits);
        out.put("page", page);
        out.put("limit", limit);
        return jsonResult(out);
    }

    private static String joinStr(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static ApiResult archiveItemResult(String identifier) throws Exception {
        if (!identifier.matches("[A-Za-z0-9._-]{1,200}")) throw new ApiEx(400, "Invalid identifier");
        JSONObject rawObj = fetchJsonObj("https://archive.org/metadata/" + enc(identifier), 15000, 8 * 1024 * 1024, hdr("User-Agent", UA_DEFAULT));
        JSONObject md = obj(rawObj, "metadata");
        if (md == null) md = new JSONObject();
        String server = s(rawObj, "server");
        if (server.isEmpty()) server = "archive.org";
        String dir = s(rawObj, "dir");
        if (dir.isEmpty()) dir = "/0/items/" + identifier;
        List<JSONObject> audioFiles = new ArrayList<>();
        JSONArray files = arr(rawObj, "files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null) continue;
                String name = s(f, "name");
                if (Pattern.compile("\\.(mp3|m4a|ogg)$", Pattern.CASE_INSENSITIVE).matcher(name).find()) audioFiles.add(f);
            }
        }
        Collections.sort(audioFiles, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                long sa = lng(a, "size", 0), sb = lng(b, "size", 0);
                return Long.compare(sb, sa);
            }
        });
        String artwork = "https://archive.org/services/img/" + identifier;
        JSONObject meta = new JSONObject();
        String metaId = "ia:" + identifier;
        String metaName = !s(md, "title").isEmpty() ? s(md, "title") : identifier;
        meta.put("id", metaId);
        meta.put("name", metaName);
        meta.put("author", s(md, "creator"));
        meta.put("artwork", artwork);
        Object subj = raw(md, "subject");
        String genre = "";
        if (subj instanceof JSONArray) {
            JSONArray sa = (JSONArray) subj;
            List<String> parts = new ArrayList<>();
            for (int i = 0; i < sa.length(); i++) parts.add(strVal(sa.opt(i)));
            genre = joinStr(parts, ", ");
        } else if (subj != null) genre = String.valueOf(subj);
        meta.put("genre", genre);
        meta.put("categories", new JSONArray());
        meta.put("episodeCount", Math.min(audioFiles.size(), 5000));
        meta.put("url", "https://archive.org/details/" + identifier);
        meta.put("description", stripHtml(s(md, "description")));
        meta.put("source", "archive");
        JSONArray eps = new JSONArray();
        int lim = Math.min(5000, audioFiles.size());
        for (int i = 0; i < lim; i++) {
            JSONObject f = audioFiles.get(i);
            String fname = s(f, "name");
            JSONObject ep = new JSONObject();
            ep.put("id", "ia:" + identifier + ":" + i);
            ep.put("podcastId", metaId);
            ep.put("podcastName", metaName);
            ep.put("title", audioFiles.size() > 1 ? fname.replaceAll("\\.[^.]+$", "") : metaName);
            ep.put("description", "");
            ep.put("artwork", artwork);
            ep.put("url", "https://" + server + dir + "/" + encPath(fname));
            ep.put("date", s(md, "date"));
            ep.put("duration", iaDurationMs(s(f, "length")));
            eps.put(ep);
        }
        JSONObject out = new JSONObject();
        out.put("podcast", meta);
        out.put("episodes", eps);
        return jsonResult(out);
    }

    private static String encPath(String p) {
        String[] parts = p.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(enc(parts[i]));
        }
        return sb.toString();
    }

    private static long iaDurationMs(String len) {
        if (len == null || len.isEmpty()) return 0;
        double sec = 0;
        for (String p : len.split(":")) {
            double v;
            try { v = Double.parseDouble(p.trim()); } catch (Exception e) { v = 0; }
            sec = sec * 60 + v;
        }
        return Math.round(sec * 1000);
    }

    /* ============================ LibriVox (port) ============================ */

    private static Map<String, String> lvHeaders() {
        return hdr2("User-Agent", UA_BROWSER, "Accept", "application/json");
    }

    private static JSONObject lvFetch(String apiPath) throws Exception {
        FetchRes fr = fetchText("https://librivox.org/api/feed/audiobooks" + apiPath, 12000, 8 * 1024 * 1024, lvHeaders());
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "LibriVox upstream " + fr.status);
        return new JSONObject(fr.text);
    }

    private static String lvAuthors(JSONObject book) {
        JSONArray authors = arr(book, "authors");
        if (authors == null) return "";
        List<String> names = new ArrayList<>();
        for (int i = 0; i < authors.length(); i++) {
            JSONObject a = authors.optJSONObject(i);
            if (a == null) continue;
            String full = (s(a, "first_name") + " " + s(a, "last_name")).trim();
            if (full.isEmpty()) full = s(a, "name");
            if (!full.isEmpty()) names.add(full);
        }
        return joinStr(names, "، ");
    }

    private static ApiResult librivoxResult(Uri uri, String rest) throws Exception {
        if (rest.equals("search")) {
            String queryText = q(uri, "q").trim();
            if (queryText.isEmpty()) throw new ApiEx(400, "q is required");
            String by = q(uri, "by").equals("author") ? "author" : "title";
            int limit = qInt(uri, "limit", 20);
            if (limit < 1) limit = 1;
            if (limit > 50) limit = 50;
            String path = by.equals("author")
                ? "/author/" + enc(queryText) + "?format=json&limit=" + limit
                : "?title=" + enc(queryText) + "&format=json&limit=" + limit;
            JSONObject rawObj = lvFetch(path);
            JSONArray results = new JSONArray();
            JSONArray books = arr(rawObj, "books");
            if (books != null) {
                for (int i = 0; i < books.length(); i++) {
                    JSONObject b = books.optJSONObject(i);
                    if (b == null) continue;
                    JSONObject o = new JSONObject();
                    Object idRaw = raw(b, "id");
                    if (idRaw instanceof Number) o.put("id", ((Number) idRaw).longValue());
                    else o.put("id", idRaw == null ? "" : String.valueOf(idRaw));
                    o.put("title", s(b, "title"));
                    o.put("author", lvAuthors(b));
                    o.put("artwork", pick(b, "coverart_url", "image_url"));
                    o.put("description", stripHtml(s(b, "description")));
                    o.put("language", s(b, "language"));
                    int sections = itg(b, "num_sections", 0);
                    if (sections == 0) sections = itg(b, "total_sections", 0);
                    if (sections == 0) {
                        JSONArray sa = arr(b, "sections");
                        sections = sa == null ? 0 : sa.length();
                    }
                    o.put("sections", sections);
                    o.put("source", "librivox");
                    results.put(o);
                }
            }
            JSONObject out = new JSONObject();
            out.put("results", results);
            return jsonResult(out);
        }
        if (rest.matches("book/\\d+")) {
            String bookId = rest.substring("book/".length());
            JSONObject rawObj = lvFetch("/id/" + bookId + "?format=json");
            JSONObject b = new JSONObject();
            JSONArray books = arr(rawObj, "books");
            if (books != null && books.length() > 0) {
                JSONObject first = books.optJSONObject(0);
                if (first != null) b = first;
            }
            String artwork = pick(b, "coverart_url", "image_url");
            JSONObject meta = new JSONObject();
            String metaId = "lv:" + bookId;
            String metaName = !s(b, "title").isEmpty() ? s(b, "title") : "LibriVox " + bookId;
            meta.put("id", metaId);
            meta.put("name", metaName);
            meta.put("author", lvAuthors(b));
            meta.put("artwork", artwork);
            meta.put("genre", "");
            meta.put("categories", new JSONArray());
            int ec = itg(b, "num_sections", 0);
            if (ec == 0) {
                JSONArray sa = arr(b, "sections");
                ec = sa == null ? 0 : sa.length();
            }
            meta.put("episodeCount", ec);
            String bookUrl = pick(b, "url_librivox", "url");
            meta.put("url", !bookUrl.isEmpty() ? bookUrl : "https://librivox.org/audiobooks/" + bookId);
            meta.put("description", stripHtml(s(b, "description")));
            meta.put("source", "librivox");

            List<JSONObject> sectionList = new ArrayList<>();
            JSONArray sectionsArr = arr(b, "sections");
            if (sectionsArr != null) {
                for (int i = 0; i < sectionsArr.length(); i++) {
                    JSONObject sc = sectionsArr.optJSONObject(i);
                    if (sc != null && !s(sc, "listen_url").isEmpty()) sectionList.add(sc);
                }
            }
            JSONArray eps = new JSONArray();
            for (int i = 0; i < sectionList.size(); i++) {
                JSONObject sc = sectionList.get(i);
                Object idv = raw(sc, "id");
                if (idv == null || (idv instanceof Number && ((Number) idv).longValue() == 0)) idv = raw(sc, "section_number");
                if (idv == null || (idv instanceof Number && ((Number) idv).longValue() == 0)) idv = i;
                JSONObject ep = new JSONObject();
                ep.put("id", "lv:" + bookId + ":" + strVal(idv));
                ep.put("podcastId", metaId);
                ep.put("podcastName", metaName);
                ep.put("title", !s(sc, "title").isEmpty() ? s(sc, "title") : (sectionList.size() > 1 ? "#" + (i + 1) : metaName));
                ep.put("description", "");
                ep.put("artwork", artwork);
                ep.put("url", s(sc, "listen_url"));
                ep.put("date", "");
                ep.put("duration", Math.round(dbl(sc, "playtime", 0) * 1000));
                eps.put(ep);
            }
            if (eps.length() == 0) {
                String rssUrl = s(b, "url_rss");
                if (rssUrl.isEmpty()) rssUrl = "https://librivox.org/rss/" + bookId;
                try {
                    FetchRes fr = fetchText(rssUrl, 15000, 8 * 1024 * 1024, lvHeaders());
                    if (fr.status >= 200 && fr.status < 300) {
                        eps = lvEpisodesFromRss(fr.text, bookId, metaId, metaName, artwork);
                    }
                } catch (Exception ignored) { /* empty list surfaces as no-episodes */ }
            }
            if (eps.length() > 0) meta.put("episodeCount", eps.length());
            JSONObject out = new JSONObject();
            out.put("podcast", meta);
            out.put("episodes", eps);
            return jsonResult(out);
        }
        throw new ApiEx(404, "Unknown LibriVox route");
    }

    private static JSONArray lvEpisodesFromRss(String text, String bookId, String metaId, String metaName, String artwork) throws Exception {
        JSONArray eps = new JSONArray();
        Matcher items = Pattern.compile("<item\\b[\\s\\S]*?</item>").matcher(text);
        int i = 0;
        while (items.find()) {
            String it = items.group(0);
            Matcher em = Pattern.compile("<enclosure[^>]*\\burl=\"([^\"]+)\"").matcher(it);
            if (!em.find()) continue;
            String encUrl = em.group(1);
            Matcher tm = Pattern.compile("<title>([\\s\\S]*?)</title>").matcher(it);
            String title = "";
            if (tm.find()) title = stripHtml(tm.group(1).replace("<![CDATA[", "").replace("]]>", "")).trim();
            Matcher dm = Pattern.compile("<(?:itunes:)?duration>([^<]*)</(?:itunes:)?duration>").matcher(it);
            String dur = dm.find() ? dm.group(1) : "";
            JSONObject ep = new JSONObject();
            ep.put("id", "lv:" + bookId + ":" + i);
            ep.put("podcastId", metaId);
            ep.put("podcastName", metaName);
            ep.put("title", !title.isEmpty() ? title : "#" + (i + 1));
            ep.put("description", "");
            ep.put("artwork", artwork);
            ep.put("url", encUrl);
            ep.put("date", "");
            ep.put("duration", lvDurOf(dur));
            eps.put(ep);
            i++;
        }
        return eps;
    }

    private static long lvDurOf(String v) {
        String t = v == null ? "" : v.trim();
        if (t.isEmpty()) return 0;
        if (t.matches("\\d+(\\.\\d+)?")) {
            try { return Math.round(Double.parseDouble(t) * 1000); } catch (Exception e) { return 0; }
        }
        double sec = 0;
        for (String p : t.split(":")) {
            try { sec = sec * 60 + Double.parseDouble(p.trim()); }
            catch (Exception e) { return 0; }
        }
        return Math.round(sec * 1000);
    }

    /* ============================ Wikimedia Commons (port) ============================ */

    private static String wcCleanTitle(String fileTitle) {
        String v = fileTitle == null ? "" : fileTitle;
        v = v.replaceFirst("(?i)^File:", "").replace("_", " ");
        v = v.replaceAll("\\.[^.]+$", "").trim();
        return v;
    }

    private static String wcArtist(JSONObject em) {
        if (em == null) return "";
        String rawText = s(obj(em, "Artist"), "value");
        if (rawText.isEmpty()) rawText = s(obj(em, "Credit"), "value");
        return stripHtml(rawText);
    }

    private static JSONObject wcApi(Map<String, String> params) throws Exception {
        StringBuilder u = new StringBuilder("https://commons.wikimedia.org/w/api.php?");
        boolean first = true;
        for (Map.Entry<String, String> en : params.entrySet()) {
            if (!first) u.append('&');
            u.append(enc(en.getKey())).append('=').append(enc(en.getValue()));
            first = false;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            Map<String, String> h = hdr2("User-Agent", WC_UA, "Accept", "application/json");
            FetchRes fr = fetchText(u.toString(), 15000, 12 * 1024 * 1024, h);
            if (fr.status >= 200 && fr.status < 300) {
                JSONObject json = new JSONObject(fr.text);
                if (!json.has("error") || json.isNull("error")) return json;
                if (attempt == 0) { Thread.sleep(900); continue; }
                JSONObject err = obj(json, "error");
                String info = err == null ? "error" : pick(err, "info", "code");
                throw new ApiEx(503, "Wikimedia Commons upstream: " + (info.isEmpty() ? "error" : info));
            }
            if ((fr.status == 429 || fr.status >= 500) && attempt == 0) { Thread.sleep(900); continue; }
            throw new ApiEx(502, "Wikimedia Commons upstream " + fr.status);
        }
        throw new ApiEx(503, "Wikimedia Commons upstream");
    }

    private static Map<String, String> wcParams(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static ApiResult commonsResult(Uri uri, String rest) throws Exception {
        if (rest.equals("search")) {
            String queryText = q(uri, "q").trim();
            if (queryText.isEmpty()) throw new ApiEx(400, "q is required");
            int limit = qInt(uri, "limit", 24);
            if (limit < 1) limit = 1;
            if (limit > 50) limit = 50;
            JSONObject rawObj = wcApi(wcParams(
                "action", "query", "format", "json", "formatversion", "2",
                "generator", "search", "gsrsearch", queryText + " filetype:audio",
                "gsrnamespace", "6", "gsrlimit", String.valueOf(Math.min(50, limit * 2)),
                "prop", "imageinfo", "iiprop", "url|size|mime|extmetadata"));
            JSONArray results = new JSONArray();
            JSONObject queryObj = obj(rawObj, "query");
            JSONArray pages = queryObj == null ? null : arr(queryObj, "pages");
            if (pages != null) {
                int added = 0;
                for (int i = 0; i < pages.length() && added < limit; i++) {
                    JSONObject p = pages.optJSONObject(i);
                    if (p == null) continue;
                    JSONArray iiArr = arr(p, "imageinfo");
                    if (iiArr == null || iiArr.length() == 0) continue;
                    JSONObject ii = iiArr.optJSONObject(0);
                    if (ii == null) continue;
                    String mime = s(ii, "mime").toLowerCase(Locale.US);
                    if (mime.equals("audio/midi") || mime.equals("audio/x-midi") || mime.equals("audio/sp-midi")) continue;
                    if (!mime.startsWith("audio/") && !mime.equals("application/ogg")) continue;
                    JSONObject em = obj(ii, "extmetadata");
                    String fileTitle = s(p, "title").replaceFirst("(?i)^File:", "");
                    JSONObject o = new JSONObject();
                    o.put("id", fileTitle);
                    o.put("title", wcCleanTitle(s(p, "title")));
                    o.put("creator", wcArtist(em));
                    o.put("artwork", "");
                    o.put("url", s(ii, "url"));
                    o.put("description", stripHtml(s(obj(em, "ImageDescription"), "value")));
                    o.put("license", stripHtml(s(obj(em, "LicenseShortName"), "value")));
                    o.put("size", lng(ii, "size", 0));
                    o.put("mime", s(ii, "mime"));
                    o.put("source", "commons");
                    results.put(o);
                    added++;
                }
            }
            JSONObject out = new JSONObject();
            out.put("results", results);
            return jsonResult(out);
        }
        if (rest.startsWith("file/")) {
            String fileTitle = rest.substring("file/".length());
            try { fileTitle = Uri.decode(fileTitle); } catch (Exception e) { throw new ApiEx(400, "Invalid file title"); }
            for (int i = 0; i < 2; i++) {
                try {
                    String d = Uri.decode(fileTitle);
                    if (d.equals(fileTitle)) break;
                    fileTitle = d;
                } catch (Exception e) { break; }
            }
            fileTitle = fileTitle.replaceFirst("(?i)^File:", "").trim();
            if (fileTitle.isEmpty() || fileTitle.length() > 300 || fileTitle.contains("<") || fileTitle.contains(">") || fileTitle.contains("\\")) {
                throw new ApiEx(400, "Invalid file title");
            }
            String ft = fileTitle;
            JSONObject rawObj = wcApi(wcParams(
                "action", "query", "format", "json", "formatversion", "2",
                "titles", "File:" + ft, "prop", "imageinfo", "iiprop", "url|size|mime|extmetadata"));
            JSONObject page = new JSONObject();
            JSONObject queryObj = obj(rawObj, "query");
            JSONArray pages = queryObj == null ? null : arr(queryObj, "pages");
            if (pages != null && pages.length() > 0) {
                JSONObject p0 = pages.optJSONObject(0);
                if (p0 != null) page = p0;
            }
            JSONArray iiArr = arr(page, "imageinfo");
            JSONObject ii = iiArr == null || iiArr.length() == 0 ? null : iiArr.optJSONObject(0);
            if (ii == null || s(ii, "url").isEmpty()) throw new ApiEx(404, "Commons file not found");
            JSONObject em = obj(ii, "extmetadata");
            String name = wcCleanTitle(!s(page, "title").isEmpty() ? s(page, "title") : ft);
            JSONObject meta = new JSONObject();
            meta.put("id", "wc:" + ft);
            meta.put("name", name);
            meta.put("author", wcArtist(em));
            meta.put("artwork", "");
            meta.put("genre", stripHtml(s(obj(em, "LicenseShortName"), "value")));
            meta.put("categories", new JSONArray());
            meta.put("episodeCount", 1);
            meta.put("url", s(ii, "descriptionurl"));
            meta.put("description", stripHtml(s(obj(em, "ImageDescription"), "value")));
            meta.put("source", "commons");
            JSONObject ep = new JSONObject();
            ep.put("id", "wc:" + ft + ":0");
            ep.put("podcastId", "wc:" + ft);
            ep.put("podcastName", name);
            ep.put("title", name);
            ep.put("description", "");
            ep.put("artwork", "");
            ep.put("url", s(ii, "url"));
            ep.put("date", "");
            ep.put("duration", 0);
            JSONArray eps = new JSONArray(); eps.put(ep);
            JSONObject out = new JSONObject();
            out.put("podcast", meta);
            out.put("episodes", eps);
            return jsonResult(out);
        }
        throw new ApiEx(404, "Unknown Commons route");
    }

    /* ============================ Castbox (port) ============================ */

    private static void cbCollect(Object node, List<JSONObject> out, int depth) {
        if (depth > 6 || out.size() > 60) return;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) cbCollect(a.opt(i), out, depth + 1);
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String title = pick(o, "title", "name");
            String media = pick(o, "cover", "coverUrl", "image", "artwork", "avatarUrl");
            boolean hasId = raw(o, "channelId") != null || raw(o, "id") != null || raw(o, "url") != null;
            if (!title.isEmpty() && (!media.isEmpty() || hasId)) out.add(o);
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) cbCollect(o.opt(keys.next()), out, depth + 1);
        }
    }

    private static ApiResult castboxResult(Uri uri) throws Exception {
        String queryText = q(uri, "q").trim();
        if (queryText.isEmpty()) throw new ApiEx(400, "q is required");
        String apiUrl = "https://castbox.fm/api/search?q=" + enc(queryText) + "&type=podcast";
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", UA_BROWSER);
        h.put("Accept", "application/json");
        h.put("Accept-Language", "fa-IR,fa;q=0.9,en;q=0.8");
        FetchRes fr = fetchText(apiUrl, 12000, 5 * 1024 * 1024, h);
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Castbox upstream " + fr.status);
        Object rawObj;
        try { rawObj = new JSONObject(fr.text); }
        catch (Exception e) {
            try { rawObj = new JSONArray(fr.text); }
            catch (Exception e2) { throw new ApiEx(502, "Castbox returned no JSON data"); }
        }
        List<JSONObject> found = new ArrayList<>();
        cbCollect(rawObj, found, 0);
        List<String> seen = new ArrayList<>();
        JSONArray results = new JSONArray();
        for (JSONObject it : found) {
            String name = pick(it, "title", "name");
            Object keyRaw = raw(it, "id") != null ? raw(it, "id") : raw(it, "channelId") != null ? raw(it, "channelId") : name;
            String key = strVal(keyRaw);
            if (name.isEmpty() || seen.contains(key)) continue;
            seen.add(key);
            JSONObject o = new JSONObject();
            o.put("id", key);
            o.put("name", name);
            o.put("author", pick(it, "author", "creator", "channelTitle"));
            o.put("artwork", pick(it, "cover", "coverUrl", "image", "artwork", "avatarUrl"));
            o.put("description", stripHtml(s(it, "description")));
            o.put("url", pick(it, "url", "link", "webUrl"));
            long ec = lng(it, "episodeCount", 0);
            if (ec == 0) ec = lng(it, "numEpisodes", 0);
            o.put("episodeCount", ec);
            o.put("source", "castbox");
            results.put(o);
            if (results.length() >= 30) break;
        }
        if (results.length() == 0) throw new ApiEx(502, "Castbox returned no parseable results");
        JSONObject out = new JSONObject();
        out.put("results", results);
        return jsonResult(out);
    }

    /* ============================ feedpodcast (port) ============================ */

    private static ApiResult feedPodcastResult(String idParam) throws Exception {
        String id = idParam;
        if (!id.startsWith("feed:")) throw new ApiEx(400, "Invalid id");
        String feedUrl = b64UrlDecode(id.substring(5));
        if (!feedUrl.startsWith("http://") && !feedUrl.startsWith("https://")) throw new ApiEx(400, "Invalid feed");
        FetchRes fr = fetchText(feedUrl, 20000, 32 * 1024 * 1024, null);
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Feed upstream " + fr.status);
        RssParser.ParsedFeed pf = RssParser.parseRssFeed(fr.text, "", feedUrl, "");
        JSONObject meta = new JSONObject();
        String metaName = !pf.name.isEmpty() ? pf.name : feedUrl;
        meta.put("id", id);
        meta.put("name", metaName);
        meta.put("author", pf.author);
        meta.put("artwork", pf.artwork);
        meta.put("feedUrl", feedUrl);
        meta.put("genre", "");
        meta.put("categories", new JSONArray());
        meta.put("episodeCount", pf.episodes.length());
        meta.put("url", pf.link);
        meta.put("description", pf.description);
        meta.put("source", "feed");
        if (pf.transcriptUrl != null && !pf.transcriptUrl.isEmpty()) {
            JSONObject tr = new JSONObject();
            tr.put("url", pf.transcriptUrl);
            tr.put("type", pf.transcriptType == null ? "" : pf.transcriptType);
            meta.put("transcript", tr);
        }
        String pre = "fd" + slugOf(feedUrl) + ":";
        JSONArray eps = new JSONArray();
        for (int i = 0; i < pf.episodes.length(); i++) {
            JSONObject ep = pf.episodes.optJSONObject(i);
            if (ep == null) continue;
            ep.put("id", pre + ep.optString("id", "0"));
            ep.put("podcastId", id);
            ep.put("podcastName", metaName);
            if (s(ep, "artwork").isEmpty()) ep.put("artwork", pf.artwork);
            eps.put(ep);
        }
        JSONObject out = new JSONObject();
        out.put("podcast", meta);
        out.put("episodes", eps);
        return jsonResult(out);
    }

    /* ============================ transcript fetch (port) ============================ */

    private static Double parseTimecode(String tc) {
        if (tc == null) return null;
        Matcher m = Pattern.compile("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})").matcher(tc);
        if (!m.find()) return null;
        try {
            int h = Integer.parseInt(m.group(1));
            int min = Integer.parseInt(m.group(2));
            int sec = Integer.parseInt(m.group(3));
            String msPart = m.group(4);
            while (msPart.length() < 3) msPart += "0";
            double frac = Double.parseDouble(msPart) / 1000.0;
            return h * 3600.0 + min * 60.0 + sec + frac;
        } catch (Exception e) { return null; }
    }

    private static JSONObject cue(Double start, Double end, String text) throws Exception {
        JSONObject o = new JSONObject();
        o.put("start", start == null ? JSONObject.NULL : start);
        o.put("end", end == null ? JSONObject.NULL : end);
        o.put("text", text);
        return o;
    }

    private static JSONArray parseSubtitles(String text) throws Exception {
        JSONArray cues = new JSONArray();
        String norm = text.replace("\r\n", "\n");
        for (String block : norm.split("\n{2,}")) {
            List<String> lines = new ArrayList<>();
            for (String ln : block.split("\n")) {
                String t = ln.trim();
                if (!t.isEmpty()) lines.add(t);
            }
            int ti = -1;
            for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains("-->")) { ti = i; break; }
            if (ti < 0) continue;
            String[] parts = lines.get(ti).split("-->", -1);
            if (parts.length < 2) continue;
            StringBuilder txt = new StringBuilder();
            for (int i = ti + 1; i < lines.size(); i++) {
                if (txt.length() > 0) txt.append(' ');
                txt.append(lines.get(i));
            }
            String clean = stripHtml(txt.toString());
            if (!clean.isEmpty()) cues.put(cue(parseTimecode(parts[0]), parseTimecode(parts[1]), clean));
        }
        return cues;
    }

    private static JSONArray parseTranscriptJson(Object rawObj) throws Exception {
        JSONArray cues = new JSONArray();
        JSONArray arr = null;
        if (rawObj instanceof JSONArray) arr = (JSONArray) rawObj;
        else if (rawObj instanceof JSONObject) {
            JSONObject o = (JSONObject) rawObj;
            arr = arr(o, "transcripts");
            if (arr == null) arr = arr(o, "segments");
            if (arr == null) arr = arr(o, "items");
        }
        if (arr == null) return cues;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            Object st = raw(it, "start");
            Object en = raw(it, "end");
            Double start = st instanceof Number ? ((Number) st).doubleValue() : parseTimecode(st == null ? null : String.valueOf(st));
            Double end = en instanceof Number ? ((Number) en).doubleValue() : parseTimecode(en == null ? null : String.valueOf(en));
            String txt = stripHtml(pick(it, "text", "caption"));
            if (!txt.isEmpty()) cues.put(cue(start, end, txt));
        }
        return cues;
    }

    private static ApiResult transcriptResult(Uri uri) throws Exception {
        String u = q(uri, "url");
        if (!u.startsWith("http://") && !u.startsWith("https://")) throw new ApiEx(400, "Invalid url");
        FetchRes fr = fetchText(u, 15000, 8 * 1024 * 1024, hdr("Accept", "application/json,text/vtt,text/plain,*/*"));
        if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Transcript upstream " + fr.status);
        String text = fr.text == null ? "" : fr.text;
        String trimmed = text.trim();
        JSONArray cues = new JSONArray();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                Object parsed = trimmed.startsWith("[") ? new JSONArray(text) : new JSONObject(text);
                cues = parseTranscriptJson(parsed);
            } catch (Exception e) { cues = new JSONArray(); }
        }
        if (cues.length() == 0) cues = parseSubtitles(text);
        if (cues.length() == 0) {
            for (String ln : text.split("\n")) {
                String clean = stripHtml(ln);
                if (!clean.isEmpty()) cues.put(cue(null, null, clean));
            }
        }
        JSONObject out = new JSONObject();
        out.put("cues", cues);
        return jsonResult(out);
    }

    /* ============================ dictionary (port) ============================ */

    private static final class DictHolder {
        volatile String phonetic = "", audio = "", def1 = "", ex1 = "", def2 = "", ex2 = "", translation = "";
    }

    private static String googleTranslate(String text, String from, String to) {
        try {
            String sl = from.equals("zh") ? "zh-CN" : from;
            String tl = to.equals("zh") ? "zh-CN" : to;
            FetchRes fr = fetchText("https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + enc(sl) + "&tl=" + enc(tl) + "&dt=t&q=" + enc(text), 10000, 1024 * 1024, null);
            JSONArray root = new JSONArray(fr.text);
            JSONArray segs = root.optJSONArray(0);
            if (segs == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segs.length(); i++) {
                JSONArray seg = segs.optJSONArray(i);
                if (seg != null) sb.append(seg.optString(0, ""));
            }
            return sb.toString().trim();
        } catch (Exception ignored) { return ""; }
    }

    private static ApiResult translateResult(Uri uri) throws Exception {
        String text = q(uri, "text");
        String from = q(uri, "from");
        String to = q(uri, "to");
        if (from.isEmpty()) from = "en";
        if (to.isEmpty()) to = "fa";
        if (text.length() > 800) text = text.substring(0, 800);
        String outText = "";
        if (!text.trim().isEmpty()) {
            outText = googleTranslate(text, from, to); // Google first: more natural, no daily quota wall
            if (outText.isEmpty()) {
                try {
                    FetchRes fr = fetchText("https://api.mymemory.translated.net/get?q=" + enc(text) + "&langpair=" + enc(from + "|" + to), 10000, 1024 * 1024, null);
                    JSONObject rawObj = new JSONObject(fr.text);
                    JSONObject rd = obj(rawObj, "responseData");
                    String tr = rd == null ? "" : s(rd, "translatedText").trim();
                    if (!tr.isEmpty()
                            && !Pattern.compile("MYMEMORY WARNING|INVALID|QUERY LENGTH|NO QUERY", Pattern.CASE_INSENSITIVE).matcher(tr).find()) {
                        outText = tr;
                    }
                } catch (Exception ignored) {}
            }
        }
        JSONObject out = new JSONObject();
        out.put("text", outText);
        ApiResult r = new ApiResult();
        r.body = out.toString().getBytes("UTF-8");
        return r;
    }

    private static ApiResult dictResult(Uri uri) throws Exception {
        String word = q(uri, "word").trim();
        if (word.length() > 80) word = word.substring(0, 80);
        final String from = q(uri, "from").equals("fa") ? "fa" : "en";
        final String to = q(uri, "to").equals("fa") ? "fa" : "en";
        if (word.isEmpty()) throw new ApiEx(400, "word is required");
        final String w = word;
        final DictHolder h = new DictHolder();

        Thread t1 = null;
        if (from.equals("en")) {
            t1 = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        FetchRes fr = fetchText("https://api.dictionaryapi.dev/api/v2/entries/en/" + enc(w), 10000, 2 * 1024 * 1024, null);
                        JSONArray arrj = new JSONArray(fr.text);
                        JSONObject e = arrj.length() > 0 ? arrj.optJSONObject(0) : null;
                        if (e != null) {
                            h.phonetic = s(e, "phonetic");
                            JSONArray phs = arr(e, "phonetics");
                            if (phs != null) {
                                for (int i = 0; i < phs.length(); i++) {
                                    JSONObject ph = phs.optJSONObject(i);
                                    if (ph == null) continue;
                                    if (h.phonetic.isEmpty() && !s(ph, "text").isEmpty()) h.phonetic = s(ph, "text");
                                    if (h.audio.isEmpty() && !s(ph, "audio").isEmpty()) h.audio = s(ph, "audio");
                                }
                            }
                            JSONArray meanings = arr(e, "meanings");
                            JSONObject m0 = meanings == null || meanings.length() == 0 ? null : meanings.optJSONObject(0);
                            JSONArray defs = m0 == null ? null : arr(m0, "definitions");
                            JSONObject d0 = defs == null || defs.length() == 0 ? null : defs.optJSONObject(0);
                            if (d0 != null) {
                                h.def1 = s(d0, "definition");
                                h.ex1 = s(d0, "example");
                            }
                        }
                    } catch (Exception ignored) {}
                }
            });
        }
        Thread t2 = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String host = from.equals("fa") ? "fa.wiktionary.org" : "en.wiktionary.org";
                    FetchRes fr = fetchText("https://" + host + "/api/rest_v1/page/definition/" + enc(w), 10000, 2 * 1024 * 1024, hdr("User-Agent", UA_DEFAULT));
                    JSONObject rawObj = new JSONObject(fr.text);
                    JSONArray senses = arr(rawObj, from);
                    JSONObject s0 = senses == null || senses.length() == 0 ? null : senses.optJSONObject(0);
                    JSONArray defs = s0 == null ? null : arr(s0, "definitions");
                    JSONObject d0 = defs == null || defs.length() == 0 ? null : defs.optJSONObject(0);
                    if (d0 != null) {
                        h.def2 = stripHtml(s(d0, "definition"));
                        JSONArray exs = arr(d0, "examples");
                        JSONObject ex0 = exs == null || exs.length() == 0 ? null : exs.optJSONObject(0);
                        if (ex0 != null) h.ex2 = stripHtml(s(ex0, "example"));
                    }
                } catch (Exception ignored) {}
            }
        });
        Thread t3 = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String tr = googleTranslate(w, from, to);
                    if (tr.isEmpty()) {
                        FetchRes fr = fetchText("https://api.mymemory.translated.net/get?q=" + enc(w) + "&langpair=" + enc(from + "|" + to), 10000, 1024 * 1024, null);
                        JSONObject rawObj = new JSONObject(fr.text);
                        JSONObject rd = obj(rawObj, "responseData");
                        tr = rd == null ? "" : s(rd, "translatedText").trim();
                    }
                    if (!tr.isEmpty()
                        && !Pattern.compile("MYMEMORY WARNING|INVALID|QUERY LENGTH|NO QUERY", Pattern.CASE_INSENSITIVE).matcher(tr).find()
                        && !tr.equalsIgnoreCase(w)) {
                        h.translation = tr;
                    }
                } catch (Exception ignored) {}
            }
        });
        if (t1 != null) t1.start();
        t2.start(); t3.start();
        try {
            if (t1 != null) t1.join(12000);
            t2.join(12000); t3.join(12000);
        } catch (InterruptedException ignored) {}

        JSONObject out = new JSONObject();
        out.put("word", w);
        out.put("from", from);
        out.put("to", to);
        out.put("phonetic", h.phonetic);
        out.put("audio", h.audio);
        out.put("definition", !h.def1.isEmpty() ? h.def1 : h.def2);
        out.put("example", !h.ex1.isEmpty() ? h.ex1 : h.ex2);
        out.put("translation", h.translation);
        return jsonResult(out);
    }

    /* ============================ Tatoeba (port) ============================ */

    private static String tatoebaCode(String p) {
        switch (p == null ? "" : p) {
            case "en": return "eng"; case "fa": return "pes"; case "de": return "deu";
            case "fr": return "fra"; case "es": return "spa"; case "it": return "ita";
            case "pt": return "por"; case "ru": return "rus"; case "ja": return "jpn";
            case "ko": return "kor"; case "zh": return "cmn"; case "ar": return "ara";
            case "tr": return "tur"; default: return null;
        }
    }

    private static ApiResult tatoebaResult(Uri uri) throws Exception {
        String fromParam = q(uri, "from");
        if (fromParam.isEmpty()) fromParam = "en";
        String toParam = q(uri, "to");
        if (toParam.isEmpty()) toParam = "fa";
        String from2 = tatoebaCode(fromParam) != null ? fromParam : "en";
        String to2 = (tatoebaCode(toParam) != null && !tatoebaCode(toParam).equals(tatoebaCode(from2)))
            ? toParam : (from2.equals("en") ? "fa" : "en");
        String from = tatoebaCode(from2), to = tatoebaCode(to2);
        FetchRes fr;
        JSONObject data;
        try {
            String qs = "lang=" + enc(from) + "&trans%3Alang=" + enc(to) + "&trans%3Ais_direct=yes&sort=random&limit=5&showtrans=matching";
            fr = fetchText("https://api.tatoeba.org/v1/sentences?" + qs, 10000, 2 * 1024 * 1024,
                hdr2("User-Agent", "NavaPodcast/1.0", "Accept", "application/json"));
            if (fr.status < 200 || fr.status >= 300) throw new ApiEx(502, "Tatoeba unavailable");
            data = new JSONObject(fr.text);
        } catch (ApiEx e) {
            throw e;
        } catch (Exception e) {
            throw new ApiEx(502, "Tatoeba unavailable");
        }
        JSONArray sentences = arr(data, "data");
        if (sentences == null) sentences = arr(data, "sentences");
        if (sentences != null) {
            for (int i = 0; i < sentences.length(); i++) {
                JSONObject it = sentences.optJSONObject(i);
                if (it == null || s(it, "text").isEmpty()) continue;
                JSONObject sentence = new JSONObject();
                Object sid = raw(it, "id");
                sentence.put("id", sid == null ? JSONObject.NULL : sid instanceof Number ? ((Number) sid).longValue() : sid);
                sentence.put("lang", !s(it, "lang").isEmpty() ? s(it, "lang") : from);
                sentence.put("text", s(it, "text"));
                JSONObject translation = null;
                JSONArray trs = arr(it, "translations");
                if (trs != null) {
                    JSONObject found = null;
                    for (int j = 0; j < trs.length(); j++) {
                        JSONObject tr = trs.optJSONObject(j);
                        if (tr != null && to.equals(s(tr, "lang")) && !s(tr, "text").isEmpty()) { found = tr; break; }
                    }
                    if (found == null) {
                        for (int j = 0; j < trs.length(); j++) {
                            JSONObject tr = trs.optJSONObject(j);
                            if (tr != null && !s(tr, "text").isEmpty()) { found = tr; break; }
                        }
                    }
                    if (found != null) {
                        translation = new JSONObject();
                        Object tid = raw(found, "id");
                        translation.put("id", tid == null ? JSONObject.NULL : tid instanceof Number ? ((Number) tid).longValue() : tid);
                        translation.put("lang", !s(found, "lang").isEmpty() ? s(found, "lang") : to);
                        translation.put("text", s(found, "text"));
                    }
                }
                JSONObject out = new JSONObject();
                out.put("sentence", sentence);
                out.put("translation", translation == null ? JSONObject.NULL : translation);
                return jsonResult(out);
            }
        }
        throw new ApiEx(404, "No example sentences found");
    }

    /* ============================ audio proxy (direct, port) ============================ */

    private static ApiResult audio(Uri uri, Map<String, String> reqHeaders) {
        String target = uri.getQueryParameter("url");
        if (target == null || target.isEmpty()) return errorResult(400, "url is required");
        URL current;
        try {
            current = new URL(target);
        } catch (Exception e) {
            return errorResult(400, "Invalid url");
        }
        String proto = current.getProtocol();
        if (!proto.equals("http") && !proto.equals("https")) return errorResult(400, "Only http(s) audio URLs are allowed");
        int redirects = 0;
        while (true) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) current.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(180000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", UA_DEFAULT);
                conn.setRequestProperty("Accept", "audio/*, */*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (reqHeaders != null) {
                    String range = reqHeaders.get("Range");
                    if (range == null) range = reqHeaders.get("range");
                    if (range != null) conn.setRequestProperty("Range", range);
                }
                int status = conn.getResponseCode();
                if ((status == 301 || status == 302 || status == 303 || status == 307 || status == 308)
                    && conn.getHeaderField("Location") != null && redirects < 12) {
                    redirects++;
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    current = new URL(current, loc);
                    continue;
                }
                InputStream body = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (body == null) body = new ByteArrayInputStream(new byte[0]);
                String ct = conn.getContentType();
                String mime = "audio/mpeg";
                if (ct != null && !ct.trim().isEmpty()) {
                    int semi = ct.indexOf(';');
                    mime = (semi >= 0 ? ct.substring(0, semi) : ct).trim();
                    if (mime.isEmpty()) mime = "audio/mpeg";
                }
                Map<String, String> rh = new HashMap<>();
                for (String hn : new String[]{"Content-Length", "Content-Range", "Accept-Ranges", "Cache-Control", "Content-Encoding", "ETag", "Last-Modified"}) {
                    String v = conn.getHeaderField(hn);
                    if (v != null) rh.put(hn, v);
                }
                ApiResult r = new ApiResult();
                r.status = status;
                r.mime = mime;
                r.stream = body;
                r.headers = rh;
                r.cacheable = false;
                return r;
            } catch (Exception e) {
                if (conn != null) conn.disconnect();
                String m = e.getMessage() == null ? "upstream error" : e.getMessage();
                return errorResult(502, "Upstream audio error: " + m);
            }
        }
    }
}
