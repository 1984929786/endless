# 本地模型（MNN LLM）引擎编译
#
# 用 MNN 官方预编译 libMNN/libMNN_Express/libllm（jniLibs），
# 配上 vendor 到 ../src 的引擎源码 + ../include 的 MNN 全套头，编出 libmnnllmapp.so。
#
# 注意：本文件所有注释保持 ASCII，避免 CMake 在 GBK/UTF8 混排下解析出错。
cmake_minimum_required(VERSION 3.22.1)

# 16KB page size support (Android 15+ requires it)
add_link_options("-Wl,-z,max-page-size=16384")

project("mnnllmapp" CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(MNN_DIR ${CMAKE_CURRENT_SOURCE_DIR}/..)
set(ENGINE_DIR ${MNN_DIR}/src)
set(INCLUDE_DIR ${MNN_DIR}/include)

# Engine sources: transformers/llm/engine/src + tokenizer + speculative_decoding
set(ENGINE_SRCS
    ${ENGINE_DIR}/src/llm.cpp
    ${ENGINE_DIR}/src/llmconfig.cpp
    ${ENGINE_DIR}/src/sampler.cpp
    ${ENGINE_DIR}/src/attention_mask.cpp
    ${ENGINE_DIR}/src/embedding.cpp
    ${ENGINE_DIR}/src/diskembedding.cpp
    ${ENGINE_DIR}/src/tokenizer/tokenizer.cpp
    ${ENGINE_DIR}/src/tokenizer/unicode.cpp
    ${ENGINE_DIR}/src/tokenizer/unicode_data.cpp
    ${ENGINE_DIR}/src/speculative_decoding/generate.cpp
    ${ENGINE_DIR}/src/speculative_decoding/lookahead.cpp
    ${ENGINE_DIR}/src/speculative_decoding/eagle.cpp
    ${ENGINE_DIR}/src/speculative_decoding/dflash.cpp
    ${ENGINE_DIR}/src/speculative_decoding/mtp.cpp
)

add_library(mnnllmapp SHARED
    llm_mnn_jni.cpp
    mnn_wrapper_jni.cpp
    llm_session.cpp
    ${ENGINE_SRCS}
)

include_directories(
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${ENGINE_DIR}/include
    ${ENGINE_DIR}/src
    ${ENGINE_DIR}/src/tokenizer
    ${ENGINE_DIR}/src/speculative_decoding
    ${INCLUDE_DIR}
)

# Link prebuilt MNN libs from jniLibs/arm64-v8a
# 用 CMAKE_CURRENT_SOURCE_DIR（本文件所在目录），不要用 CMAKE_SOURCE_DIR
# （Gradle 传的是 app/ 作为 source dir，CMAKE_SOURCE_DIR 会指向 app/，路径算错）
# 本文件在 app/src/mnn/app_jni ; ../../main/jniLibs = app/src/main/jniLibs
set(LIB_PATH "${CMAKE_CURRENT_SOURCE_DIR}/../../main/jniLibs/arm64-v8a")
# 2026-12-13: do NOT link c++_shared here.
# APK already ships Termux's libc++_shared.so (needed by libnode.so = node runtime).
# NDK's libc++_shared.so has the SAME soname but a NEWER ABI: it drops symbols node
# needs (e.g. _ZNSt6__ndk113__hash_memoryEPKvm) -> node fails to start -> gateway can't
# bind -> "port unreachable". So this engine uses its own static STL
# (ANDROID_STL=c++_static set in app/build.gradle), never the shared one.
foreach(lib MNN MNN_Express llm)
    add_library(${lib} SHARED IMPORTED)
    set_target_properties(${lib} PROPERTIES IMPORTED_LOCATION "${LIB_PATH}/lib${lib}.so")
    target_link_libraries(mnnllmapp ${lib})
endforeach()

target_link_libraries(mnnllmapp android log)

target_compile_definitions(mnnllmapp PRIVATE GIT_COMMIT_ID="unknown")
target_compile_options(mnnllmapp PRIVATE -std=c++17 -fexceptions -frtti -O2)
