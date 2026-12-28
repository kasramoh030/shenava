package com.shenava.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import android.util.Xml;

import java.io.StringReader;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Faithful port of server.js parseRssFeed()/helpers (stripHtml,
 * httpsifyAudioUrl, parseItunesDuration, hash31) so the native app can
 * read podcast RSS feeds directly without any backend.
 */
final class RssParser {

    static final class ParsedFeed {
        String name = "", author = "", artwork = "", description = "", link = "";
        String transcriptUrl = null, transcriptType = "";
        JSONArray episodes = new JSONArray();
    }

    private RssParser() {}

    /* ---------------- shared text helpers (port of server.js) ---------------- */

    static String stripHtml(String html) {
        if (html == null) return "";
        String v = html.replaceAll("<[^>]*>", " ");
        v = v.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
             .replace("&gt;", ">").replace("&quot;", "\"").replace("&#0?39;", "'");
        v = decodeNumericEntities(v);
        return v.replaceAll("\\s+", " ").trim();
    }

    private static String decodeNumericEntities(String s) {
        String out = s;
        try {
            Matcher m = Pattern.compile("&#x([0-9a-fA-F]+);").matcher(out);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String rep;
                try { rep = String.valueOf((char) Integer.parseInt(m.group(1), 16)); }
                catch (Exception e) { rep = m.group(0); }
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            }
            m.appendTail(sb);
            out = sb.toString();
            m = Pattern.compile("&#(\\d+);").matcher(out);
            sb = new StringBuffer();
            while (m.find()) {
                String rep;
                try { rep = String.valueOf((char) Integer.parseInt(m.group(1))); }
                catch (Exception e) { rep = m.group(0); }
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            }
            m.appendTail(sb);
            out = sb.toString();
        } catch (Exception ignored) {}
        return out;
    }

    static String httpsifyAudioUrl(String u) {
        if (u == null || u.isEmpty()) return u;
        if (u.startsWith("http://media.blubrry.com/")) return "https://" + u.substring(7);
        if (u.startsWith("http://open.live.bbc.co.uk/mediaselector/")) {
            return ("https://" + u.substring(7)).replace("/proto/http/", "/proto/https/");
        }
        if (Pattern.compile("^http://([\\w-]+\\.)*bbc\\.co\\.uk/", Pattern.CASE_INSENSITIVE).matcher(u).find()) {
            return "https://" + u.substring(7);
        }
        return u;
    }

    static long parseItunesDuration(String v) {
        if (v == null || v.isEmpty()) return 0;
        v = v.trim();
        if (v.matches("\\d+")) {
            try { return Long.parseLong(v) * 1000L; } catch (NumberFormatException e) { return 0; }
        }
        String[] parts = v.split(":");
        long sec = 0;
        for (String p : parts) {
            try { sec = sec * 60 + Long.parseLong(p.trim()); }
            catch (NumberFormatException e) { return 0; }
        }
        return sec * 1000L;
    }

    static int hash31(String str) {
        int h = 5381;
        for (int i = 0; i < str.length(); i++) h = ((h << 5) + h + str.charAt(i));
        return Math.abs(h);
    }

    private static String isoDate(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String v = raw.trim();
        String[] patterns = {
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm:ss",
            "EEE, dd MMM yyyy HH:mm Z",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ssZ",
            "yyyy-MM-dd HH:mm:ss"
        };
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                if (p.endsWith("'Z'")) {
                    TimeZone utc = TimeZone.getTimeZone("UTC");
                    f.setTimeZone(utc);
                }
                Date d = f.parse(v);
                if (d != null) {
                    SimpleDateFormat out = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
                    out.setTimeZone(TimeZone.getTimeZone("UTC"));
                    return out.format(d);
                }
            } catch (Exception ignored) {}
        }
        return "";
    }

    /* ---------------- RSS parsing (port of parseRssFeed) ---------------- */

    private static final class Item {
        String title = "", enclosureUrl = "", encType = "", guid = "", pubDate = "",
               descRaw = "", summaryRaw = "", epArtwork = "", durRaw = "";
        String trUrl = null, trType = "";
    }

    static ParsedFeed parseRssFeed(String xml, String fbName, String fbFeed, String fbLink) throws Exception {
        ParsedFeed out = new ParsedFeed();
        XmlPullParser x = Xml.newPullParser();
        x.setFeature("http://xmlpull.org/v1/doc/features.html#process-namespaces", false);
        x.setInput(new StringReader(xml == null ? "" : xml));

        ArrayDeque<String> tags = new ArrayDeque<>();
        ArrayDeque<StringBuilder> texts = new ArrayDeque<>();
        boolean inItem = false;
        Item item = null;
        String channelTitle = "", chAuthor = "", chArtwork = "", chDesc = "", chSummary = "", chLink = "";
        String chTrUrl = null, chTrType = "";

        int ev = x.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String name = x.getName() == null ? "" : x.getName().toLowerCase(Locale.US);
                tags.push(name);
                texts.push(new StringBuilder());
                if (name.equals("item") && !inItem) {
                    inItem = true;
                    item = new Item();
                } else if (name.equals("enclosure") && inItem && item != null) {
                    item.enclosureUrl = attr(x, "url");
                    item.encType = attr(x, "type");
                } else if (name.equals("itunes:image")) {
                    String href = attr(x, "href");
                    if (inItem && item != null) { if (item.epArtwork.isEmpty()) item.epArtwork = href; }
                    else if (chArtwork.isEmpty()) chArtwork = href;
                } else if (name.equals("podcast:transcript")) {
                    String u = attr(x, "url"), t = attr(x, "type");
                    if (inItem && item != null) { item.trUrl = u; item.trType = t; }
                    else { chTrUrl = u; chTrType = t; }
                }
            } else if (ev == XmlPullParser.TEXT) {
                if (!texts.isEmpty() && x.getText() != null) texts.peek().append(x.getText());
            } else if (ev == XmlPullParser.END_TAG) {
                String name = x.getName() == null ? "" : x.getName().toLowerCase(Locale.US);
                StringBuilder sb = texts.isEmpty() ? new StringBuilder() : texts.pop();
                String parent = "";
                if (!tags.isEmpty()) tags.pop();
                if (!tags.isEmpty()) parent = tags.peek();
                String text = sb.toString().trim();

                if (name.equals("item")) {
                    if (inItem && item != null) {
                        String title = stripHtml(item.title);
                        if (!title.isEmpty() && !item.enclosureUrl.isEmpty()) {
                            JSONObject ep = buildEpisode(item, title, channelTitle, fbName, chArtwork, chTrUrl, chTrType);
                            if (ep != null) out.episodes.put(ep);
                        }
                    }
                    inItem = false;
                    item = null;
                } else if (!inItem) {
                    if (name.equals("title") && channelTitle.isEmpty()) channelTitle = text;
                    else if (name.equals("itunes:author") && chAuthor.isEmpty()) chAuthor = text;
                    else if (name.equals("description") && chDesc.isEmpty()) chDesc = text;
                    else if (name.equals("itunes:summary") && chSummary.isEmpty()) chSummary = text;
                    else if (name.equals("link") && chLink.isEmpty()) chLink = text;
                    else if (name.equals("url") && parent.equals("image") && chArtwork.isEmpty()) chArtwork = text;
                } else if (item != null) {
                    if (name.equals("title")) item.title = text;
                    else if (name.equals("description")) item.descRaw = text;
                    else if (name.equals("itunes:summary")) item.summaryRaw = text;
                    else if (name.equals("guid")) item.guid = text;
                    else if (name.equals("pubdate") || name.equals("dc:date")) item.pubDate = text;
                    else if (name.equals("itunes:duration")) item.durRaw = text;
                }
            }
            ev = x.next();
        }

        out.name = stripHtml(channelTitle.isEmpty() ? (fbName == null ? "" : fbName) : channelTitle);
        out.author = stripHtml(!chAuthor.isEmpty() ? chAuthor : out.name);
        out.artwork = chArtwork;
        String desc = !chDesc.isEmpty() ? chDesc : chSummary;
        out.description = stripHtml(desc);
        out.link = !chLink.isEmpty() ? chLink : (fbLink == null ? "" : fbLink);
        out.transcriptUrl = chTrUrl;
        out.transcriptType = chTrType == null ? "" : chTrType;

        sortEpisodesByDateDesc(out.episodes);
        if (out.episodes.length() > 10000) {
            JSONArray trimmed = new JSONArray();
            for (int i = 0; i < 10000; i++) trimmed.put(out.episodes.get(i));
            out.episodes = trimmed;
        }
        return out;
    }

    private static String attr(XmlPullParser x, String name) {
        String v = x.getAttributeValue(null, name);
        return v == null ? "" : v;
    }

    private static JSONObject buildEpisode(Item item, String title, String channelTitle,
                                           String fbName, String chArtwork,
                                           String chTrUrl, String chTrType) throws JSONException {
        String enclosureUrl = item.enclosureUrl;
        String encType = item.encType == null ? "" : item.encType;
        boolean isVideo = encType.startsWith("video/")
            || Pattern.compile("\\.(mp4|webm|mov|m4v)(\\?|#|$)", Pattern.CASE_INSENSITIVE).matcher(enclosureUrl).find();
        String guid = item.guid.isEmpty() ? enclosureUrl : item.guid;
        String descRaw = !item.descRaw.isEmpty() ? item.descRaw : item.summaryRaw;
        String description = stripHtml(descRaw);
        if (description.length() > 2000) description = description.substring(0, 2000);

        JSONObject ep = new JSONObject();
        ep.put("id", hash31(guid + "|" + enclosureUrl));
        ep.put("podcastId", 0);
        ep.put("podcastName", stripHtml(channelTitle.isEmpty() ? (fbName == null ? "" : fbName) : channelTitle));
        ep.put("title", title);
        ep.put("description", description);
        ep.put("url", httpsifyAudioUrl(enclosureUrl));
        ep.put("artwork", !item.epArtwork.isEmpty() ? item.epArtwork : chArtwork);
        ep.put("date", isoDate(item.pubDate));
        ep.put("duration", parseItunesDuration(item.durRaw));
        if (isVideo) ep.put("video", true);
        String trUrl = item.trUrl != null ? item.trUrl : chTrUrl;
        String trType = item.trUrl != null ? item.trType : chTrType;
        if (trUrl != null && !trUrl.isEmpty()) {
            JSONObject tr = new JSONObject();
            tr.put("url", trUrl);
            tr.put("type", trType == null ? "" : trType);
            ep.put("transcript", tr);
        }
        return ep;
    }

    private static void sortEpisodesByDateDesc(JSONArray eps) throws JSONException {
        // Insertion sort (episodes are few hundred at most; stable + simple).
        for (int i = 1; i < eps.length(); i++) {
            JSONObject cur = eps.optJSONObject(i);
            if (cur == null) continue;
            String curDate = cur.optString("date", "");
            int j = i - 1;
            while (j >= 0) {
                JSONObject prev = eps.optJSONObject(j);
                String prevDate = prev == null ? "" : prev.optString("date", "");
                if (prevDate.compareTo(curDate) >= 0) break;
                eps.put(j + 1, prev);
                j--;
            }
            eps.put(j + 1, cur);
        }
    }
}
