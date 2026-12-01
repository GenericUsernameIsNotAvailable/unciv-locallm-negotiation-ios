// High-speed JNI bridge connecting JniLlamaCppBridge.kt to llama.cpp on Android (arm64-v8a), iOS (arm64 Metal), and Desktop.
// v1.3.6 parity:
// 1. Persistent llama_context across turns with separate decode (P-core) & batch-prefill thread pools (C++11/14 safe)
// 2. Native chat template query (nativeGetChatTemplate) via llama_model_chat_template
// 3. Sampler-level thinking suppression via llama_sampler_init_logit_bias (-INFINITY) + output block stripping
// 4. Safe KV-cache prefix reuse + background pre-prefill (nativePrePrefill) for full-attention models,
//    and clean llama_memory_clear for hybrid/iSWA models (Gemma 4, LFM2.5, Qwen 3.5)
// 5. UTF-8-safe live token streaming (nativeGenerateStream) with comprehensive stop markers
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <limits>
#include <string>
#include <thread>
#include <vector>
#include "llama.h"
#ifdef __APPLE__
#include <TargetConditionals.h>
#include <sys/sysctl.h>
#endif

struct UncivLlamaHolder {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    int contextSize = 2048;
    int nThreadsDecode = 4;
    int nThreadsBatch = 6;
    std::vector<llama_token> cachedTokens;
};

static int clampInt(int value, int lo, int hi) {
    if (value < lo) return lo;
    if (value > hi) return hi;
    return value;
}

static int computeDecodeThreads() {
#ifdef __APPLE__
    int pcores = 0;
    size_t psize = sizeof(pcores);
    if (sysctlbyname("hw.perflevel0.physicalcpu", &pcores, &psize, nullptr, 0) == 0 && pcores > 0) {
        return clampInt(pcores, 2, 6);
    }
#endif
    unsigned int hw = std::thread::hardware_concurrency();
    if (hw >= 8) return 4;
    if (hw >= 4) return static_cast<int>(hw);
    return 4;
}

static int computeBatchThreads(int decodeThreads) {
#ifdef __APPLE__
    int pcores = 0;
    size_t psize = sizeof(pcores);
    if (sysctlbyname("hw.perflevel0.physicalcpu", &pcores, &psize, nullptr, 0) == 0 && pcores > 0) {
        // Keep iOS batch prefill on P-cores to avoid E-core barrier stalls on A12Z/A14+
        return clampInt(pcores, 2, 6);
    }
#endif
    unsigned int hw = std::thread::hardware_concurrency();
    if (hw >= 8) return 6;
    if (hw >= 4) return std::max(decodeThreads, static_cast<int>(hw));
    return std::max(decodeThreads, 4);
}

static bool hasStopMarker(const std::string& out, size_t& cutPos) {
    static const char* markers[] = {
        "<turn|>",
        "<|turn>",
        "<|im_end|>",
        "<end_of_turn>",
        "<|eot_id|>",
        "<|end|>",
        "<|endoftext|>",
        "</s>",
        "<|tool_call_start|>",
        "\nUser:",
        "\nPlayer:",
        "\nHuman:",
        nullptr
    };
    for (int i = 0; markers[i] != nullptr; ++i) {
        size_t pos = out.find(markers[i]);
        if (pos != std::string::npos) {
            cutPos = pos;
            return true;
        }
    }
    return false;
}

static std::string stripChannelBlocks(const std::string& raw) {
    std::string s = raw;
    while (true) {
        size_t start = s.find("<|channel>");
        if (start == std::string::npos) break;
        size_t end = s.find("<channel|>", start);
        if (end != std::string::npos) {
            s.erase(start, (end + 10) - start);
        } else {
            s.erase(start);
            break;
        }
    }
    size_t strayChannelEnd = s.find("<channel|>");
    if (strayChannelEnd != std::string::npos) {
        s.erase(0, strayChannelEnd + 10);
    }
    while (true) {
        size_t start = s.find("<think>");
        if (start == std::string::npos) break;
        size_t end = s.find("</think>", start);
        if (end != std::string::npos) {
            s.erase(start, (end + 8) - start);
        } else {
            s.erase(start);
            break;
        }
    }
    size_t strayThinkEnd = s.find("</think>");
    if (strayThinkEnd != std::string::npos) {
        s.erase(0, strayThinkEnd + 8);
    }
    return s;
}

static size_t validUtf8PrefixLength(const std::string& buf) {
    size_t len = buf.size();
    size_t i = 0;
    while (i < len) {
        unsigned char c = static_cast<unsigned char>(buf[i]);
        size_t charLen = 1;
        if ((c & 0x80) == 0x00) {
            charLen = 1;
        } else if ((c & 0xE0) == 0xC0) {
            charLen = 2;
        } else if ((c & 0xF0) == 0xE0) {
            charLen = 3;
        } else if ((c & 0xF8) == 0xF0) {
            charLen = 4;
        } else {
            i += 1;
            continue;
        }
        if (i + charLen > len) {
            break;
        }
        i += charLen;
    }
    return i;
}

static bool tokenizeText(const llama_vocab* vocab, const std::string& text, std::vector<llama_token>& outTokens) {
    const int n = -llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()), nullptr, 0, true, true);
    if (n <= 0) return false;
    outTokens.resize(static_cast<size_t>(n));
    return llama_tokenize(
        vocab, text.c_str(), static_cast<int32_t>(text.size()),
        outTokens.data(), static_cast<int32_t>(outTokens.size()), true, true
    ) >= 0;
}

static void addThoughtSuppressionBias(const llama_vocab* vocab, std::vector<llama_logit_bias>& biases) {
    static const char* thoughtTokens[] = {
        "<|channel>",
        "<think>",
        "<|think|>",
        "<|thought|>",
        nullptr
    };
    const float negInf = -std::numeric_limits<float>::infinity();
    for (int i = 0; thoughtTokens[i] != nullptr; ++i) {
        std::string tokStr(thoughtTokens[i]);
        llama_token buf[8];
        int n = llama_tokenize(vocab, tokStr.c_str(), static_cast<int32_t>(tokStr.size()), buf, 8, false, true);
        if (n == 1) {
            bool exists = false;
            for (size_t j = 0; j < biases.size(); ++j) {
                if (biases[j].token == buf[0]) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                llama_logit_bias b;
                b.token = buf[0];
                b.bias = negInf;
                biases.push_back(b);
            }
        }
    }
}

static std::string runGeneration(
    JNIEnv* env,
    UncivLlamaHolder* holder,
    const std::string& prompt,
    int maxTokens,
    float temperature,
    bool suppressThoughtChannel,
    bool allowPrefixReuse,
    jobject tokenSinkObj
) {
    if (!holder || !holder->model || !holder->ctx) return "";

    const llama_vocab* vocab = llama_model_get_vocab(holder->model);
    std::vector<llama_token> tokens;
    if (!tokenizeText(vocab, prompt, tokens)) return "";

    const int tokenCap = (maxTokens > 0 && maxTokens <= 1024) ? maxTokens : 140;
    if (static_cast<int>(tokens.size()) + tokenCap + 16 > holder->contextSize) {
        int maxPromptTokens = std::max(128, holder->contextSize - tokenCap - 16);
        if (static_cast<int>(tokens.size()) > maxPromptTokens) {
            tokens.resize(static_cast<size_t>(maxPromptTokens));
        }
    }

    llama_context* ctx = holder->ctx;
    llama_memory_t mem = llama_get_memory(ctx);

    size_t commonPrefix = 0;
    if (allowPrefixReuse && !holder->cachedTokens.empty()) {
        while (commonPrefix < holder->cachedTokens.size() &&
               commonPrefix + 1 < tokens.size() &&
               holder->cachedTokens[commonPrefix] == tokens[commonPrefix]) {
            ++commonPrefix;
        }
        if (commonPrefix > 0) {
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(commonPrefix), -1)) {
                llama_memory_clear(mem, true);
                holder->cachedTokens.clear();
                commonPrefix = 0;
            }
        } else {
            llama_memory_clear(mem, true);
            holder->cachedTokens.clear();
        }
    } else {
        llama_memory_clear(mem, true);
        holder->cachedTokens.clear();
    }

    llama_batch fullBatch = llama_batch_get_one(
        tokens.data() + commonPrefix,
        static_cast<int32_t>(tokens.size() - commonPrefix)
    );
    if (llama_decode(ctx, fullBatch) != 0) {
        holder->cachedTokens.clear();
        return "";
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);

    std::vector<llama_logit_bias> biases;
    if (suppressThoughtChannel) {
        addThoughtSuppressionBias(vocab, biases);
        if (!biases.empty()) {
            llama_sampler_chain_add(
                smpl,
                llama_sampler_init_logit_bias(
                    llama_vocab_n_tokens(vocab),
                    static_cast<int32_t>(biases.size()),
                    biases.data()
                )
            );
        }
    }

    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.12f, 0.0f, 0.0f));
    if (temperature <= 0.05f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.92f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    jmethodID onTokenMethod = nullptr;
    if (tokenSinkObj != nullptr) {
        jclass sinkClass = env->GetObjectClass(tokenSinkObj);
        if (sinkClass != nullptr) {
            onTokenMethod = env->GetMethodID(sinkClass, "onToken", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(sinkClass);
        }
    }

    std::string out;
    out.reserve(512);
    std::string pendingUtf8;
    pendingUtf8.reserve(64);
    bool inHiddenBlock = false;

    for (int i = 0; i < tokenCap; ++i) {
        llama_token id = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;

        char buf[256];
        int n = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, true);
        if (n > 0) {
            out.append(buf, static_cast<size_t>(n));
            if (onTokenMethod != nullptr) {
                pendingUtf8.append(buf, static_cast<size_t>(n));
                if (pendingUtf8.find("<|channel>") != std::string::npos ||
                    pendingUtf8.find("<think>") != std::string::npos) {
                    inHiddenBlock = true;
                }
                if (inHiddenBlock) {
                    size_t chEnd = pendingUtf8.find("<channel|>");
                    size_t thEnd = pendingUtf8.find("</think>");
                    if (chEnd != std::string::npos) {
                        pendingUtf8.erase(0, chEnd + 10);
                        inHiddenBlock = false;
                    } else if (thEnd != std::string::npos) {
                        pendingUtf8.erase(0, thEnd + 8);
                        inHiddenBlock = false;
                    } else {
                        pendingUtf8.clear();
                    }
                }
                if (!inHiddenBlock && !pendingUtf8.empty()) {
                    size_t safeLen = validUtf8PrefixLength(pendingUtf8);
                    size_t ltPos = pendingUtf8.find('<');
                    if (ltPos != std::string::npos && ltPos < safeLen) {
                        safeLen = ltPos;
                    }
                    if (safeLen > 0) {
                        std::string chunk = pendingUtf8.substr(0, safeLen);
                        pendingUtf8.erase(0, safeLen);
                        jstring jChunk = env->NewStringUTF(chunk.c_str());
                        if (jChunk != nullptr) {
                            env->CallVoidMethod(tokenSinkObj, onTokenMethod, jChunk);
                            env->DeleteLocalRef(jChunk);
                            if (env->ExceptionCheck()) {
                                env->ExceptionClear();
                            }
                        }
                    }
                }
            }
        }

        size_t cutPos = std::string::npos;
        if (hasStopMarker(out, cutPos)) {
            out.erase(cutPos);
            break;
        }

        llama_batch nextBatch = llama_batch_get_one(&id, 1);
        if (llama_decode(ctx, nextBatch) != 0) break;
    }

    llama_sampler_free(smpl);

    if (allowPrefixReuse) {
        if (llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(tokens.size()), -1)) {
            holder->cachedTokens = tokens;
        } else {
            holder->cachedTokens.clear();
        }
    } else {
        holder->cachedTokens.clear();
    }

    return stripChannelBlocks(out);
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeIsAvailable(
    JNIEnv*, jclass
) {
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeLoadModel(
    JNIEnv* env, jclass, jstring modelPathJ, jint contextSize, jint gpuLayers
) {
    llama_backend_init();
    const char* path = env->GetStringUTFChars(modelPathJ, nullptr);
    llama_model_params mparams = llama_model_default_params();
#ifdef __APPLE__
    mparams.n_gpu_layers = gpuLayers > 0 ? gpuLayers : 99;
#else
    mparams.n_gpu_layers = gpuLayers;
#endif
    llama_model* model = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(modelPathJ, path);
    if (!model) return 0;

    int ctxLen = contextSize > 0 ? contextSize : 2048;
    int decodeThreads = computeDecodeThreads();
    int batchThreads = computeBatchThreads(decodeThreads);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = ctxLen;
    cparams.n_batch = ctxLen;
#if defined(__APPLE__) && TARGET_OS_IPHONE
    cparams.n_ubatch = 256;
#else
    cparams.n_ubatch = 512;
#endif
    cparams.n_threads = decodeThreads;
    cparams.n_threads_batch = batchThreads;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        llama_model_free(model);
        return 0;
    }
    UncivLlamaHolder* holder = new UncivLlamaHolder();
    holder->model = model;
    holder->ctx = ctx;
    holder->contextSize = ctxLen;
    holder->nThreadsDecode = decodeThreads;
    holder->nThreadsBatch = batchThreads;
    return reinterpret_cast<jlong>(holder);
}

JNIEXPORT void JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeFreeModel(
    JNIEnv*, jclass, jlong handle
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder) return;
    if (holder->ctx) llama_free(holder->ctx);
    if (holder->model) llama_model_free(holder->model);
    delete holder;
}

JNIEXPORT jstring JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeGetChatTemplate(
    JNIEnv* env, jclass, jlong handle
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder || !holder->model) return env->NewStringUTF("");
    const char* tmpl = llama_model_chat_template(holder->model, nullptr);
    return env->NewStringUTF(tmpl ? tmpl : "");
}

JNIEXPORT void JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativePrePrefill(
    JNIEnv* env, jclass, jlong handle, jstring promptPrefixJ, jboolean allowPrefixReuse
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder || !holder->model || !holder->ctx || !allowPrefixReuse) return;

    const char* prefixChars = env->GetStringUTFChars(promptPrefixJ, nullptr);
    std::string prefix(prefixChars);
    env->ReleaseStringUTFChars(promptPrefixJ, prefixChars);
    if (prefix.empty()) return;

    const llama_vocab* vocab = llama_model_get_vocab(holder->model);
    std::vector<llama_token> tokens;
    if (!tokenizeText(vocab, prefix, tokens)) return;

    int maxPrefixTokens = std::max(128, holder->contextSize - 256);
    if (static_cast<int>(tokens.size()) > maxPrefixTokens) {
        tokens.resize(static_cast<size_t>(maxPrefixTokens));
    }

    llama_context* ctx = holder->ctx;
    llama_memory_t mem = llama_get_memory(ctx);

    size_t commonPrefix = 0;
    while (commonPrefix < holder->cachedTokens.size() &&
           commonPrefix < tokens.size() &&
           holder->cachedTokens[commonPrefix] == tokens[commonPrefix]) {
        ++commonPrefix;
    }
    if (commonPrefix == tokens.size() && holder->cachedTokens.size() == tokens.size()) {
        return;
    }
    if (commonPrefix > 0) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(commonPrefix), -1)) {
            llama_memory_clear(mem, true);
            holder->cachedTokens.clear();
            commonPrefix = 0;
        }
    } else {
        llama_memory_clear(mem, true);
        holder->cachedTokens.clear();
    }

    if (commonPrefix < tokens.size()) {
        llama_batch batch = llama_batch_get_one(
            tokens.data() + commonPrefix,
            static_cast<int32_t>(tokens.size() - commonPrefix)
        );
        if (llama_decode(ctx, batch) == 0) {
            holder->cachedTokens = tokens;
        } else {
            holder->cachedTokens.clear();
        }
    }
}

JNIEXPORT jstring JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeGenerate(
    JNIEnv* env, jclass, jlong handle, jstring promptJ, jint maxTokens, jfloat temperature
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder || !holder->model || !holder->ctx) return env->NewStringUTF("");
    const char* promptChars = env->GetStringUTFChars(promptJ, nullptr);
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(promptJ, promptChars);
    std::string result = runGeneration(env, holder, prompt, maxTokens, temperature, true, false, nullptr);
    return env->NewStringUTF(result.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeGenerateStream(
    JNIEnv* env, jclass,
    jlong handle,
    jstring promptJ,
    jint maxTokens,
    jfloat temperature,
    jboolean suppressThoughtChannel,
    jboolean allowPrefixReuse,
    jobject tokenSinkObj
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder || !holder->model || !holder->ctx) return env->NewStringUTF("");
    const char* promptChars = env->GetStringUTFChars(promptJ, nullptr);
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(promptJ, promptChars);
    std::string result = runGeneration(
        env, holder, prompt, maxTokens, temperature,
        suppressThoughtChannel == JNI_TRUE,
        allowPrefixReuse == JNI_TRUE,
        tokenSinkObj
    );
    return env->NewStringUTF(result.c_str());
}

} // extern "C"
