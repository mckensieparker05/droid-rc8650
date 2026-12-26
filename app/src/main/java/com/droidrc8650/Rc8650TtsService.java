package com.droidrc8650;

import android.content.Context;
import android.media.AudioFormat;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.speech.tts.Voice;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Android text-to-speech engine backed by the RC8650 emulator.
 *
 * The service runs in its own process (:tts) because librc8650 allows only one
 * engine per process. It shares the app's saved firmware file
 * (filesDir/firmware.srec, copied there when the user picks a file in the app).
 */
public class Rc8650TtsService extends TextToSpeechService {

    private static final String TAG = "Rc8650Tts";
    private static final int SMOOTH_OUT_RATE = 10017;
    private static final int STAGE_OUT_RATE = 48000;
    private static final int TEXT_PIECE = 1200;

    private native long nativeOpen(byte[] srec);
    private native void nativeClose(long h);
    private native int nativeVoiceCount(long h);
    private native String nativeVoiceName(long h, int i);
    private native int nativeSpeedMax(long h);
    private native int nativeFormantMax(long h);
    private native int nativeDefaultSpeed(long h);
    private native int nativeVoiceFormant(long h, int i);
    private native void nativeSetStage(long h, int mode, int filterHz);
    private native void nativeSetParams(long h, int[] params);
    private native void nativeSayTts(long h, String text, int voice, int ratePct, int pitchPct);
    private native int nativeRead(long h, short[] buf);
    private native void nativeStop(long h);

    static {
        System.loadLibrary("droidrc8650");
    }

    private final Object lock = new Object();
    private final Map<String, Integer> voiceIndex = new HashMap<String, Integer>();
    private final List<Voice> voiceList = new ArrayList<Voice>();
    private String[] voiceIds;
    private int[] voiceFormant;
    private long engine = 0;
    private int voiceCount = 0;
    private int speedMax = 9;
    private int formantMax = 9;
    private int defaultSpeed = 1;
    private int loadedVoice = 0;
    private String lastSavedId = null;
    private String loadedVoiceName = null;
    private volatile boolean stopRequested = false;
    private boolean loadTried = false;

    static final String VOICE_FILE = "tts_voice.txt";
    static final String FILTER_FILE = "tts_filter.txt";
    static final String RESAMPLING_FILE = "tts_resampling.txt";
    static final String PARAMS_FILE = "tts_params.txt";
    static final String RESAMPLING_DEFAULT = "smooth";

    /**
     * Folder that holds the firmware and the saved settings. Device-protected
     * storage can be read before the first unlock after a phone restart
     * (Direct Boot), so the TTS engine works on the lock screen too. Files in
     * the older app folder are copied there on first use (that folder can be
     * read only after unlock).
     */
    static File storageDir(Context ctx) {
        Context de = ctx.isDeviceProtectedStorage() ? ctx : ctx.createDeviceProtectedStorageContext();
        File dir = de != null ? de.getFilesDir() : ctx.getFilesDir();
        if (dir == null) dir = ctx.getFilesDir();
        if (dir != null) dir.mkdirs();
        if (!ctx.isDeviceProtectedStorage()) migrateLegacyFiles(ctx, dir);
        return dir;
    }

    private static void migrateLegacyFiles(Context ctx, File dest) {
        if (dest == null) return;
        File old;
        try {
            old = ctx.getFilesDir();
        } catch (Throwable t) {
            return; // locked before the first unlock
        }
        if (old == null || old.getAbsolutePath().equals(dest.getAbsolutePath())) return;
        String[] names = old.list();
        if (names == null) return;
        for (String name : names) {
            if (!name.equals("firmware.srec") && !name.startsWith("tts_")) continue;
            File src = new File(old, name);
            File dst = new File(dest, name);
            if (!src.isFile() || dst.exists()) continue;
            try {
                byte[] data = readAll(new FileInputStream(src));
                File tmp = new File(dest, name + ".tmp");
                FileOutputStream out = new FileOutputStream(tmp);
                try {
                    out.write(data);
                } finally {
                    out.close();
                }
                if (!tmp.renameTo(dst)) {
                    FileOutputStream out2 = new FileOutputStream(dst);
                    try {
                        out2.write(data);
                    } finally {
                        out2.close();
                    }
                    tmp.delete();
                }
                Log.i(TAG, "Moved " + name + " to device-protected storage");
            } catch (Throwable t) {
                Log.w(TAG, "Cannot move old file " + name, t);
            }
        }
    }

    /** Small text setting shared by the app and the TTS service. */
    static String readSavedText(File dir, String name) {
        try {
            File f = new File(dir, name);
            if (!f.exists()) return null;
            int len = (int) f.length();
            if (len <= 0 || len > 512) return null;
            byte[] b = new byte[len];
            FileInputStream in = new FileInputStream(f);
            try {
                int off = 0;
                while (off < len) {
                    int n = in.read(b, off, len - off);
                    if (n <= 0) break;
                    off += n;
                }
            } finally {
                in.close();
            }
            String s = new String(b, "UTF-8").trim();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    static void writeSavedText(File dir, String name, String text) {
        if (text == null || text.isEmpty()) return;
        try {
            if (text.equals(readSavedText(dir, name))) return;
            File f = new File(dir, name);
            File tmp = new File(dir, name + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(text.getBytes("UTF-8"));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                FileOutputStream out2 = new FileOutputStream(f);
                try {
                    out2.write(text.getBytes("UTF-8"));
                } finally {
                    out2.close();
                }
                tmp.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "Cannot save setting " + name, e);
        }
    }

    /** Voice chosen in the app; the TTS service reads it from the shared app folder. */
    static String readSavedVoiceId(File dir) {
        return readSavedText(dir, VOICE_FILE);
    }

    static void writeSavedVoiceId(File dir, String id) {
        writeSavedText(dir, VOICE_FILE, id);
    }

    /** Resampling mode: "smooth", "staircase" or "bookport". */
    static String readSavedResampling(File dir) {
        String s = readSavedText(dir, RESAMPLING_FILE);
        if ("staircase".equals(s) || "bookport".equals(s)) return s;
        return RESAMPLING_DEFAULT;
    }

    /** 0 = smooth, 1 = staircase, 2 = bookport. */
    static int resamplingMode(File dir) {
        String s = readSavedResampling(dir);
        if ("staircase".equals(s)) return 1;
        if ("bookport".equals(s)) return 2;
        return 0;
    }

    /**
     * Saved chip parameters for nativeSetParams:
     * {pitch, articulation, formant, tone, expression, reverb, wordDelay,
     *  volume, pfr}.  -1 means use the voice preset or chip default.
     * pfr is the Punctuation Filter Register (nB): bits 1-0 punctuation mode,
     * bit 2 numbers, bit 3 leading zeros, bit 4 years (0 = read years).
     */
    static int[] readSavedParams(File dir) {
        int[] p = new int[9];
        for (int i = 0; i < p.length; i++) p[i] = -1;
        String text = readSavedText(dir, PARAMS_FILE);
        if (text == null) return p;
        int punctuation = -1, numbers = -1, lz = -1, years = -1;
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            int v;
            try {
                v = Integer.parseInt(line.substring(eq + 1).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if ("pitch".equals(key)) p[0] = v;
            else if ("articulation".equals(key)) p[1] = v;
            else if ("formant".equals(key)) p[2] = v;
            else if ("tone".equals(key)) p[3] = v;
            else if ("expression".equals(key)) p[4] = v;
            else if ("reverb".equals(key)) p[5] = v;
            else if ("worddelay".equals(key)) p[6] = v;
            else if ("volume".equals(key)) p[7] = v;
            else if ("punctuation".equals(key)) punctuation = v;
            else if ("numbers".equals(key)) numbers = v;
            else if ("leadingzeros".equals(key)) lz = v;
            else if ("years".equals(key)) years = v;
        }
        if (punctuation >= 0 || numbers >= 0 || lz >= 0 || years >= 0) {
            if (punctuation < 0) punctuation = 2;
            // Old files used the chip's mode 0 for "All"; that mode reads the
            // word "space" for every space.  Use mode 1 (all punctuation
            // except CR, LF and space) instead.
            if (punctuation == 0) punctuation = 1;
            if (numbers < 0) numbers = 1;
            if (lz < 0) lz = 1;
            if (years < 0) years = 1;
            p[8] = (punctuation & 3)
                    | (numbers != 0 ? 4 : 0)
                    | (lz != 0 ? 8 : 0)
                    | (years != 0 ? 0 : 16);
        }
        return p;
    }

    /** Output filter corner in Hz; 0 means off. Default is off. */
    static int readSavedFilterHz(File dir) {
        String s = readSavedText(dir, FILTER_FILE);
        if (s == null) return 0;
        try {
            int hz = Integer.parseInt(s);
            return hz > 0 ? hz : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String makeVoiceId(int index, String name) {
        StringBuilder sb = new StringBuilder("rc8650-en-us-");
        String base = (name == null || name.isEmpty()) ? ("voice-" + index) : name;
        boolean lastDash = false;
        for (int k = 0; k < base.length(); k++) {
            char c = base.charAt(k);
            if (c >= 'A' && c <= 'Z') c = (char) (c - 'A' + 'a');
            boolean keep = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (keep) {
                sb.append(c);
                lastDash = false;
            } else if (!lastDash) {
                sb.append('-');
                lastDash = true;
            }
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) bos.write(buf, 0, n);
                if (bos.size() > 8 * 1024 * 1024)
                    throw new Exception("file is too large for a firmware image");
            }
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private boolean ensureEngine() {
        synchronized (lock) {
            if (engine != 0) return true;
            if (loadTried) return false;
            loadTried = true;
            try {
                File saved = new File(storageDir(this), "firmware.srec");
                if (!saved.exists()) {
                    // Same adb-testing fallback as the main activity.
                    File ext = getExternalFilesDir(null);
                    File[] files = ext == null ? null : ext.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f.isFile() && f.getName().endsWith(".srec")) {
                                byte[] data = readAll(new FileInputStream(f));
                                FileOutputStream out = new FileOutputStream(saved);
                                try {
                                    out.write(data);
                                } finally {
                                    out.close();
                                }
                                break;
                            }
                        }
                    }
                }
                if (!saved.exists()) {
                    Log.w(TAG, "No firmware yet: open Droid rc8650 and choose an .srec file");
                    loadTried = false;
                    return false;
                }
                byte[] srec = readAll(new FileInputStream(saved));
                long h = nativeOpen(srec);
                engine = h;

                voiceCount = Math.max(0, nativeVoiceCount(h));
                speedMax = Math.max(0, nativeSpeedMax(h));
                formantMax = Math.max(0, nativeFormantMax(h));
                defaultSpeed = Math.min(speedMax, Math.max(0, nativeDefaultSpeed(h)));
                voiceIds = new String[voiceCount];
                voiceFormant = new int[voiceCount];
                voiceIndex.clear();
                voiceList.clear();
                for (int i = 0; i < voiceCount; i++) {
                    String name = nativeVoiceName(h, i);
                    String id = makeVoiceId(i, name);
                    voiceIds[i] = id;
                    voiceFormant[i] = Math.min(formantMax,
                            Math.max(0, nativeVoiceFormant(h, i)));
                    voiceIndex.put(id, i);
                    Set<String> features = new HashSet<String>();
                    voiceList.add(new Voice(id, Locale.US, Voice.QUALITY_NORMAL,
                            Voice.LATENCY_NORMAL, false, features));
                }
                Log.i(TAG, "TTS engine ready: " + voiceCount + " voices, speed 0-"
                        + speedMax + ", formant 0-" + formantMax);
                return true;
            } catch (Throwable t) {
                Log.e(TAG, "Cannot load firmware for TTS", t);
                if (engine != 0) {
                    try {
                        nativeClose(engine);
                    } catch (Throwable ignored) {
                    }
                }
                engine = 0;
                loadTried = false;
                return false;
            }
        }
    }

    @Override
    protected String[] onGetLanguage() {
        // ISO 639-2/T + ISO 3166 alpha-3, as TextToSpeechService expects.
        return new String[]{"eng", "USA", ""};
    }

    @Override
    protected int onIsLanguageAvailable(String lang, String country, String variant) {
        if (lang == null) return TextToSpeech.LANG_NOT_SUPPORTED;
        String l = lang.trim().toLowerCase(Locale.US);
        if (!(l.equals("eng") || l.equals("en"))) return TextToSpeech.LANG_NOT_SUPPORTED;
        if (country != null && country.length() > 0)
            return TextToSpeech.LANG_COUNTRY_AVAILABLE;
        return TextToSpeech.LANG_AVAILABLE;
    }

    @Override
    protected int onLoadLanguage(String lang, String country, String variant) {
        return onIsLanguageAvailable(lang, country, variant);
    }

    @Override
    protected Set<String> onGetFeaturesForLanguage(String lang, String country, String variant) {
        return new HashSet<String>();
    }

    @Override
    public List<Voice> onGetVoices() {
        ensureEngine();
        synchronized (lock) {
            return new ArrayList<Voice>(voiceList);
        }
    }

    @Override
    public String onGetDefaultVoiceNameFor(String lang, String country, String variant) {
        ensureEngine();
        synchronized (lock) {
            String saved = currentSavedId();
            if (saved != null && voiceIndex.containsKey(saved)) return saved;
            if (voiceIds != null && voiceIds.length > 0) return voiceIds[0];
            return null;
        }
    }

    @Override
    public int onIsValidVoiceName(String voiceName) {
        ensureEngine();
        synchronized (lock) {
            return voiceIndex.containsKey(voiceName) ? TextToSpeech.SUCCESS : TextToSpeech.ERROR;
        }
    }

    @Override
    public int onLoadVoice(String voiceName) {
        ensureEngine();
        synchronized (lock) {
            Integer idx = voiceIndex.get(voiceName);
            if (idx == null) return TextToSpeech.ERROR;
            loadedVoice = idx;
            loadedVoiceName = voiceName;
            return TextToSpeech.SUCCESS;
        }
    }

    /** Read the app's saved voice and forget any earlier explicit voice load
     * when the saved choice changes. Call with lock held. */
    private String currentSavedId() {
        String saved = readSavedVoiceId(storageDir(this));
        boolean changed = saved == null ? lastSavedId != null : !saved.equals(lastSavedId);
        if (changed) {
            lastSavedId = saved;
            loadedVoiceName = null;
        }
        return saved;
    }

    /**
     * Pick the voice for one request. The voice saved in the app is the engine
     * default. A voice that a client loaded with onLoadVoice (setVoice) is
     * used for that client until the app saves a different voice. This drops
     * stale default voice names that clients send after the app changed the
     * voice.
     */
    private int resolveVoice(String reqName, String savedId, Integer savedIdx) {
        Integer idx = reqName == null ? null : voiceIndex.get(reqName);
        if (savedIdx != null) {
            if (idx != null && reqName.equals(loadedVoiceName)) return idx;
            return savedIdx;
        }
        if (idx != null) return idx;
        return loadedVoice;
    }

    @Override
    protected void onStop() {
        stopRequested = true;
        synchronized (lock) {
            if (engine != 0) nativeStop(engine);
        }
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        synchronized (lock) {
            if (engine != 0) {
                try {
                    nativeClose(engine);
                } catch (Throwable ignored) {
                }
                engine = 0;
            }
        }
        super.onDestroy();
    }

    @Override
    protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        stopRequested = false;
        if (!ensureEngine()) {
            callback.error(TextToSpeech.ERROR);
            return;
        }

        // The firmware reads control bytes as commands, and its input buffer
        // is 2 KB. Keep printable ASCII and split long text into utterances.
        String text = sanitizeAscii(request.getText());

        int resampling = resamplingMode(storageDir(this));
        int filterHz = readSavedFilterHz(storageDir(this));
        int[] params = readSavedParams(storageDir(this));
        int sampleRate = resampling == 0 ? SMOOTH_OUT_RATE : STAGE_OUT_RATE;

        List<String> pieces = splitText(text, TEXT_PIECE);
        if (pieces.isEmpty()) {
            int start = callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1);
            if (start == TextToSpeech.SUCCESS) callback.done();
            else callback.error(TextToSpeech.ERROR);
            return;
        }

        int voice;
        int ratePct;
        int pitchPct;
        synchronized (lock) {
            File dir = storageDir(this);
            String savedId = currentSavedId();
            Integer savedIdx = savedId == null ? null : voiceIndex.get(savedId);
            voice = resolveVoice(request.getVoiceName(), savedId, savedIdx);
            if (voice < 0 || voice >= voiceCount) voice = 0;
            ratePct = request.getSpeechRate();
            if (ratePct <= 0) ratePct = 100;
            if (ratePct < 10) ratePct = 10;
            if (ratePct > 600) ratePct = 600;
            pitchPct = request.getPitch();
            if (pitchPct <= 0) pitchPct = 100;
            if (pitchPct < 25) pitchPct = 25;
            if (pitchPct > 400) pitchPct = 400;
            StringBuilder plog = new StringBuilder();
            for (int pi = 0; pi < params.length; pi++)
                plog.append(pi == 0 ? "" : ",").append(params[pi]);
            Log.i(TAG, "synthesize voice='" + request.getVoiceName() + "' -> "
                    + voiceIds[voice] + " rate=" + ratePct + " pitch=" + pitchPct
                    + " resampling=" + resampling + " filter=" + filterHz
                    + " params=" + plog);
        }

        int startStatus = callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1);
        if (startStatus != TextToSpeech.SUCCESS) {
            Log.w(TAG, "callback.start returned " + startStatus);
            return;
        }

        synchronized (lock) {
            if (engine == 0 || stopRequested) {
                callback.error(TextToSpeech.ERROR);
                return;
            }
            nativeSetStage(engine, resampling, filterHz);
            nativeSetParams(engine, params);
        }

        boolean ok = false;
        short[] samples = new short[1024];
        byte[] bytes = new byte[2048];
        try {
            // Send one piece, read all its audio, then send the next. Queuing
            // several pieces at once would overrun the chip's 2 KB input buffer.
            for (int piece = 0; piece < pieces.size() && !stopRequested; piece++) {
                synchronized (lock) {
                    if (engine == 0 || stopRequested) break;
                    nativeSayTts(engine, pieces.get(piece), voice, ratePct, pitchPct);
                }
                while (!stopRequested) {
                    int n;
                    synchronized (lock) {
                        if (engine == 0) break;
                        n = nativeRead(engine, samples);
                    }
                    if (n <= 0) {
                        if (piece == pieces.size() - 1) ok = true;
                        break;
                    }
                    int maxBytes = callback.getMaxBufferSize();
                    if (maxBytes < 2) maxBytes = 2;
                    int perChunk = maxBytes / 2;
                    int off = 0;
                    while (off < n && !stopRequested) {
                        int chunk = Math.min(n - off, perChunk);
                        if (bytes.length < chunk * 2) bytes = new byte[chunk * 2];
                        for (int i = 0; i < chunk; i++) {
                            short s = samples[off + i];
                            bytes[i * 2] = (byte) (s & 0xff);
                            bytes[i * 2 + 1] = (byte) ((s >> 8) & 0xff);
                        }
                        int r = callback.audioAvailable(bytes, 0, chunk * 2);
                        if (r != TextToSpeech.SUCCESS) {
                            ok = false;
                            stopRequested = true;
                            break;
                        }
                        off += chunk;
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Synthesis failed", t);
            ok = false;
        }

        if (!callback.hasFinished()) {
            if (ok && !stopRequested) callback.done();
            else callback.error(TextToSpeech.ERROR);
        }
    }

    /** Keep printable ASCII only. The firmware reads other bytes as controls. */
    static String sanitizeAscii(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                // Curly quotes, dashes and ellipsis are common in screen reader
                // labels. Keep their meaning instead of turning them into spaces.
                case '\u2018': case '\u2019': case '\u02bc':
                    sb.append('\'');
                    break;
                case '\u201c': case '\u201d':
                    sb.append('"');
                    break;
                case '\u2010': case '\u2011': case '\u2012':
                case '\u2013': case '\u2014':
                    sb.append('-');
                    break;
                case '\u2026':
                    sb.append("...");
                    break;
                default:
                    sb.append(c >= 0x20 && c <= 0x7e ? c : ' ');
            }
        }
        return sb.toString();
    }

    /** Split long text at sentence or word boundaries so no piece overflows the chip's input buffer. */
    static List<String> splitText(String text, int max) {
        List<String> out = new ArrayList<String>();
        int n = text.length();
        int start = 0;
        while (start < n) {
            while (start < n && Character.isWhitespace(text.charAt(start))) start++;
            if (start >= n) break;
            int end = Math.min(n, start + max);
            if (end < n) {
                int cut = -1;
                for (int i = end; i > start + max / 2; i--) {
                    char c = text.charAt(i - 1);
                    if (c == '.' || c == '!' || c == '?' || c == '\n'
                            || c == ',' || c == ';' || c == ':') {
                        cut = i;
                        break;
                    }
                }
                if (cut < 0) {
                    for (int i = end; i > start + max / 2; i--) {
                        if (Character.isWhitespace(text.charAt(i - 1))) {
                            cut = i;
                            break;
                        }
                    }
                }
                if (cut > start) end = cut;
            }
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) out.add(piece);
            start = end;
        }
        return out;
    }
}
