package com.shenava.app;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.HomophoneReplacerConfig;
import com.k2fsa.sherpa.onnx.KaldiModelConfig;
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig;
import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig;
import com.k2fsa.sherpa.onnx.OfflineCtcFstDecoderConfig;
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFunAsrNanoModelConfig;
import com.k2fsa.sherpa.onnx.OfflineMedAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineW2vBertCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig;
import com.k2fsa.sherpa.onnx.QnnConfig;
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

/**
 * On-device Whisper transcription (whisper.cpp via JNI, libshenava_whisper).
 * Downloads the multilingual model once (ggml-base, ~142MB), decodes the
 * episode audio to 16kHz mono PCM with MediaCodec in 240s windows and
 * transcribes each window, so no microphone / speech service is needed.
 */
public class WhisperNative {
    private static final String TAG = "ShenavaWhisper";
    private static final String MODEL_BASE_URL =
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/";
    private static final String MODEL_MULTI = "ggml-base-q8_0.bin";
    private static final long MODEL_MIN_BYTES = 60_000_000L; // base-q8_0 ~77MB, all languages
    private static String loadedModelPath = null;
    private static final int SR = 16000;
    private static final int WINDOW_SEC = 240;
    private static final int OVERLAP_SEC = 5;

    static boolean LIB_OK = false;
    static {
        try { System.loadLibrary("shenava_whisper"); LIB_OK = true; }
        catch (Throwable t) { Log.e(TAG, "loadLibrary failed", t); }
    }

    private static native long nativeInit(String modelPath);
    private static native void nativeFree(long ctx);
    private static native String nativeTranscribe(long ctx, float[] samples, String lang, boolean translate);
    private static native String nativeTranscribeWords(long ctx, float[] samples, String lang, boolean translate);
    private static native int nativeProgress();
    private static native String nativeDetectLang(long ctx, float[] samples);

    private static final Object LOCK = new Object();
    private static long ctx = 0;
    private static volatile boolean busy = false;
    private static volatile boolean cancelled = false;
    // live-progress watcher state (polled from nativeProgress while a window transcribes)
    private static volatile long watchBaseSec = 0;
    private static volatile double watchDurSec = -1;
    private static volatile int watchWindows = 0;
    private static volatile int watchLastPct = 0;

    public static void cancel() { cancelled = true; }

    public interface Listener {
        void onProgress(String stage, int pct); // "model" | "transcribe"
        void onCues(String json);               // incremental cues batch {epId, cues}
        void onDone(String json);
    }

    public static String modelStatus(Context context) {
        if (!LIB_OK) return "unavailable";
        File multi = new File(modelDir(context), MODEL_MULTI);
        return (multi.exists() && multi.length() >= MODEL_MIN_BYTES) ? "ready" : "missing";
    }

    private static File modelDir(Context context) {
        File dir = new File(context.getFilesDir(), "whisper");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File modelFile(Context context) {
        return new File(modelDir(context), MODEL_MULTI);
    }

    public static void start(final Context context, final String audioUrl, final String lang, final String epId, final long startOffsetSec, final double resumeHintSec, final Listener listener) {
        if (!LIB_OK) { listener.onDone(errJson("whisper-lib-unavailable")); return; }
        if (busy) { listener.onDone(errJson("busy")); return; }
        busy = true;
        cancelled = false;
        watchBaseSec = 0; watchDurSec = -1; watchWindows = 0; watchLastPct = 0;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String json = runTranscription(context, audioUrl, lang, epId, startOffsetSec, resumeHintSec, listener);
                    listener.onDone(json);
                } catch (Exception e) {
                    Log.e(TAG, "transcription failed", e);
                    listener.onDone(errJson(String.valueOf(e.getMessage())));
                } finally {
                    busy = false;
                }
            }
        }, "shenava-whisper").start();
    }

    private static String errJson(String msg) {
        try { return new JSONObject().put("ok", false).put("error", msg == null ? "error" : msg).toString(); }
        catch (Exception e) { return "{\"ok\":false,\"error\":\"error\"}"; }
    }

    private static long ensureContext(Context context, Listener listener) throws Exception {
        File model = modelFile(context);
        if (!(model.exists() && model.length() >= MODEL_MIN_BYTES)) {
            downloadModel(model, listener);
        }
        // free obsolete models from earlier versions to reclaim space
        try {
            File dir = modelDir(context);
            new File(dir, "ggml-base.bin").delete();
            new File(dir, "ggml-small.en-q5_1.bin").delete();
            new File(dir, "ggml-small-q5_1.bin").delete();
            new File(dir, "ggml-base.en-q8_0.bin").delete();
        } catch (Exception ignored) {}
        synchronized (LOCK) {
            String path = model.getAbsolutePath();
            if (ctx != 0 && loadedModelPath != null && !loadedModelPath.equals(path)) {
                try { nativeFree(ctx); } catch (Exception ignored) {}
                ctx = 0; loadedModelPath = null;
            }
            if (ctx == 0) {
                ctx = nativeInit(path);
                if (ctx == 0) {
                    model.delete();
                    throw new Exception("model-load-failed");
                }
                loadedModelPath = path;
            }
            return ctx;
        }
    }

    private static void downloadModel(File target, Listener listener) throws Exception {
        String modelUrl = MODEL_BASE_URL + target.getName();
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        if (tmp.exists()) tmp.delete();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(modelUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(120000);
            conn.setRequestProperty("User-Agent", "Shenava/1.0 Android");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("model-http-" + code);
            long total = conn.getContentLengthLong();
            InputStream in = conn.getInputStream();
            OutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[1 << 16];
            long done = 0;
            int pct = 0, n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled) { try { out.close(); } catch (Exception ignored) {} tmp.delete(); throw new Exception("cancelled"); }
                out.write(buf, 0, n);
                done += n;
                int p = total > 0 ? (int) Math.min(99, done * 100 / total) : (int) Math.min(99, done * 100 / 81000000L);
                if (p != pct) { pct = p; listener.onProgress("model", pct); }
            }
            out.flush(); out.close(); in.close();
            if (done < MODEL_MIN_BYTES) { tmp.delete(); throw new Exception("model-small-" + done); }
            if (!tmp.renameTo(target)) throw new Exception("model-rename-failed");
            listener.onProgress("model", 100);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void startProgressWatcher(final Listener listener) {
        new Thread(new Runnable() {
            @Override public void run() {
                while (busy && !cancelled) {
                    try { Thread.sleep(600); } catch (InterruptedException e) { break; }
                    if (!busy || cancelled) break;
                    int p;
                    try { p = nativeProgress(); } catch (Throwable t) { continue; }
                    if (p < 0) p = 0; if (p > 100) p = 100;
                    int pct;
                    double dur = watchDurSec;
                    if (dur > 0) {
                        double pos = watchBaseSec + (WINDOW_SEC * p / 100.0);
                        pct = (int) Math.min(98, pos * 100.0 / dur);
                    } else {
                        pct = (int) Math.min(95, 8 + watchWindows * 9 + p / 10);
                    }
                    if (pct > watchLastPct) {
                        watchLastPct = pct;
                        listener.onProgress("transcribe", pct);
                    }
                }
            }
        }, "shenava-whisper-progress").start();
    }

    private static String runTranscription(Context context, String audioUrl, String lang, String epId, long startOffsetSec, double resumeHintSec, Listener listener) throws Exception {
        long handle = ensureContext(context, listener);
        listener.onProgress("transcribe", 0);

        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(audioUrl);
        int trackIdx = -1;
        MediaFormat format = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) { trackIdx = i; format = f; break; }
        }
        if (trackIdx < 0 || format == null) { extractor.release(); throw new Exception("no-audio-track"); }
        extractor.selectTrack(trackIdx);

        int srcRate = 16000;
        try { srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE); } catch (Exception ignored) {}
        if (srcRate <= 0) srcRate = 16000;
        int channels = 1;
        try { channels = Math.max(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)); } catch (Exception ignored) {}
        long durationUs = -1;
        try { if (format.containsKey(MediaFormat.KEY_DURATION)) durationUs = format.getLong(MediaFormat.KEY_DURATION); } catch (Exception ignored) {}
        double durationSec = durationUs > 0 ? durationUs / 1e6 : -1;
        if (durationSec <= 0) {
            try {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                mmr.setDataSource(audioUrl);
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                mmr.release();
                if (d != null) durationSec = Long.parseLong(d) / 1000.0;
            } catch (Exception ignored) {}
        }
        watchDurSec = durationSec;
        ResumeState rs = loadResume(context, epId, audioUrl, startOffsetSec, resumeHintSec);
        if (rs != null) {
            int initPct = 0;
            if (durationSec > 0) {
                double covered = rs.pass == 1
                        ? Math.max(0, durationSec - rs.offsetSec) + rs.frontierSec
                        : Math.max(0, rs.frontierSec - rs.offsetSec);
                initPct = (int) Math.min(97, covered * 100.0 / durationSec);
            }
            watchLastPct = initPct;
            if (initPct > 0) listener.onProgress("transcribe", initPct);
        }
        startProgressWatcher(listener);
        return transcribeStream(handle, extractor, format, srcRate, channels, durationSec, epId, startOffsetSec, listener, context, rs);
    }

    // ---- resume state: survives process death so a restarted job continues
    // ---- from the frontier instead of re-transcribing from the beginning.
    private static class ResumeState {
        String epId = "";
        String urlHash = "";
        long offsetSec = 0;
        int pass = 0;           // 0 = first pass, 1 = second pass
        double frontierSec = 0; // timeline seconds covered in the current pass
        int eng = 0;            // 0 undecided, 1 whisper, 2 sherpa
    }

    private static File progressFile(Context c) {
        return new File(c.getFilesDir(), "trprog.dat");
    }

    private static String urlHash(String u) {
        return Integer.toHexString(u == null ? 0 : u.hashCode()) + ":" + (u == null ? 0 : u.length());
    }

    private static ResumeState loadResume(Context c, String epId, String url, long reqOffset, double hintSec) {
        File f = progressFile(c);
        if (hintSec <= 0) { // JS holds no partial cues; covered ranges would be lost -> fresh start
            try { f.delete(); } catch (Exception ignored) {}
            return null;
        }
        ResumeState rs = null;
        try {
            if (f.exists() && f.length() > 0 && f.length() < 65536) {
                FileInputStream in = new FileInputStream(f);
                byte[] data = new byte[(int) f.length()];
                int off = 0, n;
                while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) off += n;
                in.close();
                rs = new ResumeState();
                for (String line : new String(data, 0, off, StandardCharsets.UTF_8).split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq), v = line.substring(eq + 1).trim();
                    try {
                        if (k.equals("ep")) rs.epId = v;
                        else if (k.equals("uh")) rs.urlHash = v;
                        else if (k.equals("off")) rs.offsetSec = Long.parseLong(v);
                        else if (k.equals("pass")) rs.pass = Integer.parseInt(v);
                        else if (k.equals("front")) rs.frontierSec = Double.parseDouble(v);
                        else if (k.equals("eng")) rs.eng = Integer.parseInt(v);
                    } catch (Exception ignored) {}
                }
                if (!epId.equals(rs.epId) || !urlHash(url).equals(rs.urlHash)) rs = null;
            }
        } catch (Exception ignored) { rs = null; }
        if (rs == null) {
            rs = new ResumeState();
            rs.epId = epId;
            rs.urlHash = urlHash(url);
            rs.offsetSec = reqOffset;
            rs.pass = 0;
            rs.frontierSec = hintSec;
            rs.eng = 0;
        }
        return rs;
    }

    private static void saveResume(Context c, ResumeState rs) {
        try {
            String s = "ep=" + rs.epId + "\nuh=" + rs.urlHash + "\noff=" + rs.offsetSec
                    + "\npass=" + rs.pass + "\nfront=" + rs.frontierSec + "\neng=" + rs.eng + "\n";
            FileOutputStream o = new FileOutputStream(progressFile(c));
            o.write(s.getBytes(StandardCharsets.UTF_8));
            o.close();
        } catch (Exception ignored) {}
    }

    private static void clearResume(Context c) {
        try { progressFile(c).delete(); } catch (Exception ignored) {}
    }

    // ---- streaming decode + windowed transcription ----


    // ---- segment planning (shared by both engines) ----
    // Atomics: VAD speech spans (0.35s gap rule) further split at sustained
    // energy-level steps; step ratios are kept as boundary scores.
    // Detect units: >=15s speech spans (split only at very strong boundaries)
    // used for per-unit language detection. Decode pieces: <=26s spans that
    // never cross strong boundaries. This keeps every decode short and
    // speech-local, so timestamps stay anchored to real speech even in
    // bilingual podcasts with loud music intros.
    private static class Atomics {
        final List<double[]> segs = new ArrayList<>();
        final Map<Double, Double> scores = new HashMap<>();
    }

    private static class LangProb { String code = ""; double prob = 0; }

    private static class Piece {
        double p0, p1;
        List<double[]> spans;
    }

    private static float[] rmsSeries(float[] samples) {
        final int hop = SR / 100, win = SR / 50;
        if (samples.length < win * 2) return new float[0];
        int nFr = (samples.length - win) / hop + 1;
        float[] rms = new float[nFr];
        for (int i = 0; i < nFr; i++) {
            int off = i * hop;
            double sq = 0; int cnt = 0;
            for (int j = 0; j < win; j += 4) { float v = samples[off + j]; sq += (double) v * v; cnt++; }
            rms[i] = (float) Math.sqrt(sq / Math.max(1, cnt));
        }
        return rms;
    }

    private static double medianOf(float[] a, int from, int to) {
        if (to <= from) return 0;
        float[] cp = Arrays.copyOfRange(a, from, to);
        Arrays.sort(cp);
        return cp[cp.length / 2];
    }

    private static void splitSeg(float[] rms, double s0, double s1, int depth, Atomics out) {
        if (depth > 4 || s1 - s0 < 4) {
            if (s1 - s0 >= 0.25) out.segs.add(new double[]{s0, s1});
            return;
        }
        int a = (int) ((s0 + 1.5) * 100), b = (int) ((s1 - 1.5) * 100);
        if (b <= a) {
            if (s1 - s0 >= 0.25) out.segs.add(new double[]{s0, s1});
            return;
        }
        int best = -1; double bestScore = 0;
        for (int fi = a; fi < b; fi++) {
            double pre = medianOf(rms, Math.max(0, fi - 40), fi);
            double post = medianOf(rms, fi, Math.min(rms.length, fi + 40));
            if (pre <= 0 || post <= 0) continue;
            double r = post / pre;
            double sc = r >= 1 ? r : 1.0 / r;
            if (sc > bestScore) { bestScore = sc; best = fi; }
        }
        if (best >= 0 && bestScore >= 2.2) {
            double t = best * (SR / 100) / (double) SR;
            double tr = Math.round(t * 100) / 100.0;
            out.scores.put(tr, bestScore);
            splitSeg(rms, s0, tr, depth + 1, out);
            splitSeg(rms, tr, s1, depth + 1, out);
        } else if (s1 - s0 >= 0.25) {
            out.segs.add(new double[]{s0, s1});
        }
    }

    private static Atomics atomics(float[] samples) {
        Atomics out = new Atomics();
        float[] rms = rmsSeries(samples);
        if (rms.length == 0) return out;
        final int hop = SR / 100, win = SR / 50;
        float peak = 0;
        for (float r : rms) peak = Math.max(peak, r);
        if (peak <= 0) return out;
        float thr = Math.max(0.006f, peak * 0.06f);
        List<double[]> segs = new ArrayList<>();
        int i = 0, nFr = rms.length;
        while (i < nFr) {
            if (rms[i] < thr) { i++; continue; }
            int start = i, last = i, gap = 0, j = i + 1;
            while (j < nFr) {
                if (rms[j] >= thr) { last = j; gap = 0; }
                else { gap++; if (gap > 35) break; }
                j++;
            }
            double s0 = start * hop / (double) SR, s1 = (last * hop + win) / (double) SR;
            if (s1 - s0 >= 0.25) segs.add(new double[]{s0, s1});
            i = Math.max(j, last + 1);
        }
        for (double[] sg : segs) splitSeg(rms, sg[0], sg[1], 0, out);
        return out;
    }

    private static boolean isHard(List<double[]> atom, int idx, Map<Double, Double> scores, double ratio) {
        double a = atom.get(idx)[0];
        Double sc = scores.get(Math.round(a * 100) / 100.0);
        if (sc != null && sc >= ratio) return true;
        return idx > 0 && (a - atom.get(idx - 1)[1]) >= 0.8;
    }

    private static List<List<double[]>> makeUnits(List<double[]> atom, Map<Double, Double> scores) {
        List<List<double[]>> units = new ArrayList<>();
        List<double[]> cur = new ArrayList<>();
        for (int idx = 0; idx < atom.size(); idx++) {
            if (!cur.isEmpty() && isHard(atom, idx, scores, 6.0)) { units.add(cur); cur = new ArrayList<>(); }
            cur.add(atom.get(idx));
            double sp = 0;
            for (double[] s : cur) sp += s[1] - s[0];
            if (sp >= 15.0) { units.add(cur); cur = new ArrayList<>(); }
        }
        if (!cur.isEmpty()) units.add(cur);
        return units;
    }

    private static List<Piece> makePieces(List<double[]> atom, Map<Double, Double> scores) {
        List<Piece> pieces = new ArrayList<>();
        double cur0 = 0, cur1 = 0;
        boolean has = false;
        List<double[]> spans = new ArrayList<>();
        for (int idx = 0; idx < atom.size(); idx++) {
            double a = atom.get(idx)[0], b = atom.get(idx)[1];
            if (has && (isHard(atom, idx, scores, 4.5) || (cur1 - cur0 >= 16.0) || (b - cur0 > 26.0))) {
                Piece pc = new Piece(); pc.p0 = cur0; pc.p1 = cur1; pc.spans = new ArrayList<>(spans);
                pieces.add(pc);
                has = false; spans.clear();
            }
            if (!has) {
                cur0 = a; cur1 = b; has = true; spans.add(atom.get(idx));
                if (b - a > 26.0) {
                    double t = a;
                    while (t < b - 0.05) {
                        double u = Math.min(b, t + 26.0);
                        Piece pc = new Piece(); pc.p0 = t; pc.p1 = u;
                        pc.spans = new ArrayList<>(); pc.spans.add(new double[]{t, u});
                        pieces.add(pc);
                        t = u;
                    }
                    has = false; spans.clear();
                }
            } else {
                cur1 = b; spans.add(atom.get(idx));
            }
        }
        if (has) {
            Piece pc = new Piece(); pc.p0 = cur0; pc.p1 = cur1; pc.spans = new ArrayList<>(spans);
            pieces.add(pc);
        }
        return pieces;
    }

    private static LangProb detectLangProb(long handle, float[] audio) {
        LangProb lp = new LangProb();
        try {
            String r = nativeDetectLang(handle, audio);
            if (r != null) {
                int bar = r.indexOf('|');
                if (bar >= 0) {
                    lp.code = r.substring(0, bar).trim();
                    try { lp.prob = Double.parseDouble(r.substring(bar + 1).trim()); } catch (Exception ignored) {}
                } else {
                    lp.code = r.trim();
                }
            }
        } catch (Throwable ignored) {}
        return lp;
    }

    private static void appendCue(StringBuilder sb, float startSec, float endSec, StringBuilder cur) {
        String text = cur.toString().replaceAll("\\s+", " ").trim()
                .replace("\t", " ").replace("\n", " ").replace("\r", " ");
        if (text.isEmpty()) return;
        long ms0 = Math.round(startSec * 1000f);
        long ms1 = Math.round(endSec * 1000f);
        if (ms1 <= ms0) ms1 = ms0 + 300;
        sb.append(ms0).append('\t').append(ms1).append('\t').append(text).append('\n');
    }

    private static boolean isNoiseCue(String text) {
        return text.length() < 40 &&
                ((text.startsWith("[") && text.endsWith("]")) ||
                 (text.startsWith("(") && text.endsWith(")")));
    }

    // Whisper word timestamps -> sentence cues (window-relative via padL offset).
    private static void appendWhisperWords(StringBuilder sb, long handle, float[] sub, String lang,
                                           double padL, double p0, double p1) {
        String words;
        try { words = nativeTranscribeWords(handle, sub, lang == null ? "" : lang, false); }
        catch (Throwable t) { return; }
        if (words == null || words.startsWith("__WHISPER_ERROR__")) return;
        StringBuilder curText = new StringBuilder();
        double curStart = -1, lastEnd = -1;
        for (String line : words.split("\n")) {
            String[] pp = line.split("\t", 3);
            if (pp.length < 3) continue;
            long ms0, ms1;
            try { ms0 = Long.parseLong(pp[0].trim()); ms1 = Long.parseLong(pp[1].trim()); }
            catch (Exception ex) { continue; }
            String w = pp[2].trim();
            if (w.isEmpty()) continue;
            double gs = padL + ms0 / 1000.0, ge = padL + ms1 / 1000.0;
            if (curStart < 0) curStart = gs;
            if (curText.length() > 0 && gs - lastEnd > 0.9) {
                if (curStart >= p0 - 0.25 && curStart < p1 + 0.25)
                    appendCue(sb, (float) curStart, (float) lastEnd, curText);
                curText = new StringBuilder(); curStart = gs;
            }
            if (curText.length() > 0 && ".,!?;:%)]}".indexOf(w.charAt(0)) < 0) curText.append(' ');
            curText.append(w);
            lastEnd = ge;
            boolean sentEnd = w.endsWith(".") || w.endsWith("!") || w.endsWith("?") || w.endsWith("\u2026");
            if (sentEnd || (lastEnd - curStart) > 7.0 || curText.length() > 110) {
                if (curStart >= p0 - 0.25 && curStart < p1 + 0.25)
                    appendCue(sb, (float) curStart, (float) lastEnd, curText);
                curText = new StringBuilder(); curStart = -1; lastEnd = -1;
            }
        }
        if (curText.length() > 0 && curStart >= 0 && curStart >= p0 - 0.25 && curStart < p1 + 0.25)
            appendCue(sb, (float) curStart, (float) lastEnd, curText);
    }

    private static double unionMapTime(double frac, List<double[]> spans) {
        double tot = 0;
        for (double[] sp : spans) tot += sp[1] - sp[0];
        if (tot <= 0) return spans.isEmpty() ? 0 : spans.get(0)[0];
        double target = frac * tot, acc = 0;
        for (double[] sp : spans) {
            if (acc + (sp[1] - sp[0]) >= target) return sp[0] + (target - acc);
            acc += sp[1] - sp[0];
        }
        return spans.get(spans.size() - 1)[1];
    }

    // Moonshine sentence timing over the piece's speech-union timeline
    // (silences inside the piece do not consume cue time).
    private static void propCuesUnion(StringBuilder sb, String text, List<double[]> spans) {
        if (spans.isEmpty()) return;
        String[] sents = text.split("(?<=[.!?])\\s+");
        long tot = 0;
        for (String s0 : sents) tot += s0.length();
        if (tot <= 0) tot = 1;
        double f = 0;
        for (String s0 : sents) {
            String s = s0.trim();
            if (s.isEmpty()) continue;
            double f1 = f + s0.length() / (double) tot;
            double a = unionMapTime(f, spans), b = unionMapTime(f1, spans);
            appendCue(sb, (float) a, (float) b, new StringBuilder(s));
            f = f1;
        }
    }

    private static class WindowSink {
        float[] buf = new float[WINDOW_SEC * SR];
        int len = 0;
        long startSec = 0;            // timeline position of buf[0]
        boolean first = true;
        final List<String[]> cues = new ArrayList<>();  // [startMs, endMs, text] absolute ms
        final String epId;
        final Listener listener;
        final Context appCtx;
        boolean sherpaTried = false;
        boolean sherpaOk = false;
        double lastWindowEndSec = 0;
        ResumeState resumeState = null;
        int currentPass = 0;

        WindowSink(String epId, Listener listener, Context appCtx) {
            this.epId = epId; this.listener = listener; this.appCtx = appCtx;
        }

        private boolean ensureSherpa() {
            if (sherpaOk) return true;
            if (sherpaTried) return false;
            sherpaTried = true;
            try { SherpaMoon.ensure(appCtx, listener); sherpaOk = true; return true; }
            catch (Exception e) { return false; }
        }

        // Per-window pipeline: atomics -> detect units (>=15s speech, language
        // per unit) -> decode pieces (<=26s, never across strong boundaries).
        // English units use Moonshine (fast, speech-union sentence timing);
        // everything else uses Whisper word timestamps grouped into sentences.
        // No episode-wide engine/language lock: bilingual podcasts route each
        // unit independently.
        String transcribeChunk(long handle, float[] chunk) {
            try {
                Atomics at = atomics(chunk);
                if (at.segs.isEmpty()) return "";
                double chunkDur = chunk.length / (double) SR;
                List<List<double[]>> units = makeUnits(at.segs, at.scores);
                List<double[]> unitSpan = new ArrayList<>();
                List<LangProb> unitLp = new ArrayList<>();
                for (List<double[]> u : units) {
                    double u0 = u.get(0)[0], u1 = u.get(u.size() - 1)[1];
                    int i0 = (int) (u0 * SR), i1 = (int) (Math.min(u1, u0 + 30) * SR);
                    float[] audio = Arrays.copyOfRange(chunk, i0, Math.min(chunk.length, i1));
                    unitSpan.add(new double[]{u0, u1});
                    unitLp.add(detectLangProb(handle, audio));
                }
                List<Piece> pieces = makePieces(at.segs, at.scores);
                StringBuilder sb = new StringBuilder();
                for (Piece pc : pieces) {
                    String ulang = ""; double uprob = 0;
                    for (int ui = 0; ui < unitSpan.size(); ui++) {
                        double u0 = unitSpan.get(ui)[0], u1 = unitSpan.get(ui)[1];
                        if (pc.p0 + 0.01 >= u0 && pc.p0 + 0.01 < u1) {
                            ulang = unitLp.get(ui).code; uprob = unitLp.get(ui).prob; break;
                        }
                    }
                    double padL = Math.max(0, pc.p0 - 0.25);
                    double padR = Math.min(chunkDur, pc.p1 + 0.25);
                    float[] sub = Arrays.copyOfRange(chunk, (int) (padL * SR),
                            Math.min(chunk.length, (int) (padR * SR)));
                    boolean wantMoon = ulang.startsWith("en") && uprob >= 0.80;
                    boolean didMoon = false;
                    if (wantMoon && ensureSherpa()) {
                        String text = SherpaMoon.decodeText(sub);
                        if (text != null && !text.isEmpty()) {
                            propCuesUnion(sb, text, pc.spans);
                            didMoon = true;
                        }
                    }
                    if (!didMoon) {
                        String wlang = wantMoon ? "en" : (uprob >= 0.85 ? ulang : "");
                        appendWhisperWords(sb, handle, sub, wlang, padL, pc.p0, pc.p1);
                    }
                    if (cancelled) throw new Exception("cancelled");
                }
                return sb.toString();
            } catch (Throwable t) {
                if (cancelled) return "";
                try { return nativeTranscribe(handle, chunk, "", false); }
                catch (Throwable t2) { return ""; }
            }
        }

        void reset(long passStartSec) { len = 0; startSec = passStartSec; first = true; }

        void fireCues(int from) {
            if (listener == null || cues.size() <= from) return;
            try {
                JSONArray arr = new JSONArray();
                for (int i = from; i < cues.size(); i++) {
                    String[] c = cues.get(i);
                    JSONObject o = new JSONObject();
                    o.put("start", Math.round(Long.parseLong(c[0]) / 10.0) / 100.0);
                    o.put("end", Math.round(Long.parseLong(c[1]) / 10.0) / 100.0);
                    o.put("text", c[2]);
                    arr.put(o);
                }
                JSONObject res = new JSONObject();
                res.put("epId", epId);
                res.put("cues", arr);
                listener.onCues(res.toString());
            } catch (Exception ignored) {}
            saveProgress(lastWindowEndSec);
        }

        void emit(long handle) {
            if (len < SR * 2) return;
            float[] chunk = new float[len];
            System.arraycopy(buf, 0, chunk, 0, len);
            watchBaseSec = startSec;
            String tsv = transcribeChunk(handle, chunk);
            watchWindows++;
            if (tsv == null || tsv.startsWith("__WHISPER_ERROR__")) return;
            long baseMs = startSec * 1000L;
            int fromIdx = cues.size();
            for (String line : tsv.split("\n")) {
                String[] p = line.split("\t", 3);
                if (p.length < 3) continue;
                long s, e;
                try { s = Long.parseLong(p[0].trim()); e = Long.parseLong(p[1].trim()); }
                catch (Exception ex) { continue; }
                String text = p[2].trim();
                if (text.isEmpty()) continue;
                if (s < OVERLAP_SEC * 1000L && !first) continue;      // covered by previous window overlap
                if (isNoiseCue(text)) continue;
                cues.add(new String[]{String.valueOf(baseMs + s), String.valueOf(baseMs + e), text});
            }
            lastWindowEndSec = startSec + len / (double) SR;
            fireCues(fromIdx);
            first = false;
            // slide window: keep last OVERLAP_SEC as head of next window
            int keep = Math.min(len, OVERLAP_SEC * SR);
            System.arraycopy(buf, len - keep, buf, 0, keep);
            len = keep;
            startSec += (WINDOW_SEC - OVERLAP_SEC);
        }
        void finish(long handle) {
            if (len >= SR * 2) {
                float[] chunk = new float[len];
                System.arraycopy(buf, 0, chunk, 0, len);
                watchBaseSec = startSec;
                String tsv = transcribeChunk(handle, chunk);
                watchWindows++;
                if (tsv != null && !tsv.startsWith("__WHISPER_ERROR__")) {
                    long baseMs = startSec * 1000L;
                    int fromIdx = cues.size();
                    for (String line : tsv.split("\n")) {
                        String[] p = line.split("\t", 3);
                        if (p.length < 3) continue;
                        long s, e;
                        try { s = Long.parseLong(p[0].trim()); e = Long.parseLong(p[1].trim()); }
                        catch (Exception ex) { continue; }
                        String text = p[2].trim();
                        if (text.isEmpty()) continue;
                        if (s < OVERLAP_SEC * 1000L && !first) continue;
                        if (isNoiseCue(text)) continue;
                        cues.add(new String[]{String.valueOf(baseMs + s), String.valueOf(baseMs + e), text});
                    }
                    lastWindowEndSec = startSec + len / (double) SR;
                    fireCues(fromIdx);
                }
            }
        }

        void saveProgress(double frontierSec) {
            if (resumeState == null || appCtx == null) return;
            resumeState.pass = currentPass;
            resumeState.frontierSec = frontierSec;
            saveResume(appCtx, resumeState);
        }

        boolean push(float v) { // returns true when a full window was emitted
            if (len >= buf.length) { return false; }
            buf[len++] = v;
            return len >= buf.length;
        }
    }

    private static String transcribeStream(long handle, MediaExtractor extractor, MediaFormat format,
                                           int srcRate, int channels, double durationSec, String epId,
                                           long startOffsetSec, Listener listener, Context appCtx, ResumeState rs) throws Exception {
        MediaCodec codec = null;
        try {
            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            WindowSink sink = new WindowSink(epId, listener, appCtx);
            sink.resumeState = rs;
            long origOffset = rs != null ? rs.offsetSec : startOffsetSec;
            long[] passes;
            long firstPassLimit;
            if (rs != null && rs.pass == 1) {
                long from = Math.max(0L, (long) Math.floor(rs.frontierSec) - OVERLAP_SEC);
                passes = new long[]{from};
                firstPassLimit = -1L;
            } else if (rs != null) {
                long from = Math.max(origOffset, (long) Math.floor(rs.frontierSec) - OVERLAP_SEC);
                passes = origOffset > 5 ? new long[]{from, 0L} : new long[]{from};
                firstPassLimit = -1L;
            } else {
                passes = startOffsetSec > 5 ? new long[]{startOffsetSec, 0L} : new long[]{0L};
                firstPassLimit = passes.length > 1 ? startOffsetSec : -1L;
            }
            // Position pass 0 accurately. MP3 (audio/mpeg) seeks can be off by
            // minutes on VBR files without a seek table, so for MP3 (and when a
            // seek lands far from the target) decode-through from 0 and discard
            // samples until the target timeline position instead of seeking.
            boolean isMp3 = "audio/mpeg".equals(mime);
            double passBaseSec0 = 0;
            long discardUntil0 = 0;
            long effPass0Start = passes[0];
            if (passes[0] > 5) {
                boolean positioned = false;
                if (!isMp3) {
                    try {
                        extractor.seekTo(passes[0] * 1000000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                        long stUs = extractor.getSampleTime();
                        if (stUs > 0) {
                            long eff = Math.round(stUs / 1e6);
                            if (Math.abs(eff - passes[0]) <= 3) { effPass0Start = eff; positioned = true; }
                        } else {
                            positioned = true; // no sample time available: trust the seek
                        }
                    } catch (Exception ignored) {}
                }
                if (positioned) {
                    passBaseSec0 = effPass0Start;
                } else {
                    try { extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC); } catch (Exception ignored) {}
                    try { codec.flush(); } catch (Exception ignored) {}
                    passBaseSec0 = 0;
                    discardUntil0 = passes[0];
                    effPass0Start = passes[0];
                }
            }
            double step = (double) srcRate / SR;
            double nextPos = 0.0;      // in input-sample units
            long inIdx = 0;            // index of current input mono sample
            float prev = 0f;
            boolean havePrev = false;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            long lastPipeMs = System.currentTimeMillis();

            // Pass 1: from the current playback position to the end (subtitles appear
            // around the playhead first). Pass 2 (only when we started mid-file):
            // the beginning up to that position. (passes/firstPassLimit planned above,
            // honoring any resume state.)
            for (int pi = 0; pi < passes.length; pi++) {
                long passStart = passes[pi];
                double baseSec = (pi == 0) ? passBaseSec0 : 0;
                long discardUntil = (pi == 0) ? discardUntil0 : 0;
                long resetStart = (pi == 0) ? effPass0Start : passStart;
                long passLimitTimeline = -1L;
                if (pi == 0 && firstPassLimit > 0) passLimitTimeline = resetStart + firstPassLimit;
                else if (pi == 1 && origOffset > 5) passLimitTimeline = origOffset;
                sink.currentPass = (rs != null && rs.pass == 1) ? 1 : pi;
                if (pi > 0) {
                    try { extractor.seekTo(passStart * 1000000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC); } catch (Exception ignored) {}
                    try { codec.flush(); } catch (Exception ignored) {}
                }
                inIdx = 0; nextPos = 0; havePrev = false; prev = 0;
                inputDone = false; outputDone = false;
                sink.reset(resetStart);
                lastPipeMs = System.currentTimeMillis();

                while (!outputDone) {
                    if (cancelled) throw new Exception("cancelled");
                    if (System.currentTimeMillis() - lastPipeMs > 240000L) throw new Exception("decode-stalled");
                    if (passLimitTimeline > 0 && srcRate > 0 && (baseSec + inIdx / (double) srcRate) >= passLimitTimeline) { outputDone = true; break; }
                    if (!inputDone) {
                        int inIdxBuf = codec.dequeueInputBuffer(10000);
                        if (inIdxBuf >= 0) {
                            ByteBuffer inBuf = codec.getInputBuffer(inIdxBuf);
                            int n = extractor.readSampleData(inBuf, 0);
                            if (n < 0) {
                                codec.queueInputBuffer(inIdxBuf, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIdxBuf, 0, n, extractor.getSampleTime(), 0);
                                extractor.advance();
                                lastPipeMs = System.currentTimeMillis();
                            }
                        }
                    }
                    int outIdx = codec.dequeueOutputBuffer(info, 10000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = codec.getOutputFormat();
                        try { channels = Math.max(1, of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)); } catch (Exception ignored) {}
                        try { int r = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); if (r > 0) { srcRate = r; step = (double) srcRate / SR; } } catch (Exception ignored) {}
                    } else if (outIdx >= 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset); outBuf.limit(info.offset + info.size);
                            while (outBuf.remaining() >= 2 * channels) {
                                int frames = Math.min(8192, outBuf.remaining() / (2 * channels));
                                for (int fr = 0; fr < frames; fr++) {
                                    int sum = 0;
                                    for (int c = 0; c < channels; c++) sum += outBuf.getShort();
                                    float mono = (sum / (float) channels) / 32768f;
                                    if (havePrev) {
                                        while (nextPos <= inIdx) {
                                            double t = nextPos - (inIdx - 1);
                                            if (t < 0) t = 0; if (t > 1) t = 1;
                                            float v = (float) (prev + (mono - prev) * t);
                                            if (baseSec + nextPos / (double) srcRate >= discardUntil && sink.push(v)) {
                                                sink.emit(handle);
                                                lastPipeMs = System.currentTimeMillis();
                                                if (cancelled) throw new Exception("cancelled");
                                                if (durationSec > 0) {
                                                    int pct = (int) Math.min(97, (sink.startSec * 100.0) / durationSec);
                                                    listener.onProgress("transcribe", pct);
                                                }
                                            }
                                            nextPos += step;
                                        }
                                    }
                                    prev = mono; havePrev = true; inIdx++;
                                }
                            }
                        }
                        lastPipeMs = System.currentTimeMillis();
                        codec.releaseOutputBuffer(outIdx, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    }
                }
                sink.finish(handle);
                if (cancelled) throw new Exception("cancelled");
            }
            if (appCtx != null) clearResume(appCtx); // finished: nothing left to resume
            extractor.release();
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}

            JSONArray arr = new JSONArray();
            for (String[] c : sink.cues) {
                JSONObject o = new JSONObject();
                o.put("start", Math.round(Long.parseLong(c[0]) / 10.0) / 100.0);
                o.put("end", Math.round(Long.parseLong(c[1]) / 10.0) / 100.0);
                o.put("text", c[2]);
                arr.put(o);
            }
            JSONObject res = new JSONObject();
            res.put("ok", arr.length() > 0);
            res.put("cues", arr);
            res.put("lang", "auto");
            res.put("translated", false);
            if (arr.length() == 0) res.put("error", "no-cues");
            return res.toString();
        } catch (Exception e) {
            try { extractor.release(); } catch (Exception ignored) {}
            if (codec != null) { try { codec.release(); } catch (Exception ignored) {} }
            throw e;
        }
    }
    /** Moonshine tiny-en (int8) via sherpa-onnx: much faster than Whisper for
     *  English on phone CPUs, similar-or-better accuracy than base Whisper.
     *  Used only when Whisper language detection on the first window says
     *  English; any failure (download/init/decode) falls back to Whisper. */
    private static class SherpaMoon {
        private static final String BASE =
                "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/main/";
        private static final String[] FILES = {
                "preprocess.onnx", "encode.int8.onnx", "cached_decode.int8.onnx",
                "uncached_decode.int8.onnx", "tokens.txt"};
        private static final long[] MIN = {1000000L, 5000000L, 10000000L, 10000000L, 10000L};
        private static final long TOTAL_EST = 124000000L;
        private static volatile OfflineRecognizer recognizer = null;
        private static volatile boolean failed = false;

        private static File dir(Context c) {
            File d = new File(c.getFilesDir(), "moonshine-tiny");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        static synchronized OfflineRecognizer ensure(Context ctx, Listener listener) throws Exception {
            if (recognizer != null) return recognizer;
            if (failed) throw new Exception("sherpa-unavailable");
            try {
                File d = dir(ctx);
                long doneBytes = 0;
                for (int i = 0; i < FILES.length; i++) {
                    File f = new File(d, FILES[i]);
                    if (f.exists() && f.length() >= MIN[i]) { doneBytes += f.length(); continue; }
                    doneBytes += downloadFile(BASE + FILES[i], f, listener, doneBytes);
                }
                OfflineMoonshineModelConfig moonshine = new OfflineMoonshineModelConfig(
                        new File(d, "preprocess.onnx").getAbsolutePath(),
                        new File(d, "encode.int8.onnx").getAbsolutePath(),
                        new File(d, "uncached_decode.int8.onnx").getAbsolutePath(),
                        new File(d, "cached_decode.int8.onnx").getAbsolutePath(),
                        "",
                        new QnnConfig());
                OfflineModelConfig modelConfig = new OfflineModelConfig(
                        new OfflineTransducerModelConfig(),
                        new OfflineParaformerModelConfig(),
                        new OfflineWhisperModelConfig(),
                        new OfflineFireRedAsrModelConfig(),
                        moonshine,
                        new OfflineNemoEncDecCtcModelConfig(),
                        new OfflineSenseVoiceModelConfig(),
                        new OfflineDolphinModelConfig(),
                        new OfflineZipformerCtcModelConfig(),
                        new OfflineWenetCtcModelConfig(),
                        new OfflineOmnilingualAsrCtcModelConfig(),
                        new OfflineMedAsrCtcModelConfig(),
                        new OfflineFunAsrNanoModelConfig(),
                        new OfflineQwen3AsrModelConfig(),
                        new OfflineFireRedAsrCtcModelConfig(),
                        new OfflineCanaryModelConfig(),
                        new OfflineCohereTranscribeModelConfig(),
                        new OfflineW2vBertCtcModelConfig(),
                        new KaldiModelConfig(),
                        new File(d, "tokens.txt").getAbsolutePath(),
                        4,
                        false,
                        "cpu",
                        "", "", "", "");
                OfflineRecognizerConfig config = new OfflineRecognizerConfig(
                        new FeatureConfig(),
                        modelConfig,
                        new HomophoneReplacerConfig(),
                        "greedy_search",
                        4,
                        "",
                        0f,
                        "",
                        "",
                        0f,
                        new OfflineCtcFstDecoderConfig());
                recognizer = new OfflineRecognizer(ctx.getAssets(), config);
                return recognizer;
            } catch (Exception e) {
                if (!"cancelled".equals(e.getMessage())) failed = true;
                throw e;
            }
        }

        private static long downloadFile(String url, File target, Listener listener, long baseDone) throws Exception {
            File tmp = new File(target.getAbsolutePath() + ".tmp");
            if (tmp.exists()) tmp.delete();
            HttpURLConnection conn = null;
            long got = 0;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(120000);
                conn.setRequestProperty("User-Agent", "Shenava/1.0 Android");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) throw new Exception("moonshine-http-" + code);
                InputStream in = conn.getInputStream();
                OutputStream out = new FileOutputStream(tmp);
                byte[] buf = new byte[1 << 16];
                int lastPct = -1, n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled) { try { out.close(); } catch (Exception ignored) {} tmp.delete(); throw new Exception("cancelled"); }
                    out.write(buf, 0, n);
                    got += n;
                    int p = (int) Math.min(99, (baseDone + got) * 100 / TOTAL_EST);
                    if (p != lastPct) { lastPct = p; listener.onProgress("model", p); }
                }
                out.flush(); out.close(); in.close();
                if (!tmp.renameTo(target)) throw new Exception("moonshine-rename-failed");
                return got;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private static String decodeChunk(OfflineRecognizer rec, float[] sub) {
            OfflineStream stream = rec.createStream();
            try {
                stream.acceptWaveform(sub, SR);
                rec.decode(stream);
                OfflineRecognizerResult r = rec.getResult(stream);
                return r.getText() == null ? "" : r.getText().trim();
            } catch (Throwable t) {
                return null;
            } finally {
                try { stream.release(); } catch (Throwable ignored) {}
            }
        }

        static String decodeText(float[] sub) {
            OfflineRecognizer rec = recognizer;
            if (rec == null) return null;
            return decodeChunk(rec, sub);
        }

    }

}
