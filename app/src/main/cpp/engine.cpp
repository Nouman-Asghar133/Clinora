#include <jni.h>
#include <unistd.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <cstring>
#include <cstdio>
#include <string>
#include <vector>
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

static llama_model *model = nullptr;
static llama_context *ctx = nullptr;
static mtmd_context *vision = nullptr;
static std::string mmprojPath;
static int N_CTX = 4096;
static const int RESERVE = 1024; // minimum room kept for the answer
static std::atomic<bool> stopped{false};
static int maxNew = 1 << 30; // debug builds can limit the answer length in tests
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ClinoraNative", __VA_ARGS__)

extern "C" JNIEXPORT void JNICALL Java_com_clinora_app_Engine_stop(JNIEnv *, jobject) { stopped = true; }
extern "C" JNIEXPORT void JNICALL Java_com_clinora_app_Engine_setMaxNew(JNIEnv *, jobject, jint n) { maxNew = n; }

// length of the text that ends on a complete UTF-8 character
static size_t utf8_len(const std::string &s) {
    size_t n = s.size(), back = 0;
    while (back < 3 && back < n && ((unsigned char) s[n - 1 - back] & 0xC0) == 0x80) back++;
    if (back == n) return n;
    unsigned char lead = s[n - 1 - back];
    size_t need = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1;
    return back + 1 >= need ? n : n - 1 - back;
}

static void release() {
    if (vision) mtmd_free(vision);
    if (ctx) llama_free(ctx);
    if (model) llama_model_free(model);
    vision = nullptr; ctx = nullptr; model = nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_com_clinora_app_Engine_releaseVision(JNIEnv *, jobject) {
    if (vision) mtmd_free(vision);
    vision = nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_com_clinora_app_Engine_unload(JNIEnv *, jobject) { release(); }

// llama.cpp and ggml write to the Android log, so a slow step can be seen in the test output
static void forward_log(enum ggml_log_level level, const char *text, void *) {
    int prio = level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : level == GGML_LOG_LEVEL_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    __android_log_write(prio, "ClinoraLlama", text);
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_clinora_app_Engine_load(JNIEnv *env, jobject, jint fd, jstring mmproj, jint size) {
    release();
    N_CTX = size;
    llama_log_set(forward_log, nullptr);
    llama_backend_init();
    FILE *f = fdopen(dup(fd), "rb");
    if (!f) return JNI_FALSE;
    model = llama_model_load_from_file_ptr(f, llama_model_default_params());
    fclose(f);
    if (!model) return JNI_FALSE;
    auto p = llama_context_default_params();
    p.n_ctx = N_CTX; p.n_batch = N_CTX;
    ctx = llama_init_from_model(model, p);
    const char *path = env->GetStringUTFChars(mmproj, nullptr);
    mmprojPath = path;
    env->ReleaseStringUTFChars(mmproj, path);
    if (!ctx) release();
    return ctx != nullptr;
}

// Fills the context from text and images. Returns false if it does not fit.
static bool feed(const std::string &prompt, const std::vector<mtmd_bitmap *> &images, llama_pos &n_past) {
    const int limit = N_CTX - RESERVE;
    if (images.empty()) {
        std::vector<llama_token> t(limit);
        int n = llama_tokenize(llama_model_get_vocab(model), prompt.data(), prompt.size(), t.data(), limit, true, true);
        if (n <= 0 || llama_decode(ctx, llama_batch_get_one(t.data(), n)) != 0) return false;
        n_past = n;
        return true;
    }
    if (!vision) {
        if (mmprojPath.empty()) return false;
        auto vp = mtmd_context_params_default();
        vp.use_gpu = false;
        vp.warmup = false; // the warm-up pass is a full extra image encode; the first real image does the same job
        auto t0 = std::chrono::steady_clock::now();
        auto secs = [&]() { return std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(); };
        LOGI("loading the vision encoder");
        vision = mtmd_init_from_file(mmprojPath.c_str(), model, vp);
        LOGI("vision encoder %s after %.0f s", vision ? "ready" : "FAILED", secs());
        if (!vision) return false;
    }
    auto t1 = std::chrono::steady_clock::now();
    mtmd_input_text text{prompt.data(), prompt.size(), true, true};
    std::vector<const mtmd_bitmap *> bm(images.begin(), images.end());
    mtmd_input_chunks *chunks = mtmd_input_chunks_init();
    bool ok = mtmd_tokenize(vision, chunks, &text, bm.data(), bm.size()) == 0;
    LOGI("tokenized: %s, %d tokens", ok ? "ok" : "FAILED", ok ? (int) mtmd_helper_get_n_tokens(chunks) : 0);
    ok = ok && (int) mtmd_helper_get_n_tokens(chunks) <= limit
        && mtmd_helper_eval_chunks(vision, ctx, chunks, 0, 0, N_CTX, true, &n_past) == 0;
    LOGI("picture and prompt evaluated: %s in %.0f s", ok ? "ok" : "FAILED", std::chrono::duration<double>(std::chrono::steady_clock::now() - t1).count());
    mtmd_input_chunks_free(chunks);
    return ok;
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_com_clinora_app_Engine_generate(
        JNIEnv *env, jobject, jbyteArray in, jobjectArray rgb, jintArray w, jintArray h, jobject listener) {
    jmethodID onText = listener ? env->GetMethodID(env->GetObjectClass(listener), "onText", "([B)V") : nullptr;
    std::string prompt(env->GetArrayLength(in), '\0'), out;
    env->GetByteArrayRegion(in, 0, prompt.size(), reinterpret_cast<jbyte *>(&prompt[0]));
    if (ctx) {
        const std::string marker = mtmd_default_marker();
        for (size_t at = prompt.find('\1'); at != std::string::npos; at = prompt.find('\1'))
            prompt.replace(at, 1, marker);
        std::vector<mtmd_bitmap *> images;
        for (int i = 0; i < env->GetArrayLength(rgb); i++) {
            auto a = (jbyteArray) env->GetObjectArrayElement(rgb, i);
            std::vector<unsigned char> px(env->GetArrayLength(a));
            env->GetByteArrayRegion(a, 0, px.size(), reinterpret_cast<jbyte *>(px.data()));
            jint x, y;
            env->GetIntArrayRegion(w, i, 1, &x);
            env->GetIntArrayRegion(h, i, 1, &y);
            images.push_back(mtmd_bitmap_init(x, y, px.data()));
            env->DeleteLocalRef(a);
        }
        LOGI("generate called: %zu bytes of prompt, %d image(s)", prompt.size(), (int) images.size());
        llama_memory_clear(llama_get_memory(ctx), true);
        stopped = false;
        llama_pos n_past = 0;
        auto t0 = std::chrono::steady_clock::now();
        auto secs = [&]() { return std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(); };
        bool fed = feed(prompt, images, n_past);
        LOGI("prompt %s: %d tokens, %.0f s (%zu image(s))", fed ? "processed" : "FAILED", (int) n_past, secs(), images.size());
        if (fed) {
            const llama_vocab *v = llama_model_get_vocab(model);
            int i = 0, gen = 0;
            const char *why = "context full";
            t0 = std::chrono::steady_clock::now();
            llama_sampler *s = llama_sampler_chain_init(llama_sampler_chain_default_params());
            llama_sampler_chain_add(s, llama_sampler_init_greedy());
            while (!stopped && n_past < N_CTX) {
                if (gen >= maxNew) { why = "token limit (test)"; break; }
                llama_token id = llama_sampler_sample(s, ctx, -1);
                const char *txt = llama_vocab_get_text(v, id);
                // end of the model's turn; checked by text too, in case a file does not mark it as an end token
                if (llama_vocab_is_eog(v, id) || (txt && (!strcmp(txt, "<end_of_turn>") || !strcmp(txt, "<start_of_turn>") || !strcmp(txt, "<eos>")))) { why = "end of answer"; break; }
                char buf[256];
                int len = llama_token_to_piece(v, id, buf, sizeof(buf), 0, false);
                if (len > 0) out.append(buf, len);
                gen++;
                if (gen % 16 == 0) LOGI("generated %d tokens in %.0f s", gen, secs());
                if (onText && (i++ % 3) == 0) { // live text for the screen
                    size_t k = utf8_len(out);
                    jbyteArray part = env->NewByteArray(k);
                    env->SetByteArrayRegion(part, 0, k, reinterpret_cast<const jbyte *>(out.data()));
                    env->CallVoidMethod(listener, onText, part);
                    env->DeleteLocalRef(part);
                }
                // explicit position: after images, positions differ from the token count
                llama_batch b = llama_batch_get_one(&id, 1);
                llama_pos pos = n_past++;
                b.pos = &pos;
                if (llama_decode(ctx, b) != 0) { why = "decode error"; break; }
            }
            if (stopped) why = "stopped by the user";
            LOGI("answer finished: %d tokens in %.0f s, reason: %s", gen, secs(), why);
            if (n_past >= N_CTX) out += "\n[Stopped: the model's memory is full]";
            llama_sampler_free(s);
        }
        for (auto *b : images) mtmd_bitmap_free(b);
    }
    jbyteArray r = env->NewByteArray(out.size());
    env->SetByteArrayRegion(r, 0, out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return r;
}
