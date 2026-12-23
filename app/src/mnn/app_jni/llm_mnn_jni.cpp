// ============================================================================
// MNN LLM 的 JNI 桥（com.xundao.direct.LocalLlmSession）
//
// 引擎逻辑全在 llm_session.cpp（mls::LlmSession），本文件只做 JNI 编解码。
//
// F64（2026-12-14）：s48 报「No implementation found for ... initNative(...)」。
// 拆 APK 里的 libmnnllmapp.so 发现 .dynsym 中 JNI_OnLoad / Java_..._initNative 地址
// 都在，但 NDK 按名字导出后实际绑定不可靠 —— 老写法用前向声明的 Java_ 符号做注册表，
// 编译器给出的是「别处的定义」，注册进去的地址是错的。
// 修法：所有实现改用内部名 xundao_xxx，JNI_OnLoad 里用显式表 RegisterNatives，
// 地址就是本文件里的函数，不依赖名字拼写，也顺便把签名核对提前到 loadLibrary()。
// ============================================================================
#include <jni.h>
#include <string>
#include <vector>
#include <utility>
#include <functional>
#include <cstdint>
#include <android/log.h>
#include "llm_session.h"

#define XLOG(...) __android_log_print(ANDROID_LOG_DEBUG, "MNN_DEBUG", __VA_ARGS__)
#define XERR(...) __android_log_print(ANDROID_LOG_ERROR, "MNN_DEBUG", __VA_ARGS__)

static JavaVM* g_vm = nullptr;

namespace {

// 跨线程取 JNIEnv（MNN 推理线程里也会回调 progress）
JNIEnv* getEnv() {
    if (!g_vm) return nullptr;
    JNIEnv* env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    // 已被 attach 过的线程需要重新 GetEnv；没 attach 的直接跳过回调，不影响生成
    return nullptr;
}

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return std::string();
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

const MNN::Transformer::LlmContext* callResponse(mls::LlmSession* s, const std::string& prompt,
                                                bool keep_history,
                                                const std::function<bool(const std::string&)>& cb) {
    // LlmSession::Response 的回调是 (const std::string&, bool is_eop)；is_eop 表示流结束。
    // Java 侧 onProgress(String?):Boolean —— 结束帧传 null。
    // 2026-12-17 s56：把 Java 传来的 keep_history 真正透传给本次 Response。
    s->setResponseKeepHistory(keep_history);
    return s->Response(prompt, [&](const std::string& text, bool is_eop) -> bool {
        if (is_eop) return false;  // 结束帧不回调，避免 Kotlin 侧误判
        return cb(text);
    });
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
xundao_initNative(JNIEnv* env, jobject thiz, jstring modelDir, jobject history,
                  jstring mergedConfigStr, jstring configJsonStr) {
    std::string dir = jstr(env, modelDir);
    std::string mergedCfgStr = jstr(env, mergedConfigStr);
    std::string runtimeCfgStr = jstr(env, configJsonStr);

    // Java List<String>（首尾 "role\u0001content" 可选，引擎构造函数会自动组装）
    std::vector<std::string> hist;
    if (history) {
        jclass lc = env->GetObjectClass(history);
        jmethodID sizeM = env->GetMethodID(lc, "size", "()I");
        jmethodID getM = env->GetMethodID(lc, "get", "(I)Ljava/lang/Object;");
        jint n = env->CallIntMethod(history, sizeM);
        for (jint i = 0; i < n; i++) {
            jstring e = (jstring) env->CallObjectMethod(history, getM, i);
            hist.push_back(jstr(env, e));
            if (e) env->DeleteLocalRef(e);
        }
    }

    XLOG("initNative dir=%s history=%zu mergedConfig=%zuB runtimeConfig=%zuB",
         dir.c_str(), hist.size(), mergedCfgStr.size(), runtimeCfgStr.size());

    auto throwISE = [&](const std::string& msg) {
        jclass ex = env->FindClass("java/lang/IllegalStateException");
        if (ex) env->ThrowNew(ex, msg.c_str());
    };

    if (dir.empty()) {
        throwISE("模型目录为空");
        return 0;
    }
    if (mergedCfgStr.empty()) {
        throwISE("模型结构配置（mergedConfig）为空 —— 应是 llm_config.json 的内容");
        return 0;
    }

    try {
        json mergedCfg = json::parse(mergedCfgStr);
        json runtimeCfg = json::parse(runtimeCfgStr.empty() ? "{}" : runtimeCfgStr);
        auto* s = new mls::LlmSession(dir, mergedCfg, runtimeCfg, hist);
        bool ok = s->Load();
        if (!ok || !s->isModelReady()) {
            std::string err = s->getLastLoadError();
            if (err.empty()) err = "模型加载失败（引擎未给出原因）：" + dir;
            XERR("initNative load failed: %s", err.c_str());
            delete s;
            throwISE(err);
            return 0;
        }
        jlong ptr = (jlong)(intptr_t) s;
        XLOG("initNative ok llm_ptr=%lld", (long long) ptr);
        return ptr;
    } catch (const std::exception& e) {
        XERR("initNative exception: %s", e.what());
        throwISE(std::string("native 初始化异常：") + e.what());
    } catch (...) {
        XERR("initNative unknown exception");
        throwISE("native 初始化抛出未知异常");
    }
    return 0;
}

JNIEXPORT jobject JNICALL
xundao_submitNative(JNIEnv* env, jobject thiz, jlong llmPtr, jstring inputStr,
                    jboolean keepHistory, jobject progressListener) {
    auto* s = (mls::LlmSession*)(intptr_t) llmPtr;
    jclass mapClass = env->FindClass("java/util/HashMap");
    jmethodID mapInit = env->GetMethodID(mapClass, "<init>", "()V");
    jmethodID mapPut = env->GetMethodID(mapClass, "put",
                                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    jmethodID longInit = env->GetMethodID(env->FindClass("java/lang/Long"), "<init>", "(J)V");

    jobject map = env->NewObject(mapClass, mapInit);
    if (!s) {
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"),
                              env->NewStringUTF("本地模型未就绪"));
        return map;
    }

    std::string prompt = jstr(env, inputStr);

    // 进度回调：Java 侧 onProgress(String?):Boolean
    jobject listenerGlobal = nullptr;
    jmethodID onProgress = nullptr;
    if (progressListener) {
        listenerGlobal = env->NewGlobalRef(progressListener);
        onProgress = env->GetMethodID(env->GetObjectClass(progressListener),
                                      "onProgress", "(Ljava/lang/String;)Z");
    }
    auto cb = [&](const std::string& text) -> bool {
        JNIEnv* e = getEnv();
        if (!e || !listenerGlobal || !onProgress) return false;
        jstring js = e->NewStringUTF(text.c_str());
        jboolean stop = e->CallBooleanMethod(listenerGlobal, onProgress, js);
        if (js) e->DeleteLocalRef(js);
        return (bool) stop;
    };

    const MNN::Transformer::LlmContext* ctx = nullptr;
    try {
        ctx = callResponse(s, prompt, keepHistory != 0, cb);
    } catch (const std::exception& ex) {
        XERR("submit exception: %s", ex.what());
        if (listenerGlobal) env->DeleteGlobalRef(listenerGlobal);
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"),
                              env->NewStringUTF(ex.what()));
        return map;
    }
    if (listenerGlobal) env->DeleteGlobalRef(listenerGlobal);

    if (!ctx) {
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"),
                              env->NewStringUTF("生成失败：引擎返回空上下文"));
        return map;
    }

    auto putLong = [&](const char* k, jlong v) {
        env->CallObjectMethod(map, mapPut, env->NewStringUTF(k),
                              env->NewObject(env->FindClass("java/lang/Long"), longInit, v));
    };
    putLong("prompt_len", ctx->prompt_len);
    putLong("decode_len", ctx->gen_seq_len);
    putLong("vision_time", ctx->vision_us);
    putLong("audio_time", ctx->audio_us);
    putLong("prefill_time", ctx->prefill_us);
    putLong("decode_time", ctx->decode_us);
    return map;
}

JNIEXPORT jobject JNICALL xundao_submitWithHistoryNative(JNIEnv* env, jobject thiz, jlong llmPtr,
                                                         jstring inputStr, jstring messagesJson,
                                                         jobject progressListener);

JNIEXPORT jobject JNICALL
xundao_submitWithImagesNative(JNIEnv* env, jobject thiz, jlong llmPtr, jstring inputStr,
                              jstring messagesJson, jobjectArray images, jobject progressListener) {
    // 2026-12-23 S120：本地多模态 —— 把图片路径包成 <img>path</img> 拼在当前 user prompt 前面，
    // MNN Omni::tokenizer_encode 会按这个标签读文件 → vision.mnn 编码。
    std::string prompt = jstr(env, inputStr);
    std::string imgTags;
    if (images) {
        jsize n = env->GetArrayLength(images);
        for (jsize i = 0; i < n; i++) {
            jstring p = (jstring) env->GetObjectArrayElement(images, i);
            std::string ps = jstr(env, p);
            if (!ps.empty()) {
                imgTags += "<img>";
                imgTags += ps;
                imgTags += "</img>";
            }
            if (p) env->DeleteLocalRef(p);
        }
    }
    if (imgTags.empty()) {
        return xundao_submitWithHistoryNative(env, thiz, llmPtr, inputStr, messagesJson, progressListener);
    }
    std::string full = imgTags + prompt;
    XLOG("submitWithImages images=%zu prompt=%zuB", (size_t)(images ? env->GetArrayLength(images) : 0), full.size());
    jstring jfull = env->NewStringUTF(full.c_str());
    jobject r = xundao_submitWithHistoryNative(env, thiz, llmPtr, jfull, messagesJson, progressListener);
    if (jfull) env->DeleteLocalRef(jfull);
    return r;
}

JNIEXPORT jobject JNICALL
xundao_submitWithHistoryNative(JNIEnv* env, jobject thiz, jlong llmPtr, jstring inputStr,
                                jstring messagesJson, jobject progressListener) {
    // 2026-12-17 s59：本地文本对话第 3 轮起就把「用户：…助手：…」整段塞进单条 user 消息，
    // MiniCPM5/Qwen3 的 chat template 把它当文本续写（实机：「用户：有什么能力？ 助手：有什么能力？」）。
    // 根因是历史格式错：历史必须是真正的多轮 messages，而不是一段带前缀的字符串。
    // 这里走引擎本来就有、但从未接出来的 ResponseWithHistory：整段 messages 一起过 chat template，
    // 引擎自己管 prompt cache 前缀比对，且不改动成员 history_（文本/语音两条链互不污染）。
    auto* s = (mls::LlmSession*)(intptr_t) llmPtr;
    jclass mapClass = env->FindClass("java/util/HashMap");
    jmethodID mapInit = env->GetMethodID(mapClass, "<init>", "()V");
    jmethodID mapPut = env->GetMethodID(mapClass, "put",
                                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    jmethodID longInit = env->GetMethodID(env->FindClass("java/lang/Long"), "<init>", "(J)V");

    jobject map = env->NewObject(mapClass, mapInit);
    if (!s) {
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"),
                              env->NewStringUTF("本地模型未就绪"));
        return map;
    }

    std::string prompt = jstr(env, inputStr);
    std::string rawJson = jstr(env, messagesJson);

    // messagesJson: [{"role":"system|user|assistant","content":"..."}, ...]（不含本轮 prompt）
    std::vector<mls::PromptItem> full;
    try {
        if (!rawJson.empty()) {
            json arr = json::parse(rawJson);
            if (arr.is_array()) {
                for (auto& m : arr) {
                    std::string role = m.value("role", "user");
                    std::string content = m.value("content", "");
                    if (role != "system" && role != "user" && role != "assistant") continue;
                    if (content.empty()) continue;
                    full.emplace_back(role, content);
                }
            }
        }
    } catch (const std::exception& e) {
        XERR("submitWithHistory: messagesJson parse failed: %s", e.what());
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"),
                              env->NewStringUTF("history json parse failed"));
        return map;
    }
    full.emplace_back("user", prompt);
    if (prompt.empty()) full.pop_back();  // 句脉全在 messagesJson 里时 prompt 可为空，别塞一条空 user

    XLOG("submitWithHistory entries=%zu prompt=%zuB", full.size(), prompt.size());

    jobject listenerGlobal = nullptr;
    jmethodID onProgress = nullptr;
    if (progressListener) {
        listenerGlobal = env->NewGlobalRef(progressListener);
        onProgress = env->GetMethodID(env->GetObjectClass(progressListener),
                                      "onProgress", "(Ljava/lang/String;)Z");
    }
    auto cb = [&](const std::string& text) -> bool {
        JNIEnv* e = getEnv();
        if (!e || !listenerGlobal || !onProgress) return false;
        jstring js = e->NewStringUTF(text.c_str());
        jboolean stop = e->CallBooleanMethod(listenerGlobal, onProgress, js);
        if (js) e->DeleteLocalRef(js);
        return (bool) stop;
    };

    const MNN::Transformer::LlmContext* ctx = nullptr;
    try {
        ctx = s->ResponseWithHistory(full, [&](const std::string& text, bool is_eop) -> bool {
            if (is_eop) return false;
            return cb(text);
        });
    } catch (const std::exception& ex) {
        XERR("submitWithHistory exception: %s", ex.what());
        if (listenerGlobal) env->DeleteGlobalRef(listenerGlobal);
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"), env->NewStringUTF(ex.what()));
        return map;
    }
    if (listenerGlobal) env->DeleteGlobalRef(listenerGlobal);

    if (!ctx) {
        env->CallObjectMethod(map, mapPut, env->NewStringUTF("error"),
                              env->NewStringUTF("生成失败：引擎返回空上下文"));
        return map;
    }
    auto putLong = [&](const char* k, jlong v) {
        env->CallObjectMethod(map, mapPut, env->NewStringUTF(k),
                              env->NewObject(env->FindClass("java/lang/Long"), longInit, v));
    };
    putLong("prompt_len", ctx->prompt_len);
    putLong("decode_len", ctx->gen_seq_len);
    putLong("vision_time", ctx->vision_us);
    putLong("audio_time", ctx->audio_us);
    putLong("prefill_time", ctx->prefill_us);
    putLong("decode_time", ctx->decode_us);
    return map;
}

JNIEXPORT void JNICALL
xundao_resetNative(JNIEnv* env, jobject thiz, jlong llmPtr) {
    auto* s = (mls::LlmSession*)(intptr_t) llmPtr;
    if (s) s->Reset();
}

JNIEXPORT void JNICALL
xundao_releaseNative(JNIEnv* env, jobject thiz, jlong llmPtr) {
    auto* s = (mls::LlmSession*)(intptr_t) llmPtr;
    if (s) {
        XLOG("releaseNative llm_ptr=%lld", (long long) llmPtr);
        delete s;
    }
}

JNIEXPORT void JNICALL
xundao_updateSystemPromptNative(JNIEnv* env, jobject thiz, jlong llmPtr, jstring sp) {
    auto* s = (mls::LlmSession*)(intptr_t) llmPtr;
    if (s && sp) s->setSystemPrompt(jstr(env, sp));
}

JNIEXPORT void JNICALL
xundao_updateMaxNewTokensNative(JNIEnv* env, jobject thiz, jlong llmPtr, jint n) {
    auto* s = (mls::LlmSession*)(intptr_t) llmPtr;
    if (s) s->SetMaxNewTokens((int) n);
}

// ---------------------------------------------------------------------------
// 显式注册表：地址就是本文件里的 xundao_xxx，不依赖 Java_ 名字拼写
// ---------------------------------------------------------------------------
static const JNINativeMethod kXundaoMethods[] = {
    {"initNative", "(Ljava/lang/String;Ljava/util/List;Ljava/lang/String;Ljava/lang/String;)J",
     (void*) xundao_initNative},
    {"submitNative",
     "(JLjava/lang/String;ZLcom/xundao/direct/GenerateProgressListener;)Ljava/util/HashMap;",
     (void*) xundao_submitNative},
    {"resetNative", "(J)V", (void*) xundao_resetNative},
    {"releaseNative", "(J)V", (void*) xundao_releaseNative},
    {"updateSystemPromptNative", "(JLjava/lang/String;)V", (void*) xundao_updateSystemPromptNative},
    {"updateMaxNewTokensNative", "(JI)V", (void*) xundao_updateMaxNewTokensNative},
    {"submitWithHistoryNative",
     "(JLjava/lang/String;Ljava/lang/String;Lcom/xundao/direct/GenerateProgressListener;)Ljava/util/HashMap;",
     (void*) xundao_submitWithHistoryNative},
    {"submitWithImagesNative",
     "(JLjava/lang/String;Ljava/lang/String;[Ljava/lang/String;Lcom/xundao/direct/GenerateProgressListener;)Ljava/util/HashMap;",
     (void*) xundao_submitWithImagesNative},
};

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) {
    g_vm = vm;
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        XERR("JNI_OnLoad: GetEnv failed");
        return JNI_VERSION_1_6;
    }
    jclass cls = env->FindClass("com/xundao/direct/LocalLlmSession");
    if (!cls) {
        XERR("JNI_OnLoad: class com/xundao/direct/LocalLlmSession not found");
        return JNI_VERSION_1_6;
    }
    const int n = (int)(sizeof(kXundaoMethods) / sizeof(kXundaoMethods[0]));
    if (env->RegisterNatives(cls, kXundaoMethods, n) != JNI_OK) {
        XERR("JNI_OnLoad: RegisterNatives FAILED (%d methods)", n);
        jclass ex = env->FindClass("java/lang/UnsatisfiedLinkError");
        if (ex) env->ThrowNew(ex, "JNI RegisterNatives 失败：Kotlin 声明与 native 签名不一致");
        return JNI_VERSION_1_6;
    }
    XLOG("JNI_OnLoad: RegisterNatives ok (%d methods)", n);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNI_OnUnload(JavaVM* vm, void* reserved) {
    g_vm = nullptr;
}

} // extern "C"
