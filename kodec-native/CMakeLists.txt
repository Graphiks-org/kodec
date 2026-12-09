cmake_minimum_required(VERSION 3.24)
if(CMAKE_HOST_SYSTEM_NAME STREQUAL "Darwin")
    if(NOT CMAKE_OSX_DEPLOYMENT_TARGET)
        set(CMAKE_OSX_DEPLOYMENT_TARGET "11.0" CACHE STRING "Match original Skia desktop deployment" FORCE)
    endif()
    if(NOT CMAKE_OSX_SYSROOT)
        execute_process(COMMAND xcrun --show-sdk-path OUTPUT_VARIABLE codec_sdk OUTPUT_STRIP_TRAILING_WHITESPACE COMMAND_ERROR_IS_FATAL ANY)
        set(CMAKE_OSX_SYSROOT "${codec_sdk}" CACHE PATH "Explicit desktop SDK" FORCE)
    endif()
endif()
project(kodec LANGUAGES C CXX)

find_package(Python3 3.12 REQUIRED COMPONENTS Interpreter)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

option(KODEC_SANITIZERS "Enable AddressSanitizer and UndefinedBehaviorSanitizer" OFF)
if(KODEC_SANITIZERS)
    if(NOT CMAKE_CXX_COMPILER_ID MATCHES "Clang|GNU")
        message(FATAL_ERROR "Codec sanitizers require Clang or GCC")
    endif()
    add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer)
    add_link_options(-fsanitize=address,undefined)
endif()

set(KODEC_MODULE "${CMAKE_CURRENT_SOURCE_DIR}")
set(CODEC_DEPS "${KODEC_MODULE}/build/deps")
set(KODEC_TEST_DATA "${KODEC_MODULE}/../test-data")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    "${KODEC_MODULE}/dependencies.lock.json"
    "${CMAKE_CURRENT_SOURCE_DIR}/include/kodec.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/include/codec_backend.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/codec_backend.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/png_backend.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/png_stream.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/png_stream.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/jpeg_backend.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/webp_backend.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/ring_buffer.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/ring_buffer.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/jpeg_stream.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/jpeg_stream.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/kodec_api.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/config/pnglibconf.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols.txt"
    "${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols.map"
    "${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols_fault.txt"
    "${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols_fault.map"
    "${CMAKE_CURRENT_SOURCE_DIR}/include/kodec_fault_hooks.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/tests/fault_core.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/tests/fault_core.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/tests/icc_lcms_test.cpp")
execute_process(COMMAND "${Python3_EXECUTABLE}" "${KODEC_MODULE}/tools/prepare_native.py"
    RESULT_VARIABLE verification)
if(NOT verification EQUAL 0)
    message(FATAL_ERROR "Locked dependencies/configurations are missing or modified; run prepareNative explicitly")
endif()
# Verify even when invoking cmake --build directly on an existing build tree.
add_custom_target(verify_codec_dependencies
    COMMAND "${Python3_EXECUTABLE}" "${KODEC_MODULE}/tools/prepare_native.py"
    VERBATIM)

include(cmake/SourceManifest.cmake)
include(cmake/Dependencies.cmake)

add_library(kodec_backend STATIC src/codec_backend.cpp src/png_backend.cpp src/jpeg_backend.cpp src/webp_backend.cpp)
target_include_directories(kodec_backend PUBLIC include)
target_link_libraries(kodec_backend PUBLIC codec_png codec_jpeg codec_webp)
add_dependencies(kodec_backend verify_codec_dependencies)

# The session sources, shared verbatim by the shared library and the
# fault-matrix test (whose overrides must bind the library's own
# allocations — see fault_injection_test below). One list, no drift.
set(KODEC_SESSION_SOURCES
    src/kodec_api.cpp
    src/kodec_encoder.cpp
    src/ring_buffer.cpp
    src/jpeg_stream.cpp
    src/png_stream.cpp)
add_library(kodec SHARED ${KODEC_SESSION_SOURCES})
target_include_directories(kodec PUBLIC include PRIVATE "${CODEC_DEPS}/zlib" "${CODEC_DEPS}/libpng" "${KODEC_MODULE}/config")
target_link_libraries(kodec PRIVATE kodec_backend)
# Export allowlist: only the seventeen kodec entry points leave the binary. Upstream
# libpng/libjpeg/libwebp/zlib symbols stay hidden so they cannot interpose
# when the library is loaded next to Skia's own codec builds (binding use).
# Windows (the publication plan's win32-x86-64): kodec.h's KODEC_API expands to
# __declspec(dllexport) under _WIN32, so the annotated entry points are exactly
# what the DLL exports — the same allowlist contract with no .def file (the
# Mach-O export list and the ELF version script have no Windows role); the
# vendored libraries carry no dllexport annotations and stay internal.
set(KODEC_EXPORTS "${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols.txt")
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_link_options(kodec PRIVATE "-Wl,-exported_symbols_list,${KODEC_EXPORTS}")
elseif(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    configure_file("${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols.map"
        "${CMAKE_CURRENT_BINARY_DIR}/exported_symbols.map" COPYONLY)
    target_link_options(kodec PRIVATE "-Wl,--version-script,${CMAKE_CURRENT_BINARY_DIR}/exported_symbols.map")
elseif(CMAKE_SYSTEM_NAME STREQUAL "Windows")
    # kodec.h's KODEC_API dllexport is the mechanism; nothing to link here.
endif()

enable_testing()
add_executable(kodec_api_test tests/kodec_api_test.cpp)
target_link_libraries(kodec_api_test PRIVATE kodec)
add_test(NAME kodec_api COMMAND kodec_api_test "${KODEC_TEST_DATA}")
add_executable(malformed_input_test tests/malformed_input_test.cpp)
target_link_libraries(malformed_input_test PRIVATE kodec_backend)
add_test(NAME malformed_input COMMAND malformed_input_test "${KODEC_TEST_DATA}/images")
add_executable(kodec_encoder_test tests/kodec_encoder_test.cpp)
target_link_libraries(kodec_encoder_test PRIVATE kodec)
add_test(NAME kodec_encoder COMMAND kodec_encoder_test "${KODEC_TEST_DATA}")
set_tests_properties(kodec_api malformed_input kodec_encoder PROPERTIES TIMEOUT 120)

add_executable(corpus_decode_test tests/corpus_decode_test.cpp)
target_link_libraries(corpus_decode_test PRIVATE kodec)
add_test(NAME corpus_extract COMMAND "${Python3_EXECUTABLE}" "${KODEC_MODULE}/tools/extract_corpus.py"
    --test-data "${KODEC_TEST_DATA}" --out "${CMAKE_BINARY_DIR}/corpus")
add_test(NAME corpus_decode COMMAND corpus_decode_test "${CMAKE_BINARY_DIR}/corpus" "${KODEC_TEST_DATA}")
set_tests_properties(corpus_extract PROPERTIES FIXTURES_SETUP CORPUS)
set_tests_properties(corpus_decode PROPERTIES FIXTURES_REQUIRED CORPUS TIMEOUT 600)

# Fault matrix (task 5): allocation-failure injection over the kdc_* session
# API. The probes bind the process-wide new/malloc overrides to the library's
# own allocations, so the session sources compile into this test binary: a
# macOS shared library resolves its symbols two-level and would never see an
# executable-side override, leaving libkodec.dylib's allocations uncountable.
# kodec_backend stays static; the entry points are the harness's own sources.
# The fault plumbing itself is the shared core (tests/fault_core.{h,cpp}),
# which the libkodec_fault variant below compiles too — one implementation.
add_executable(fault_injection_test tests/fault_injection_test.cpp tests/fault_core.cpp ${KODEC_SESSION_SOURCES})
target_include_directories(fault_injection_test PRIVATE tests)
# KODEC_FAULT_SITES: the encoder session's allocation calls rename onto the
# fault core's per-site allocators (tests/fault_core.h) in the fault builds,
# so the encoder sweep targets each site by name — never in the shipping
# libkodec, whose bytes and exports stay the plain-allocator ones.
target_compile_definitions(fault_injection_test PRIVATE KODEC_FAULT_SITES=1)
target_link_libraries(fault_injection_test PRIVATE kodec_backend)
add_test(NAME fault_injection COMMAND fault_injection_test "${KODEC_TEST_DATA}")
set_tests_properties(fault_injection PROPERTIES TIMEOUT 300)

# ICC compiler gate (task K4): the golden profiles the JVM suite writes and
# pins (test-data/icc-golden/, inventory-pinned) must open as valid profiles
# in littleCMS2, carry the nine tags, and transform the primaries to the
# independently computed PCS values at ±0.001. TEST-ONLY oracle: lcms2 is
# linked into this binary alone — never into kodec/kodec_fault, never into
# the publication artifacts.
add_executable(icc_lcms_test tests/icc_lcms_test.cpp)
target_link_libraries(icc_lcms_test PRIVATE codec_lcms)
add_test(NAME icc_lcms COMMAND icc_lcms_test "${KODEC_TEST_DATA}")
set_tests_properties(icc_lcms PROPERTIES TIMEOUT 120)

# Leak detection rides the sanitizer variant (replaces the vacuous CI `leaks`
# check, publication F1): where the sanitizer runtime supports LeakSanitizer,
# every test binary runs with it explicitly on, so a green sanitizer run is a
# leak audit too — the corpus replay and the fault-matrix probes included.
# Supported on Linux (clang and GCC). Apple clang's ASan runtime REFUSES leak
# detection on macOS outright — "AddressSanitizer: detect_leaks is not
# supported on this platform" (measured on Apple clang 21.0.0, arm64 and
# x86_64) — so the darwin sanitizer variant stays memory-error/UB-only and
# the real leak audit is the native matrix's linux-x86-64-lsan job. The
# option rides ctest's per-test environment, not the shell: a binary run by
# hand keeps the runtime's own default behaviour. exitcode=23 lifts every
# fatal sanitizer report off the runtime's default exit (1 on GCC 13.3 /
# ubuntu-24.04 — a reported leak already exits non-zero without the option)
# into one distinct code: triage and gating key on "23 = a sanitizer report
# fired", and which class fired is read from the report header, never the
# exit code. GCC's ASan also defaults detect_leaks on for Linux; the
# explicit flag declares the gate rather than inheriting a default.
if(KODEC_SANITIZERS AND CMAKE_SYSTEM_NAME STREQUAL "Linux")
    set_property(TEST kodec_api malformed_input kodec_encoder corpus_decode fault_injection icc_lcms
        PROPERTY ENVIRONMENT "ASAN_OPTIONS=detect_leaks=1:exitcode=23")
endif()

# Fault-hook variant (JVM fault matrix): the same session sources with the
# same shared fault core, as a second shared library whose kdc_fault_* C-ABI
# hooks (include/kodec_fault_hooks.h) drive the exhausted-from-k injection
# from Kotlin. TEST-ONLY: this target never ships. KODEC_FAULT_DYLIB forces
# the plain-malloc tier — under two-level symbol resolution a dylib-side
# malloc override would neither see nor safely interpose the engines' C
# allocators, so the engines' internal allocations stay uncountable here
# exactly like in the sanitizer build; kodec's own allocations ARE covered —
# the operator-new tier through the core's overrides and, under
# KODEC_FAULT_SITES below, the encoder session's own allocation calls
# through the per-site allocators. kodec.h stays
# frozen: the hooks live in their own header and their own export allowlist
# (the pinned config/exported_symbols.* of the main library are untouched).
add_library(kodec_fault SHARED ${KODEC_SESSION_SOURCES} tests/fault_core.cpp)
target_include_directories(kodec_fault PUBLIC include PRIVATE tests)
target_compile_definitions(kodec_fault PRIVATE KODEC_FAULT_DYLIB=1 KODEC_FAULT_SITES=1)
target_link_libraries(kodec_fault PRIVATE kodec_backend)
# Windows: kodec_fault's hooks are KODEC_API-annotated (kodec_fault_hooks.h), so
# the dllexport mechanism covers the fault DLL exactly like the main library.
set(KODEC_FAULT_EXPORTS "${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols_fault.txt")
if(CMAKE_SYSTEM_NAME STREQUAL "Darwin")
    target_link_options(kodec_fault PRIVATE "-Wl,-exported_symbols_list,${KODEC_FAULT_EXPORTS}")
elseif(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    configure_file("${CMAKE_CURRENT_SOURCE_DIR}/config/exported_symbols_fault.map"
        "${CMAKE_CURRENT_BINARY_DIR}/exported_symbols_fault.map" COPYONLY)
    target_link_options(kodec_fault PRIVATE "-Wl,--version-script,${CMAKE_CURRENT_BINARY_DIR}/exported_symbols_fault.map")
endif()

# Record actual source lists/hashes and flags, rather than upstream defaults.
function(json_array output)
    set(items "")
    foreach(item IN LISTS ARGN)
        string(REPLACE "\\" "\\\\" item "${item}")
        string(REPLACE "\"" "\\\"" item "${item}")
        list(APPEND items "\"${item}\"")
    endforeach()
    list(JOIN items "," joined)
    set(${output} "[${joined}]" PARENT_SCOPE)
endfunction()

file(READ "${KODEC_MODULE}/dependencies.lock.json" dependency_lock)
set(manifest "{\n\"dependencies\":${dependency_lock},\n")
string(TOUPPER "${CMAKE_BUILD_TYPE}" configuration)
json_array(c_flags "${CMAKE_C_FLAGS}" "${CMAKE_C_FLAGS_${configuration}}")
json_array(cxx_flags "${CMAKE_CXX_FLAGS}" "${CMAKE_CXX_FLAGS_${configuration}}")
json_array(link_flags "${CMAKE_EXE_LINKER_FLAGS}" "${CMAKE_EXE_LINKER_FLAGS_${configuration}}")
string(APPEND manifest "\"c_flags\":${c_flags},\"cxx_flags\":${cxx_flags},\"link_flags\":${link_flags},\n")
string(APPEND manifest "\"compile_commands_file\":\"compile_commands.json\",\n")
string(APPEND manifest "\"link_command_file\":\"CMakeFiles/kodec.dir/link.txt\",\n")
string(APPEND manifest "\"architecture\":\"${CMAKE_SYSTEM_PROCESSOR}\",\"system\":\"${CMAKE_SYSTEM_NAME}\",\n")
string(APPEND manifest "\"c_compiler\":\"${CMAKE_C_COMPILER}\",\"c_compiler_version\":\"${CMAKE_C_COMPILER_VERSION}\",\n")
string(APPEND manifest "\"cxx_compiler\":\"${CMAKE_CXX_COMPILER}\",\"cxx_compiler_version\":\"${CMAKE_CXX_COMPILER_VERSION}\",\n")
string(APPEND manifest "\"build_type\":\"${CMAKE_BUILD_TYPE}\",\"sanitizers\":\"${KODEC_SANITIZERS}\",\n")
string(APPEND manifest "\"pic\":true,\"visibility\":\"hidden\",\"cxx_standard\":17,\n\"targets\":[")
set(separator "")
foreach(target IN ITEMS codec_zlib codec_png codec_jpeg16 codec_jpeg12 codec_jpeg codec_webp_sse41 codec_webp kodec_backend kodec)
    get_target_property(sources ${target} SOURCES)
    get_target_property(definitions ${target} COMPILE_DEFINITIONS)
    get_target_property(options ${target} COMPILE_OPTIONS)
    if(NOT definitions)
        set(definitions "")
    endif()
    if(NOT options)
        set(options "")
    endif()
    json_array(definitions_json ${definitions})
    json_array(options_json ${options})
    string(APPEND manifest "${separator}{\"name\":\"${target}\",\"definitions\":${definitions_json},\"options\":${options_json},\"sources\":[")
    set(source_separator "")
    foreach(source IN LISTS sources)
        if(NOT IS_ABSOLUTE "${source}")
            set(source "${CMAKE_CURRENT_SOURCE_DIR}/${source}")
        endif()
        file(SHA256 "${source}" hash)
        file(RELATIVE_PATH relative "${KODEC_MODULE}" "${source}")
        get_source_file_property(source_options "${source}" COMPILE_OPTIONS)
        if(NOT source_options)
            set(source_options "")
        endif()
        json_array(source_options_json ${source_options})
        string(APPEND manifest "${source_separator}{\"path\":\"${relative}\",\"sha256\":\"${hash}\",\"options\":${source_options_json}}")
        set(source_separator ",")
    endforeach()
    string(APPEND manifest "]}")
    set(separator ",")
endforeach()
string(APPEND manifest "]}\n")
file(WRITE "${CMAKE_BINARY_DIR}/build-manifest.json" "${manifest}")
