// JNI bridge: whisper.cpp transcription for the ClipForge Android app.
//
// Exposes three functions to io.github.rustys90.clipforge.stt.WhisperEngine
// (declared @JvmStatic in the companion object, hence the plain class names):
//   jlong  nativeInit(String modelPath)              -> whisper_context* (0 on failure)
//   void   nativeFree(jlong ctx)
//   String nativeTranscribe(jlong ctx, String wavPath, ProgressListener listener)
//            -> JSON array of segments
//            [{"s":startSec,"e":endSec,"t":"text"}, ...]
//          or {"error":"message"} on failure.
//   String nativeTranscribeWords(jlong ctx, String wavPath, ProgressListener listener)
//            -> JSON array of words with TRUE word-level timestamps
//            [{"s":startSec,"e":endSec,"t":"word"}, ...]
//          or {"error":"message"} on failure.
// The listener may be null; when present it receives whisper.cpp's real
// inference progress (0-100) on the calling thread.
//
// The WAV must be 16 kHz mono PCM (16-bit) or 32-bit float — the app's audio
// pipeline (FFmpeg) produces exactly that before calling in.
// Segment timestamps from whisper.cpp are in 10 ms units; converted to seconds.
//
// NOTE: whisper_full() is not thread-safe on one context. The Kotlin wrapper
// serializes all transcribe calls with a Mutex.

#include <jni.h>
#include <android/log.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#include "whisper.h"

#define TAG "ManiClipsWhisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ---------------------------------------------------------------------------
// Real inference progress: whisper.cpp's progress_callback (0-100) is
// forwarded to a Kotlin ProgressListener so the UI can show a genuine
// progress bar + ETA instead of an indeterminate spinner.
// The callback fires on the same thread that runs whisper_full(), so the
// JNIEnv* captured at entry is valid for the whole call.
// ---------------------------------------------------------------------------

struct ProgressBridge {
    JNIEnv * env;
    jobject listener; // global ref
    jmethodID mid;    // ProgressListener.onProgress(I)V
};

static void whisper_progress_cb(struct whisper_context * /*ctx*/,
                                struct whisper_state * /*state*/,
                                int progress,
                                void * user_data) {
    auto * bridge = reinterpret_cast<ProgressBridge *>(user_data);
    bridge->env->CallVoidMethod(bridge->listener, bridge->mid, (jint) progress);
    if (bridge->env->ExceptionCheck()) bridge->env->ExceptionClear();
}

static ProgressBridge * setup_progress(JNIEnv * env, jobject listener) {
    if (!listener) return nullptr;
    jclass cls = env->GetObjectClass(listener);
    if (!cls) return nullptr;
    jmethodID mid = env->GetMethodID(cls, "onProgress", "(I)V");
    if (!mid) return nullptr;
    auto * bridge = new ProgressBridge();
    bridge->env = env;
    bridge->listener = env->NewGlobalRef(listener);
    bridge->mid = mid;
    return bridge;
}

static void teardown_progress(ProgressBridge * bridge) {
    if (!bridge) return;
    bridge->env->DeleteGlobalRef(bridge->listener);
    delete bridge;
}

// ---------------------------------------------------------------------------
// Minimal WAV reader (RIFF, 16 kHz mono, 16-bit PCM or 32-bit float)
// ---------------------------------------------------------------------------

struct WavData {
    std::vector<float> samples;
    bool ok = false;
    std::string error;
};

static uint32_t read_u32le(const uint8_t * p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static uint16_t read_u16le(const uint8_t * p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static WavData read_wav_16k_mono(const char * path) {
    WavData out;
    FILE * f = fopen(path, "rb");
    if (!f) { out.error = "cannot open wav file"; return out; }

    uint8_t hdr[12];
    if (fread(hdr, 1, 12, f) != 12 || memcmp(hdr, "RIFF", 4) != 0 || memcmp(hdr + 8, "WAVE", 4) != 0) {
        fclose(f);
        out.error = "not a RIFF/WAVE file";
        return out;
    }

    uint16_t audio_fmt = 0, channels = 0, bits = 0;
    uint32_t sample_rate = 0;
    long data_off = -1;
    uint32_t data_len = 0;
    bool have_fmt = false;

    while (!feof(f)) {
        uint8_t ch[8];
        if (fread(ch, 1, 8, f) != 8) break;
        uint32_t sz = read_u32le(ch + 4);
        if (memcmp(ch, "fmt ", 4) == 0) {
            std::vector<uint8_t> fmt(sz);
            if (fread(fmt.data(), 1, sz, f) != sz || sz < 16) {
                fclose(f);
                out.error = "bad fmt chunk";
                return out;
            }
            audio_fmt   = read_u16le(fmt.data() + 0);
            channels    = read_u16le(fmt.data() + 2);
            sample_rate = read_u32le(fmt.data() + 4);
            bits        = read_u16le(fmt.data() + 14);
            have_fmt = true;
        } else if (memcmp(ch, "data", 4) == 0) {
            data_off = ftell(f);
            data_len = sz;
            break; // data is what we need; stop scanning
        } else {
            fseek(f, sz + (sz & 1), SEEK_CUR); // skip + pad byte
        }
    }

    if (!have_fmt)        { fclose(f); out.error = "wav has no fmt chunk"; return out; }
    if (data_off < 0)     { fclose(f); out.error = "wav has no data chunk"; return out; }
    if (sample_rate != 16000) { fclose(f); out.error = "wav must be 16 kHz"; return out; }
    if (channels != 1)    { fclose(f); out.error = "wav must be mono"; return out; }
    if (!((audio_fmt == 1 && bits == 16) || (audio_fmt == 3 && bits == 32))) {
        fclose(f);
        out.error = "wav must be 16-bit PCM or 32-bit float";
        return out;
    }

    fseek(f, data_off, SEEK_SET);
    if (audio_fmt == 1) {
        size_t n = data_len / 2;
        std::vector<int16_t> pcm(n);
        size_t got = fread(pcm.data(), 2, n, f);
        out.samples.resize(got);
        for (size_t i = 0; i < got; i++) out.samples[i] = pcm[i] / 32768.0f;
    } else {
        size_t n = data_len / 4;
        out.samples.resize(n);
        size_t got = fread(out.samples.data(), 4, n, f);
        out.samples.resize(got);
    }
    fclose(f);

    if (out.samples.empty()) { out.error = "wav has no audio samples"; return out; }
    out.ok = true;
    return out;
}

// ---------------------------------------------------------------------------
// JSON helpers
// ---------------------------------------------------------------------------

static void json_escape(std::string & dst, const char * src) {
    for (const char * p = src; *p; p++) {
        unsigned char c = (unsigned char)*p;
        switch (c) {
            case '\"': dst += "\\\""; break;
            case '\\': dst += "\\\\"; break;
            case '\b': dst += "\\b";  break;
            case '\f': dst += "\\f";  break;
            case '\n': dst += "\\n";  break;
            case '\r': dst += "\\r";  break;
            case '\t': dst += "\\t";  break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    dst += buf;
                } else {
                    dst += (char)c;
                }
        }
    }
}

static std::string json_error(const std::string & msg) {
    std::string j = "{\"error\":\"";
    json_escape(j, msg.c_str());
    j += "\"}";
    return j;
}

// ---------------------------------------------------------------------------
// JNI entry points
// ---------------------------------------------------------------------------

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeInit(JNIEnv * env, jclass, jstring model_path) {
    const char * path = env->GetStringUTFChars(model_path, nullptr);
    LOGI("loading model: %s", path);
    whisper_context * ctx =
        whisper_init_from_file_with_params(path, whisper_context_default_params());
    env->ReleaseStringUTFChars(model_path, path);
    if (!ctx) {
        LOGE("whisper_init_from_file_with_params failed");
        return 0;
    }
    LOGI("model loaded");
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeFree(JNIEnv *, jclass, jlong ctx_ptr) {
    auto * ctx = reinterpret_cast<whisper_context *>(ctx_ptr);
    if (ctx) whisper_free(ctx);
}

JNIEXPORT jstring JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeTranscribe(
        JNIEnv * env, jclass, jlong ctx_ptr, jstring wav_path, jobject listener) {
    auto * ctx = reinterpret_cast<whisper_context *>(ctx_ptr);
    if (!ctx) return env->NewStringUTF(json_error("transcriber not initialized").c_str());

    const char * path = env->GetStringUTFChars(wav_path, nullptr);
    WavData wav = read_wav_16k_mono(path);
    env->ReleaseStringUTFChars(wav_path, path);
    if (!wav.ok) return env->NewStringUTF(json_error(wav.error).c_str());

    unsigned hw = std::thread::hardware_concurrency();
    int n_threads = hw == 0 ? 4 : (int) (hw > 8 ? 8 : hw);

    ProgressBridge * bridge = setup_progress(env, listener);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_realtime   = false;
    params.print_progress   = false;
    params.print_timestamps = false;
    params.print_special    = false;
    params.translate        = false;
    params.language         = "auto"; // auto-detect; desktop parity for mixed-language videos
    params.n_threads        = n_threads;
    params.offset_ms        = 0;
    params.no_context       = true;
    params.single_segment   = false;
    if (bridge) {
        params.progress_callback = whisper_progress_cb;
        params.progress_callback_user_data = bridge;
    }

    LOGI("transcribing %zu samples on %d threads", wav.samples.size(), n_threads);
    int rc = whisper_full(ctx, params, wav.samples.data(), (int) wav.samples.size());
    teardown_progress(bridge);
    if (rc != 0) {
        return env->NewStringUTF(json_error("whisper_full failed").c_str());
    }

    const int n_segments = whisper_full_n_segments(ctx);
    std::string json;
    json.reserve(n_segments * 64);
    json += "[";
    for (int i = 0; i < n_segments; i++) {
        const double t0 = whisper_full_get_segment_t0(ctx, i) * 0.01; // 10ms units -> s
        const double t1 = whisper_full_get_segment_t1(ctx, i) * 0.01;
        const char * text = whisper_full_get_segment_text(ctx, i);
        if (i > 0) json += ",";
        char times[64];
        snprintf(times, sizeof(times), "{\"s\":%.2f,\"e\":%.2f,\"t\":\"", t0, t1);
        json += times;
        json_escape(json, text ? text : "");
        json += "\"}";
    }
    json += "]";
    LOGI("transcription done: %d segments", n_segments);
    return env->NewStringUTF(json.c_str());
}

// ---------------------------------------------------------------------------
// Word-level transcription using whisper.cpp token timestamps.
// Tokens are grouped into words on BPE word boundaries (leading space).
// Returns [{"s":startSec,"e":endSec,"t":"word"}, ...]
// ---------------------------------------------------------------------------

static std::string trim_spaces(const std::string & s) {
    size_t a = s.find_first_not_of(" \t");
    if (a == std::string::npos) return "";
    size_t b = s.find_last_not_of(" \t");
    return s.substr(a, b - a + 1);
}

JNIEXPORT jstring JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeTranscribeWords(
        JNIEnv * env, jclass, jlong ctx_ptr, jstring wav_path, jobject listener) {
    auto * ctx = reinterpret_cast<whisper_context *>(ctx_ptr);
    if (!ctx) return env->NewStringUTF(json_error("transcriber not initialized").c_str());

    const char * path = env->GetStringUTFChars(wav_path, nullptr);
    WavData wav = read_wav_16k_mono(path);
    env->ReleaseStringUTFChars(wav_path, path);
    if (!wav.ok) return env->NewStringUTF(json_error(wav.error).c_str());

    unsigned hw = std::thread::hardware_concurrency();
    int n_threads = hw == 0 ? 4 : (int) (hw > 8 ? 8 : hw);

    ProgressBridge * bridge = setup_progress(env, listener);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_realtime   = false;
    params.print_progress   = false;
    params.print_timestamps = false;
    params.print_special    = false;
    params.translate        = false;
    params.language         = "auto";
    params.n_threads        = n_threads;
    params.offset_ms        = 0;
    params.no_context       = true;
    params.single_segment   = false;
    params.token_timestamps = true; // enable per-token timing
    if (bridge) {
        params.progress_callback = whisper_progress_cb;
        params.progress_callback_user_data = bridge;
    }

    LOGI("word-transcribing %zu samples on %d threads", wav.samples.size(), n_threads);
    int rc = whisper_full(ctx, params, wav.samples.data(), (int) wav.samples.size());
    teardown_progress(bridge);
    if (rc != 0) {
        return env->NewStringUTF(json_error("whisper_full failed").c_str());
    }

    const int n_segments = whisper_full_n_segments(ctx);
    std::string json = "[";
    bool first_word = true;

    auto emit_word = [&](const std::string & text, double t0, double t1) {
        std::string w = trim_spaces(text);
        if (w.empty() || t0 < 0 || t1 < t0) return;
        if (!first_word) json += ",";
        first_word = false;
        char times[64];
        snprintf(times, sizeof(times), "{\"s\":%.2f,\"e\":%.2f,\"t\":\"", t0, t1);
        json += times;
        json_escape(json, w.c_str());
        json += "\"}";
    };

    for (int i = 0; i < n_segments; i++) {
        const int n_tokens = whisper_full_n_tokens(ctx, i);
        std::string cur;
        double cur_t0 = -1.0, cur_t1 = -1.0;

        for (int j = 0; j < n_tokens; j++) {
            whisper_token_data data = whisper_full_get_token_data(ctx, i, j);
            if (data.t0 < 0) continue; // no timestamp: special token, skip
            const char * txt = whisper_full_get_token_text(ctx, i, j);
            std::string s(txt ? txt : "");
            if (s.empty()) continue;

            const bool boundary = (s[0] == ' ');
            if (boundary && !cur.empty()) {
                emit_word(cur, cur_t0, cur_t1);
                cur.clear();
                cur_t0 = -1.0;
            }
            if (boundary) {
                s = trim_spaces(s);
                cur_t0 = data.t0 * 0.01; // 10ms units -> s
            } else if (cur.empty()) {
                cur_t0 = data.t0 * 0.01;
            }
            cur += s;
            cur_t1 = data.t1 * 0.01;
        }
        if (!cur.empty()) emit_word(cur, cur_t0, cur_t1);
    }

    json += "]";
    LOGI("word transcription done");
    return env->NewStringUTF(json.c_str());
}

} // extern "C"
