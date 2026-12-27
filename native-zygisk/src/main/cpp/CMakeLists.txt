cmake_minimum_required(VERSION 3.22.1)
project(fbclean_zygisk LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

include(FetchContent)

# 1. Prebuilt static Dobby (libdobby.a) via AGP Prefab
find_package(dobby REQUIRED CONFIG)

# 2. LSPlant v6.4 (static library, standard C++20, patched for Android 13+ GC & reflection safety)
set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
FetchContent_Declare(
    lsplant
    GIT_REPOSITORY https://github.com/LSPosed/LSPlant.git
    GIT_TAG v6.4
    GIT_SUBMODULES "lsplant/src/main/jni/external/dex_builder"
)
FetchContent_Populate(lsplant)
set(LSPLANT_SRC_DIR "${lsplant_SOURCE_DIR}")
include("${CMAKE_CURRENT_SOURCE_DIR}/patch_lsplant.cmake")
add_subdirectory("${lsplant_SOURCE_DIR}/lsplant/src/main/jni" "${lsplant_BINARY_DIR}")

# 3. DexKit 2.3.1 C++ core (dexkit_static, isolated via ld -r + --localize-hidden to avoid
#    ODR collision between DexKit's third_party/slicer and LSPlant's DexBuilder slicer)
set(EXECUTABLE_TEST OFF CACHE BOOL "" FORCE)
FetchContent_Declare(
    dexkit
    GIT_REPOSITORY https://github.com/LuckyPray/DexKit.git
    GIT_TAG 2.3.1
    GIT_SHALLOW TRUE
    SOURCE_SUBDIR Core
)
FetchContent_MakeAvailable(dexkit)

target_compile_options(dexkit_static PRIVATE
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)

add_library(dexkit_jni_lib STATIC
    src/dexkit_jni.cpp
)
target_include_directories(dexkit_jni_lib PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)
target_link_libraries(dexkit_jni_lib PRIVATE dexkit_static)
target_compile_options(dexkit_jni_lib PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)

set(DEXKIT_MERGED_OBJ "${CMAKE_CURRENT_BINARY_DIR}/dexkit_merged.o")
set(DEXKIT_ISOLATED_OBJ "${CMAKE_CURRENT_BINARY_DIR}/dexkit_isolated.o")

add_custom_command(
    OUTPUT "${DEXKIT_ISOLATED_OBJ}"
    COMMAND "${CMAKE_CXX_COMPILER}"
        --target=${CMAKE_CXX_COMPILER_TARGET}
        --sysroot=${CMAKE_SYSROOT}
        -fuse-ld=lld
        -r -nostdlib
        -Wl,--whole-archive
            "$<TARGET_FILE:dexkit_jni_lib>"
            "$<TARGET_FILE:dexkit_static>"
        -Wl,--no-whole-archive
        -o "${DEXKIT_MERGED_OBJ}"
    COMMAND "${CMAKE_OBJCOPY}" --localize-hidden
        "${DEXKIT_MERGED_OBJ}"
        "${DEXKIT_ISOLATED_OBJ}"
    DEPENDS dexkit_jni_lib dexkit_static
    COMMENT "Isolating DexKit + slicer symbols into dexkit_isolated.o"
    VERBATIM
)
add_custom_target(dexkit_isolated_target DEPENDS "${DEXKIT_ISOLATED_OBJ}")

# 4. xz-embedded (tiny public-domain XZ decoder for .gnu_debugdata in libart.so)
FetchContent_Declare(
    xz_embedded
    GIT_REPOSITORY https://github.com/tukaani-project/xz-embedded.git
    GIT_TAG 52f2742ffcc8e19ad8fed94c03b8b16337b28bd0
)
FetchContent_Populate(xz_embedded)

add_library(xz_embedded STATIC
    ${xz_embedded_SOURCE_DIR}/linux/lib/xz/xz_crc32.c
    ${xz_embedded_SOURCE_DIR}/linux/lib/xz/xz_crc64.c
    ${xz_embedded_SOURCE_DIR}/linux/lib/xz/xz_sha256.c
    ${xz_embedded_SOURCE_DIR}/linux/lib/xz/xz_dec_stream.c
    ${xz_embedded_SOURCE_DIR}/linux/lib/xz/xz_dec_lzma2.c
    ${xz_embedded_SOURCE_DIR}/linux/lib/xz/xz_dec_bcj.c
)
target_include_directories(xz_embedded PUBLIC
    ${xz_embedded_SOURCE_DIR}/linux/include/linux
    ${xz_embedded_SOURCE_DIR}/userspace
)
target_compile_definitions(xz_embedded PUBLIC
    XZ_DEC_ARM64
    XZ_USE_CRC64
    XZ_USE_SHA256
    XZ_DEC_ANY_CHECK
    XZ_DEC_CONCATENATED
)
set_target_properties(xz_embedded PROPERTIES POSITION_INDEPENDENT_CODE ON)

# 5. Single self-contained Zygisk module shared library
add_library(fbclean_zygisk SHARED
    src/companion.cpp
    src/elf_img.cpp
    src/art_hook_jni.cpp
    src/zygisk_entry.cpp
    "${DEXKIT_ISOLATED_OBJ}"
)
add_dependencies(fbclean_zygisk dexkit_isolated_target)
set_source_files_properties("${DEXKIT_ISOLATED_OBJ}" PROPERTIES EXTERNAL_OBJECT TRUE GENERATED TRUE)

target_include_directories(fbclean_zygisk PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(fbclean_zygisk PRIVATE
    -O2
    -D_FORTIFY_SOURCE=2
    -fstack-protector-strong
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(fbclean_zygisk PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,relro
    -Wl,-z,now
    -Wl,-z,noexecstack
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map
)

target_link_libraries(fbclean_zygisk PRIVATE
    dobby::dobby
    lsplant_static
    xz_embedded
    z
    log
)
