#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <sys/stat.h>
#include <cstdint>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

namespace {
constexpr const char * TAG = "SeeAssistOfflineVQA";
std::mutex inference_mutex;
std::once_flag backend_once;

struct JString {
    JNIEnv * env;
    jstring value;
    const char * data;
    JString(JNIEnv * e, jstring v) : env(e), value(v), data(e->GetStringUTFChars(v, nullptr)) {}
    ~JString() { if (data) env->ReleaseStringUTFChars(value, data); }
    std::string str() const {
        if (!data) throw std::runtime_error("Unable to read input text");
        return data;
    }
};

struct ModelDel { void operator()(llama_model * p) const { if (p) llama_model_free(p); } };
struct CtxDel { void operator()(llama_context * p) const { if (p) llama_free(p); } };
struct MtmdDel { void operator()(mtmd_context * p) const { if (p) mtmd_free(p); } };
struct ChunksDel { void operator()(mtmd_input_chunks * p) const { if (p) mtmd_input_chunks_free(p); } };
struct SampDel { void operator()(llama_sampler * p) const { if (p) llama_sampler_free(p); } };
struct BatchDel { void operator()(llama_batch_ext * p) const { if (p) llama_batch_ext_free(p); } };


using Clock = std::chrono::steady_clock;
long long millis(Clock::time_point a, Clock::time_point b) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(b-a).count();
}
struct Stamp {
    off_t size; time_t sec; long nsec;
    bool operator==(const Stamp & b) const {
        return size == b.size && sec == b.sec && nsec == b.nsec;
    }
};
Stamp file_stamp(const std::string & path) {
    struct stat st{};
    if (stat(path.c_str(), &st) != 0) throw std::runtime_error("Installed model is missing");
    return {st.st_size, st.st_mtim.tv_sec, st.st_mtim.tv_nsec};
}
struct Engine {
    std::string language_path, vision_path;
    Stamp language_stamp{}, vision_stamp{};
    // Destructors run in reverse order: vision and context before language weights.
    std::unique_ptr<llama_model, ModelDel> model;
    std::unique_ptr<llama_context, CtxDel> context;
    std::unique_ptr<mtmd_context, MtmdDel> vision;
};
std::unique_ptr<Engine> cached;
std::string last_profile;

bool ensure_engine(const std::string & language_path, const std::string & vision_path) {
    std::call_once(backend_once, [] { llama_backend_init(); });
    const Stamp lang = file_stamp(language_path);
    const Stamp vis = file_stamp(vision_path);
    if (cached && cached->language_path == language_path &&
        cached->vision_path == vision_path &&
        cached->language_stamp == lang && cached->vision_stamp == vis) {
        return true;
    }

    // Bound peak memory when the user replaces an imported model.
    cached.reset();
    auto fresh = std::make_unique<Engine>();
    fresh->language_path = language_path;
    fresh->vision_path = vision_path;
    fresh->language_stamp = lang;
    fresh->vision_stamp = vis;
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    fresh->model.reset(llama_model_load_from_file(language_path.c_str(), mp));
    if (!fresh->model) throw std::runtime_error("Could not open the trained Q4 model");

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = 4096;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = 4;
    cp.n_threads_batch = 4;
    fresh->context.reset(llama_init_from_model(fresh->model.get(), cp));
    if (!fresh->context) throw std::runtime_error("Insufficient RAM for the language context");

    mtmd_context_params vp = mtmd_context_params_default();
    vp.use_gpu = false;
    vp.n_threads = 4;
    vp.print_timings = false;
    fresh->vision.reset(mtmd_init_from_file(vision_path.c_str(), fresh->model.get(), vp));
    if (!fresh->vision) throw std::runtime_error("Could not initialize the vision component");
    cached = std::move(fresh);
    return false;
}

std::string generate(const std::string & model_path,
                     const std::string & vision_path,
                     const std::vector<unsigned char> & jpeg,
                     const std::string & question) {
    if (jpeg.empty() || jpeg.size() > 8 * 1024 * 1024)
        throw std::runtime_error("JPEG must be between 1 byte and 8 MB");
    if (question.empty() || question.size() > 1000)
        throw std::runtime_error("Question must contain 1 to 1000 bytes");

    const auto started = Clock::now();
    const bool was_warm = ensure_engine(model_path, vision_path);
    const auto loaded = Clock::now();
    // Reset all previous image/text tokens; weights and inference buffers stay cached.
    llama_memory_clear(llama_get_memory(cached->context.get()), true);
    const auto vision_started = Clock::now();
    auto init_opt = mtmd_helper_init_opt_default();
    auto bitmap = mtmd_helper_bitmap_init_from_buf(
        cached->vision.get(), jpeg.data(), jpeg.size(), false, init_opt);
    if (!bitmap.bitmap) throw std::runtime_error("Unable to decode JPEG image");
    if (bitmap.video_ctx) {
        mtmd_helper_video_free(bitmap.video_ctx);
    }
    // mtmd_tokenize copies image input into internally managed chunks.
    std::string prompt =
        "<|im_start|>user\n<__media__>\n" + question +
        "\n<|im_end|>\n<|im_start|>assistant\n";
    mtmd_input_text txt = {prompt.data(), prompt.size(), true, true};
    const mtmd_bitmap * images[] = {bitmap.bitmap};
    std::unique_ptr<mtmd_input_chunks, ChunksDel> chunks(mtmd_input_chunks_init());
    if (!chunks) {
        mtmd_bitmap_free(bitmap.bitmap);
        throw std::runtime_error("Cannot allocate vision tokens");
    }
    const int t = mtmd_tokenize(cached->vision.get(), chunks.get(), &txt, images, 1);
    mtmd_bitmap_free(bitmap.bitmap);
    if (t != 0) throw std::runtime_error("Image tokenization failed: " + std::to_string(t));

    llama_pos n_past = 0;
    const int ev = mtmd_helper_eval_chunks(
        cached->vision.get(), cached->context.get(), chunks.get(), 0, 0, 512, true, &n_past);
    if (ev != 0) throw std::runtime_error("Vision encoding failed: " + std::to_string(ev));
    if (n_past >= 4096 - 64) throw std::runtime_error("Image exceeded the model context limit");

    const auto vision_done = Clock::now();

    std::unique_ptr<llama_sampler, SampDel> sampler(llama_sampler_init_greedy());
    std::unique_ptr<llama_batch_ext, BatchDel> batch(llama_batch_ext_init(cached->context.get()));
    if (!sampler || !batch) throw std::runtime_error("Unable to create response sampler");
    const llama_vocab * vocab = llama_model_get_vocab(cached->model.get());
    std::string answer;
    constexpr int max_tokens = 48;

    for (int i = 0; i < max_tokens; ++i) {
        const llama_token token = llama_sampler_sample(sampler.get(), cached->context.get(), -1);
        if (llama_vocab_is_eog(vocab, token)) break;

        char token_buf[4096];
        const int nchars = llama_token_to_piece(vocab, token, token_buf, sizeof(token_buf), 0, false);
        if (nchars < 0 || nchars >= static_cast<int>(sizeof(token_buf))) {
            throw std::runtime_error("Unexpected oversized model token");
        }
        if (nchars > 0) answer.append(token_buf, nchars);

        llama_batch_ext_clear(batch.get());
        const int idx = llama_batch_ext_add_token(batch.get(), 0, token);
        if (idx < 0 ||
            !llama_batch_ext_set_pos(batch.get(), idx, &n_past) ||
            !llama_batch_ext_set_output_logits(batch.get(), idx, true) ||
            llama_process(cached->context.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            throw std::runtime_error("Response generation failed");
        }
        ++n_past;
    }
    if (answer.empty()) throw std::runtime_error("The model produced no text");
    const auto finished = Clock::now();
    char profile[256];
    std::snprintf(profile, sizeof(profile),
        "AI total %.1fs | setup %.1fs | vision %.1fs | answer %.1fs (%s)",
        millis(started, finished) / 1000.0,
        millis(started, loaded) / 1000.0,
        millis(vision_started, vision_done) / 1000.0,
        millis(vision_done, finished) / 1000.0,
        was_warm ? "warm" : "cold");
    last_profile = profile;
    __android_log_print(ANDROID_LOG_INFO, TAG, "%s", profile);
    return answer;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_offline_OfflineVqaEngine_answerFromJpeg(
    JNIEnv * env, jobject /*self*/, jstring model_path, jstring vision_path,
    jbyteArray image_bytes, jstring question) {

    std::lock_guard<std::mutex> lock(inference_mutex);
    try {
        if (!model_path || !vision_path || !image_bytes || !question) {
            throw std::runtime_error("Missing model, projector, image, or question");
        }
        JString model(env, model_path);
        JString vision(env, vision_path);
        JString prompt(env, question);
        const jsize len = env->GetArrayLength(image_bytes);
        if (len < 1 || len > 8 * 1024 * 1024) {
            throw std::runtime_error("Invalid image size");
        }
        std::vector<unsigned char> jpeg(static_cast<size_t>(len));
        env->GetByteArrayRegion(image_bytes, 0, len,
            reinterpret_cast<jbyte *>(jpeg.data()));
        if (env->ExceptionCheck()) return nullptr;

        const std::string result = generate(model.str(), vision.str(), jpeg, prompt.str());
        return env->NewStringUTF(result.c_str());
    } catch (const std::exception & e) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", e.what());
        jclass clazz = env->FindClass("java/lang/IllegalStateException");
        if (clazz) env->ThrowNew(clazz, e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_offline_OfflineVqaEngine_warmUpModelsNative(
    JNIEnv * env, jobject, jstring language_path, jstring vision_path) {
    std::lock_guard<std::mutex> lock(inference_mutex);
    try {
        if (!language_path || !vision_path) throw std::runtime_error("Model paths missing");
        const JString lang(env, language_path);
        const JString vis(env, vision_path);
        ensure_engine(lang.str(), vis.str());
    } catch (const std::exception & e) {
        jclass type = env->FindClass("java/lang/IllegalStateException");
        if (type) env->ThrowNew(type, e.what());
    }
}
extern "C" JNIEXPORT jstring JNICALL
Java_com_example_offline_OfflineVqaEngine_lastTimingsNative(
    JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> lock(inference_mutex);
    return env->NewStringUTF(last_profile.c_str());
}
