// JNI bridge: Kotlin (NativeLlama) <-> llama.cpp (pinned tag b13723 API).
// One model + one context for the whole process, guarded by a mutex:
// generation is serialized, which is exactly what a phone should do
// (one inference at a time, bounded RAM, bounded heat).
#include <jni.h>
#include <android/log.h>

#include "llama.h"

#include <algorithm>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "AndroidAiLlama"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

std::recursive_mutex g_mutex;
llama_model * g_model = nullptr;
llama_context * g_ctx = nullptr;
bool g_backend_ready = false;

void cleanup_locked() {
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

// Fill the batch with tokens at consecutive positions starting at pos_0,
// requesting logits only for the last token (same pattern as the
// upstream examples/simple in llama.cpp b13723).
void batch_set_tokens(llama_batch_ext * batch, const llama_token * tokens,
                      int32_t n_tokens, llama_pos pos_0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n_tokens; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        const llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    llama_batch_ext_set_output_logits(batch, n_tokens - 1, true);
}

std::string jstring_to_string(JNIEnv * env, jstring value) {
    if (value == nullptr) return "";
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return "";
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeLoad(
        JNIEnv * env, jclass /*clazz*/, jstring path, jint context_size, jint threads) {
    std::lock_guard<std::recursive_mutex> lock(g_mutex);
    cleanup_locked();

    std::string model_path = jstring_to_string(env, path);
    if (model_path.empty()) {
        LOGE("nativeLoad: empty model path");
        return -1;
    }

    if (!g_backend_ready) {
        llama_backend_init();
        g_backend_ready = true;
    }

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0; // pure CPU on phones: reliable everywhere

    g_model = llama_model_load_from_file(model_path.c_str(), model_params);
    if (g_model == nullptr) {
        LOGE("nativeLoad: llama_model_load_from_file failed for %s", model_path.c_str());
        return -2;
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = context_size > 0 ? (uint32_t) context_size : 4096;
    ctx_params.n_batch = 2048;
    ctx_params.n_threads = threads > 0 ? threads : 4;
    ctx_params.n_threads_batch = ctx_params.n_threads;
    ctx_params.no_perf = true;

    g_ctx = llama_init_from_model(g_model, ctx_params);
    if (g_ctx == nullptr) {
        LOGE("nativeLoad: llama_init_from_model failed");
        cleanup_locked();
        return -3;
    }

    LOGI("nativeLoad: %s loaded (n_ctx=%u)", model_path.c_str(),
         (unsigned) llama_n_ctx(g_ctx));
    return 0;
}

JNIEXPORT void JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeUnload(
        JNIEnv * /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::recursive_mutex> lock(g_mutex);
    cleanup_locked();
}

JNIEXPORT jint JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeGenerate(
        JNIEnv * env, jclass /*clazz*/, jstring prompt, jint max_tokens,
        jfloat temperature, jfloat top_p, jint top_k, jobject sink) {
    std::lock_guard<std::recursive_mutex> lock(g_mutex);
    if (g_ctx == nullptr || g_model == nullptr) {
        LOGE("nativeGenerate: no model loaded");
        return -100;
    }

    jmethodID on_token_method = nullptr;
    if (sink != nullptr) {
        jclass sink_class = env->GetObjectClass(sink);
        if (sink_class == nullptr) return -101;
        on_token_method = env->GetMethodID(sink_class, "onToken", "(Ljava/lang/String;)V");
        if (on_token_method == nullptr) {
            env->ExceptionClear();
            return -101;
        }
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::string prompt_text = jstring_to_string(env, prompt);
    if (prompt_text.empty()) return -102;

    // Tokenize (add_special + parse_special, so chat-template markers
    // such as <|im_start|> become real special tokens).
    const int32_t needed = -llama_tokenize(
        vocab, prompt_text.c_str(), (int32_t) prompt_text.size(), nullptr, 0, true, true);
    if (needed <= 0) {
        LOGE("nativeGenerate: llama_tokenize size query failed (%d)", needed);
        return -102;
    }
    std::vector<llama_token> tokens((size_t) needed);
    const int32_t n_prompt_raw = llama_tokenize(
        vocab, prompt_text.c_str(), (int32_t) prompt_text.size(),
        tokens.data(), (int32_t) tokens.size(), true, true);
    if (n_prompt_raw < 0) {
        LOGE("nativeGenerate: llama_tokenize failed (%d)", n_prompt_raw);
        return -102;
    }
    tokens.resize((size_t) n_prompt_raw);

    // Never let prompt + generation overflow the context: keep the tail
    // (preserves the final assistant header) and rely on the loop bound.
    const int32_t n_ctx = (int32_t) llama_n_ctx(g_ctx);
    int32_t max_prompt = n_ctx - max_tokens;
    if (max_prompt < 8) max_prompt = 8;
    if (max_prompt > n_ctx - 1) max_prompt = n_ctx - 1;
    if ((int32_t) tokens.size() > max_prompt) {
        const size_t excess = tokens.size() - (size_t) max_prompt;
        tokens.erase(tokens.begin(), tokens.begin() + (ptrdiff_t) excess);
        LOGI("nativeGenerate: truncated prompt to last %d tokens", max_prompt);
    }
    const int32_t n_prompt = (int32_t) tokens.size();

    llama_memory_clear(llama_get_memory(g_ctx), true);

    // Sampler chain: greedy for temperature ~0, else top-k/top-p/temp/dist.
    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    llama_sampler * sampler = llama_sampler_chain_init(sampler_params);
    if (sampler == nullptr) return -103;
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        if (top_k > 0) llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
        if (top_p > 0.0f && top_p < 1.0f) {
            llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
        }
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(42));
    }

    llama_batch_ext * batch = llama_batch_ext_init(g_ctx);
    if (batch == nullptr) {
        llama_sampler_free(sampler);
        return -103;
    }

    int32_t result = 0;
    bool failed = false;

    // Prompt evaluation in chunks of n_batch.
    int32_t chunk = (int32_t) llama_n_batch(g_ctx);
    if (chunk <= 0) chunk = 512;
    for (int32_t offset = 0; offset < n_prompt && !failed; offset += chunk) {
        const int32_t cur = std::min(chunk, n_prompt - offset);
        batch_set_tokens(batch, tokens.data() + offset, cur, offset);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("nativeGenerate: prompt eval failed at offset %d", offset);
            failed = true;
        }
    }

    // Generation loop.
    int32_t generated = 0;
    int32_t n_pos = n_prompt;
    while (!failed && generated < max_tokens) {
        const llama_token new_token = llama_sampler_sample(sampler, g_ctx, -1);

        if (llama_vocab_is_eog(vocab, new_token)) break;

        char buf[256];
        const int32_t piece_len = llama_token_to_piece(
            vocab, new_token, buf, (int32_t) sizeof(buf), 0, false);
        if (piece_len < 0) {
            LOGE("nativeGenerate: token_to_piece failed");
            break;
        }
        std::string piece(buf, (size_t) piece_len);

        if (sink != nullptr && on_token_method != nullptr && !piece.empty()) {
            jstring piece_java = env->NewStringUTF(piece.c_str());
            if (piece_java != nullptr) {
                env->CallVoidMethod(sink, on_token_method, piece_java);
                env->DeleteLocalRef(piece_java);
                if (env->ExceptionCheck()) {
                    // Kotlin callback threw (e.g. client disconnected
                    // mid-stream). Clear it and stop generating quietly.
                    env->ExceptionClear();
                    LOGI("nativeGenerate: token callback aborted");
                    break;
                }
            }
        }

        ++generated;
        if (generated >= max_tokens) break;

        batch_set_tokens(batch, &new_token, 1, n_pos);
        ++n_pos;
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("nativeGenerate: decode failed after %d tokens", generated);
            break;
        }
    }
    result = failed ? -104 : generated;

    llama_batch_ext_free(batch);
    llama_sampler_free(sampler);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeIsLoaded(
        JNIEnv * /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::recursive_mutex> lock(g_mutex);
    return (g_model != nullptr && g_ctx != nullptr) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeVersion(
        JNIEnv * env, jclass /*clazz*/) {
    const char * version = llama_version();
    return env->NewStringUTF(version != nullptr ? version : "unknown");
}

} // extern "C"
