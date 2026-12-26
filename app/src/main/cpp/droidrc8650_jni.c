/* JNI bridge between MainActivity.java and librc8650. */
#include <jni.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "rc8650.h"

#define OUT_RATE 48000

typedef struct {
    rc8650_t *e;
    rc8650_profile prof;
    /* Chip parameters for the next utterance: pitch, articulation, formant,
     * tone, expression, reverb, word delay, volume, PFR.  -1 = use the voice
     * preset (or the chip default for volume and PFR). */
    int params[9];
} engine_t;

static void throw_ise(JNIEnv *env, const char *msg)
{
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls)
        (*env)->ThrowNew(env, cls, msg ? msg : "RC8650 error");
}

/* Output stage, as in the NVDA add-on: mode 0 = smooth (chip's own rate, no
 * D/A images), 1 = D/A staircase at 48 kHz, 2 = BookPort (staircase with the
 * D/A resampled to 10.488 kHz and a gentle 5 kHz filter).  filter_hz is the
 * reconstruction low-pass corner; 0 turns it off.  BookPort overrides it. */
static void apply_stage (engine_t *g, int mode, int filter_hz)
{
    unsigned out_rate, dac_rate, corner, order;

    if (mode == 2) {
        out_rate = 48000;
        dac_rate = 10488;
        corner = 5000;
        order = 1;
    } else if (mode == 1) {
        out_rate = 48000;
        dac_rate = 0;
        corner = (unsigned)(filter_hz > 0 ? filter_hz : 0);
        order = 2;
    } else {
        out_rate = 0;
        dac_rate = 0;
        corner = (unsigned)(filter_hz > 0 ? filter_hz : 0);
        order = 2;
    }
    rc8650_set_lowpass_order(g->e, order);
    rc8650_set_output_rate(g->e, out_rate);
    rc8650_set_dac_rate(g->e, dac_rate);
    /* Last: the filter is designed for the rate it runs at. */
    rc8650_set_lowpass_hz(g->e, corner);
}

JNIEXPORT jlong JNICALL
Java_com_droidrc8650_MainActivity_nativeOpen(JNIEnv *env, jobject thiz, jbyteArray arr)
{
    jsize len = (*env)->GetArrayLength(env, arr);
    jbyte *bytes = (*env)->GetByteArrayElements(env, arr, NULL);
    char *err = NULL;
    rc8650_t *e = rc8650_new_from_memory(bytes, (size_t)len, &err);
    (*env)->ReleaseByteArrayElements(env, arr, bytes, JNI_ABORT);
    if (!e) {
        throw_ise(env, err ? err : "Could not load firmware image");
        free(err);
        return 0;
    }
    engine_t *g = (engine_t *)calloc(1, sizeof(*g));
    if (!g) {
        rc8650_free(e);
        throw_ise(env, "Out of memory");
        return 0;
    }
    g->e = e;
    {
        int i;
        for (i = 0; i < 9; i++) g->params[i] = -1;
    }
    if (rc8650_get_profile(e, &g->prof) != 0) {
        rc8650_free(e);
        free(g);
        throw_ise(env, "Firmware did not answer the profile probe");
        return 0;
    }
    /* Every command stream sets STM, so the chip reports the start and end of
     * its own output.  The library then ends an utterance on that message
     * instead of guessing from silence, which could cut speech short. */
    rc8650_set_status_messages(e, 1);
    /* Default stage: smooth, output filter off. */
    apply_stage(g, 0, 0);
    return (jlong)(intptr_t)g;
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeClose(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g) return;
    rc8650_stop(g->e);
    rc8650_free(g->e);
    free(g);
}

JNIEXPORT jstring JNICALL
Java_com_droidrc8650_MainActivity_nativeInfo(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g) return (*env)->NewStringUTF(env, "");
    const rc8650_profile *p = &g->prof;
    char buf[256];
    unsigned vhi = p->version >> 8, vlo = p->version & 0xff;
    snprintf(buf, sizeof buf,
             "RC%u v%u.%02u (model %u) - %u voices, formant 0-%u",
             p->chip, vhi, vlo, p->model, p->voices, p->formant_max);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeVoiceCount(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    return g ? (jint)g->prof.voices : 0;
}

JNIEXPORT jstring JNICALL
Java_com_droidrc8650_MainActivity_nativeVoiceName(JNIEnv *env, jobject thiz, jlong h, jint i)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g || i < 0 || (unsigned)i >= g->prof.voices)
        return (*env)->NewStringUTF(env, "");
    const char *name = g->prof.voice_name[i];
    if (!name || !*name) {
        char buf[32];
        snprintf(buf, sizeof buf, "Voice %d", (int)i);
        return (*env)->NewStringUTF(env, buf);
    }
    return (*env)->NewStringUTF(env, name);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeSpeedMax(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g) return 0;
    return (jint)((g->prof.por_default & 0x80)
                  ? g->prof.speed_max_v86 : g->prof.speed_max_v8600);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeFormantMax(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    return g ? (jint)g->prof.formant_max : 0;
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeDefaultSpeed(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g) return 0;
    const rc8650_profile *p = &g->prof;
    if (p->rate_default < p->rungs)
        return (jint)p->rate[p->rate_default].speed;
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeVoiceFormant(JNIEnv *env, jobject thiz, jlong h, jint i)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g || i < 0 || (unsigned)i >= g->prof.voices) return 0;
    unsigned f = g->prof.preset[i].formant;
    if (f > g->prof.formant_max) f = g->prof.formant_max;
    return (jint)f;
}

/* Send a chip command such as CTRL+A "3O" or CTRL+A "129G".  The command
 * ends at its letter, so no CR is sent: with the punctuation filter set to All
 * the chip speaks a CR as "return".  NVDA builds its commands the same way. */
static void send_num (engine_t *g, int value, char letter)
{
    char cmd[32];
    int n = snprintf(cmd, sizeof cmd, "\x01%d%c", value, letter);
    if (n > 0)
        rc8650_write(g->e, cmd, (size_t)n);
}

static int clamp_int (int v, int lo, int hi)
{
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

/* A saved parameter, or the voice preset / chip default when it is -1. */
static int param_or (const engine_t *g, int idx, int preset_val, int def)
{
    int v = g->params[idx];
    if (v < 0) return preset_val >= 0 ? preset_val : def;
    return v;
}

/* Apply a voice and all chip parameters.  v86 < 0 keeps the power-on speed
 * scale.  pitch_override >= 0 replaces the saved pitch (for Android's pitch
 * multiplier).  Every parameter is sent explicitly so it follows the selected
 * voice and the saved settings even after an earlier utterance changed it. */
static void apply_voice (engine_t *g, int voice, int v86, int speed, int formant,
                         int pitch_override)
{
    const rc8650_profile *p = &g->prof;
    const rc8650_preset *q;
    /* STM (bit 0) makes the chip report the start and end of its output. */
    unsigned por = p->por_default | 0x01u;
    int pitch, artic, tone, expr, rev, delay, vol, pfr;

    if (voice < 0 || (unsigned)voice >= p->voices) voice = 0;
    if (speed < 0) speed = 0;
    q = &p->preset[voice];
    formant = clamp_int(formant, 0, (int)p->formant_max);
    pitch = pitch_override >= 0 ? pitch_override
                                : param_or(g, 0, q->pitch, 50);
    pitch = clamp_int(pitch, 0, 99);
    artic = clamp_int(param_or(g, 1, q->articulation, 5), 0, 9);
    tone  = clamp_int(param_or(g, 3, q->tone, 1), 0, 2);
    expr  = clamp_int(param_or(g, 4, q->expression, 5), 0, 9);
    rev   = clamp_int(param_or(g, 5, q->reverb, 0), 0, 9);
    delay = clamp_int(param_or(g, 6, q->word_delay, 0), 0, 15);
    vol   = clamp_int(param_or(g, 7, 5, 5), 0, 9);
    pfr   = clamp_int(param_or(g, 8, 14, 14), 0, 31);
    /* He does not use mode 0 ("All"): it reads the word "space" for every
     * space.  Mode 1 is all punctuation except CR, LF and space. */
    if ((pfr & 3) == 0) pfr |= 1;

    if (v86 >= 0) {
        por = (por & ~0x80u) | (v86 ? 0x80u : 0u);
    }
    send_num(g, (int)por, 'G');
    send_num(g, voice, 'O');
    send_num(g, pitch, 'P');
    send_num(g, artic, 'A');
    send_num(g, tone, 'X');
    send_num(g, expr, 'E');
    send_num(g, rev, 'R');
    send_num(g, delay, 'T');
    send_num(g, speed, 'S');
    send_num(g, formant, 'F');
    send_num(g, vol, 'V');
    send_num(g, pfr, 'B');
}

/* Queue text and end it with NUL, not CR. With the punctuation filter set to
 * All the chip speaks CR (it says "return"); NUL ends the utterance silently
 * in every punctuation mode. The Java callers pass printable ASCII only, so
 * the text has no control bytes of its own. */
static void say_nul (engine_t *g, const char *text)
{
    if (!g || !text || !*text) return;
    rc8650_write(g->e, text, strlen(text));
    rc8650_write(g->e, "\0", 1);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeSay(JNIEnv *env, jobject thiz, jlong h,
                                            jstring jtext, jint voice, jint speed, jint formant)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g || !jtext) return;
    apply_voice(g, voice, -1, speed, formant, -1);

    const char *text = (*env)->GetStringUTFChars(env, jtext, NULL);
    if (text) {
        say_nul(g, text);
        (*env)->ReleaseStringUTFChars(env, jtext, text);
    }
}

/* Speak for the TTS service: map Android's speech rate and pitch (percent,
 * 100 = normal) onto the chip's speed ladder and formant control. */
JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeSayTts(JNIEnv *env, jobject thiz, jlong h,
                                               jstring jtext, jint voice,
                                               jint rate_pct, jint pitch_pct)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g || !jtext) return;
    const rc8650_profile *p = &g->prof;
    int v86 = -1;
    int speed = 0;
    int formant;
    int pitch;
    int v;

    if (voice < 0 || (unsigned)voice >= p->voices) voice = 0;
    v = (int)voice;
    if (rate_pct <= 0) rate_pct = 100;
    if (pitch_pct <= 0) pitch_pct = 100;

    /* Speed: pick the rung of the measured rate ladder whose sentence length
     * is closest to the normal length divided by the requested rate. */
    if (p->rungs > 0 && p->rate_default < p->rungs
        && p->rate[p->rate_default].samples > 0) {
        double base = (double)p->rate[p->rate_default].samples;
        double target = base * 100.0 / (double)rate_pct;
        double best = -1.0;
        unsigned i;
        for (i = 0; i < p->rungs; i++) {
            double s = (double)p->rate[i].samples;
            double d;
            if (s <= 0.0) continue;
            d = s > target ? s / target : target / s;
            if (best < 0.0 || d < best) {
                best = d;
                v86 = p->rate[i].v86 ? 1 : 0;
                speed = p->rate[i].speed;
            }
        }
    }
    if (v86 < 0) {
        /* No ladder: scale the power-on speed range around its default. */
        int max = (p->por_default & 0x80) ? (int)p->speed_max_v86
                                           : (int)p->speed_max_v8600;
        int base = 0;
        if (p->rate_default < p->rungs) base = p->rate[p->rate_default].speed;
        if (max < 0) max = 0;
        if (rate_pct >= 100) {
            double f = (double)(rate_pct - 100) / 500.0;
            if (f > 1.0) f = 1.0;
            speed = base + (int)((max - base) * f + 0.5);
        } else {
            double f = (double)(100 - rate_pct) / 75.0;
            if (f > 1.0) f = 1.0;
            speed = base - (int)(base * f + 0.5);
        }
        if (speed < 0) speed = 0;
        if (speed > max) speed = max;
    }

    /* Pitch: Android's multiplier scales the chip's own pitch setting (nP,
     * 0-99) about the saved or preset value.  Formant comes from the saved
     * or preset setting, as it does in the app. */
    pitch = param_or(g, 0, p->preset[v].pitch, 50);
    pitch = (int)lround((double)pitch * (double)pitch_pct / 100.0);
    pitch = clamp_int(pitch, 0, 99);
    formant = param_or(g, 2, p->preset[v].formant, 0);
    formant = clamp_int(formant, 0, (int)p->formant_max);

    apply_voice(g, v, v86, speed, formant, pitch);

    const char *text = (*env)->GetStringUTFChars(env, jtext, NULL);
    if (text) {
        say_nul(g, text);
        (*env)->ReleaseStringUTFChars(env, jtext, text);
    }
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeRead(JNIEnv *env, jobject thiz, jlong h, jshortArray arr)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (!g) return 0;
    jsize cap = (*env)->GetArrayLength(env, arr);
    if (cap > 4096) cap = 4096;
    int16_t tmp[4096];
    int done = 0;
    size_t n = rc8650_read_s16(g->e, tmp, (size_t)cap, &done);
    if (n > 0)
        (*env)->SetShortArrayRegion(env, arr, 0, (jsize)n, tmp);
    return (jint)n;
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeStop(JNIEnv *env, jobject thiz, jlong h)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    if (g) rc8650_stop(g->e);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeSetOutputRate(JNIEnv *env, jobject thiz, jlong h, jint hz)
{
    (void)thiz;
    engine_t *g = (engine_t *)(intptr_t)h;
    if (g && hz > 0) rc8650_set_output_rate(g->e, (unsigned)hz);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeSetStage(JNIEnv *env, jobject thiz, jlong h,
                                                 jint mode, jint filter_hz)
{
    (void)thiz;
    engine_t *g = (engine_t *)(intptr_t)h;
    if (g) apply_stage(g, (int)mode, (int)filter_hz);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeSetParams(JNIEnv *env, jobject thiz, jlong h,
                                                  jintArray arr)
{
    (void)thiz;
    engine_t *g = (engine_t *)(intptr_t)h;
    jint tmp[9];
    jsize n, i;
    if (!g || !arr) return;
    n = (*env)->GetArrayLength(env, arr);
    if (n > 9) n = 9;
    for (i = 0; i < 9; i++) tmp[i] = -1;
    (*env)->GetIntArrayRegion(env, arr, 0, n, tmp);
    for (i = 0; i < 9; i++) g->params[i] = tmp[i];
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_MainActivity_nativeVoiceParam(JNIEnv *env, jobject thiz, jlong h,
                                                  jint i, jint field)
{
    engine_t *g = (engine_t *)(intptr_t)h;
    const rc8650_preset *q;
    if (!g || i < 0 || (unsigned)i >= g->prof.voices) return 0;
    q = &g->prof.preset[i];
    switch (field) {
    case 0: return q->pitch;
    case 1: return q->articulation;
    case 2: return q->formant;
    case 3: return q->tone;
    case 4: return q->expression;
    case 5: return q->reverb;
    case 6: return q->word_delay;
    }
    return 0;
}

/* --- Text-to-speech service bindings --------------------------------------
 * The TTS service runs in its own process (:tts), so it gets its own copy of
 * the emulator core. These forward to the same native helpers above; only
 * nativeSetOutputRate is new, since the TTS framework picks the sample rate
 * per request. */

JNIEXPORT jlong JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeOpen(JNIEnv *env, jobject thiz, jbyteArray arr)
{
    return Java_com_droidrc8650_MainActivity_nativeOpen(env, thiz, arr);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeClose(JNIEnv *env, jobject thiz, jlong h)
{
    Java_com_droidrc8650_MainActivity_nativeClose(env, thiz, h);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeVoiceCount(JNIEnv *env, jobject thiz, jlong h)
{
    return Java_com_droidrc8650_MainActivity_nativeVoiceCount(env, thiz, h);
}

JNIEXPORT jstring JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeVoiceName(JNIEnv *env, jobject thiz, jlong h, jint i)
{
    return Java_com_droidrc8650_MainActivity_nativeVoiceName(env, thiz, h, i);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeSpeedMax(JNIEnv *env, jobject thiz, jlong h)
{
    return Java_com_droidrc8650_MainActivity_nativeSpeedMax(env, thiz, h);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeFormantMax(JNIEnv *env, jobject thiz, jlong h)
{
    return Java_com_droidrc8650_MainActivity_nativeFormantMax(env, thiz, h);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeDefaultSpeed(JNIEnv *env, jobject thiz, jlong h)
{
    return Java_com_droidrc8650_MainActivity_nativeDefaultSpeed(env, thiz, h);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeVoiceFormant(JNIEnv *env, jobject thiz, jlong h, jint i)
{
    return Java_com_droidrc8650_MainActivity_nativeVoiceFormant(env, thiz, h, i);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeSetOutputRate(JNIEnv *env, jobject thiz, jlong h, jint hz)
{
    Java_com_droidrc8650_MainActivity_nativeSetOutputRate(env, thiz, h, hz);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeSetStage(JNIEnv *env, jobject thiz, jlong h,
                                                     jint mode, jint filter_hz)
{
    Java_com_droidrc8650_MainActivity_nativeSetStage(env, thiz, h, mode, filter_hz);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeSetParams(JNIEnv *env, jobject thiz, jlong h,
                                                      jintArray arr)
{
    Java_com_droidrc8650_MainActivity_nativeSetParams(env, thiz, h, arr);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeSay(JNIEnv *env, jobject thiz, jlong h,
                                                jstring jtext, jint voice, jint speed, jint formant)
{
    Java_com_droidrc8650_MainActivity_nativeSay(env, thiz, h, jtext, voice, speed, formant);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_MainActivity_nativeSayTts(JNIEnv *env, jobject thiz, jlong h,
                                               jstring jtext, jint voice,
                                               jint rate_pct, jint pitch_pct);

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeSayTts(JNIEnv *env, jobject thiz, jlong h,
                                                   jstring jtext, jint voice,
                                                   jint rate_pct, jint pitch_pct)
{
    Java_com_droidrc8650_MainActivity_nativeSayTts(env, thiz, h, jtext, voice, rate_pct, pitch_pct);
}

JNIEXPORT jint JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeRead(JNIEnv *env, jobject thiz, jlong h, jshortArray arr)
{
    return Java_com_droidrc8650_MainActivity_nativeRead(env, thiz, h, arr);
}

JNIEXPORT void JNICALL
Java_com_droidrc8650_Rc8650TtsService_nativeStop(JNIEnv *env, jobject thiz, jlong h)
{
    Java_com_droidrc8650_MainActivity_nativeStop(env, thiz, h);
}
