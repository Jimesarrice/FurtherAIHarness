# 从源码构建 BigMoeOnEdge 的 Android arm64 引擎，并打包进 :engine:bmoe。
#
# 与官方脚本的区别（BMOE_ANDROID_HOST_APP）：
#   - 核心库改名 libbmoe-*.so，避免与 :engine:local 的 libllama/libggml 同名；
#   - 后端扫描只加载本构建的 libggml-cpu-android_* 模块，不碰同目录下另一套 ggml。
# 引擎二进制仍以 libbmoe-server.so 命名，由 App 在 nativeLibraryDir 启动。
#
# 先初始化子模块：git -C references/BigMoeOnEdge submodule update --init --depth 1 third_party/llama.cpp
param(
    [string]$BuildDir = 'build/bmoe/android',
    [string]$Ndk = 'D:\Program Files\Android\Sdk\ndk\27.0.12077973',
    [int]$ApiLevel = 29
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$src = Join-Path $root 'references/BigMoeOnEdge'
$build = Join-Path $root $BuildDir
$cmake = 'D:\Program Files\Android\Sdk\cmake\3.22.1\bin\cmake.exe'
$ninja = 'D:\Program Files\Android\Sdk\cmake\3.22.1\bin\ninja.exe'
$dest = Join-Path $root 'engine/bmoe/src/main/jniLibs/arm64-v8a'

if (-not (Test-Path (Join-Path $src 'third_party/llama.cpp/CMakeLists.txt'))) {
    throw 'llama.cpp submodule missing: git -C references/BigMoeOnEdge submodule update --init --depth 1 third_party/llama.cpp'
}
if (-not (Test-Path $cmake)) { throw "cmake not found: $cmake" }
if (-not (Test-Path $ninja)) { throw "ninja not found: $ninja" }
if (-not (Test-Path (Join-Path $Ndk 'build/cmake/android.toolchain.cmake'))) { throw "NDK not found: $Ndk" }

function Invoke-Native {
    param([string]$What, [scriptblock]$Cmd)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $Cmd } finally { $ErrorActionPreference = $prev }
    if ($LASTEXITCODE -ne 0) { throw "$What failed (exit $LASTEXITCODE)" }
}

Invoke-Native 'cmake configure' {
    & $cmake -S $src -B $build -G Ninja `
        "-DCMAKE_MAKE_PROGRAM=$ninja" `
        "-DCMAKE_TOOLCHAIN_FILE=$(Join-Path $Ndk 'build/cmake/android.toolchain.cmake')" `
        -DANDROID_ABI=arm64-v8a `
        "-DANDROID_PLATFORM=android-$ApiLevel" `
        -DANDROID_STL=c++_shared `
        "-DCMAKE_CXX_STANDARD_LIBRARIES=-latomic -lm -lc++_shared" `
        "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384" `
        "-DCMAKE_MODULE_LINKER_FLAGS=-Wl,-z,max-page-size=16384" `
        "-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384" `
        -DCMAKE_BUILD_TYPE=Release `
        -DBMOE_BUILD_TESTS=OFF `
        -DBMOE_BUILD_CLI=OFF `
        -DBMOE_BUILD_SERVER=ON `
        -DBMOE_BUILD_DESKTOP=OFF `
        -DBMOE_BUILD_TOOLS=OFF `
        -DBMOE_BACKEND_MODULES=ON `
        -DBMOE_ANDROID_HOST_APP=ON `
        -DGGML_NATIVE=OFF `
        -DGGML_OPENCL=OFF `
        -DGGML_OPENMP=OFF `
        -DGGML_VULKAN=OFF `
        -DLLAMA_CURL=OFF
}
Invoke-Native 'cmake build' { & $cmake --build $build --target bmoe-server -j 8 }

$bin = Join-Path $build 'bin'
$server = Join-Path $bin 'bmoe-server'
if (-not (Test-Path $server)) { throw "bmoe-server missing under $bin" }

New-Item -ItemType Directory -Force $dest | Out-Null
Get-ChildItem $dest -Recurse -File -Filter '*.so' | Remove-Item -Force
Remove-Item -Recurse -Force (Join-Path $dest 'bmoe') -ErrorAction SilentlyContinue

Copy-Item $server (Join-Path $dest 'libbmoe-server.so') -Force
$core = Get-ChildItem $bin -Filter 'libbmoe-*.so'
if (-not $core) { throw 'no libbmoe-*.so under bin: private core naming did not apply' }
foreach ($lib in $core) { Copy-Item $lib.FullName (Join-Path $dest $lib.Name) -Force }
$cpu = Get-ChildItem $bin -Filter 'libggml-cpu-android_*.so'
if (-not $cpu) { throw 'no libggml-cpu-android_*.so under bin: CPU tier modules missing' }
foreach ($lib in $cpu) { Copy-Item $lib.FullName (Join-Path $dest $lib.Name) -Force }

# 引擎与模块依赖 c++_shared；应用其余原生库已用同一 NDK 打包一份，故不重复携带。
Copy-Item (Join-Path $src 'LICENSE') (Join-Path $root 'engine/bmoe/LICENSE-BigMoeOnEdge.txt') -Force

Write-Host "staged BMOE android engine -> $dest"
Get-ChildItem $dest -File | Select-Object Name, Length | Format-Table -AutoSize
