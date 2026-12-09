# Copyright 2016 Google Inc.
# Use of the adapted Skia recipes is governed by LICENSES/Skia-BSD.txt.
# All codec libraries are built from verified module-local sources, never find_library().
# Supported recipe ports: desktop Darwin/Linux/Windows ARM64 and x86_64.
# Windows (win32-x86-64, the publication plan): the same hand-listed C sources
# compile under MSVC — the x64 target has SSSE3/SSE4.1/SSE4.2/PCLMUL intrinsics
# unconditionally, so the GNU-only per-file arch flags below are guarded off and
# no vendored source or define changes (TURBO_FOR_WINDOWS and X86_NOT_WINDOWS
# are the recipes' own Windows-awareness). Toolchain-layer adaptation only.
if(NOT CMAKE_SYSTEM_NAME MATCHES "^(Darwin|Linux|Windows)$")
    message(FATAL_ERROR "Codec recipes currently support desktop Darwin/Linux/Windows only")
endif()
# Cross-aware target arch (the publication matrix's darwin-x86-64 cross-builds
# from an arm64 runner): CMAKE_OSX_ARCHITECTURES names the TARGET when set, so
# it wins over the host processor.
set(CODEC_TARGET_ARCH "${CMAKE_SYSTEM_PROCESSOR}")
if(CMAKE_OSX_ARCHITECTURES MATCHES "x86_64")
    set(CODEC_TARGET_ARCH "x86_64")
elseif(CMAKE_OSX_ARCHITECTURES MATCHES "arm64")
    set(CODEC_TARGET_ARCH "arm64")
endif()
if(CODEC_TARGET_ARCH MATCHES "^(arm64|aarch64)$")
    set(CODEC_ARM64 TRUE)
elseif(CODEC_TARGET_ARCH MATCHES "^(x86_64|AMD64)$")
    set(CODEC_X64 TRUE)
else()
    message(FATAL_ERROR "No verified codec SIMD recipe for ${CODEC_TARGET_ARCH}")
endif()

function(codec_library target dependency)
    set(sources "")
    foreach(source IN LISTS ARGN)
        list(APPEND sources "${CODEC_DEPS}/${dependency}/${source}")
    endforeach()
    add_library(${target} STATIC ${sources})
    target_include_directories(${target} PUBLIC "${CODEC_DEPS}/${dependency}")
    add_dependencies(${target} verify_codec_dependencies)
endfunction()

set(zlib_sources ${ZLIB_SOURCES} ${ZLIB_CHUNK_SOURCES} ${ZLIB_ADLER_SOURCES})
set(zlib_defines ZLIB_IMPLEMENTATION INFLATE_CHUNK_READ_64LE)
if(CODEC_ARM64)
    list(APPEND zlib_sources ${ZLIB_CRC_ARM_SOURCES})
    list(APPEND zlib_defines ADLER32_SIMD_NEON CRC32_ARMV8_CRC32
        INFLATE_CHUNK_SIMD_NEON DEFLATE_SLIDE_HASH_NEON)
    if(APPLE)
        list(APPEND zlib_defines ARMV8_OS_MACOS)
    else()
        list(APPEND zlib_defines ARMV8_OS_LINUX)
    endif()
    if(NOT CMAKE_C_COMPILER_ID MATCHES "Clang")
        set_source_files_properties("${CODEC_DEPS}/zlib/crc32_simd.c" PROPERTIES COMPILE_OPTIONS "-march=armv8-a+aes+crc")
    endif()
else()
    list(APPEND zlib_sources ${ZLIB_CRC_X86_SOURCES})
    # The vendored BUILD.gn names the x64 windows/non-windows cases mutually
    # exclusively (cpu_features.c branches on them): X86_WINDOWS under MSVC,
    # X86_NOT_WINDOWS otherwise.
    if(MSVC)
        list(APPEND zlib_defines ADLER32_SIMD_SSSE3 X86_WINDOWS INFLATE_CHUNK_SIMD_SSE2
            CRC32_SIMD_SSE42_PCLMUL DEFLATE_SLIDE_HASH_SSE2)
    else()
        list(APPEND zlib_defines ADLER32_SIMD_SSSE3 X86_NOT_WINDOWS INFLATE_CHUNK_SIMD_SSE2
            CRC32_SIMD_SSE42_PCLMUL DEFLATE_SLIDE_HASH_SSE2)
    endif()
    # GNU/Clang need the arch flags for these intrinsics; x64 MSVC has them
    # unconditionally (the defines above are compiler-neutral).
    if(NOT MSVC)
        set_source_files_properties("${CODEC_DEPS}/zlib/adler32_simd.c" PROPERTIES COMPILE_OPTIONS "-mssse3")
        set_source_files_properties("${CODEC_DEPS}/zlib/crc32_simd.c" "${CODEC_DEPS}/zlib/crc_folding.c"
            PROPERTIES COMPILE_OPTIONS "-msse4.2;-mpclmul")
    endif()
endif()
codec_library(codec_zlib zlib ${zlib_sources})
target_compile_definitions(codec_zlib PRIVATE ${zlib_defines})
if(CODEC_ARM64)
    # Original GN uses separate source sets for SIMD. Preserve their per-unit
    # defines rather than applying the union of every SIMD feature everywhere.
    set_property(TARGET codec_zlib PROPERTY COMPILE_DEFINITIONS ZLIB_IMPLEMENTATION)
    foreach(source IN LISTS ZLIB_SOURCES)
        set_source_files_properties("${CODEC_DEPS}/zlib/${source}" PROPERTIES COMPILE_DEFINITIONS "${zlib_defines}")
    endforeach()
    set_source_files_properties("${CODEC_DEPS}/zlib/adler32_simd.c" PROPERTIES COMPILE_DEFINITIONS ADLER32_SIMD_NEON)
    foreach(source IN LISTS ZLIB_CHUNK_SOURCES)
        set_source_files_properties("${CODEC_DEPS}/zlib/${source}" PROPERTIES COMPILE_DEFINITIONS "INFLATE_CHUNK_SIMD_NEON;INFLATE_CHUNK_READ_64LE")
    endforeach()
    set_source_files_properties("${CODEC_DEPS}/zlib/crc32_simd.c" PROPERTIES COMPILE_DEFINITIONS "CRC32_ARMV8_CRC32;$<IF:$<BOOL:${APPLE}>,ARMV8_OS_MACOS,ARMV8_OS_LINUX>")
endif()
target_include_directories(codec_zlib PRIVATE "${CODEC_DEPS}/zlib/contrib/optimizations")
if(CMAKE_C_COMPILER_ID MATCHES "Clang")
    target_compile_options(codec_zlib PRIVATE -Wno-incompatible-pointer-types -Wunused-variable)
endif()

set(png_sources ${PNG_SOURCES})
if(CODEC_ARM64)
    list(APPEND png_sources ${PNG_ARM_SOURCES})
else()
    list(APPEND png_sources ${PNG_X86_SOURCES})
endif()
codec_library(codec_png libpng ${png_sources})
target_include_directories(codec_png BEFORE PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}/config")
# The encoder's mid-init deflate release (kodec_png_zstream_release.c):
# compiled into the libpng target because pngpriv.h — png_struct's zstream
# and the ZSTREAM_INITIALIZED flag the destroy's deflateEnd is gated on — is
# readable only inside the libpng build. kodec_encoder.cpp declares and calls
# it at the landing pad (free_encoder_libs).
target_sources(codec_png PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/src/kodec_png_zstream_release.c")
# These feature-presence macros are also defined empty by the locked headers.
# Spell them empty here to preserve the feature without redefinition warnings.
target_compile_definitions(codec_png PRIVATE PNG_SET_OPTION_SUPPORTED=)
if(CODEC_X64)
    target_compile_definitions(codec_png PRIVATE PNG_INTEL_SSE)
endif()
target_link_libraries(codec_png PUBLIC codec_zlib)

codec_library(codec_jpeg16 libjpeg-turbo ${JPEG16_SOURCES})
codec_library(codec_jpeg12 libjpeg-turbo ${JPEG12_SOURCES})
foreach(precision IN ITEMS 12 16)
    target_include_directories(codec_jpeg${precision} PUBLIC "${CODEC_DEPS}/libjpeg-turbo/src")
    target_compile_definitions(codec_jpeg${precision} PRIVATE NO_GETENV NO_PUTENV BITS_IN_JSAMPLE=${precision})
endforeach()
set(jpeg_sources ${JPEG8_SOURCES})
if(CODEC_ARM64)
    list(APPEND jpeg_sources ${JPEG_ARM_SOURCES} ${JPEG_ARM64_SOURCES})
endif()
codec_library(codec_jpeg libjpeg-turbo ${jpeg_sources})
target_include_directories(codec_jpeg PUBLIC "${CODEC_DEPS}/libjpeg-turbo/src")
target_compile_definitions(codec_jpeg PRIVATE TURBO_FOR_WINDOWS C_ARITH_CODING_SUPPORTED=1
    D_ARITH_CODING_SUPPORTED=1)
# The recipe's own define (BUILD.gn sets it on arm64 AND x64 to avoid the 64K
# jpeg_nbits table) — kept on every toolchain that can spell the CLZ branch.
# Only x64 MSVC cannot (its spelling is the ARM64-only _CountLeadingZeros).
if(NOT MSVC OR CODEC_ARM64)
    target_compile_definitions(codec_jpeg PRIVATE USE_CLZ_INTRINSIC=)
endif()
if(CODEC_ARM64)
    target_compile_definitions(codec_jpeg PRIVATE NEON_INTRINSICS WITH_SIMD)
    target_include_directories(codec_jpeg PRIVATE "${CODEC_DEPS}/libjpeg-turbo/simd/arm")
endif()
# Skia's x64 recipe does not enable JPEG SIMD (no NASM dependency).
target_link_libraries(codec_jpeg PUBLIC codec_jpeg12 codec_jpeg16)

codec_library(codec_webp_sse41 libwebp ${WEBP_SSE41_SOURCES})
codec_library(codec_webp libwebp ${WEBP_SOURCES})
foreach(target IN ITEMS codec_webp codec_webp_sse41)
    target_include_directories(${target} PUBLIC "${CODEC_DEPS}/libwebp/src")
    target_compile_definitions(${target} PRIVATE WEBP_SWAP_16BIT_CSP)
endforeach()
if(CODEC_X64)
    if(NOT MSVC)
        target_compile_options(codec_webp_sse41 PRIVATE -msse4.1)
    endif()
endif()
target_link_libraries(codec_webp PUBLIC codec_webp_sse41)
# littleCMS2 (lcms2): a TEST-ONLY oracle for the owned ICC compiler (the
# icc_lcms_test gate). Never linked into kodec or kodec_fault, never part of
# the export allowlist, the publication gates or the runtime POM attribution
# — this static library has exactly one consumer, the test binary below.
# Sources hand-listed in SourceManifest.cmake (no globbing), pinned in
# dependencies.lock.json like every other vendored dependency. lcms2's own
# CMake/config headers are unused: the plain sources compile against its
# include/ as-is on every supported toolchain.
codec_library(codec_lcms lcms2 ${LCMS_SOURCES})
target_include_directories(codec_lcms PUBLIC "${CODEC_DEPS}/lcms2/include")
if(NOT APPLE AND NOT WIN32)
    # lcms2 pulls the C math runtime on Linux (the parametric curves use pow).
    target_link_libraries(codec_lcms PUBLIC m)
endif()
# Match the actually observed original codec release commands. These flags are
# module-local; production never loads an oracle manifest or links Skia.
if(CMAKE_C_COMPILER_ID MATCHES "Clang|GNU")
    foreach(target IN ITEMS codec_zlib codec_png codec_jpeg16 codec_jpeg12 codec_jpeg codec_webp codec_webp_sse41)
        target_compile_options(${target} PRIVATE -O3 -g -gdwarf-4 -ffp-contract=off -fstrict-aliasing)
    endforeach()
endif()
if(NOT APPLE AND NOT WIN32)
    # libwebp/libpng use the C math runtime on Linux, no system codec libraries.
    target_link_libraries(codec_webp PUBLIC m)
    target_link_libraries(codec_png PUBLIC m)
endif()
