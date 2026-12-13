#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>
#include <string>
#include <utility>
#include <vector>
#include <thread>
#include <mutex>
#include <ostream>
#include <sstream>
#include <chrono>
#include "mls_log.h"
#include "MNN/expr/ExecutorScope.hpp"
#include "nlohmann/json.hpp"
#include "llm_stream_buffer.hpp"
#include "utf8_stream_processor.hpp"
#include "llm_session.h"

using MNN::Transformer::Llm;
using json = nlohmann::json;

namespace {
JavaVM* g_jvm = nullptr;
constexpr const char* kCrashReportContextClass = "com/alibaba/mnnllm/android/utils/CrashReportContext";
constexpr const char* kReportMethodName = "reportLlmSetConfig";
constexpr const char* kReportMethodSignature = "(Ljava/lang/String;Ljava/lang/String;)V";
}

// 2026-12-13 s48b：所有 JNI 函数的前置声明必须放在这里（文件顶部、extern "C" 块之前），
// 因为 RegisterNatives 函数表在 JNI_OnLoad 里就要引用它们的地址。
// 教训：声明写在定义旁边没用——表在文件前面，编译器按顺序看，前面看不到后面。
extern "C" {
JNIEXPORT jlong JNICALL Java_com_xundao_direct_LocalLlmSession_initNative(JNIEnv *env, jobject thiz,
                                                                         jstring modelDir,
                                                                         jobject chat_history,
                                                                         jstring mergeConfigStr,
                                                                         jstring configJsonStr);
JNIEXPORT jobject JNICALL Java_com_xundao_direct_LocalLlmSession_submitNative(JNIEnv *env, jobject thiz,
                                                                              jlong llmPtr,
                                                                              jstring inputStr,
                                                                              jboolean keepHistory,
                                                                              jobject progressListener);
JNIEXPORT void JNICALL Java_com_xundao_direct_LocalLlmSession_resetNative(JNIEnv *env, jobject thiz,
                                                                          jlong llmPtr);
JNIEXPORT void JNICALL Java_com_xundao_direct_LocalLlmSession_releaseNative(JNIEnv *env, jobject thiz,
                                                                            jlong llmPtr);
JNIEXPORT void JNICALL Java_com_xundao_direct_LocalLlmSession_updateSystemPromptNative(JNIEnv *env, jobject thiz,
                                                                                       jlong llm_ptr,
                                                                                       jstring system_promp_j);
JNIEXPORT void JNICALL Java_com_xundao_direct_LocalLlmSession_updateMaxNewTokensNative(JNIEnv *env, jobject thiz,
                                                                                       jlong llm_ptr,
                                                                                       jint max_new_tokens);
}

void ReportLlmSetConfigToFirebase(const std::string& stage, const std::string& config_json) {
    // [xundao] crash report disabled：不依赖 com.alibaba.mnnllm 的 Java 类
    return;
    if (g_jvm == nullptr) {
        return;
    }
    JNIEnv* env = nullptr;
    bool need_detach = false;
    if (g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_4) != JNI_OK) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
            return;
        }
        need_detach = true;
    }
    jclass crash_class = env->FindClass(kCrashReportContextClass);
    if (crash_class == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        if (need_detach) {
            g_jvm->DetachCurrentThread();
        }
        return;
    }
    jmethodID report_method = env->GetStaticMethodID(
            crash_class, kReportMethodName, kReportMethodSignature);
    if (report_method == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(crash_class);
        if (need_detach) {
            g_jvm->DetachCurrentThread();
        }
        return;
    }
    jstring stage_j = env->NewStringUTF(stage.c_str());
    jstring config_j = env->NewStringUTF(config_json.c_str());
    env->CallStaticVoidMethod(crash_class, report_method, stage_j, config_j);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(stage_j);
    env->DeleteLocalRef(config_j);
    env->DeleteLocalRef(crash_class);
    if (need_detach) {
        g_jvm->DetachCurrentThread();
    }
}

extern "C" {

// --------------------------------------------------------------------------
// 2026-12-13 s48：JNI 注册改为 RegisterNatives 显式表。
//
// 实机根因：s47 已经把 dlopen 修通（libmnnllmapp.so 能加载），但调 initNative 时报
//   No implementation found for long com.xundao.direct.LocalLlmSession.initNative(
//       java.lang.String, java.util.List, java.lang.String, java.lang.String)
// 而 .dynsym 里 Java_com_xundao_direct_LocalLlmSession_initNative 确实存在。
// 也就是说：符号在、名字对，但 JNI 还是没认 —— 靠「名字长路径」匹配的方式太脆，
// 一个参数类型差一点（比如接口 vs 类、varargs、nullable 变了）就全静默失效，
// 而且报错只给你一句 No implementation found，完全看不出是哪一位不对。
//
// 改成显式表：签名写在表里，JNI 自己按签名去 Kotlin 声明里核对；
// 对不上就在 loadLibrary() 时直接抛，报错里带方法名和签名，不再等到调用时才炸。
// 原来那些 Java_... 导出函数保留不动（表里引用的就是它们），零逻辑改动。
// --------------------------------------------------------------------------
static const JNINativeMethod kXundaoMethods[] = {
    {"initNative",
     "(Ljava/lang/String;Ljava/util/List;Ljava/lang/String;Ljava/lang/String;)J",
     (void *) Java_com_xundao_direct_LocalLlmSession_initNative},
    {"submitNative",
     "(JLjava/lang/String;ZLcom/xundao/direct/GenerateProgressListener;)Ljava/util/HashMap;",
     (void *) Java_com_xundao_direct_LocalLlmSession_submitNative},
    {"resetNative", "(J)V", (void *) Java_com_xundao_direct_LocalLlmSession_resetNative},
    {"releaseNative", "(J)V", (void *) Java_com_xundao_direct_LocalLlmSession_releaseNative},
    {"updateSystemPromptNative", "(JLjava/lang/String;)V",
     (void *) Java_com_xundao_direct_LocalLlmSession_updateSystemPromptNative},
    {"updateMaxNewTokensNative", "(JI)V",
     (void *) Java_com_xundao_direct_LocalLlmSession_updateMaxNewTokensNative},
};

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_jvm = vm;
    __android_log_print(ANDROID_LOG_DEBUG, "MNN_DEBUG", "JNI_OnLoad");
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_4) != JNI_OK || env == nullptr) {
        return JNI_VERSION_1_4;
    }
    jclass cls = env->FindClass("com/xundao/direct/LocalLlmSession");
    if (cls == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, "MNN_DEBUG", "RegisterNatives: LocalLlmSession class not found");
        return JNI_VERSION_1_4;
    }
    const int n = static_cast<int>(sizeof(kXundaoMethods) / sizeof(kXundaoMethods[0]));
    if (env->RegisterNatives(cls, kXundaoMethods, n) != JNI_OK) {
        // 注册失败必然意味着 Kotlin 声明与上表签名不一致。抛出去比静默留雷好：
        // Java 侧 System.loadLibrary 会拿到 UnsatisfiedLinkError，直接看到原因。
        __android_log_print(ANDROID_LOG_ERROR, "MNN_DEBUG",
                            "RegisterNatives FAILED (%d methods) - Java declaration mismatch", n);
        jclass ex = env->FindClass("java/lang/UnsatisfiedLinkError");
        if (ex) {
            env->ThrowNew(ex, "JNI RegisterNatives failed: Kotlin 声明与 kXundaoMethods 签名不一致");
        }
        return JNI_VERSION_1_4;
    }
    __android_log_print(ANDROID_LOG_DEBUG, "MNN_DEBUG", "RegisterNatives ok (%d methods)", n);
    return JNI_VERSION_1_4;
}

JNIEXPORT void JNI_OnUnload(JavaVM *vm, void *reserved) {
    g_jvm = nullptr;
    __android_log_print(ANDROID_LOG_DEBUG, "MNN_DEBUG", "JNI_OnUnload");
}

// 2026-12-13 s48：声明已统一提到文件顶部（见 kXundaoMethods 上方），这里不再重复。
JNIEXPORT jlong JNICALL Java_com_xundao_direct_LocalLlmSession_initNative(JNIEnv *env,
                                                                                  jobject thiz,
                                                                                  jstring modelDir,
                                                                                  jobject chat_history,
                                                                                  jstring mergeConfigStr,
                                                                                  jstring configJsonStr) {
    const char *model_dir = env->GetStringUTFChars(modelDir, nullptr);
    auto model_dir_str = std::string(model_dir);
    const char *config_json_cstr = env->GetStringUTFChars(configJsonStr, nullptr);
    const char *merged_config_cstr = env->GetStringUTFChars(mergeConfigStr, nullptr);
    json merged_config = json::parse(merged_config_cstr);
    json extra_json_config = json::parse(config_json_cstr);
    env->ReleaseStringUTFChars(modelDir, model_dir);
    env->ReleaseStringUTFChars(configJsonStr, config_json_cstr);
    env->ReleaseStringUTFChars(mergeConfigStr, merged_config_cstr);
    MNN_DEBUG("createLLM BeginLoad %s", model_dir);
    std::vector<std::string> history;
    history.clear();
    if (chat_history != nullptr) {
        jclass listClass = env->GetObjectClass(chat_history);
        jmethodID sizeMethod = env->GetMethodID(listClass, "size", "()I");
        jmethodID getMethod = env->GetMethodID(listClass, "get", "(I)Ljava/lang/Object;");
        jint listSize = env->CallIntMethod(chat_history, sizeMethod);
        for (jint i = 0; i < listSize; i++) {
            jobject element = env->CallObjectMethod(chat_history, getMethod, i);
            const char *elementCStr = env->GetStringUTFChars((jstring) element, nullptr);
            history.emplace_back(elementCStr);
            env->ReleaseStringUTFChars((jstring) element, elementCStr);
            env->DeleteLocalRef(element);
        }
    }
    auto llm_session = new mls::LlmSession(model_dir_str, merged_config, extra_json_config,
                                           history);
    bool load_success = llm_session->Load();
    MNN_DEBUG("LIFECYCLE: LlmSession CREATED at %p, load_success=%d", llm_session, load_success);
    if (!load_success || !llm_session->isModelReady()) {
        std::string err_msg = llm_session->getLastLoadError();
        if (err_msg.empty()) {
            err_msg = "Model load failed for config: " + model_dir_str;
        }
        MNN_DEBUG("Model load failed, cleaning up LlmSession: %s", err_msg.c_str());
        // 2026-12-13 s43：以前这里只 ThrowNew，Java 侧 catch 到的一直是默认信息「initNative returned 0」。
        // 真因（哪个文件缺、内存不够、json 不认）全丢在 native 里，用户只能看到一句猜的提示。
        // 改成抛带真因的异常：LocalLlmSession.load() 会把 message 记进 lastError。
        std::string err = err_msg;
        delete llm_session;
        jclass exClass = env->FindClass("java/lang/IllegalStateException");
        if (exClass) {
            env->ThrowNew(exClass, err.c_str());
        }
        return 0;
    }
    MNN_DEBUG("createLLM EndLoad %ld ", reinterpret_cast<jlong>(llm_session));
    return reinterpret_cast<jlong>(llm_session);
}


JNIEXPORT jobject JNICALL Java_com_xundao_direct_LocalLlmSession_submitNative(JNIEnv *env,
                                                                                      jobject thiz,
                                                                                      jlong llmPtr,
                                                                                      jstring inputStr,
                                                                                      jboolean keepHistory,
                                                                                      jobject
                                                                                      progressListener) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llmPtr);
    if (!llm) {
        // Return a HashMap with error info to match the Java signature
        jclass hashMapClass = env->FindClass("java/util/HashMap");
        jmethodID hashMapInit = env->GetMethodID(hashMapClass, "<init>", "()V");
        jmethodID putMethod = env->GetMethodID(hashMapClass, "put",
                                               "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
        jobject hashMap = env->NewObject(hashMapClass, hashMapInit);
        env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("error"),
                              env->NewStringUTF("Failed, Chat is not ready!"));
        return hashMap;
    }
    const char *input_str = env->GetStringUTFChars(inputStr, nullptr);
    jclass progressListenerClass = env->GetObjectClass(progressListener);
    jmethodID onProgressMethod = env->GetMethodID(progressListenerClass, "onProgress",
                                                  "(Ljava/lang/String;)Z");
    if (!onProgressMethod) {
        MNN_DEBUG("ProgressListener onProgress method not found.");
    }
    auto *context = llm->Response(input_str, [&, progressListener, onProgressMethod](
            const std::string &response, bool is_eop) {
        if (progressListener && onProgressMethod) {
            jstring javaString = is_eop ? nullptr : env->NewStringUTF(response.c_str());
            jboolean user_stop_requested = env->CallBooleanMethod(progressListener,
                                                                  onProgressMethod, javaString);
            env->DeleteLocalRef(javaString);
            return (bool) user_stop_requested;
        } else {
            return true;
        }
    });
    int64_t prompt_len = 0;
    int64_t decode_len = 0;
    int64_t vision_time = 0;
    int64_t audio_time = 0;
    int64_t prefill_time = 0;
    int64_t decode_time = 0;
    prompt_len += context->prompt_len;
    decode_len += context->gen_seq_len;
    vision_time += context->vision_us;
    audio_time += context->audio_us;
    prefill_time += context->prefill_us;
    decode_time += context->decode_us;
    jclass hashMapClass = env->FindClass("java/util/HashMap");
    jmethodID hashMapInit = env->GetMethodID(hashMapClass, "<init>", "()V");
    jmethodID putMethod = env->GetMethodID(hashMapClass, "put",
                                           "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    jobject hashMap = env->NewObject(hashMapClass, hashMapInit);

    // Add metrics to the HashMap
    env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("prompt_len"),
                          env->NewObject(env->FindClass("java/lang/Long"),
                                         env->GetMethodID(env->FindClass("java/lang/Long"),
                                                          "<init>", "(J)V"), prompt_len));
    env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("decode_len"),
                          env->NewObject(env->FindClass("java/lang/Long"),
                                         env->GetMethodID(env->FindClass("java/lang/Long"),
                                                          "<init>", "(J)V"), decode_len));
    env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("vision_time"),
                          env->NewObject(env->FindClass("java/lang/Long"),
                                         env->GetMethodID(env->FindClass("java/lang/Long"),
                                                          "<init>", "(J)V"), vision_time));
    env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("audio_time"),
                          env->NewObject(env->FindClass("java/lang/Long"),
                                         env->GetMethodID(env->FindClass("java/lang/Long"),
                                                          "<init>", "(J)V"), audio_time));
    env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("prefill_time"),
                          env->NewObject(env->FindClass("java/lang/Long"),
                                         env->GetMethodID(env->FindClass("java/lang/Long"),
                                                          "<init>", "(J)V"), prefill_time));
    env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("decode_time"),
                          env->NewObject(env->FindClass("java/lang/Long"),
                                         env->GetMethodID(env->FindClass("java/lang/Long"),
                                                          "<init>", "(J)V"), decode_time));
    return hashMap;
}



// 新增：支持完整历史消息的JNI方法
JNIEXPORT jobject JNICALL Java_com_xundao_direct_LocalLlmSession_submitFullHistoryNative(
        JNIEnv *env,
        jobject thiz,
        jlong llmPtr,
        jobject historyList,  // List<Pair<String, String>>
        jobject progressListener
) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llmPtr);
    if (!llm) {
        // Return a HashMap with error info to match the Java signature
        jclass hashMapClass = env->FindClass("java/util/HashMap");
        jmethodID hashMapInit = env->GetMethodID(hashMapClass, "<init>", "()V");
        jmethodID putMethod = env->GetMethodID(hashMapClass, "put",
                                               "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
        jobject hashMap = env->NewObject(hashMapClass, hashMapInit);
        env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("error"),
                              env->NewStringUTF("Failed, Chat is not ready!"));
        return hashMap;
    }

    // 解析 Java List<Pair<String, String>> 到 C++ vector
    std::vector<mls::PromptItem> history;

    // 获取List类和相关方法
    jclass listClass = env->GetObjectClass(historyList);
    jmethodID sizeMethod = env->GetMethodID(listClass, "size", "()I");
    jmethodID getMethod = env->GetMethodID(listClass, "get", "(I)Ljava/lang/Object;");

    jint listSize = env->CallIntMethod(historyList, sizeMethod);

    // 获取 Pair 类和相关方法，修改为 android.util.Pair
    jclass pairClass = env->FindClass("android/util/Pair");
    if (pairClass == nullptr) {
        MNN_DEBUG("Failed to find android.util.Pair class");
        // Return a HashMap with error info to match the Java signature
        jclass hashMapClass = env->FindClass("java/util/HashMap");
        jmethodID hashMapInit = env->GetMethodID(hashMapClass, "<init>", "()V");
        jmethodID putMethod = env->GetMethodID(hashMapClass, "put",
                                               "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
        jobject hashMap = env->NewObject(hashMapClass, hashMapInit);
        env->CallObjectMethod(hashMap, putMethod, env->NewStringUTF("error"),
                              env->NewStringUTF("Failed to find android.util.Pair class"));
        return hashMap;
    }
    // 使用 GetFieldID 访问 first 字段
    jfieldID firstField = env->GetFieldID(pairClass, "first", "Ljava/lang/Object;");
    // 使用 GetFieldID 访问 second 字段
    jfieldID secondField = env->GetFieldID(pairClass, "second", "Ljava/lang/Object;");

    // 遍历List，提取每个Pair
    for (jint i = 0; i < listSize; i++) {
        jobject pairObj = env->CallObjectMethod(historyList, getMethod, i);
        if (pairObj == nullptr) {
            continue;
        }
        // 使用 GetObjectField 访问 first 字段
        jobject roleObj = env->GetObjectField(pairObj, firstField);
        // 使用 GetObjectField 访问 second 字段
        jobject contentObj = env->GetObjectField(pairObj, secondField);

        const char *role = nullptr;
        const char *content = nullptr;
        if (roleObj != nullptr) {
            role = env->GetStringUTFChars((jstring) roleObj, nullptr);
        }
        if (contentObj != nullptr) {
            content = env->GetStringUTFChars((jstring) contentObj, nullptr);
        }

        if (role && content) {
            history.emplace_back(std::string(role), std::string(content));
        }

        if (role) {
            env->ReleaseStringUTFChars((jstring) roleObj, role);
        }
        if (content) {
            env->ReleaseStringUTFChars((jstring) contentObj, content);
        }
        env->DeleteLocalRef(pairObj);
        if (roleObj) {
            env->DeleteLocalRef(roleObj);
        }
        if (contentObj) {
            env->DeleteLocalRef(contentObj);
        }
    }

    // 设置进度回调
    jclass progressListenerClass = env->GetObjectClass(progressListener);
    jmethodID onProgressMethod = env->GetMethodID(progressListenerClass, "onProgress",
                                                  "(Ljava/lang/String;)Z");

    if (!onProgressMethod) {
        MNN_DEBUG("ProgressListener onProgress method not found.");
    }

    // 调用API服务推理方法
    auto *context = llm->ResponseWithHistory(history, [&, progressListener, onProgressMethod](
            const std::string &response, bool is_eop) {
        if (progressListener && onProgressMethod) {
            jstring javaString = is_eop ? nullptr : env->NewStringUTF(response.c_str());
            jboolean user_stop_requested = env->CallBooleanMethod(progressListener,
                                                                  onProgressMethod, javaString);
            if (javaString) {
                env->DeleteLocalRef(javaString);
            }
            return (bool) user_stop_requested;
        } else {
            return true;
        }
    });

    // 构建返回结果
    int64_t prompt_len = 0;
    int64_t decode_len = 0;
    int64_t vision_time = 0;
    int64_t audio_time = 0;
    int64_t prefill_time = 0;
    int64_t decode_time = 0;

    if (context) {
        prompt_len += context->prompt_len;
        decode_len += context->gen_seq_len;
        vision_time += context->vision_us;
        audio_time += context->audio_us;
        prefill_time += context->prefill_us;
        decode_time += context->decode_us;
    }

    jclass hashMapClass = env->FindClass("java/util/HashMap");
    jmethodID hashMapInit = env->GetMethodID(hashMapClass, "<init>", "()V");
    jmethodID hashMapPut = env->GetMethodID(hashMapClass, "put",
                                            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    jobject hashMap = env->NewObject(hashMapClass, hashMapInit);

    // 添加统计信息
    jclass longClass = env->FindClass("java/lang/Long");
    jmethodID longInit = env->GetMethodID(longClass, "<init>", "(J)V");

    env->CallObjectMethod(hashMap, hashMapPut, env->NewStringUTF("prompt_len"),
                          env->NewObject(longClass, longInit, prompt_len));
    env->CallObjectMethod(hashMap, hashMapPut, env->NewStringUTF("decode_len"),
                          env->NewObject(longClass, longInit, decode_len));
    env->CallObjectMethod(hashMap, hashMapPut, env->NewStringUTF("vision_time"),
                          env->NewObject(longClass, longInit, vision_time));
    env->CallObjectMethod(hashMap, hashMapPut, env->NewStringUTF("audio_time"),
                          env->NewObject(longClass, longInit, audio_time));
    env->CallObjectMethod(hashMap, hashMapPut, env->NewStringUTF("prefill_time"),
                          env->NewObject(longClass, longInit, prefill_time));
    env->CallObjectMethod(hashMap, hashMapPut, env->NewStringUTF("decode_time"),
                          env->NewObject(longClass, longInit, decode_time));

    return hashMap;
}



JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_resetNative(JNIEnv *env, jobject thiz,
                                                           jlong object_ptr) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(object_ptr);
    if (llm) {
        MNN_DEBUG("RESET");
        llm->Reset();
    }
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_xundao_direct_LocalLlmSession_setWavformCallbackNative(
        JNIEnv *env, jobject thiz, jlong instance_id, jobject listener) {

    if (instance_id == 0 || !listener) {
        return JNI_FALSE;
    }
    auto *session = reinterpret_cast<mls::LlmSession *>(instance_id);
    jobject global_ref = env->NewGlobalRef(listener);
    JavaVM *jvm;
    env->GetJavaVM(&jvm);
    session->SetWavformCallback(
            [jvm, global_ref](const float *data, size_t size, bool is_end) -> bool {
                bool needDetach = false;
                JNIEnv *env;
                if (jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
                    jvm->AttachCurrentThread(&env, NULL);
                    needDetach = true;
                }
                jvm->AttachCurrentThread(&env, NULL);
                jclass listenerClass = env->GetObjectClass(global_ref);
                jmethodID onAudioDataMethod = env->GetMethodID(listenerClass, "onAudioData",
                                                               "([FZ)Z");
                jfloatArray audioDataArray = env->NewFloatArray(size);
                env->SetFloatArrayRegion(audioDataArray, 0, size, data);
                jboolean result = env->CallBooleanMethod(global_ref, onAudioDataMethod,
                                                         audioDataArray, is_end);
                env->DeleteLocalRef(audioDataArray);
                env->DeleteLocalRef(listenerClass);
                if (needDetach) {
                    jvm->DetachCurrentThread();
                }
                return result == JNI_TRUE;
            });

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_xundao_direct_LocalLlmSession_getDebugInfoNative(JNIEnv *env, jobject thiz,
                                                                  jlong objecPtr) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(objecPtr);
    if (llm == nullptr) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(llm->getDebugInfo().c_str());
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_xundao_direct_LocalLlmSession_dumpConfigNative(JNIEnv *env, jobject thiz,
                                                                jlong objecPtr) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(objecPtr);
    if (llm == nullptr) {
        return env->NewStringUTF("{}");
    }
    return env->NewStringUTF(llm->dumpConfig().c_str());
}

JNIEXPORT void JNICALL Java_com_xundao_direct_LocalLlmSession_releaseNative(JNIEnv *env,
                                                                                    jobject thiz,
                                                                                    jlong objecPtr) {
    MNN_DEBUG("LIFECYCLE: About to DESTROY LlmSession at %p", reinterpret_cast<void*>(objecPtr));
    auto *llm = reinterpret_cast<mls::LlmSession *>(objecPtr);
    delete llm;
    MNN_DEBUG("LIFECYCLE: LlmSessionInner DESTROYED at %p", reinterpret_cast<void*>(objecPtr));
}

extern "C"
JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_updateMaxNewTokensNative(JNIEnv *env, jobject thiz,
                                                                        jlong llm_ptr,
                                                                        jint max_new_tokens) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    if (llm) {
        llm->SetMaxNewTokens(max_new_tokens);
    }

}
extern "C"
JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_updateSystemPromptNative(JNIEnv *env, jobject thiz,
                                                                        jlong llm_ptr,
                                                                        jstring system_promp_j) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    const char *system_prompt_cstr = env->GetStringUTFChars(system_promp_j, nullptr);
    if (llm) {
        llm->setSystemPrompt(system_prompt_cstr);
    }
    env->ReleaseStringUTFChars(system_promp_j, system_prompt_cstr);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_updateAssistantPromptNative(JNIEnv *env,
                                                                           jobject thiz,
                                                                           jlong llm_ptr,
                                                                           jstring assistant_prompt_j) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    const char *assistant_prompt_cstr = env->GetStringUTFChars(assistant_prompt_j, nullptr);
    if (llm) {
        llm->SetAssistantPrompt(assistant_prompt_cstr);
    }
    env->ReleaseStringUTFChars(assistant_prompt_j, assistant_prompt_cstr);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_updateConfigNative(JNIEnv *env,
                                                                 jobject thiz,
                                                                 jlong llm_ptr,
                                                                 jstring config_json_j) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    const char *config_json_cstr = env->GetStringUTFChars(config_json_j, nullptr);
    if (llm) {
        llm->updateConfig(config_json_cstr);
    }
    env->ReleaseStringUTFChars(config_json_j, config_json_cstr);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_updateEnableAudioOutputNative(JNIEnv *env,jobject thiz, jlong llm_ptr, jboolean enable) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    if (llm) {
        llm->enableAudioOutput((bool)enable);
    }
}


extern "C"
JNIEXPORT jstring JNICALL
Java_com_xundao_direct_LocalLlmSession_getSystemPromptNative(JNIEnv *env, jobject thiz,
                                                                     jlong llm_ptr) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    if (llm) {
        std::string system_prompt = llm->getSystemPrompt();
        return env->NewStringUTF(system_prompt.c_str());
    }
    return nullptr;
}


extern "C"
JNIEXPORT void JNICALL
Java_com_xundao_direct_LocalLlmSession_clearHistoryNative(JNIEnv *env, jobject thiz,
                                                                  jlong llm_ptr) {
    auto *llm = reinterpret_cast<mls::LlmSession *>(llm_ptr);
    if (llm) {
        llm->clearHistory();
    }
}

// [xundao] extern "C" 块由上面的 extern "C" { 开启，这里不能再重复声明

} // extern "C"
