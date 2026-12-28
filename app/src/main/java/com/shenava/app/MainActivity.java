package com.shenava.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import org.json.JSONObject;
import java.util.ArrayList;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Shenava native shell.
 *
 * The complete web app (HTML/CSS/JS/icons) is bundled in assets/www and
 * served locally for the virtual https origin https://app.shenava.local,
 * so the app always opens instantly — even when the backend tunnel is
 * briefly down. Requests below /api/ on that origin are proxied by
 * shouldInterceptRequest to the remote server (BuildConfig.APP_URL),
 * which is the single place to change when the server address changes.
 */
public class MainActivity extends Activity {
    private static final String LOCAL_HOST = "app.shenava.local";
    private static final String LOCAL_URL = "https://" + LOCAL_HOST + "/";

    private WebView web;
    private ProgressBar progress;
    private LinearLayout errorLayout;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#212121"));

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setSupportZoom(true);
        // Some podcast artwork/enclosures are plain http; the web app upgrades
        // what it can and falls back to the /api/audio proxy. Allow those
        // subresources instead of silently blocking all playback.
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String host = request.getUrl().getHost();
                if (host == null || host.equals(LOCAL_HOST)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl())); } catch (Exception ignored) {}
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return null;
                if (LOCAL_HOST.equals(uri.getHost())) {
                    String path = uri.getPath();
                    if (path == null || path.isEmpty()) path = "/";
                    if (path.startsWith("/api/")) {
                        return proxyApi(request, uri);
                    }
                    return serveAsset(path);
                }
                // External media: serve from the on-disk cache when available,
                // otherwise fetch once and store (images fully, audio via tee).
                try {
                    String ua = web.getSettings().getUserAgentString();
                    if (MediaCache.isImageRequest(request, uri)) {
                        return MediaCache.serveImage(MainActivity.this.getApplicationContext(), request, ua);
                    }
                    if (MediaCache.isAudioRequest(request, uri)) {
                        return MediaCache.serveAudio(MainActivity.this.getApplicationContext(), uri.toString(), request.getRequestHeaders(), ua);
                    }
                } catch (Exception ignored) {}
                return null;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    view.stopLoading();
                    web.setVisibility(View.GONE);
                    errorLayout.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                errorLayout.setVisibility(View.GONE);
                web.setVisibility(View.VISIBLE);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // Renderer was killed (usually low memory): reload the local shell.
                view.post(() -> web.loadUrl(LOCAL_URL));
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                boolean audio = false;
                String[] resources = request.getResources();
                if (resources != null) {
                    for (String r : resources) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) audio = true;
                    }
                }
                if (!audio) { request.deny(); return; }
                ensureMicPermission(
                    () -> request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE}),
                    () -> request.deny());
            }
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 6);
        pp.gravity = Gravity.TOP;
        root.addView(progress, pp);

        errorLayout = buildErrorLayout();
        root.addView(errorLayout, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web.addJavascriptInterface(new NativeBridge(), "ShenavaNative");
        setContentView(root);
        web.loadUrl(LOCAL_URL);
    }

    /** Serve a bundled file from assets/www for the local virtual origin. */
    private WebResourceResponse serveAsset(String path) {
        String clean = path;
        while (clean.contains("..")) clean = clean.replace("..", "");
        String rel = clean.equals("/") ? "index.html" : clean.replaceFirst("^/", "");
        if (rel.isEmpty()) rel = "index.html";
        // Extension-less routes are SPA entries: always the shell.
        boolean looksLikeFile = rel.contains(".");
        String assetPath = "www/" + (looksLikeFile ? rel : "index.html");
        try {
            InputStream in = getAssets().open(assetPath);
            return new WebResourceResponse(mimeFor(rel), "UTF-8", in);
        } catch (IOException e) {
            byte[] body = new byte[0];
            return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(body));
        }
    }

    private static String mimeFor(String rel) {
        String lower = rel.toLowerCase();
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "text/javascript";
        if (lower.endsWith(".json") || lower.endsWith(".webmanifest")) return "application/json";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    /** Forward an /api/* call from the local origin to the real server. */
    private WebResourceResponse proxyApi(WebResourceRequest request, Uri uri) {
        // On-device API (no hosting needed): NativeApi answers /api/* directly
        // from the public upstreams. Transcription stays on the optional
        // remote server below (Whisper cannot run in a WebView); if that
        // server is unreachable the web app falls back to browser STT.
        String reqPath = uri.getPath() == null ? "" : uri.getPath();
        if (reqPath.equals("/api/audio")) {
            try {
                String target = uri.getQueryParameter("url");
                if (target != null && !target.isEmpty()) {
                    WebResourceResponse cached = MediaCache.serveAudio(getApplicationContext(), target,
                        request.getRequestHeaders(), web.getSettings().getUserAgentString());
                    if (cached != null) return cached;
                }
            } catch (Exception ignored) {}
        }
        if (!reqPath.startsWith("/api/transcribe")) {
            try {
                WebResourceResponse nativeResp = NativeApi.handle(uri, request.getRequestHeaders(), this);
                if (nativeResp != null) return nativeResp;
            } catch (Exception ignored) {}
        }
        String base = BuildConfig.APP_URL;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String target = base + uri.getPath();
        if (uri.getEncodedQuery() != null) target += "?" + uri.getEncodedQuery();

        String path = uri.getPath() == null ? "" : uri.getPath();
        boolean isAudio = path.startsWith("/api/audio");
        boolean isGet = "GET".equalsIgnoreCase(request.getMethod());
        int attempts = (isGet && !isAudio) ? 6 : 1;

        for (int attempt = 0; attempt < attempts; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(target).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(isAudio ? 180000 : 30000);
                conn.setRequestMethod(request.getMethod());
                // Ask for identity encoding: we stream the raw body to the
                // WebView, which should not have to guess about gzip.
                conn.setRequestProperty("Accept-Encoding", "identity");
                Map<String, String> reqHeaders = request.getRequestHeaders();
                if (reqHeaders != null) {
                    for (String h : new String[]{"Range", "Accept", "Content-Type", "If-None-Match", "If-Modified-Since"}) {
                        String v = reqHeaders.get(h);
                        if (v != null) conn.setRequestProperty(h, v);
                    }
                }
                if (!isGet) {
                    // The web app sends body-less POSTs (params travel in the
                    // query string); declare an empty body explicitly.
                    conn.setDoOutput(true);
                    conn.getOutputStream().close();
                }

                int status = conn.getResponseCode();
                if (status == 530 && attempt + 1 < attempts) {
                    // Cloudflare answers 530 while the quick tunnel re-registers
                    // its edge connection (usually ~20s). Wait and retry instead
                    // of surfacing a dead-end error to the app.
                    try { InputStream es = conn.getErrorStream(); if (es != null) es.close(); } catch (Exception ignored) {}
                    conn.disconnect();
                    try { Thread.sleep(2000L * (attempt + 1)); } catch (InterruptedException ignored) {}
                    continue;
                }
                InputStream body = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (body == null) body = new ByteArrayInputStream(new byte[0]);

                String contentType = conn.getContentType();
                String mime = "application/octet-stream";
                if (contentType != null) {
                    int semi = contentType.indexOf(';');
                    mime = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
                }
                Map<String, String> respHeaders = new HashMap<>();
                for (String h : new String[]{"Content-Length", "Content-Range", "Accept-Ranges",
                        "Cache-Control", "Content-Encoding", "ETag", "Last-Modified"}) {
                    String v = conn.getHeaderField(h);
                    if (v != null) respHeaders.put(h, v);
                }
                String encoding = (mime.startsWith("audio/") || mime.startsWith("video/") || mime.startsWith("image/")) ? null : "UTF-8";
                // NOTE: conn (and its socket) stays alive via `body` until the
                // WebView finishes consuming the stream.
                return new WebResourceResponse(mime, encoding, status, conn.getResponseMessage(), respHeaders, body);
            } catch (Exception e) {
                if (conn != null) conn.disconnect();
                if (attempt + 1 < attempts) {
                    try { Thread.sleep(1200L * (attempt + 1)); } catch (InterruptedException ignored) {}
                    continue;
                }
                byte[] msg = "{\"error\":\"اتصال به سرور برقرار نشد\"}".getBytes(StandardCharsets.UTF_8);
                return new WebResourceResponse("application/json", "UTF-8", 502, "Bad Gateway",
                        new HashMap<>(), new ByteArrayInputStream(msg));
            }
        }
        byte[] msg = "{\"error\":\"اتصال به سرور برقرار نشد\"}".getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse("application/json", "UTF-8", 502, "Bad Gateway",
                new HashMap<>(), new ByteArrayInputStream(msg));
    }

    private LinearLayout buildErrorLayout() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(48, 48, 48, 48);
        box.setVisibility(View.GONE);
        TextView msg = new TextView(this);
        msg.setText(R.string.load_error);
        msg.setTextSize(16);
        msg.setGravity(Gravity.CENTER);
        box.addView(msg);
        Button retry = new Button(this);
        retry.setText(R.string.retry);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 40;
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        retry.setLayoutParams(lp);
        retry.setOnClickListener(v -> {
            errorLayout.setVisibility(View.GONE);
            web.setVisibility(View.VISIBLE);
            web.loadUrl(LOCAL_URL);
        });
        box.addView(retry);
        return box;
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    /* ---- On-device speech recognition (transcript engine in the APK) + cache bridge ---- */
    private static final int REQ_RECORD_AUDIO = 4201;
    private SpeechRecognizer recognizer;
    private boolean sttRunning = false;
    private String sttLangTag = "en-US";
    private int sttErrors = 0;
    private Runnable pendingMicGranted;
    private Runnable pendingMicDenied;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private void ensureMicPermission(Runnable onGranted, Runnable onDenied) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onGranted.run();
            return;
        }
        pendingMicGranted = onGranted;
        pendingMicDenied = onDenied;
        mainHandler.post(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_RECORD_AUDIO) return;
        Runnable g = pendingMicGranted, d = pendingMicDenied;
        pendingMicGranted = null; pendingMicDenied = null;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && g != null) g.run();
        else if (!granted && d != null) d.run();
    }

    private void sttEmitResult(String text, boolean isFinal) {
        if (web == null) return;
        String js = "window.__navaSTT&&window.__navaSTT.onResult(" + JSONObject.quote(text) + "," + (isFinal ? "true" : "false") + ")";
        web.evaluateJavascript(js, null);
    }

    private void sttEmitError(String code) {
        if (web == null) return;
        web.evaluateJavascript("window.__navaSTT&&window.__navaSTT.onError(" + JSONObject.quote(code) + ")", null);
    }

    private void sttScheduleRestart() {
        mainHandler.postDelayed(() -> { if (sttRunning) sttStartListening(); }, 350);
    }

    private void sttStartListening() {
        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                recognizer.setRecognitionListener(sttListener);
            }
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, sttLangTag);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            recognizer.startListening(intent);
        } catch (Exception e) {
            sttScheduleRestart();
        }
    }

    private void sttDestroy() {
        try { if (recognizer != null) recognizer.destroy(); } catch (Exception ignored) {}
        recognizer = null;
    }

    private final RecognitionListener sttListener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle params) { sttErrors = 0; }
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onError(int error) {
            if (!sttRunning) return;
            sttErrors++;
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                sttRunning = false; sttDestroy(); sttEmitError("mic-denied"); return;
            }
            if (sttErrors >= 6) {
                sttRunning = false; sttDestroy(); sttEmitError("error"); return;
            }
            sttScheduleRestart();
        }
        @Override public void onResults(Bundle results) {
            sttErrors = 0;
            ArrayList<String> matches = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (matches != null && !matches.isEmpty()) sttEmitResult(matches.get(0), true);
            if (sttRunning) sttScheduleRestart();
        }
        @Override public void onPartialResults(Bundle partialResults) {
            ArrayList<String> matches = partialResults == null ? null : partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (matches != null && !matches.isEmpty()) sttEmitResult(matches.get(0), false);
        }
        @Override public void onEvent(int eventType, Bundle params) {}
    };

    private final class NativeBridge {
        @JavascriptInterface
        public boolean startSTT(String lang) {
            if (!SpeechRecognizer.isRecognitionAvailable(MainActivity.this)) return false;
            sttLangTag = (lang == null || lang.isEmpty()) ? "en-US" : lang;
            sttRunning = true;
            sttErrors = 0;
            ensureMicPermission(
                () -> mainHandler.post(() -> { if (sttRunning) sttStartListening(); }),
                () -> { sttRunning = false; sttEmitError("mic-denied"); });
            return true;
        }
        @JavascriptInterface
        public void stopSTT() {
            sttRunning = false;
            mainHandler.post(() -> sttDestroy());
        }
        @JavascriptInterface
        public String cacheSizesJson() {
            return MediaCache.sizesJson(getApplicationContext());
        }
        @JavascriptInterface
        public boolean clearCache(String kind) {
            return MediaCache.clear(getApplicationContext(), kind);
        }

        @JavascriptInterface public void whisperTranscribeAsync(final String url, final String epId, final String lang, final double startSec) {
            whisperTranscribeAsync(url, epId, lang, startSec, 0);
        }

        @JavascriptInterface public void whisperTranscribeAsync(final String url, final String epId, final String lang, final double startSec, final double resumeHintSec) {
            final android.webkit.WebView wv = web;
            WhisperNative.start(getApplicationContext(), url, lang, epId, (long) startSec, resumeHintSec, new WhisperNative.Listener() {
                @Override public void onProgress(final String stage, final int pct) {
                    if (wv != null) wv.post(new Runnable() { @Override public void run() {
                        try { wv.evaluateJavascript("window.__navaWhisperProgress && window.__navaWhisperProgress('" + stage + "'," + pct + ")", null); } catch (Exception ignored) {}
                    }});
                }
                @Override public void onCues(final String json) {
                    if (wv != null) wv.post(new Runnable() { @Override public void run() {
                        try { wv.evaluateJavascript("window.__navaWhisperCues && window.__navaWhisperCues(" + org.json.JSONObject.quote(json) + ")", null); } catch (Exception ignored) {}
                    }});
                }
                @Override public void onDone(final String json) {
                    if (wv != null) wv.post(new Runnable() { @Override public void run() {
                        try { wv.evaluateJavascript("window.__navaWhisper && window.__navaWhisper(" + org.json.JSONObject.quote(json) + ")", null); } catch (Exception ignored) {}
                    }});
                }
            });
        }

        @JavascriptInterface public void whisperCancel() {
            WhisperNative.cancel();
        }

        @JavascriptInterface public String whisperModelStatus() {
            return WhisperNative.modelStatus(getApplicationContext());
        }
    }

    @Override
    protected void onDestroy() {
        sttRunning = false;
        sttDestroy();
        if (web != null) { web.destroy(); }
        super.onDestroy();
    }
}
