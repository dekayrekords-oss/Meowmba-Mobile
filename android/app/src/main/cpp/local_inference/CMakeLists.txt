cmake_minimum_required(VERSION 3.22)
project(meow_local_inference LANGUAGES C CXX)

# This graph is intentionally separate from stable-diffusion.cpp: both pinned
# runtimes own differently versioned GGML targets and cannot share a CMake graph.
# The output is built from these production sources, never an inherited QA .so.
if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "The local inference backend requires Android arm64-v8a")
endif()
set(MEOW_LLAMA_SOURCE_DIR "" CACHE PATH "Exact verified b11960 upstream source")
set(MEOW_LLAMA_PIN "8642541b255bfb5dc39cd351a178be09013a55d6")
file(READ "${CMAKE_CURRENT_SOURCE_DIR}/upstream-files.json" source_manifest)
string(JSON source_count LENGTH "${source_manifest}")
math(EXPR last_source "${source_count} - 1")
set(expected_files)
foreach(index RANGE 0 ${last_source})
    string(JSON relative MEMBER "${source_manifest}" ${index})
    string(JSON expected_hash GET "${source_manifest}" "${relative}")
    set(path "${MEOW_LLAMA_SOURCE_DIR}/${relative}")
    if(NOT EXISTS "${path}" OR IS_SYMLINK "${path}")
        message(FATAL_ERROR "Pinned upstream source missing or linked: ${relative}")
    endif()
    file(SHA256 "${path}" actual_hash)
    if(NOT actual_hash STREQUAL expected_hash)
        message(FATAL_ERROR "Pinned upstream source changed: ${relative}")
    endif()
    list(APPEND expected_files "${relative}")
endforeach()
file(GLOB_RECURSE actual_files LIST_DIRECTORIES FALSE RELATIVE "${MEOW_LLAMA_SOURCE_DIR}" "${MEOW_LLAMA_SOURCE_DIR}/*")
list(SORT actual_files)
list(SORT expected_files)
if(NOT actual_files STREQUAL expected_files)
    message(FATAL_ERROR "Pinned upstream source contains unregistered files")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)
set(FETCHCONTENT_FULLY_DISCONNECTED ON CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_USE_SYSTEM_GGML OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_IS_DEV OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU ON CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
# ARMv8-A is the Android arm64 baseline. Never compile optional FP16 arithmetic,
# dot-product, I8MM, SVE or SME into an unconditional production CPU code path.
set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
foreach(feature GGML_CPU_KLEIDIAI GGML_CPU_ALL_VARIANTS GGML_CPU_REPACK GGML_OPENMP
        GGML_OPENMP_FETCH GGML_LLAMAFILE GGML_METAL GGML_ACCELERATE GGML_BLAS
        GGML_CUDA GGML_VULKAN GGML_OPENCL GGML_HEXAGON GGML_RPC GGML_CCACHE
        GGML_CPU_HBM GGML_MUSA GGML_HIP GGML_WEBGPU GGML_ZDNN GGML_VIRTGPU
        GGML_VIRTGPU_BACKEND GGML_SYCL GGML_OPENVINO GGML_ET GGML_ET_SYSEMU
        GGML_ZENDNN GGML_BUILD_TESTS GGML_BUILD_EXAMPLES)
    set(${feature} OFF CACHE BOOL "" FORCE)
endforeach()
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
foreach(feature LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES
        LLAMA_BUILD_APP LLAMA_BUILD_SERVER LLAMA_BUILD_UI LLAMA_USE_PREBUILT_UI
        LLAMA_CONNECT LLAMA_SUBPROCESS LLAMA_OPENSSL LLAMA_LLGUIDANCE
        LLAMA_BUILD_BORINGSSL LLAMA_BUILD_LIBRESSL)
    set(${feature} OFF CACHE BOOL "" FORCE)
endforeach()
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMIT "${MEOW_LLAMA_PIN}" CACHE STRING "" FORCE)
set(LLAMA_BUILD_NUMBER "11960" CACHE STRING "" FORCE)
# Archive source has no .git. Prevent GGML's optional git probe from walking
# into the surrounding Android repository and mislabelling its runtime commit.
set(GIT_EXE "" CACHE FILEPATH "Archive build uses its verified commit" FORCE)
set(GGML_BUILD_COMMIT "${MEOW_LLAMA_PIN}")
add_subdirectory("${MEOW_LLAMA_SOURCE_DIR}" "${CMAKE_BINARY_DIR}/llama" EXCLUDE_FROM_ALL)

add_library(meow_lfm3_jni SHARED lfm3_jni.cpp)
target_include_directories(meow_lfm3_jni PRIVATE
    "${MEOW_LLAMA_SOURCE_DIR}/include" "${MEOW_LLAMA_SOURCE_DIR}/common"
    "${MEOW_LLAMA_SOURCE_DIR}/tools/mtmd")
target_compile_definitions(meow_lfm3_jni PRIVATE
    MEOW_LFM3_RUNTIME_COMMIT="${MEOW_LLAMA_PIN}"
    MEOW_LFM3_CPU_ARCH="armv8-a"
    MEOW_LFM3_REQUIRE_ARM_DOTPROD_I8MM=0)
target_compile_options(meow_lfm3_jni PRIVATE -march=armv8-a -Wall -Wextra -Werror=return-type)
# Hide every embedded GGML symbol, including archive symbols, so the SD and
# chat libraries cannot bind to each other's incompatible runtime internals.
target_link_options(meow_lfm3_jni PRIVATE
    "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL" "-Wl,--no-undefined"
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
set_property(TARGET meow_lfm3_jni APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
target_link_libraries(meow_lfm3_jni PRIVATE mtmd llama-common llama log android)
