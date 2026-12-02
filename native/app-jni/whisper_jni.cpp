#include <jni.h>
#include <android/log.h>
#include <whisper.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <memory>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#define TAG "MDSMomentWhisper"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct AudioData {
    std::vector<float> samples;
};

uint16_t u16(const unsigned char* p) {
    return static_cast<uint16_t>(p[0] | (p[1] << 8));
}
uint32_t u32(const unsigned char* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

bool readWav16kMono(const char* path, AudioData& out, std::string& error) {
    std::ifstream in(path, std::ios::binary);
    if (!in) { error = "Cannot open WAV file"; return false; }

    unsigned char header[12];
    if (!in.read(reinterpret_cast<char*>(header), sizeof(header)) ||
        std::memcmp(header, "RIFF", 4) != 0 ||
        std::memcmp(header + 8, "WAVE", 4) != 0) {
        error = "Invalid RIFF/WAVE file"; return false;
    }

    uint16_t format = 0, channels = 0, bits = 0;
    uint32_t sampleRate = 0;
    std::vector<unsigned char> pcm;
    while (in && (!format || pcm.empty())) {
        unsigned char chunk[8];
        if (!in.read(reinterpret_cast<char*>(chunk), 8)) break;
        const uint32_t size = u32(chunk + 4);
        if (std::memcmp(chunk, "fmt ", 4) == 0) {
            std::vector<unsigned char> fmt(size);
            if (size < 16 || !in.read(reinterpret_cast<char*>(fmt.data()), size)) {
                error = "Invalid WAV fmt chunk"; return false;
            }
            format = u16(fmt.data());
            channels = u16(fmt.data() + 2);
            sampleRate = u32(fmt.data() + 4);
            bits = u16(fmt.data() + 14);
        } else if (std::memcmp(chunk, "data", 4) == 0) {
            pcm.resize(size);
            if (!in.read(reinterpret_cast<char*>(pcm.data()), size)) {
                error = "Truncated WAV data"; return false;
            }
        } else {
            in.seekg(size, std::ios::cur);
        }
        if (size & 1) in.seekg(1, std::ios::cur);
    }

    if (format != 1 || channels != 1 || sampleRate != WHISPER_SAMPLE_RATE || bits != 16) {
        error = "Expected 16 kHz, mono, 16-bit PCM WAV"; return false;
    }
    if (pcm.empty() || (pcm.size() % 2) != 0) {
        error = "WAV contains no valid PCM samples"; return false;
    }
    out.samples.resize(pcm.size() / 2);
    for (size_t i = 0; i < out.samples.size(); ++i) {
        const int16_t value = static_cast<int16_t>(u16(pcm.data() + i * 2));
        out.samples[i] = static_cast<float>(value) / 32768.0f;
    }
    return true;
}

std::string jsonEscape(const char* value) {
    std::string out = "\"";
    if (value) {
        for (const unsigned char c : std::string(value)) {
            switch (c) {
                case '"': out += "\\\""; break;
                case '\\': out += "\\\\"; break;
                case '\n': out += "\\n"; break;
                case '\r': out += "\\r"; break;
                case '\t': out += "\\t"; break;
                default:
                    if (c < 0x20) {
                        const char hex[] = "0123456789abcdef";
                        out += "\\u00";
                        out += hex[(c >> 4) & 0xf];
                        out += hex[c & 0xf];
                    } else out += static_cast<char>(c);
            }
        }
    }
    out += "\"";
    return out;
}

struct ProgressData {
    JavaVM* vm = nullptr;
    jobject listener = nullptr;
    jmethodID method = nullptr;
};

void onProgress(struct whisper_context*, struct whisper_state*, int percent, void* userData) {
    auto* data = static_cast<ProgressData*>(userData);
    if (!data || !data->vm || !data->listener || !data->method) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint status = data->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (data->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (status != JNI_OK) return;
    env->CallVoidMethod(data->listener, data->method, static_cast<jint>(std::clamp(percent, 0, 100)));
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) data->vm->DetachCurrentThread();
}

jobject makeProgressData(JNIEnv* env, jobject listener, ProgressData& data) {
    if (!listener) return nullptr;
    env->GetJavaVM(&data.vm);
    data.listener = env->NewGlobalRef(listener);
    jclass cls = env->GetObjectClass(listener);
    data.method = env->GetMethodID(cls, "onProgress", "(I)V");
    env->DeleteLocalRef(cls);
    return data.listener;
}

void releaseProgressData(JNIEnv* env, ProgressData& data) {
    if (data.listener) env->DeleteGlobalRef(data.listener);
    data.listener = nullptr;
}

std::string transcribe(struct whisper_context* ctx, const char* path, jobject listener,
                       JNIEnv* env, bool wordsOnly) {
    if (!ctx) return "{\"error\":\"Whisper context is not initialized\"}";
    AudioData audio;
    std::string error;
    if (!readWav16kMono(path, audio, error)) {
        return std::string("{\"error\":") + jsonEscape(error.c_str()) + "}";
    }

    ProgressData progress;
    makeProgressData(env, listener, progress);
    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    // Keep inference responsive on mid-range Android phones. Using every
    // available core can cause thermal throttling and make the editor appear
    // frozen; cap Whisper to a small, predictable worker pool.
    const unsigned int cores = std::thread::hardware_concurrency();
    const int recommendedThreads = cores > 1 ? static_cast<int>(cores) - 1 : 2;
    params.n_threads = std::clamp(recommendedThreads, 2, 4);
    params.language = "auto";
    params.detect_language = true;
    params.translate = false;
    params.no_context = true;
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.token_timestamps = wordsOnly;
    params.progress_callback = onProgress;
    params.progress_callback_user_data = &progress;

    const int rc = whisper_full(ctx, params, audio.samples.data(),
                                static_cast<int>(audio.samples.size()));
    releaseProgressData(env, progress);
    if (rc != 0) return "{\"error\":\"whisper_full inference failed\"}";

    std::ostringstream json;
    json << "[";
    bool first = true;
    const int nSegments = whisper_full_n_segments(ctx);
    for (int i = 0; i < nSegments; ++i) {
        const double segStart = whisper_full_get_segment_t0(ctx, i) * 0.01;
        const double segEnd = whisper_full_get_segment_t1(ctx, i) * 0.01;
        if (!wordsOnly) {
            if (!first) json << ",";
            first = false;
            json << "{\"s\":" << segStart << ",\"e\":" << segEnd
                 << ",\"t\":" << jsonEscape(whisper_full_get_segment_text(ctx, i)) << "}";
            continue;
        }

        std::string current;
        int64_t currentStart = -1, currentEnd = -1;
        const int nTokens = whisper_full_n_tokens(ctx, i);
        auto flush = [&]() {
            if (current.empty()) return;
            if (!first) json << ",";
            first = false;
            const double s = currentStart >= 0 ? currentStart * 0.01 : segStart;
            const double e = currentEnd >= 0 ? currentEnd * 0.01 : segEnd;
            json << "{\"s\":" << s << ",\"e\":" << std::max(e, s + 0.01)
                 << ",\"t\":" << jsonEscape(current.c_str()) << "}";
            current.clear();
            currentStart = currentEnd = -1;
        };
        for (int j = 0; j < nTokens; ++j) {
            const char* token = whisper_full_get_token_text(ctx, i, j);
            if (!token || !*token || token[0] == '<') continue;
            const bool beginsWord = token[0] == ' ' || token[0] == '\n' || token[0] == '\t';
            if (beginsWord && !current.empty()) flush();
            if (current.empty()) currentStart = whisper_full_get_token_data(ctx, i, j).t0;
            current += token;
            currentEnd = whisper_full_get_token_data(ctx, i, j).t1;
        }
        flush();
    }
    json << "]";
    return json.str();
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeInit(
        JNIEnv* env, jclass, jstring modelPath) {
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_context_params params = whisper_context_default_params();
    params.use_gpu = false;
    whisper_context* ctx = whisper_init_from_file_with_params(path, params);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!ctx) LOGE("Failed to initialize Whisper model");
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeFree(
        JNIEnv*, jclass, jlong handle) {
    auto* ctx = reinterpret_cast<whisper_context*>(handle);
    if (ctx) whisper_free(ctx);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeTranscribe(
        JNIEnv* env, jclass, jlong handle, jstring wavPath, jobject listener) {
    const char* path = env->GetStringUTFChars(wavPath, nullptr);
    const std::string result = transcribe(reinterpret_cast<whisper_context*>(handle),
                                           path, listener, env, false);
    env->ReleaseStringUTFChars(wavPath, path);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_rustys90_clipforge_stt_WhisperEngine_nativeTranscribeWords(
        JNIEnv* env, jclass, jlong handle, jstring wavPath, jobject listener) {
    const char* path = env->GetStringUTFChars(wavPath, nullptr);
    const std::string result = transcribe(reinterpret_cast<whisper_context*>(handle),
                                           path, listener, env, true);
    env->ReleaseStringUTFChars(wavPath, path);
    return env->NewStringUTF(result.c_str());
}
