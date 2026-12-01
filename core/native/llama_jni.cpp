// High-speed JNI bridge connecting JniLlamaCppBridge.kt to llama.cpp on Android (arm64-v8a), iOS (arm64), and Desktop.
// Universal iOS & Android adaptive runtime:
// 1. Runtime Metal capability probe on Apple (MTLGPUFamilyApple7 / Metal3 -> GPU offload; pre-Apple7 -> CPU + Accelerate)
//    with automatic CPU fallback if GPU init fails on memory-constrained devices.
// 2. Darwin QOS_CLASS_USER_INITIATED promotion so iOS schedules llama.cpp threads on Performance cores (never E-core throttled).
// 3. RAM-aware context sizing on iOS (1536 on <=4.5 GB devices to stay inside Jetsam limits, 2048 on 6 GB+ devices).
// 4. Native chat template query, logit-bias thought suppression, hybrid-aware KV prefix reuse + pre-prefill,
//    UTF-8-safe live token streaming, and runtime speed telemetry.
#include <jni.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <limits>
#include <string>
#include <thread>
#include <vector>
#include "llama.h"
#ifdef __APPLE__
#include <TargetConditionals.h>
#include <sys/sysctl.h>
#include <pthread/qos.h>
#include <objc/objc.h>
#include <objc/runtime.h>
#include <objc/message.h>

extern "C" id MTLCreateSystemDefaultDevice(void);
#endif

struct UncivLlamaHolder {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    int contextSize = 2048;
    int nThreadsDecode = 4;
    int nThreadsBatch = 6;
    int gpuLayersUsed = 0;
    std::string backendLabel;
    std::string lastTelemetry;
    std::vector<llama_token> cachedTokens;
};

static int clampInt(int value, int lo, int hi) {
    if (value < lo) return lo;
    if (value > hi) return hi;
    return value;
}

#ifdef __APPLE__
static void promoteAppleThreadQoS() {
    // Prevent iOS/macOS power management from pinning inference worker threads to slow Efficiency cores.
    pthread_set_qos_class_self_np(QOS_CLASS_USER_INITIATED, 0);
}

static int applePerformanceCoreCount() {
    int pcores = 0;
    size_t psize = sizeof(pcores);
    if (sysctlbyname("hw.perflevel0.physicalcpu", &pcores, &psize, nullptr, 0) == 0 && pcores > 0) {
        return pcores;
    }
    int phys = 0;
    size_t physSize = sizeof(phys);
    if (sysctlbyname("hw.physicalcpu", &phys, &physSize, nullptr, 0) == 0 && phys > 0) {
        return phys;
    }
    return 4;
}

static uint64_t applePhysicalMemoryBytes() {
    uint64_t mem = 0;
    size_t size = sizeof(mem);
    if (sysctlbyname("hw.memsize", &mem, &size, nullptr, 0) == 0) {
        return mem;
    }
    return 0;
}

static bool appleDeviceSupportsMetalSimdgroup() {
    // llama.cpp Metal matrix kernels require simdgroup_reduction, gated on MTLGPUFamilyApple7 (1007, A14/M1+)
    // or MTLGPUFamilyMetal3 (5001). Pre-Apple7 iOS GPUs (A11/A12/A12X/A12Z/A13) lack this and stall/split on Metal.
    id device = MTLCreateSystemDefaultDevice();
    if (!device) return false;
    bool supported = false;
    SEL respondsSel = sel_registerName("respondsToSelector:");
    SEL supportsFamilySel = sel_registerName("supportsFamily:");
    typedef BOOL (*RespondsFn)(id, SEL, SEL);
    typedef BOOL (*SupportsFamilyFn)(id, SEL, long);
    if (reinterpret_cast<RespondsFn>(objc_msgSend)(device, respondsSel, supportsFamilySel)) {
        SupportsFamilyFn supportsFn = reinterpret_cast<SupportsFamilyFn>(objc_msgSend);
        supported = (supportsFn(device, supportsFamilySel, 1007L) != NO) ||
                    (supportsFn(device, supportsFamilySel, 5001L) != NO);
    }
    typedef void (*ReleaseFn)(id, SEL);
    reinterpret_cast<ReleaseFn>(objc_msgSend)(device, sel_registerName("release"));
    return supported;
}
#endif

static int computeDecodeThreads(bool usingGpu) {
#ifdef __APPLE__
    int pcores = applePerformanceCoreCount();
    if (usingGpu) {
        // GPU handles matrix ops; keep CPU threads light so LibGDX rendering stays smooth.
        return clampInt(pcores, 2, 4);
    }
    return clampInt(pcores, 2, 6);
#else
    (void)usingGpu;
    unsigned int hw = std::thread::hardware_concurrency();
    if (hw >= 8) return 4;
    if (hw >= 4) return static_cast<int>(hw);
    return 4;
#endif
}

static int computeBatchThreads(int decodeThreads, bool usingGpu) {
#ifdef __APPLE__
    int pcores = applePerformanceCoreCount();
    if (usingGpu) {
        return clampInt(pcores, 2, 4);
    }
    // Keep iOS CPU batch prefill strictly on P-cores to avoid E-core barrier stalls across all Apple Silicon chips.
    return clampInt(pcores, 2, 6);
#else
    (void)usingGpu;
    unsigned int hw = std::thread::hardware_concurrency();
    if (hw >= 8) return 6;
    if (hw >= 4) return std::max(decodeThreads, static_cast<int>(hw));
    return std::max(decodeThreads, 4);
#endif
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

static UncivLlamaHolder* tryCreateHolder(const char* path, int ctxLen, int effectiveGpuLayers) {
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = effectiveGpuLayers;

    llama_model* model = llama_model_load_from_file(path, mparams);
    if (!model) return nullptr;

    bool usingGpu = effectiveGpuLayers > 0;
    int decodeThreads = computeDecodeThreads(usingGpu);
    int batchThreads = computeBatchThreads(decodeThreads, usingGpu);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = ctxLen;
    cparams.n_batch = ctxLen;
#if defined(__APPLE__) && TARGET_OS_IPHONE
    cparams.n_ubatch = usingGpu ? 512 : 256;
#else
    cparams.n_ubatch = 512;
#endif
    cparams.n_threads = decodeThreads;
    cparams.n_threads_batch = batchThreads;
    cparams.offload_kqv = usingGpu;
    cparams.op_offload = usingGpu;
    cparams.flash_attn_type = usingGpu ? LLAMA_FLASH_ATTN_TYPE_AUTO : LLAMA_FLASH_ATTN_TYPE_DISABLED;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        llama_model_free(model);
        return nullptr;
    }

    UncivLlamaHolder* holder = new UncivLlamaHolder();
    holder->model = model;
    holder->ctx = ctx;
    holder->contextSize = ctxLen;
    holder->nThreadsDecode = decodeThreads;
    holder->nThreadsBatch = batchThreads;
    holder->gpuLayersUsed = effectiveGpuLayers;
    char labelBuf[96];
#ifdef __APPLE__
    if (usingGpu) {
        std::snprintf(labelBuf, sizeof(labelBuf), "Metal GPU (%dT)", decodeThreads);
    } else {
        std::snprintf(labelBuf, sizeof(labelBuf), "CPU+Accelerate (%dP)", decodeThreads);
    }
#else
    std::snprintf(labelBuf, sizeof(labelBuf), "CPU (%d/%dT)", decodeThreads, batchThreads);
#endif
    holder->backendLabel = labelBuf;
    return holder;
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
#ifdef __APPLE__
    promoteAppleThreadQoS();
#endif

    const auto tStart = std::chrono::steady_clock::now();
    const llama_vocab* vocab = llama_model_get_vocab(holder->model);
    std::vector<llama_token> tokens;
    if (!tokenizeText(vocab, prompt, tokens)) return "";

    const int tokenCap = (maxTokens > 0 && maxTokens <= 1024) ? maxTokens : 128;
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

    const int32_t promptEvalCount = static_cast<int32_t>(tokens.size() - commonPrefix);
    llama_batch fullBatch = llama_batch_get_one(
        tokens.data() + commonPrefix,
        promptEvalCount
    );
    if (llama_decode(ctx, fullBatch) != 0) {
        holder->cachedTokens.clear();
        return "";
    }
    const auto tAfterPrefill = std::chrono::steady_clock::now();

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
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                onTokenMethod = nullptr;
            }
        }
    }

    std::string out;
    out.reserve(512);
    std::string pendingUtf8;
    pendingUtf8.reserve(64);
    bool inHiddenBlock = false;
    int generatedTokens = 0;

    for (int i = 0; i < tokenCap; ++i) {
        llama_token id = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;
        ++generatedTokens;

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
                    // Only hold back a potential partial control tag (<|im_end|>, etc.); flush if > 20 chars after '<'.
                    if (ltPos != std::string::npos && ltPos < safeLen && (pendingUtf8.size() - ltPos) < 20) {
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

    const auto tEnd = std::chrono::steady_clock::now();
    const double prefillSec = std::chrono::duration<double>(tAfterPrefill - tStart).count();
    const double decodeSec = std::chrono::duration<double>(tEnd - tAfterPrefill).count();
    const double tps = (decodeSec > 0.001 && generatedTokens > 0) ? (generatedTokens / decodeSec) : 0.0;
    char teleBuf[128];
    std::snprintf(
        teleBuf, sizeof(teleBuf), "%s | prefill %.1fs (%dt) | %.1f tok/s",
        holder->backendLabel.c_str(), prefillSec, promptEvalCount, tps
    );
    holder->lastTelemetry = teleBuf;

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
#ifdef __APPLE__
    promoteAppleThreadQoS();
#endif
    llama_backend_init();
    const char* path = env->GetStringUTFChars(modelPathJ, nullptr);

    int ctxLen = contextSize > 0 ? contextSize : 2048;
#if defined(__APPLE__) && TARGET_OS_IPHONE
    const uint64_t memBytes = applePhysicalMemoryBytes();
    if (memBytes > 0 && memBytes <= (4600ULL * 1024ULL * 1024ULL) && ctxLen > 1536) {
        ctxLen = 1536; // Reduce KV-cache footprint on 4 GB iOS devices to stay well below Jetsam limits
    }
#endif

    int desiredGpuLayers = 0;
#ifdef __APPLE__
    if (gpuLayers < 0) {
        // Universal Apple auto-detection: Metal on Apple7+ / Metal3 (A14/M1+), CPU+Accelerate on pre-Apple7 (A11-A13).
        desiredGpuLayers = appleDeviceSupportsMetalSimdgroup() ? 99 : 0;
    } else if (gpuLayers > 0) {
        desiredGpuLayers = appleDeviceSupportsMetalSimdgroup() ? gpuLayers : 0;
    } else {
        desiredGpuLayers = 0;
    }
#else
    desiredGpuLayers = gpuLayers > 0 ? gpuLayers : 0;
#endif

    UncivLlamaHolder* holder = tryCreateHolder(path, ctxLen, desiredGpuLayers);
    if (!holder && desiredGpuLayers > 0) {
        // Automatic fallback to CPU+Accelerate if Metal allocation fails under tight iOS memory pressure.
        holder = tryCreateHolder(path, ctxLen, 0);
    }

    env->ReleaseStringUTFChars(modelPathJ, path);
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

JNIEXPORT jstring JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativeGetRuntimeSummary(
    JNIEnv* env, jclass, jlong handle
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder) return env->NewStringUTF("");
    const std::string& summary = holder->lastTelemetry.empty() ? holder->backendLabel : holder->lastTelemetry;
    return env->NewStringUTF(summary.c_str());
}

JNIEXPORT void JNICALL
Java_com_unciv_logic_commitments_llm_JniLlamaCppBridge_nativePrePrefill(
    JNIEnv* env, jclass, jlong handle, jstring promptPrefixJ, jboolean allowPrefixReuse
) {
    UncivLlamaHolder* holder = reinterpret_cast<UncivLlamaHolder*>(handle);
    if (!holder || !holder->model || !holder->ctx || !allowPrefixReuse) return;
#ifdef __APPLE__
    promoteAppleThreadQoS();
#endif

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
