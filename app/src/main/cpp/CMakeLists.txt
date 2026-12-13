cmake_minimum_required(VERSION 3.22.1)
project(aih_qwen3_tts LANGUAGES C CXX ASM)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN YES)
set(QWEN_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/qwen3-tts")
if(NOT EXISTS "${QWEN_ROOT}/AIH_SOURCE.json")
    message(FATAL_ERROR "Restore pinned sources first: python scripts/restore-qwen3-tts.py")
endif()
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
# Optimize both C and C++ kernels, including instrumentation/debug builds.
# In particular, unoptimized C Q8_0 dot products make preset voices impractically slow.
# Keep the armv8-a baseline; GGML's NEON fallback also runs on older arm64 devices.
add_compile_options(-O2)
add_subdirectory("${QWEN_ROOT}/ggml" ggml)
add_library(aih_qwen3_tts SHARED
    qwen3_tts_jni.cpp
    "${QWEN_ROOT}/src/qwen3_tts.cpp"
    "${QWEN_ROOT}/src/gguf_loader.cpp"
    "${QWEN_ROOT}/src/text_tokenizer.cpp"
    "${QWEN_ROOT}/src/tts_transformer.cpp"
    "${QWEN_ROOT}/src/coreml_code_predictor_stub.cpp"
    "${QWEN_ROOT}/src/audio_tokenizer_encoder.cpp"
    "${QWEN_ROOT}/src/audio_tokenizer_decoder.cpp"
    "${QWEN_ROOT}/src/audio_tokenizer_codec_encoder.cpp")
target_include_directories(aih_qwen3_tts PRIVATE "${QWEN_ROOT}/src" "${QWEN_ROOT}/ggml/include")
target_link_libraries(aih_qwen3_tts PRIVATE ggml ggml-base ggml-cpu c++_static c++abi log android)
# Hide the private GGML runtime so the existing llama engines cannot bind to it.
target_link_options(aih_qwen3_tts PRIVATE "-Wl,--exclude-libs,ALL" "-Wl,-Bsymbolic" "-Wl,-z,max-page-size=16384" "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/qwen3_tts.exports")

# Standalone filesystem primitive; no GGML or other inference libraries.
add_library(aih_file_namespace SHARED file_namespace_jni.c)
target_link_libraries(aih_file_namespace PRIVATE dl)
target_link_options(aih_file_namespace PRIVATE "-Wl,-z,max-page-size=16384")
