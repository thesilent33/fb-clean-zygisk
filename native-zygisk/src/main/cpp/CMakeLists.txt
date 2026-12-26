cmake_minimum_required(VERSION 3.22.1)
project(fbclean_zygisk LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

include(FetchContent)

# 1. Prebuilt static Dobby (libdobby.a) via AGP Prefab
find_package(dobby REQUIRED CONFIG)

# 2. LSPlant v6.4 (static library, standard C++20, no external .so)
set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
FetchContent_Declare(
    lsplant
    GIT_REPOSITORY https://github.com/LSPosed/LSPlant.git
    GIT_TAG v6.4
    GIT_SUBMODULES "lsplant/src/main/jni/external/dex_builder"
    SOURCE_SUBDIR lsplant/src/main/jni
)
FetchContent_MakeAvailable(lsplant)

# 3. DexKit 2.3.1 C++ core (dexkit_static, no Kotlin/Java runtime bloat)
set(EXECUTABLE_TEST OFF CACHE BOOL "" FORCE)
FetchContent_Declare(
    dexkit
    GIT_REPOSITORY https://github.com/LuckyPray/DexKit.git
    GIT_TAG 2.3.1
    GIT_SHALLOW TRUE
    SOURCE_SUBDIR Core
)
FetchContent_MakeAvailable(dexkit)

# 4. xz-embedded (tiny public-domain XZ decoder for .gnu_debugdata in libart.so)
FetchContent_Declare(
    xz_embedded
    GIT_REPOSITORY https://github.com/tukaani-project/xz-embedded.git
    GIT_TAG master
    GIT_SHALLOW TRUE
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
target_compile_definitions(xz_embedded PRIVATE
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
    src/dexkit_jni.cpp
    src/zygisk_entry.cpp
)

target_include_directories(fbclean_zygisk PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(fbclean_zygisk PRIVATE
    -O2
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
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map
)

target_link_libraries(fbclean_zygisk PRIVATE
    dobby::dobby
    lsplant_static
    dexkit_static
    xz_embedded
    z
    log
)
