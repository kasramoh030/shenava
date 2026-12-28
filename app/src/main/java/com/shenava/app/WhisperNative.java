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
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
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

    public static void start(final Context context, final String audioUrl, final String lang, final String epId, final long startOffsetSec, final Listener listener) {
        if (!LIB_OK) { listener.onDone(errJson("whisper-lib-unavailable")); return; }
        if (busy) { listener.onDone(errJson("busy")); return; }
        busy = true;
        cancelled = false;
        watchBaseSec = 0; watchDurSec = -1; watchWindows = 0; watchLastPct = 0;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String json = runTranscription(context, audioUrl, lang, epId, startOffsetSec, listener);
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

    private static String runTranscription(Context context, String audioUrl, String lang, String epId, long startOffsetSec, Listener listener) throws Exception {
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
        startProgressWatcher(listener);
        return transcribeStream(handle, extractor, format, srcRate, channels, durationSec, epId, startOffsetSec, listener, context);
    }

    // ---- streaming decode + windowed transcription ----

    private static class WindowSink {
        float[] buf = new float[WINDOW_SEC * SR];
        int len = 0;
        long startSec = 0;            // timeline position of buf[0]
        boolean first = true;
        final List<String[]> cues = new ArrayList<>();  // [startMs, endMs, text] absolute ms
        final String epId;
        final Listener listener;
        final Context appCtx;
        boolean engineDecided = false;
        boolean useSherpa = false;

        WindowSink(String epId, Listener listener, Context appCtx) {
            this.epId = epId; this.listener = listener; this.appCtx = appCtx;
        }

        String transcribeChunk(long handle, float[] chunk) {
            if (!engineDecided) {
                engineDecided = true;
                try {
                    String lang = "";
                    float[] head = chunk.length > SR * 30 ? Arrays.copyOf(chunk, SR * 30) : chunk;
                    try { lang = nativeDetectLang(handle, head); } catch (Throwable t) { lang = ""; }
                    if (lang != null && lang.startsWith("en")) {
                        try {
                            SherpaMoon.ensure(appCtx, listener);
                            useSherpa = true;
                        } catch (Exception e) {
                            useSherpa = false;
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (useSherpa) {
                try {
                    String tsv = SherpaMoon.transcribeWindow(chunk);
                    if (tsv != null) return tsv;
                } catch (Throwable t) {
                    useSherpa = false;
                }
            }
            return nativeTranscribe(handle, chunk, "", false);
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
                if (text.startsWith("[") && text.endsWith("]") && text.length() < 40) continue; // [Music] noise
                cues.add(new String[]{String.valueOf(baseMs + s), String.valueOf(baseMs + e), text});
            }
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
                        if (text.startsWith("[") && text.endsWith("]") && text.length() < 40) continue;
                        cues.add(new String[]{String.valueOf(baseMs + s), String.valueOf(baseMs + e), text});
                    }
                    fireCues(fromIdx);
                }
            }
        }
        boolean push(float v) { // returns true when a full window was emitted
            if (len >= buf.length) { return false; }
            buf[len++] = v;
            return len >= buf.length;
        }
    }

    private static String transcribeStream(long handle, MediaExtractor extractor, MediaFormat format,
                                           int srcRate, int channels, double durationSec, String epId,
                                           long startOffsetSec, Listener listener, Context appCtx) throws Exception {
        MediaCodec codec = null;
        try {
            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            if (startOffsetSec > 5) {
                try { extractor.seekTo(startOffsetSec * 1000000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC); } catch (Exception ignored) {}
            }

            WindowSink sink = new WindowSink(epId, listener, appCtx);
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
            // the beginning up to that position.
            long[] passes = startOffsetSec > 5 ? new long[]{startOffsetSec, 0L} : new long[]{0L};
            for (int pi = 0; pi < passes.length; pi++) {
                long passStart = passes[pi];
                long passLimit = (pi == passes.length - 1) ? -1L : startOffsetSec;
                if (pi > 0) {
                    try { extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC); } catch (Exception ignored) {}
                    try { codec.flush(); } catch (Exception ignored) {}
                }
                inIdx = 0; nextPos = 0; havePrev = false; prev = 0;
                inputDone = false; outputDone = false;
                sink.reset(passStart);
                lastPipeMs = System.currentTimeMillis();

                while (!outputDone) {
                    if (cancelled) throw new Exception("cancelled");
                    if (System.currentTimeMillis() - lastPipeMs > 240000L) throw new Exception("decode-stalled");
                    if (passLimit > 0 && srcRate > 0 && (inIdx / srcRate) >= passLimit) { outputDone = true; break; }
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
                                            if (sink.push(v)) {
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

        static String transcribeWindow(float[] samples) {
            OfflineRecognizer rec = recognizer;
            if (rec == null) return null;
            OfflineStream stream = rec.createStream();
            try {
                stream.acceptWaveform(samples, SR);
                rec.decode(stream);
                OfflineRecognizerResult r = rec.getResult(stream);
                String text = r.getText() == null ? "" : r.getText().trim();
                if (text.isEmpty()) return "";
                double winDur = samples.length / (double) SR;
                String[] toks = r.getTokens();
                float[] ts = r.getTimestamps();
                StringBuilder sb = new StringBuilder();
                boolean tokenTimed = toks != null && ts != null && toks.length == ts.length && toks.length > 0 && hasWordMarkers(toks);
                if (tokenTimed) {
                    StringBuilder cur = new StringBuilder();
                    float cueStart = ts[0], prevT = ts[0];
                    for (int i = 0; i < toks.length; i++) {
                        float t = ts[i];
                        if (i > 0 && (t - prevT > 0.8f || cur.length() > 90)) {
                            appendCue(sb, cueStart, prevT, cur);
                            cur.setLength(0); cueStart = t;
                        }
                        cur.append(toks[i].replace("\u2581", " "));
                        prevT = t;
                    }
                    appendCue(sb, cueStart, prevT, cur);
                } else {
                    String[] sentences = text.split("(?<=[.!?])\\s+");
                    long totalChars = 0;
                    for (String s : sentences) totalChars += s.length();
                    if (totalChars <= 0) totalChars = 1;
                    double cursor = 0;
                    for (String s : sentences) {
                        String sent = s.trim();
                        if (sent.isEmpty()) continue;
                        double dur = winDur * s.length() / totalChars;
                        appendCue(sb, (float) cursor, (float) (cursor + dur), new StringBuilder(sent));
                        cursor += dur;
                    }
                }
                return sb.toString();
            } finally {
                stream.release();
            }
        }

        private static boolean hasWordMarkers(String[] toks) {
            int hits = 0;
            for (String t : toks) if (t.contains("\u2581") || t.startsWith(" ")) hits++;
            return toks.length > 0 && hits * 2 >= toks.length;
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
    }

}
