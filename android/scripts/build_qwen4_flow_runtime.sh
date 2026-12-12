#!/usr/bin/env bash
set -euo pipefail

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
test -n "$sdk" || { printf '%s\n' 'Set ANDROID_SDK_ROOT to your Android SDK.' >&2; exit 1; }
output="${1:?Usage: bash scripts/build_qwen4_flow_runtime.sh output-directory}"
mkdir -p "$output"
output="$(cd "$output" && pwd)"
script_dir="$(cd "$(dirname "$0")" && pwd)"
ndk="$sdk/ndk/27.1.12297006"
cmake="$sdk/cmake/3.22.1/bin/cmake"
scratch="$(mktemp -d "${TMPDIR:-/tmp}/meow-qwen4-runtime.XXXXXX")"
trap 'rm -rf "$scratch"' EXIT

fetch() {
    curl --fail --location --silent --show-error --retry 3 "$1" --output "$2"
    printf '%s  %s\n' "$3" "$2" | shasum -a 256 -c -
}

fetch https://codeload.github.com/Helldez/BigMoeOnEdge/tar.gz/refs/tags/v0.52.0 \
    "$scratch/bmoe.tar.gz" 96895e3d0f08bf5903ae8f992ee53afaed9f232ddce607ec239962f90e174201
fetch https://codeload.github.com/Helldez/llama.cpp/tar.gz/3b7be054f67ba6eb57d239c614363e55c6f9f0e2 \
    "$scratch/llama.tar.gz" 1e635bee19e87da5bf7b555404d3a7baaaa8e2fc7e2977c0d1bd28198a9ca2e4

source="$scratch/src"
mkdir -p "$source"
tar -xzf "$scratch/bmoe.tar.gz" --strip-components 1 -C "$source"
mkdir -p "$source/third_party/llama.cpp"
tar -xzf "$scratch/llama.tar.gz" --strip-components 1 -C "$source/third_party/llama.cpp"
patch -d "$source" -p1 < "$script_dir/qwen4_flow_runtime.patch"

build_runtime() {
    local name="$1"
    local arch="$2"
    local build="$scratch/$name"
    "$cmake" -S "$source" -B "$build" -G Ninja \
        -DCMAKE_MAKE_PROGRAM="$sdk/cmake/3.22.1/bin/ninja" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DANDROID_STL=c++_static \
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
        -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
        -DBMOE_BUILD_CLI=ON -DBMOE_BUILD_DESKTOP=OFF -DBMOE_BUILD_SERVER=OFF \
        -DBMOE_BUILD_TESTS=OFF -DBMOE_BUILD_TOOLS=OFF -DBMOE_BACKEND_MODULES=OFF \
        -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF "-DGGML_CPU_ARM_ARCH=$arch" \
        -DGGML_VULKAN=OFF -DGGML_OPENCL=OFF -DGGML_METAL=OFF
    "$cmake" --build "$build" --target bmoe-cli --parallel 4
    "$bin/llvm-strip" -o "$scratch/libbmoe-flow-$name.so" "$build/bin/bmoe-cli"
}

toolchains=("$ndk"/toolchains/llvm/prebuilt/*/bin)
bin="${toolchains[0]}"
build_runtime armv8 armv8-a
# Match the feature bits checked by the launcher.
build_runtime dotprod armv8-a+dotprod
build_runtime dotprod-i8mm armv8-a+dotprod+i8mm
"$bin/clang" --target=aarch64-linux-android31 -march=armv8-a -O2 -Wall -Wextra -Werror \
    -fPIE -pie -Wl,-z,max-page-size=16384 "$script_dir/qwen4_runtime_launcher.c" -o "$scratch/libbmoe-flow.so"
"$bin/llvm-strip" "$scratch/libbmoe-flow.so"

libs="$output/jniLibs/arm64-v8a"
licenses="$output/assets/licenses/qwen4-flow"
mkdir -p "$libs" "$licenses"
install -m 755 "$scratch"/libbmoe-flow*.so "$libs/"
cp "$source/LICENSE" "$source/THIRD_PARTY_LICENSES" "$licenses/"
printf '%s\n' 'BigMoeOnEdge v0.52.0 (4c289947519bab9cb7725cedd1355aae5aa1a2dc). Meowmba changes the session CLI to return one structured Flow draft only when a request sets flow_draft; other session requests stream plain text. A request that sets continue_answer resumes the last answer from its exact last character, reusing what the engine already read.' > "$licenses/NOTICE"
shasum -a 256 "$libs"/libbmoe-flow*.so
