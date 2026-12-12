#!/usr/bin/env bash
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
source_dir="$(cd "${1:?Pass the pinned BigMoeOnEdge source directory}" && pwd)"
build_root="${MEOW_QWEN_BUILD_ROOT:-$repo/build/qwen4-ios}"
cmake="${CMAKE:-cmake}"
ninja="${NINJA:-ninja}"
bridge="$repo/iosApp/QwenRuntime"
name=MeowQwenRuntime
revision=ef5b6cb0b0c996991205787d96c6201bd6d2df7f
llama_revision=3b7be054f67ba6eb57d239c614363e55c6f9f0e2

if [[ "$(git -C "$source_dir" rev-parse HEAD)" != "$revision" ||
      "$(git -C "$source_dir/third_party/llama.cpp" rev-parse HEAD)" != "$llama_revision" ]]; then
    echo "Use BigMoeOnEdge $revision with its pinned llama.cpp submodule." >&2
    exit 1
fi
git -C "$source_dir" diff --exit-code HEAD -- CMakeLists.txt cmake core third_party/llama.cpp >/dev/null
git -C "$source_dir/third_party/llama.cpp" diff --exit-code HEAD >/dev/null

slices=()
for sdk in iphoneos iphonesimulator; do
    build="$build_root/$sdk"
    metal=OFF
    metal_args=()
    if [[ "$sdk" == iphoneos ]]; then
        metal=ON
        metal_args=("-DMEOW_QWEN_METAL=1" "$build/third_party/llama.cpp/ggml/src/ggml-metal/libggml-metal.a"
                    -framework Metal -framework MetalKit -framework Foundation)
    fi
    framework="$build_root/$sdk-slice/$name.framework"
    mkdir -p "$framework/Headers" "$framework/Modules"
    "$cmake" -S "$source_dir" -B "$build" -G Ninja \
        -DCMAKE_MAKE_PROGRAM="$ninja" -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT="$sdk" \
        -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0 \
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_SHARED_LIBS=OFF \
        -DBMOE_BACKEND_MODULES=OFF -DBMOE_BUILD_SERVER=OFF -DBMOE_BUILD_TESTS=OFF \
        -DBMOE_BUILD_TOOLS=OFF -DBMOE_BUILD_DESKTOP=OFF \
        -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_METAL="$metal" -DGGML_METAL_EMBED_LIBRARY="$metal" -DGGML_BLAS=ON \
        -DGGML_BLAS_VENDOR=Apple
    "$cmake" --build "$build" --target bmoe_core --parallel "${MEOW_QWEN_BUILD_JOBS:-4}"

    target=arm64-apple-ios17.0
    if [[ "$sdk" == iphonesimulator ]]; then target="$target-simulator"; fi
    llama="$build/third_party/llama.cpp"
    printf '%s\n' _meow_qwen_job_create _meow_qwen_job_cancel _meow_qwen_job_destroy \
        _meow_qwen_generate > "$build/exported-symbols"
    xcrun --sdk "$sdk" clang++ -target "$target" -isysroot "$(xcrun --sdk "$sdk" --show-sdk-path)" \
        -std=c++17 -O2 -dynamiclib -I"$source_dir/core/include" \
        -install_name "@rpath/$name.framework/$name" -Wl,-dead_strip \
        -Wl,-exported_symbols_list,"$build/exported-symbols" \
        "$bridge/MeowQwenRuntime.cpp" "$build/core/libbmoe_core.a" \
        "$llama/common/libllama-common.a" "$llama/common/libllama-common-base.a" \
        "$llama/vendor/cpp-httplib/libcpp-httplib.a" "$llama/tools/mtmd/libmtmd.a" \
        "$llama/src/libllama.a" "$llama/ggml/src/libggml.a" \
        "$llama/ggml/src/libggml-cpu.a" "$llama/ggml/src/ggml-blas/libggml-blas.a" \
        "$llama/ggml/src/libggml-base.a" "$llama/vendor/hash/libvendor-hash.a" \
        ${metal_args[@]+"${metal_args[@]}"} -framework Accelerate -o "$framework/$name"
    cp "$bridge/MeowQwenRuntime.h" "$framework/Headers/"
    cp "$source_dir/LICENSE" "$source_dir/THIRD_PARTY_LICENSES" "$framework/"
    cat > "$framework/Modules/module.modulemap" <<'EOF'
framework module MeowQwenRuntime {
    umbrella header "MeowQwenRuntime.h"
    export *
}
EOF
    cat > "$framework/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
<key>CFBundleExecutable</key><string>MeowQwenRuntime</string>
<key>CFBundleIdentifier</key><string>com.meowmba.qwen-runtime</string>
<key>CFBundleName</key><string>MeowQwenRuntime</string>
<key>CFBundlePackageType</key><string>FMWK</string>
<key>CFBundleShortVersionString</key><string>0.52.2</string>
<key>CFBundleVersion</key><string>1</string>
<key>MinimumOSVersion</key><string>17.0</string>
</dict></plist>
EOF
    slices+=(-framework "$framework")
done

mkdir -p "$repo/iosApp/Vendor"
staging="$(mktemp -d "$repo/iosApp/Vendor/.qwen4-XXXXXX")"
trap 'rm -rf "$staging"' EXIT
xcodebuild -create-xcframework "${slices[@]}" -output "$staging/$name.xcframework"
destination="$repo/iosApp/Vendor/$name.xcframework"
if [[ -d "$destination" ]]; then mv "$destination" "$staging/previous"; fi
if ! mv "$staging/$name.xcframework" "$destination"; then
    if [[ -d "$staging/previous" ]]; then mv "$staging/previous" "$destination"; fi
    exit 1
fi
