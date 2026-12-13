# AndroidAIHarness — engine/local native 构建
#
# 双后端（09 分册 §7）：
#   AIH_LLAMA_BACKEND=official — llama.cpp（默认；产品本地引擎，稠密 / 全驻留 MoE / 1B）
#   AIH_LLAMA_BACKEND=omni     — llama.cpp-omni（保留 MoE-SSD + LES 实验路径；Qwen4 已由 bmoe-server 承担）
#
# 源码不随仓库分发：scripts/fetch-llama-sources.sh 拉取两份快照到
# third_party/，或用 -DAIH_LLAMA_SRC=<路径> 指向已有 checkout。
#
# 构建旗标沿用官方 MiniCPM-V-Apps Android demo 的已验证组合
# （references/_moe/MiniCPM-V-Apps-main/.../cpp/CMakeLists.txt）：
#   arm64-v8a: GGML_CPU_KLEIDIAI=ON, GGML_OPENMP=ON
#   GGML_NATIVE=OFF, GGML_LLAMAFILE=ON, LLAMA_CURL=OFF,
#   BUILD_SHARED_LIBS=ON, LLAMA_BUILD_COMMON=ON, LLAMA_BUILD_TOOLS=ON
# （COMMON/TOOLS 必须开：tools/ 下的兄弟目标依赖 llama-common；
#   mtmd 库本身不依赖 common，已核 tools/mtmd/CMakeLists.txt:97-102。）

cmake_minimum_required(VERSION 3.22.1)
project("aiharness_local" VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Apply before add_subdirectory so ggml/llama/mtmd and CLI shared targets inherit it.
# Aligning only the JNI wrapper leaves the default CPU package incompatible with 16 KB pages.
if(ANDROID)
    string(APPEND CMAKE_SHARED_LINKER_FLAGS " -Wl,-z,max-page-size=16384")
    string(APPEND CMAKE_MODULE_LINKER_FLAGS " -Wl,-z,max-page-size=16384")
    string(APPEND CMAKE_EXE_LINKER_FLAGS " -Wl,-z,max-page-size=16384")
endif()

set(AIH_LLAMA_BACKEND "omni" CACHE STRING "llama source backend: official | omni")
set_property(CACHE AIH_LLAMA_BACKEND PROPERTY STRINGS official omni)
set(AIH_LLAMA_SRC "" CACHE PATH "llama.cpp / llama.cpp-omni source root (overrides default)")
option(AIH_WITH_MTMD "Build with mtmd vision support" ON)
option(AIH_NATIVE_BENCH "Include llama-bench in the Android build" OFF)

# 批次 5：Hexagon NPU 后端开关（默认 OFF，保现状 CPU 构建不变）。
# ON 时启用 ggml-hexagon，需 Hexagon SDK（hexagon-clang 仅 Linux x86_64 / Windows ARM 宿主），
# 故只能在 Docker/WSL2（Linux）构建里启用——x86_64 Windows 的 Gradle/NDK 编不了 DSP skel。
# 详见 docs/交付报告-05-NPU集成.md §2.2。
option(AIH_WITH_HEXAGON "Build with Hexagon NPU backend (requires Hexagon SDK; Linux/Docker only)" OFF)
# Vulkan GPU 后端：与 Hexagon 可同时开启；着色器在构建期用 glslc 生成，
# 目标端 libvulkan 取 NDK 存根（Vulkan_GLSLC_EXECUTABLE/Vulkan_LIBRARY 由调用方 -D 传入）。
option(AIH_WITH_VULKAN "Build with Vulkan GPU backend (requires glslc and SPIRV-Headers at build time)" OFF)
option(AIH_WITH_OPENCL "Build the dynamic Adreno OpenCL backend for Android" OFF)

# ── 定位 llama 源 ─────────────────────────────────────────────────────────────
# 本文件在 <root>/engine/local/src/main/cpp，上溯 5 级才是项目根。
get_filename_component(AIH_PROJECT_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
if(NOT AIH_LLAMA_SRC)
    if(AIH_LLAMA_BACKEND STREQUAL "omni")
        set(AIH_LLAMA_SRC ${AIH_PROJECT_ROOT}/third_party/llama.cpp-omni)
    else()
        set(AIH_LLAMA_SRC ${AIH_PROJECT_ROOT}/third_party/llama.cpp)
    endif()
endif()
get_filename_component(AIH_LLAMA_SRC ${AIH_LLAMA_SRC} ABSOLUTE)
if(NOT EXISTS ${AIH_LLAMA_SRC}/CMakeLists.txt)
    message(FATAL_ERROR
        "llama source not found at ${AIH_LLAMA_SRC} (backend=${AIH_LLAMA_BACKEND}). "
        "Run scripts/fetch-llama-sources.sh or pass -DAIH_LLAMA_SRC=<path>.")
endif()
message(STATUS "aiharness: backend=${AIH_LLAMA_BACKEND} src=${AIH_LLAMA_SRC}")

# ── 非 Apple 平台兼容：F_NOCACHE ──────────────────────────────────────────────
# omni 快照的 llama-moe-slot.cpp 用 fcntl(fd, F_NOCACHE, …) 绕 page cache，
# 但只 guard 了 _WIN32、没 guard __APPLE__；F_NOCACHE 是 macOS/iOS 专属命令，
# Android/Linux 的 fcntl.h 不定义它 → 编译期 use of undeclared identifier。
# 快照字节不可改（AIH_SOURCE.txt 记 SHA256 供复现），故在本工程构建层补定义：
# 非 Apple 下把 F_NOCACHE 定义为 -1（无效命令），fcntl 立即返回 EINVAL、无副作用，
# 上游代码本就对失败只 moe_log 一行后继续；且默认 LLAMA_MOE_F_NOCACHE 未设时
# experts_nocache_desired()=false，运行期根本不会走到该调用。语义=「本平台不支持绕缓存」。
if(NOT APPLE)
    add_compile_definitions(F_NOCACHE=-1)
endif()

# ── ABI 相关旗标（demo 已验证组合）────────────────────────────────────────────
# 不设 GGML_SYSTEM_ARCH：ggml/src/CMakeLists.txt:112 会调 ggml_get_system_arch()
# 按 CMAKE_SYSTEM_PROCESSOR 无条件覆写它（NDK 下 arm64-v8a→aarch64→ARM，
# x86_64→x86），在这里预设是无效动作。已对两份真实快照核实。
if(DEFINED ANDROID_ABI)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_CPU_KLEIDIAI ON)
        set(GGML_OPENMP ON)
        # Keep cache reconfiguration consistent when switches change in a Docker volume.
        if(NOT AIH_WITH_HEXAGON OR AIH_WITH_OPENCL)
            set(GGML_BACKEND_DL ON)
            set(GGML_CPU_ALL_VARIANTS ON)
        else()
            set(GGML_BACKEND_DL OFF)
            set(GGML_CPU_ALL_VARIANTS OFF)
        endif()
    elseif(ANDROID_ABI STREQUAL "x86_64" OR ANDROID_ABI STREQUAL "x86")
        set(GGML_CPU_KLEIDIAI OFF)
        set(GGML_OPENMP OFF)
    else()
        message(WARNING "Unsupported ABI ${ANDROID_ABI}; generic CPU")
        set(GGML_CPU_KLEIDIAI OFF)
        set(GGML_OPENMP OFF)
    endif()
endif()

# KleidiAI 是**构建期下载**的（ggml-cpu/CMakeLists.txt 用 FetchContent 拉
# ARM-software/kleidiai 的 release tarball：omni 钉 v1.24.0，official 钉 v1.32.0）。
# 离线/内网构建时把已解压的源码目录传进来，CMake 会跳过下载：
#   -DAIH_KLEIDIAI_SRC=/path/to/kleidiai-v1.24.0-src
set(AIH_KLEIDIAI_SRC "" CACHE PATH "pre-extracted KleidiAI source dir (skips FetchContent download)")
if(AIH_KLEIDIAI_SRC)
    get_filename_component(AIH_KLEIDIAI_SRC ${AIH_KLEIDIAI_SRC} ABSOLUTE)
    if(NOT EXISTS ${AIH_KLEIDIAI_SRC}/CMakeLists.txt)
        message(FATAL_ERROR "AIH_KLEIDIAI_SRC has no CMakeLists.txt: ${AIH_KLEIDIAI_SRC}")
    endif()
    # The official and Omni snapshots declare FetchContent under different names.
    set(FETCHCONTENT_SOURCE_DIR_KLEIDIAI ${AIH_KLEIDIAI_SRC} CACHE PATH "" FORCE)
    set(FETCHCONTENT_SOURCE_DIR_KLEIDIAI_DOWNLOAD ${AIH_KLEIDIAI_SRC} CACHE PATH "" FORCE)
    message(STATUS "aiharness: KleidiAI from local dir ${AIH_KLEIDIAI_SRC}")
endif()

set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
# LLAMA_CURL 在两份快照里都已降级为 deprecated 选项（official CMakeLists.txt:197
# 只有 WARNING、无替代名），设它只为兼容旧版；不影响构建。
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)

# ── C++ 标准库显式链接（NDK 8.3 短路径根因修复）──────────────────────────────
# 现象：所有 CXX 共享库（ggml-base / ggml / ggml-cpu / llama / mtmd / JNI）链接报
#   undefined symbol: std::__ndk1::mutex::lock() / operator new / __cxa_guard_acquire …
# 根因（已用真实 ggml-base 对象逐组对照实证，详见 docs/决策台账.md §5.8）：
#   NDK 装在带空格的路径（D:\Program Files\…），AGP/CMake 把编译器路径转成 8.3
#   短名 CLANG_~1.EXE 写进 build.ninja。clang 驱动靠 argv[0] 是否含 "++" 判定
#   C/C++ 链接模式：短名 CLANG_~1 不含 "++" → 退回 C 模式 → 不自动链接
#   libc++_shared.so；叠加 -Wl,--no-undefined 即成致命未定义符号。
#   对照实验（同一组真实对象、同一套旗标）：
#     全名 clang++.exe        → 成功，NEEDED 含 libc++_shared.so
#     短名 CLANG_~1.EXE       → 失败（与构建日志同一批未定义符号）
#     短名 + 显式 -lc++_shared → 成功，产物与全名版字节一致（5,339,808 B）
#   故不依赖驱动自动判定，把 STL 显式写进每条 CXX 链接行。
# 安全性：驱动处于 C++ 模式时重复 -lc++_shared 会被链接器去重，无副作用；
#   CMAKE_CXX_STANDARD_LIBRARIES 只作用于 CXX 链接，纯 C 目标不受影响。
#   前提：ANDROID_STL=c++_shared（engine/local/build.gradle.kts 已钉死）。
if(ANDROID)
    string(APPEND CMAKE_CXX_STANDARD_LIBRARIES " -lc++_shared")
endif()

# ── Hexagon NPU 后端（批次 5；仅 Docker/WSL2 Linux 构建启用）─────────────────
# Hexagon and optional Adreno OpenCL share the backend registry.
set(GGML_OPENCL ${AIH_WITH_OPENCL} CACHE BOOL "" FORCE)
set(GGML_HEXAGON ${AIH_WITH_HEXAGON} CACHE BOOL "" FORCE)
set(GGML_VULKAN ${AIH_WITH_VULKAN} CACHE BOOL "" FORCE)
if(AIH_WITH_OPENCL)
    set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
endif()

if(AIH_WITH_HEXAGON)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    # ABI 块用「普通变量」设了 GGML_OPENMP ON，会遮蔽上面的 CACHE FORCE；
    # 这里再用普通变量覆写，确保 hexagon 路径真正关 OpenMP（与官方 snapdragon preset 一致，
    # 否则 libggml-cpu.so 仍链 libomp.so，真机 dlopen 缺库）。
    set(GGML_OPENMP OFF)
    set(GGML_HEXAGON ON)
    # ggml-hexagon CMake 读的是 CMake 变量而非 env；镜像把 SDK 根设为 env，
    # 这里把 env 导入 CMake 变量（若调用方未显式 -D 传入），避免 IS_DIRECTORY 空路径失败。
    if(NOT HEXAGON_SDK_ROOT AND DEFINED ENV{HEXAGON_SDK_ROOT})
        set(HEXAGON_SDK_ROOT "$ENV{HEXAGON_SDK_ROOT}")
    endif()
    if(NOT HEXAGON_TOOLS_ROOT AND DEFINED ENV{HEXAGON_TOOLS_ROOT})
        set(HEXAGON_TOOLS_ROOT "$ENV{HEXAGON_TOOLS_ROOT}")
    endif()
    # hexagon_fun.cmake 用 PREBUILT_LIB_DIR 定位 host 侧 FastRPC 头/库目录；
    # 官方 snapdragon preset 对 Android 设 android_aarch64（skel ExternalProject 另行覆写 toolv21_vXX）。
    if(NOT PREBUILT_LIB_DIR)
        set(PREBUILT_LIB_DIR "android_aarch64")
    endif()
    if(NOT HEXAGON_SDK_ROOT)
        message(FATAL_ERROR
            "AIH_WITH_HEXAGON=ON 需要 HEXAGON_SDK_ROOT（Docker 镜像内已设；见交付报告-05 §1.2）。")
    endif()
    message(STATUS "aiharness: Hexagon NPU backend ON (HEXAGON_SDK_ROOT=${HEXAGON_SDK_ROOT})")
endif()

# ── Vulkan GPU 后端 ──────────────────────────────────────────────────────────
# 与 Hexagon 可同时开启。着色器构建期由 glslc 生成；target 侧用 NDK 的 libvulkan 存根。
# 调用方需传入 Vulkan_GLSLC_EXECUTABLE；其余由 CMake FindVulkan 从 NDK sysroot 推导。
if(AIH_WITH_VULKAN)
    set(GGML_VULKAN_RUN_TESTS OFF CACHE BOOL "" FORCE)
    # 与 Hexagon 路径一致：不链 libomp，避免发布包缺 OpenMP 运行时。
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF)
    message(STATUS "aiharness: Vulkan GPU backend ON")
endif()

add_subdirectory(${AIH_LLAMA_SRC} ${CMAKE_BINARY_DIR}/build-llama)
if(AIH_NATIVE_BENCH AND NOT TARGET llama-bench)
    message(FATAL_ERROR "AIH_NATIVE_BENCH requires the llama-bench target")
endif()

if(ANDROID_ABI STREQUAL "arm64-v8a" AND GGML_BACKEND_DL AND GGML_CPU_ALL_VARIANTS)
    # Discover the snapshot's actual targets, including any future Android variants.
    # BMoE packages its own libggml-cpu-*.so with a different ggml-base ABI.
    get_property(ggml_targets DIRECTORY "${AIH_LLAMA_SRC}/ggml/src" PROPERTY BUILDSYSTEM_TARGETS)
    set(cpu_variants "")
    foreach(target IN LISTS ggml_targets)
        get_target_property(target_type ${target} TYPE)
        if(target MATCHES "^ggml-cpu-android_" AND target_type STREQUAL "MODULE_LIBRARY")
            set_target_properties(${target} PROPERTIES OUTPUT_NAME "aih-${target}")
            list(APPEND cpu_variants ${target})
        endif()
    endforeach()
    if(NOT cpu_variants)
        message(FATAL_ERROR "Runtime CPU selection enabled but no Android ggml CPU variant targets were found")
    endif()
endif()

# ── JNI 库 ────────────────────────────────────────────────────────────────────
add_library(aiharness_jni SHARED aiharness_jni.cpp)
# 16 KB 页设备（Android 15+）：所有 AArch64 共享库的 LOAD 段需按 16 KB 对齐。
target_link_options(aiharness_jni PRIVATE "-Wl,-z,max-page-size=16384")

if(AIH_LLAMA_BACKEND STREQUAL "omni")
    target_compile_definitions(aiharness_jni PRIVATE AIH_BACKEND_OMNI=1)
endif()
if(AIH_WITH_MTMD)
    target_compile_definitions(aiharness_jni PRIVATE AIH_WITH_MTMD=1)
endif()
if(AIH_WITH_HEXAGON)
    target_compile_definitions(aiharness_jni PRIVATE AIH_WITH_HEXAGON=1)
endif()

target_include_directories(aiharness_jni PRIVATE
        ${AIH_LLAMA_SRC}/include
        ${AIH_LLAMA_SRC}/ggml/include
        ${AIH_LLAMA_SRC}/tools/mtmd)

target_link_libraries(aiharness_jni
        llama
        android
        dl
        log)
if(AIH_WITH_MTMD)
    target_link_libraries(aiharness_jni mtmd)
endif()

# Describe the current configuration for the Docker packager. The build cache may
# still contain modules left by a different set of backends.
if(ANDROID)
    set(runtime_files "")
    foreach(target IN ITEMS aiharness_jni ggml ggml-base ggml-cpu llama llama-common mtmd
            ggml-hexagon ggml-opencl ggml-vulkan ${cpu_variants})
        if(TARGET ${target})
            get_target_property(target_type ${target} TYPE)
            if(target_type MATCHES "^(SHARED|MODULE)_LIBRARY$")
                string(APPEND runtime_files "$<TARGET_FILE:${target}>\n")
            endif()
        endif()
    endforeach()
    file(GENERATE OUTPUT "${CMAKE_BINARY_DIR}/android-runtime-files.txt" CONTENT "${runtime_files}")
endif()