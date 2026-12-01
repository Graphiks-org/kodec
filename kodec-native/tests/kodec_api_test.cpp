#include "kodec.h"
#include "test_read_file.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static int failures = 0;
#define CHECK(cond) do { if (!(cond)) { std::fprintf(stderr, "%s:%d CHECK(%s)\n", __FILE__, __LINE__, #cond); ++failures; } } while (0)

static void lifetime_is_safe() {
    kdc_decoder_free(nullptr);
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    kdc_decoder_free(d);
}

static void arguments_are_validated() {
    const uint8_t bytes[4] = {0x89, 'P', 'N', 'G'};
    uint8_t buf[64] = {};
    kdc_info info{};
    int32_t rows = 0;
    kdc_decoder* d = kdc_decoder_new();
    CHECK(kdc_decoder_info(nullptr, &info) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_info(d, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_info(d, &info) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 16, 1, &rows) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_read(d, buf, 15, 16, 1, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 16, 0, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 16, 1, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_push(d, nullptr, 1) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_push(nullptr, bytes, 4) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_push(d, bytes, 4) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    CHECK(kdc_decoder_push(d, bytes, 4) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_info(d, &info) == KDC_TRUNCATED);
    kdc_decoder_free(d);
}

/* Deferred task 4: null decoder and null output parameters on all the
 * functions left uncovered (in order, before any stream state). */
static void null_arguments_are_rejected() {
    uint8_t buf[64] = {};
    size_t written = 0;
    kdc_frame frame{};
    kdc_planes planes{};
    int32_t width = 0, height = 0, rows = 0;
    const kdc_output output{};
    CHECK(kdc_decoder_profile(nullptr, buf, sizeof buf, &written) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_frame(nullptr, 0, &frame) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_planes(nullptr, &planes) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(nullptr, &output) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_output_size(nullptr, &width, &height) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(nullptr, buf, sizeof buf, 16, 1, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read_planes(nullptr, buf, sizeof buf, buf, sizeof buf, buf, sizeof buf) == KDC_INVALID_ARGUMENT);
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_profile(d, buf, sizeof buf, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_frame(d, 0, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_planes(d, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_output_size(d, nullptr, &height) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_output_size(d, &width, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(d, nullptr, sizeof buf, 16, 1, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 16, 1, nullptr) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read_planes(d, nullptr, sizeof buf, buf, sizeof buf, buf, sizeof buf) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read_planes(d, buf, sizeof buf, nullptr, sizeof buf, buf, sizeof buf) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read_planes(d, buf, sizeof buf, buf, sizeof buf, nullptr, sizeof buf) == KDC_INVALID_ARGUMENT);
    kdc_decoder_free(d);
}

static void push_file(kdc_decoder* d, const char* path) {
    const std::vector<uint8_t> bytes = read_file(path);
    CHECK(!bytes.empty());
    CHECK(kdc_decoder_push(d, bytes.data(), bytes.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
}

static kdc_decoder* open_image(const char* path) {
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    if (d) push_file(d, path);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    return d;
}

static void frame_table_and_configure(const char* test_data) {
    // <test_data>/images/png.rgba.png: 6 × 2, alpha, orientation 1
    kdc_decoder* d = open_image((std::string(test_data) + "/images/png.rgba.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.format == KDC_FORMAT_PNG && info.width == 6 && info.height == 2 && info.has_alpha == 1 && info.orientation == 1);
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_INFO_READY);
    CHECK(frame.x == 0 && frame.y == 0 && frame.width == 6 && frame.height == 2 && frame.required_frame == -1);
    CHECK(kdc_decoder_frame(d, 1, &frame) == KDC_INVALID_ARGUMENT);
    const kdc_output wrong_frame{1, 0, 0, 0}, scaled{0, 3, 0, 0}, bad_premul{0, 0, 0, 2}, base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &wrong_frame) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &scaled) == KDC_UNSUPPORTED);
    CHECK(kdc_decoder_configure(d, &bad_premul) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    int32_t w = 0, h = 0;
    CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY && w == 6 && h == 2);
    uint8_t buf[64] = {};
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 23, 2, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 24, 1, &rows) == KDC_INVALID_ARGUMENT);
    // Overflow guard: (2−1)×24 + 24 = 48 > 24, refusal without writing
    // anything — the buffer's 0x5a padding must stay intact.
    std::vector<uint8_t> guard(24, 0x5a), intact(guard);
    CHECK(kdc_decoder_read(d, guard.data(), guard.size(), 24, 2, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(guard == intact);
    kdc_decoder_free(d);
}

static void profile_roundtrip(const char* test_data) {
    // <test_data>/images/png.icc.png: 488-byte profile
    kdc_decoder* d = open_image((std::string(test_data) + "/images/png.icc.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.profile_kind == KDC_PROFILE_ICC && info.profile_size == 488);
    uint8_t buf[488] = {};
    size_t written = 0;
    CHECK(kdc_decoder_profile(d, buf, 487, &written) == KDC_INVALID_ARGUMENT && written == 488);
    CHECK(kdc_decoder_profile(d, buf, sizeof buf, &written) == KDC_INFO_READY && written == 488);
    CHECK(buf[0] == 0 && buf[1] == 0 && buf[2] == 1 && buf[3] == 0xe8);
    kdc_decoder_free(d);
}

static void jpeg_planes_are_exposed(const char* test_data) {
    // <test_data>/images/jpeg.rgb.jpeg: 6 × 2 — the file is actually
    // 4:2:0 (SOF0 h=2 v=2 on Y), the subsampling comes from the engine.
    kdc_decoder* d = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    kdc_planes planes{};
    CHECK(kdc_decoder_planes(d, &planes) == KDC_INFO_READY);
    CHECK(planes.chroma == KDC_CHROMA_420 && planes.chroma_width == 3 && planes.chroma_height == 1);
    CHECK(planes.stride_y >= 6 && planes.stride_u >= 6 && planes.stride_v >= 6);
    std::vector<uint8_t> y(static_cast<size_t>(planes.stride_y) * 2), u(static_cast<size_t>(planes.stride_u) * 2),
        v(static_cast<size_t>(planes.stride_v) * 2);
    CHECK(kdc_decoder_read_planes(d, y.data(), y.size(), u.data(), u.size(), v.data(), v.size()) == KDC_FRAME_DONE);
    kdc_decoder_free(d);
}

static void sessions_are_independent(const char* test_data) {
    // interleaved: A = png.rgba.png, B = jpeg.rgb.jpeg; read B then A
    std::string root(test_data);
    kdc_decoder* a = open_image((root + "/images/png.rgba.png").c_str());
    kdc_decoder* b = open_image((root + "/images/jpeg.rgb.jpeg").c_str());
    for (kdc_decoder* d : {a, b}) {
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    }
    uint8_t rb[48] = {}, ra[48] = {};
    int32_t rows = 0;
    CHECK(kdc_decoder_read(b, rb, sizeof rb, 24, 2, &rows) == KDC_FRAME_DONE && rows == 2);
    CHECK(kdc_decoder_read(a, ra, sizeof ra, 24, 2, &rows) == KDC_FRAME_DONE && rows == 2);
    kdc_decoder_free(b);
    kdc_decoder* solo = open_image((root + "/images/png.rgba.png").c_str());
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(solo, &base) == KDC_INFO_READY);
    uint8_t rs[48] = {};
    CHECK(kdc_decoder_read(solo, rs, sizeof rs, 24, 2, &rows) == KDC_FRAME_DONE);
    CHECK(std::memcmp(ra, rs, sizeof ra) == 0);
    kdc_decoder_free(a);
    kdc_decoder_free(solo);
}

/* Deferred task 4: a read after the complete frame repeats its terminal
 * status and delivers no rows anymore. */
static void read_repeats_terminal_status(const char* test_data) {
    kdc_decoder* d = open_image((std::string(test_data) + "/images/png.rgba.png").c_str());
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    uint8_t buf[64] = {};
    int32_t rows = 0;
    const kdc_status first = kdc_decoder_read(d, buf, sizeof buf, 24, 2, &rows);
    CHECK(first == KDC_FRAME_DONE && rows == 2);
    rows = -1;
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 24, 2, &rows) == first && rows == 0);
    kdc_decoder_free(d);
}

/* Facade WebP rule, outside the engine: a failing bitstream writes nothing
 * beyond the already-decoded rows; the buffer keeps its 0x5a fill. */
static void webp_error_keeps_padding(const char* test_data) {
    // <test_data>/images/webp.truncated.webp: truncated VP8, bitstream error
    kdc_decoder* d = open_image((std::string(test_data) + "/images/webp.truncated.webp").c_str());
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    uint8_t buf[56];
    std::memset(buf, 0x5a, sizeof buf);
    static const uint8_t pad[56] = {
        0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a,
        0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a,
        0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a,
        0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a,
        0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a};
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 28, 2, &rows) == KDC_CORRUPT);
    CHECK(std::memcmp(buf, pad, sizeof buf) == 0);
    kdc_decoder_free(d);
}

/* Spec §6.5: CMYK is the canonical unmanaged feature —
 * KDC_UNSUPPORTED, and a refused request writes nothing: *rows = 0 and the
 * 48 pre-filled 0x5a bytes (6×2 RGBA) must stay intact. */
static void cmyk_writes_nothing(const char* test_data) {
    // <test-data>/images/jpeg.cmyk.jpeg: 6 × 2, CMYK/JFIF color space
    kdc_decoder* d = open_image((std::string(test_data) + "/images/jpeg.cmyk.jpeg").c_str());
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    std::vector<uint8_t> buf(48, 0x5a);
    const std::vector<uint8_t> intact(buf);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, buf.data(), buf.size(), 24, 2, &rows) == KDC_UNSUPPORTED);
    CHECK(rows == 0);
    CHECK(buf == intact);
    kdc_decoder_free(d);
}

/* Animated WebP + premultiplication: the engine refuses the combination
 * (facade rule) → KDC_UNSUPPORTED, never KDC_INTERNAL. */
static void animated_premul_maps_unsupported(const char* test_data) {
    // <test-data>/images/webp.animated.webp: 5 × 256, 2 frames
    kdc_decoder* d = open_image((std::string(test_data) + "/images/webp.animated.webp").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 2);
    const kdc_output premul{0, 0, 0, 1};
    CHECK(kdc_decoder_configure(d, &premul) == KDC_INFO_READY);
    const size_t stride = static_cast<size_t>(info.width) * 4;
    std::vector<uint8_t> buf(stride * static_cast<size_t>(info.height), 0);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, buf.data(), buf.size(), stride, info.height, &rows) == KDC_UNSUPPORTED);
    kdc_decoder_free(d);
}

/* Reconfiguration: a successful configure re-arms reading — "any frame
 * may be requested at any time". The read following a new configure
 * decodes the newly configured frame; the terminal-status repetition only
 * holds between a configure and its completion (read_repeats_terminal_status). */
static void reconfigure_redecodes(const char* test_data) {
    // <test_data>/images/webp.animated.webp: 2 frames, Success decode
    const std::string path = std::string(test_data) + "/images/webp.animated.webp";
    kdc_decoder* d = open_image(path.c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 2);
    const size_t stride = static_cast<size_t>(info.width) * 4;
    const size_t size = stride * static_cast<size_t>(info.height);
    int32_t rows = 0;
    const kdc_output frame0{0, 0, 0, 0}, frame1{1, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &frame0) == KDC_INFO_READY);
    std::vector<uint8_t> first(size, 0);
    CHECK(kdc_decoder_read(d, first.data(), first.size(), stride, info.height, &rows) == KDC_FRAME_DONE);
    CHECK(rows == info.height);
    // New configure: the next read does NOT repeat the terminal status;
    // it decodes frame 1.
    CHECK(kdc_decoder_configure(d, &frame1) == KDC_INFO_READY);
    std::vector<uint8_t> second(size, 0);
    CHECK(kdc_decoder_read(d, second.data(), second.size(), stride, info.height, &rows) == KDC_FRAME_DONE);
    CHECK(rows == info.height);
    bool differ = std::memcmp(first.data(), second.data(), size) != 0;
    if (!differ) {
        // Identical frames in the fixture: compare frame 1 against a
        // solo decode of frame 1, separate session.
        kdc_decoder* solo = open_image(path.c_str());
        CHECK(kdc_decoder_configure(solo, &frame1) == KDC_INFO_READY);
        std::vector<uint8_t> solo_bytes(size, 0);
        CHECK(kdc_decoder_read(solo, solo_bytes.data(), solo_bytes.size(), stride, info.height, &rows) == KDC_FRAME_DONE);
        differ = std::memcmp(second.data(), solo_bytes.data(), size) == 0;
        kdc_decoder_free(solo);
    }
    CHECK(differ);
    kdc_decoder_free(d);
}

/* The retained-decoder re-arm path, pinned for the sanitizer build — the
 * re-arm sequence is the memory hotspot (staging, DecBuffer and canvas
 * lifecycles across drop/recreate). D6 never grows a fragment, so a
 * resumed read is output-identical to a fresh read: what this pins is the
 * LIFECYCLE — read → re-arm → read stays consistent and free-safe, and a
 * frame switch recomposites to a solo-identical canvas. The libwebp demux
 * stores only complete frames, so the truncated animated fixture opens
 * with a single frame: its reads re-decode identically and the absent
 * index is refused without touching the engine; the truncated static
 * fixture re-arms through the bitstream-error (drop/recreate) cycle; the
 * full animated file carries the real 0 → 1 switch. */
static void webp_resume_and_frameswitch_no_crash(const char* test_data) {
    int32_t rows = 0;
    const kdc_output f0{0, 0, 0, 0}, f1{1, 0, 0, 0};
    // <test_data>/images/webp.animated-truncated.webp: the animated
    // fixture cut at ~60 % (128 of 212 bytes — frame 1 complete, frame 2
    // absent; one byte earlier the demux stores no frame at all).
    {
        kdc_decoder* d = open_image((std::string(test_data) + "/images/webp.animated-truncated.webp").c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.format == KDC_FORMAT_WEBP && info.frame_count == 1);
        const size_t stride = static_cast<size_t>(info.width) * 4;
        const size_t size = stride * static_cast<size_t>(info.height);
        std::vector<uint8_t> buf(size, 0);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows >= 0 && rows <= info.height);
        CHECK(rows == info.height);
        const std::vector<uint8_t> first(buf);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY); // re-arm
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows >= 0 && rows <= info.height);
        CHECK(buf == first); // consistent: the re-armed read is output-identical
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INVALID_ARGUMENT); // absent frame: refused, no crash
        kdc_decoder_free(d);
    }
    // Truncated static <test_data>/images/webp.truncated.webp: the
    // bitstream error is terminal per read; re-arming walks the
    // drop/recreate cycle and repeats the identical verdict.
    {
        kdc_decoder* d = open_image((std::string(test_data) + "/images/webp.truncated.webp").c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.format == KDC_FORMAT_WEBP && info.frame_count == 1);
        const size_t stride = static_cast<size_t>(info.width) * 4;
        const size_t size = stride * static_cast<size_t>(info.height);
        std::vector<uint8_t> buf(size, 0);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_CORRUPT);
        CHECK(rows == 0);
        const std::vector<uint8_t> first(buf);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY); // re-arm
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_CORRUPT);
        CHECK(rows == 0);
        CHECK(buf == first); // consistent: the re-armed decode repeats the verdict
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INVALID_ARGUMENT); // absent frame: refused, no crash
        kdc_decoder_free(d);
    }
    // Full animated <test_data>/images/webp.animated.webp (2 frames): the
    // frame switch 0 → 1 drops the retained state and recomposites the
    // canvas from frame 0; the switched canvas must equal a solo frame-1
    // decode — decode_frame_rgba ran for the new fragment.
    {
        const std::string path = std::string(test_data) + "/images/webp.animated.webp";
        kdc_decoder* d = open_image(path.c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.format == KDC_FORMAT_WEBP && info.frame_count == 2);
        const size_t stride = static_cast<size_t>(info.width) * 4;
        const size_t size = stride * static_cast<size_t>(info.height);
        std::vector<uint8_t> frame0(size, 0), frame1(size, 0);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, frame0.data(), size, stride, info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == info.height);
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, frame1.data(), size, stride, info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == info.height);
        kdc_decoder* solo = open_image(path.c_str());
        std::vector<uint8_t> solo_bytes(size, 0);
        CHECK(kdc_decoder_configure(solo, &f1) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(solo, solo_bytes.data(), size, stride, info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == info.height);
        CHECK(frame1 == solo_bytes); // solo-identical canvas after the switch
        kdc_decoder_free(solo);
        kdc_decoder_free(d);
    }
}

/* The RETAINED decoder, on committed corpus data: the truncated static
 * fixture tall0-cut-1006.webp suspends mid-fragment WITH rows decoded —
 * the engine keeps the incremental decoder (retained return of decode(),
 * export + IncompleteInput without a drop), unlike the drop/recreate
 * fixtures above whose verdicts carry zero rows. The re-arm is a
 * reconfigure to the same index — no new push, no new eof — and the
 * retained decoder replays its carried suspension through the
 * unchanged-size shortcut of feed(): the incremental decoder is RETAINED
 * (suspended-with-rows); the re-arm delivers exactly the same rows and
 * bytes. Pinned whole-file AND under a genuinely distinct two-chunk
 * split, byte-identical across sessions. */
static void webp_retained_rearm_is_deterministic(const char* test_data) {
    int32_t rows = 0;
    const kdc_output f0{0, 0, 0, 0};
    // <test_data>/webp-task7/tall0-cut-1006.webp: 17 × 65, bitstream cut
    // mid-fragment (committed corpus, task-7 cut extract).
    const std::string path = std::string(test_data) + "/webp-task7/tall0-cut-1006.webp";
    std::vector<uint8_t> reference;
    {
        kdc_decoder* d = open_image(path.c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.format == KDC_FORMAT_WEBP && info.frame_count == 1);
        CHECK(info.width == 17 && info.height == 65);
        const size_t stride = static_cast<size_t>(info.width) * 4;
        const size_t size = stride * static_cast<size_t>(info.height);
        std::vector<uint8_t> buf(size, 0);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_TRUNCATED);
        CHECK(rows == 31); // recorded from the first run: 31 of 65 rows decoded
        // Delivered: the decoded rows stand out against the zero fill…
        bool delivered = false;
        for (const uint8_t b : buf) if (b) { delivered = true; break; }
        CHECK(delivered);
        // …and everything beyond the suspension is the facade's zeros.
        bool beyond_is_zero = true;
        for (size_t i = stride * static_cast<size_t>(rows); i < size; ++i)
            if (buf[i]) { beyond_is_zero = false; break; }
        CHECK(beyond_is_zero);
        const std::vector<uint8_t> first(buf);
        // Re-arm WITHOUT any new push/eof: reconfiguring the same index
        // re-arms the facade and re-enters the RETAINED engine decoder.
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_TRUNCATED);
        CHECK(rows == 31);
        CHECK(buf == first); // deterministic re-delivery: same rows, same bytes
        reference = first;
        kdc_decoder_free(d);
    }
    // Same fixture, distinct split (37-byte head, then the rest): the
    // suspended read and the retained re-arm must reproduce the whole-file
    // verdict, rows and bytes.
    {
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(file.size() > 37);
        CHECK(kdc_decoder_push(d, file.data(), 37) == KDC_NEED_INPUT);
        CHECK(kdc_decoder_push(d, file.data() + 37, file.size() - 37) == KDC_NEED_INPUT);
        kdc_decoder_eof(d);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.format == KDC_FORMAT_WEBP && info.width == 17 && info.height == 65);
        const size_t stride = static_cast<size_t>(info.width) * 4;
        const size_t size = stride * static_cast<size_t>(info.height);
        std::vector<uint8_t> buf(size, 0);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_TRUNCATED);
        CHECK(rows == 31);
        CHECK(buf == reference); // split-invariant, like the whole-file run
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY); // re-arm
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, info.height, &rows) == KDC_TRUNCATED);
        CHECK(rows == 31);
        CHECK(buf == reference); // byte-identical again
        kdc_decoder_free(d);
    }
}

/* JPEG streaming invariant: kdc_info is available as soon as the headers
 * through SOS have been pushed (BEFORE eof), and feeding the same file in
 * chunks of 1 byte, 7 bytes (a genuinely distinct split), 64 KiB, whole or
 * deterministic pseudo-random sizes (LCG seeded 42, cycling 1..17) produces
 * the same info and the same decoded pixels as the whole-file run.
 * Asserted TWICE: the PRE-EOF probe — the streaming path's only
 * user-visible output — must equal the whole-file reference field by field
 * (all 9 of kdc_info), and the at-EOF decode must be byte-identical. */
static void jpeg_streaming_matches_whole(const char* test_data) {
    for (const char* name : {"images/jpeg.rgb.jpeg", "images/jpeg.progressive.jpeg"}) {
        const std::string path = std::string(test_data) + "/" + name;
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(!file.empty());
        // Reference: whole file in one push.
        kdc_decoder* ref = kdc_decoder_new();
        CHECK(ref != nullptr);
        CHECK(kdc_decoder_push(ref, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(ref);
        kdc_info ref_info{};
        CHECK(kdc_decoder_info(ref, &ref_info) == KDC_INFO_READY);
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(ref, &base) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(ref_info.width) * 4;
        std::vector<uint8_t> ref_pixels(stride * static_cast<size_t>(ref_info.height), 0);
        int32_t ref_rows = 0;
        CHECK(kdc_decoder_read(ref, ref_pixels.data(), ref_pixels.size(), stride,
                               ref_info.height, &ref_rows) == KDC_FRAME_DONE);
        CHECK(ref_rows == ref_info.height);
        kdc_decoder_free(ref);

        // Chunk modes: fixed sizes, whole file, then deterministic
        // pseudo-random (LCG seed 42, sizes cycling 1..17).
        const size_t fixed[] = {1, 7, 64 * 1024, file.size()};
        const int modes = 5;
        for (int mode = 0; mode < modes; ++mode) {
            const bool random_mode = mode == 4;
            uint32_t rng = 42;
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            bool ready_before_eof = false;
            kdc_info probe{};
            bool probed = false;
            size_t offset = 0;
            while (offset < file.size()) {
                size_t n;
                if (random_mode) {
                    rng = rng * 1664525u + 1013904223u;
                    n = 1u + rng % 17u;
                } else {
                    n = fixed[mode];
                }
                if (n > file.size() - offset) n = file.size() - offset;
                CHECK(kdc_decoder_push(d, file.data() + offset, n) == KDC_NEED_INPUT);
                offset += n;
                kdc_info now{};
                if (kdc_decoder_info(d, &now) == KDC_INFO_READY) {
                    if (!probed) { probe = now; probed = true; }  // first pre-EOF info
                    ready_before_eof = true;
                }
            }
            // THE streaming assertion: headers through SOS are decodable as
            // they arrive, one byte at a time like in one piece.
            CHECK(ready_before_eof);
            CHECK(probed);
            // The PRE-EOF metadata equals the whole-file reference — all
            // 9 kdc_info fields (this is what a streaming caller sees).
            CHECK(probe.format == ref_info.format && probe.width == ref_info.width &&
                  probe.height == ref_info.height && probe.has_alpha == ref_info.has_alpha &&
                  probe.orientation == ref_info.orientation &&
                  probe.profile_kind == ref_info.profile_kind &&
                  probe.profile_size == ref_info.profile_size &&
                  probe.frame_count == ref_info.frame_count &&
                  probe.repetition == ref_info.repetition);
            kdc_decoder_eof(d);
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            CHECK(info.format == ref_info.format && info.width == ref_info.width &&
                  info.height == ref_info.height && info.has_alpha == ref_info.has_alpha &&
                  info.orientation == ref_info.orientation &&
                  info.profile_kind == ref_info.profile_kind &&
                  info.profile_size == ref_info.profile_size &&
                  info.frame_count == ref_info.frame_count &&
                  info.repetition == ref_info.repetition);
            CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
            std::vector<uint8_t> pixels(stride * static_cast<size_t>(info.height), 0);
            int32_t rows = 0;
            CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), stride,
                                   info.height, &rows) == KDC_FRAME_DONE);
            CHECK(rows == ref_rows);
            CHECK(pixels == ref_pixels);
            kdc_decoder_free(d);
        }
    }
}

/* PNG streaming invariants (task 2: PNG en flux progressif): the same
 * contract as jpeg_streaming_matches_whole, with the PNG twist that the
 * info becomes ready at the first IDAT header [D6], without its payload.
 * Feeding 1 byte, 7 bytes, 64 KiB, whole or deterministic pseudo-random
 * sizes (LCG seeded 42, cycling 1..17) must produce the same kdc_info
 * (asserted PRE-EOF, field by field) and the same decoded pixels as the
 * whole-file run. */
static void png_streaming_matches_whole(const char* test_data) {
    for (const char* name : {"images/png.interlaced.png", "images/png.rgba.png",
                             "images/png.icc.png", "images/png.srgb.png"}) {
        const std::string path = std::string(test_data) + "/" + name;
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(!file.empty());
        // Reference: whole file in one push.
        kdc_decoder* ref = kdc_decoder_new();
        CHECK(ref != nullptr);
        CHECK(kdc_decoder_push(ref, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(ref);
        kdc_info ref_info{};
        CHECK(kdc_decoder_info(ref, &ref_info) == KDC_INFO_READY);
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(ref, &base) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(ref_info.width) * 4;
        std::vector<uint8_t> ref_pixels(stride * static_cast<size_t>(ref_info.height), 0);
        int32_t ref_rows = 0;
        CHECK(kdc_decoder_read(ref, ref_pixels.data(), ref_pixels.size(), stride,
                               ref_info.height, &ref_rows) == KDC_FRAME_DONE);
        CHECK(ref_rows == ref_info.height);
        kdc_decoder_free(ref);

        const size_t fixed[] = {1, 7, 64 * 1024, file.size()};
        const int modes = 5;
        for (int mode = 0; mode < modes; ++mode) {
            const bool random_mode = mode == 4;
            uint32_t rng = 42;
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            bool ready_before_eof = false;
            kdc_info probe{};
            bool probed = false;
            size_t offset = 0;
            while (offset < file.size()) {
                size_t n;
                if (random_mode) {
                    rng = rng * 1664525u + 1013904223u;
                    n = 1u + rng % 17u;
                } else {
                    n = fixed[mode];
                }
                if (n > file.size() - offset) n = file.size() - offset;
                CHECK(kdc_decoder_push(d, file.data() + offset, n) == KDC_NEED_INPUT);
                offset += n;
                kdc_info now{};
                if (kdc_decoder_info(d, &now) == KDC_INFO_READY) {
                    if (!probed) { probe = now; probed = true; }  // first pre-EOF info
                    ready_before_eof = true;
                }
            }
            // THE streaming assertion: the headers through the first IDAT
            // header are decodable as they arrive, one byte at a time like
            // in one piece.
            CHECK(ready_before_eof);
            CHECK(probed);
            // The PRE-EOF metadata equals the whole-file reference — all
            // 9 kdc_info fields (this is what a streaming caller sees).
            CHECK(probe.format == ref_info.format && probe.width == ref_info.width &&
                  probe.height == ref_info.height && probe.has_alpha == ref_info.has_alpha &&
                  probe.orientation == ref_info.orientation &&
                  probe.profile_kind == ref_info.profile_kind &&
                  probe.profile_size == ref_info.profile_size &&
                  probe.frame_count == ref_info.frame_count &&
                  probe.repetition == ref_info.repetition);
            kdc_decoder_eof(d);
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            CHECK(info.format == ref_info.format && info.width == ref_info.width &&
                  info.height == ref_info.height && info.has_alpha == ref_info.has_alpha &&
                  info.orientation == ref_info.orientation &&
                  info.profile_kind == ref_info.profile_kind &&
                  info.profile_size == ref_info.profile_size &&
                  info.frame_count == ref_info.frame_count &&
                  info.repetition == ref_info.repetition);
            CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
            std::vector<uint8_t> pixels(stride * static_cast<size_t>(info.height), 0);
            int32_t rows = 0;
            CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), stride,
                                   info.height, &rows) == KDC_FRAME_DONE);
            CHECK(rows == ref_rows);
            CHECK(pixels == ref_pixels);
            kdc_decoder_free(d);
        }
    }
}

/* [D6] The info is ready as soon as the IDAT header is seen — the same
 * contract the engine's read_header already honors (true at the sight of
 * the IDAT header, without consuming its payload/length). Up to the last
 * byte before the header: KDC_NEED_INPUT; byte by byte through the 8
 * header bytes: KDC_INFO_READY, without any IDAT payload byte. */
static void png_info_arrives_at_first_idat(const char* test_data) {
    // images/png.interlaced.png: IHDR at 8, IDAT header at 33.
    const std::string path = std::string(test_data) + "/images/png.interlaced.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(file.size() > 41);
    size_t idat = 8;
    while (idat + 8 <= file.size()) {
        const uint32_t length = uint32_t(file[idat]) << 24 | uint32_t(file[idat + 1]) << 16 |
                                uint32_t(file[idat + 2]) << 8 | file[idat + 3];
        if (std::memcmp(file.data() + idat + 4, "IDAT", 4) == 0) break;
        idat += 12 + length;
    }
    CHECK(std::memcmp(file.data() + idat + 4, "IDAT", 4) == 0);
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    // Every pre-IDAT chunk is in: still KDC_NEED_INPUT.
    CHECK(kdc_decoder_push(d, file.data(), idat) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_NEED_INPUT);
    // The IDAT header, one byte at a time: nothing before the full 8 bytes.
    for (int i = 0; i < 7; ++i)
        CHECK(kdc_decoder_push(d, file.data() + idat + i, 1) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_info(d, &info) == KDC_NEED_INPUT);
    // The 8th header byte: the info is ready, no IDAT payload was consumed.
    CHECK(kdc_decoder_push(d, file.data() + idat + 7, 1) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.format == KDC_FORMAT_PNG && info.width == 6 && info.height == 2);
    // The rest of the stream, then the same info at end, and a full read.
    CHECK(kdc_decoder_push(d, file.data() + idat + 8, file.size() - idat - 8) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    kdc_info at_eof{};
    CHECK(kdc_decoder_info(d, &at_eof) == KDC_INFO_READY);
    CHECK(at_eof.format == info.format && at_eof.width == info.width &&
          at_eof.height == info.height && at_eof.has_alpha == info.has_alpha &&
          at_eof.orientation == info.orientation &&
          at_eof.profile_kind == info.profile_kind && at_eof.profile_size == info.profile_size &&
          at_eof.frame_count == info.frame_count && at_eof.repetition == info.repetition);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    const size_t stride = static_cast<size_t>(at_eof.width) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(at_eof.height), 0);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), stride, at_eof.height, &rows) ==
          KDC_FRAME_DONE);
    kdc_decoder_free(d);
}

/* [D6] A late eXIf (after the pixels) is ignored: the orientation comes
 * from the pre-IDAT chunks only. png-task5/late-exif.png carries its
 * orientation 6 in an eXIf chunk past IDAT — the streaming verdict, and
 * the end-of-stream verdict alike, expose orientation 1 (the Skia
 * reference behavior; the legacy whole-input scan exposed 6: this is the
 * contractual change ruled by D6).
 * The late chunk must REALLY reach the decoder, so the feed is explicit,
 * in three ranges: through the IDAT header (the info turns ready
 * pre-EOF), then the ENTIRE remainder — IDAT payload, late eXIf, IEND —
 * still before eof. The assertion after that second range is the
 * load-bearing D6 pin: the orientation-6 chunk has then been pushed AND
 * processed, and the verdict must not have moved (a whole-input scan
 * over the pushed bytes would expose 6 there). eof settles the same
 * verdict, and the control run — the whole file in one push — converges:
 * the same info field by field and byte-identical pixels. */
static void png_late_exif_is_ignored(const char* test_data) {
    const std::string path = std::string(test_data) + "/png-task5/late-exif.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    // Layout IHDR@sBIT@IDAT+eXIf+IEND: walk the chunks to the IDAT
    // header (in the fixture [49, 57); the late eXIf sits at 90).
    size_t idat = 8;
    while (idat + 8 <= file.size()) {
        const uint32_t length = uint32_t(file[idat]) << 24 | uint32_t(file[idat + 1]) << 16 |
                                uint32_t(file[idat + 2]) << 8 | file[idat + 3];
        if (std::memcmp(file.data() + idat + 4, "IDAT", 4) == 0) break;
        idat += 12 + length;
    }
    CHECK(std::memcmp(file.data() + idat + 4, "IDAT", 4) == 0);
    const size_t idat_header_end = idat + 8;
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    // (a) Through the IDAT header: the info is ready, pre-EOF,
    // orientation 1 (no pixel byte consumed yet).
    CHECK(kdc_decoder_push(d, file.data(), idat_header_end) == KDC_NEED_INPUT);
    kdc_info probe{};
    CHECK(kdc_decoder_info(d, &probe) == KDC_INFO_READY);
    CHECK(probe.orientation == 1);
    // (b) The ENTIRE remainder, still before eof: the late orientation-6
    // chunk has now been pushed AND processed, and the verdict must not
    // have moved — a whole-input scan over the pushed bytes would say 6.
    CHECK(kdc_decoder_push(d, file.data() + idat_header_end, file.size() - idat_header_end) ==
          KDC_NEED_INPUT);
    kdc_info after_late{};
    CHECK(kdc_decoder_info(d, &after_late) == KDC_INFO_READY);
    CHECK(after_late.orientation == 1);
    CHECK(after_late.format == probe.format && after_late.width == probe.width &&
          after_late.height == probe.height && after_late.has_alpha == probe.has_alpha &&
          after_late.orientation == probe.orientation &&
          after_late.profile_kind == probe.profile_kind &&
          after_late.profile_size == probe.profile_size &&
          after_late.frame_count == probe.frame_count &&
          after_late.repetition == probe.repetition);
    // eof settles the same verdict.
    kdc_decoder_eof(d);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.orientation == 1);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    const size_t stride = static_cast<size_t>(info.width) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(info.height), 0);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), stride, info.height, &rows) ==
          KDC_FRAME_DONE);
    CHECK(rows == info.height);
    kdc_decoder_free(d);
    // Control: the whole file in one push converges on the pinned data —
    // the same verdict field by field and byte-identical pixels.
    kdc_decoder* w = kdc_decoder_new();
    CHECK(w != nullptr);
    CHECK(kdc_decoder_push(w, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(w);
    kdc_info whole{};
    CHECK(kdc_decoder_info(w, &whole) == KDC_INFO_READY);
    CHECK(whole.format == info.format && whole.width == info.width &&
          whole.height == info.height && whole.has_alpha == info.has_alpha &&
          whole.orientation == info.orientation &&
          whole.profile_kind == info.profile_kind &&
          whole.profile_size == info.profile_size &&
          whole.frame_count == info.frame_count &&
          whole.repetition == info.repetition);
    CHECK(whole.orientation == 1);
    CHECK(kdc_decoder_configure(w, &base) == KDC_INFO_READY);
    std::vector<uint8_t> whole_pixels(stride * static_cast<size_t>(whole.height), 0);
    int32_t whole_rows = 0;
    CHECK(kdc_decoder_read(w, whole_pixels.data(), whole_pixels.size(), stride, whole.height,
                           &whole_rows) == KDC_FRAME_DONE);
    CHECK(whole_rows == rows);
    CHECK(whole_pixels == pixels);
    kdc_decoder_free(w);
    // A pre-IDAT eXIf keeps driving the orientation.
    const std::vector<uint8_t> early = read_file((std::string(test_data) + "/png-task5/orientation.png").c_str());
    kdc_decoder* e = kdc_decoder_new();
    CHECK(e != nullptr);
    CHECK(kdc_decoder_push(e, early.data(), early.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(e);
    kdc_info early_info{};
    CHECK(kdc_decoder_info(e, &early_info) == KDC_INFO_READY);
    CHECK(early_info.orientation == 6);
    kdc_decoder_free(e);
}

/* Truncation byte-parity: a truncated stream fed 1 byte at a time yields
 * the same statuses, the same delivered row count and the same buffer
 * bytes as the whole-file run — the corpus goldens (the 57 interlace
 * truncations included) compare whole buffers of partial Adam7 pixels. */
static void png_truncation_matches_whole(const char* test_data) {
    for (const char* name : {"png-task5/interlace-truncate-43.png", "png-task5/interlace-truncate-60.png",
                             "images/png.truncated.png", "images/png.badcrc.png",
                             "png-task5/truncate-33.png"}) {
        const std::string path = std::string(test_data) + "/" + name;
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(!file.empty());
        struct Run {
            kdc_status open = KDC_NEED_INPUT, read = KDC_NEED_INPUT;
            kdc_info info{};
            int32_t rows = -1;
            std::vector<uint8_t> buffer;
        };
        auto run = [&](bool bytewise) {
            Run attempt;
            attempt.open = KDC_INTERNAL;
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            size_t offset = 0;
            do {
                const size_t n = bytewise ? 1 : file.size();
                const size_t take = n > file.size() - offset ? file.size() - offset : n;
                CHECK(kdc_decoder_push(d, file.data() + offset, take) == KDC_NEED_INPUT);
                offset += take;
            } while (offset < file.size());
            kdc_decoder_eof(d);
            attempt.open = kdc_decoder_info(d, &attempt.info);
            if (attempt.open == KDC_INFO_READY) {
                const kdc_output base{0, 0, 0, 0};
                CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
                const size_t stride = static_cast<size_t>(attempt.info.width) * 4;
                attempt.buffer.assign(stride * static_cast<size_t>(attempt.info.height), 0x5a);
                attempt.read = kdc_decoder_read(d, attempt.buffer.data(), attempt.buffer.size(),
                                                stride, attempt.info.height, &attempt.rows);
            }
            kdc_decoder_free(d);
            return attempt;
        };
        const Run whole = run(false);
        const Run bytewise = run(true);
        CHECK(bytewise.open == whole.open);
        CHECK(bytewise.info.format == whole.info.format && bytewise.info.width == whole.info.width &&
              bytewise.info.height == whole.info.height && bytewise.info.has_alpha == whole.info.has_alpha &&
              bytewise.info.orientation == whole.info.orientation &&
              bytewise.info.profile_kind == whole.info.profile_kind &&
              bytewise.info.profile_size == whole.info.profile_size);
        CHECK(bytewise.read == whole.read);
        CHECK(bytewise.rows == whole.rows);
        CHECK(bytewise.buffer == whole.buffer);
    }
}

/* Region crop (task 4): the read delivers exactly the region's sub-matrix
 * of the whole-image read of the same file — session-side extraction over
 * the staging buffer, engine-crop-equal pixels (spec §6.2). Pinned for
 * JPEG (baseline 6×2), WebP (static 6×2) and PNG (6×2, no engine crop at
 * all), with output_size reporting the region and a second rect anchored
 * on the LAST row (region_y > 0). The truncated WebP fixture pins the
 * partial-delivery rule: a region overlapping the 31 decoded rows of 65
 * gets them (and the delivery's zero fill beyond), a region below the
 * suspension gets only the zero fill and *rows = 0. */
static void region_crop_matches_full_decode(const char* test_data) {
    struct Format { const char* file; kdc_format format; };
    const Format cases[] = {
        {"images/jpeg.rgb.jpeg", KDC_FORMAT_JPEG},
        {"images/webp.lossy.webp", KDC_FORMAT_WEBP},
        {"images/png.rgba.png", KDC_FORMAT_PNG},
    };
    int32_t rows = 0;
    for (const Format& c : cases) {
        const std::string path = std::string(test_data) + "/" + c.file;
        // Reference: the whole image, tight 24-byte rows.
        kdc_decoder* ref = open_image(path.c_str());
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(ref, &base) == KDC_INFO_READY);
        uint8_t full[48] = {};
        CHECK(kdc_decoder_read(ref, full, sizeof full, 24, 2, &rows) == KDC_FRAME_DONE && rows == 2);
        kdc_decoder_free(ref);
        // Center columns 1..2 of both rows: crop {1, 0, 2, 2}.
        kdc_decoder* d = open_image(path.c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.format == c.format);
        const kdc_output crop{0, 0, 0, 0, 1, 0, 2, 2};
        CHECK(kdc_decoder_configure(d, &crop) == KDC_INFO_READY);
        int32_t w = 0, h = 0;
        CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY && w == 2 && h == 2);
        uint8_t got[16] = {};
        CHECK(kdc_decoder_read(d, got, sizeof got, 8, 2, &rows) == KDC_FRAME_DONE && rows == 2);
        for (int y = 0; y < 2; ++y)
            CHECK(std::memcmp(got + y * 8, full + y * 24 + 4, 8) == 0);
        kdc_decoder_free(d);
        // Bottom row only: crop {0, 1, 6, 1} — the region origin participates.
        kdc_decoder* b = open_image(path.c_str());
        const kdc_output bottom{0, 0, 0, 0, 0, 1, 6, 1};
        CHECK(kdc_decoder_configure(b, &bottom) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(b, &w, &h) == KDC_INFO_READY && w == 6 && h == 1);
        uint8_t last[24] = {};
        CHECK(kdc_decoder_read(b, last, sizeof last, 24, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        CHECK(std::memcmp(last, full + 24, 24) == 0);
        kdc_decoder_free(b);
    }
    // Partial delivery + region, on the committed truncated fixture
    // (17 × 65, suspends at 31 decoded rows): the region is a pure view of
    // the delivery — decoded rows first, the zero fill beyond, nothing else.
    const std::string path = std::string(test_data) + "/webp-task7/tall0-cut-1006.webp";
    std::vector<uint8_t> whole(65 * 68, 0);
    {
        kdc_decoder* ref = open_image(path.c_str());
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(ref, &base) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(ref, whole.data(), whole.size(), 68, 65, &rows) == KDC_TRUNCATED);
        CHECK(rows == 31); // recorded from the first run: 31 of 65 rows decoded
        kdc_decoder_free(ref);
    }
    {
        kdc_decoder* d = open_image(path.c_str());
        const kdc_output head{0, 0, 0, 0, 0, 0, 17, 10};
        CHECK(kdc_decoder_configure(d, &head) == KDC_INFO_READY);
        std::vector<uint8_t> got(10 * 68, 0);
        CHECK(kdc_decoder_read(d, got.data(), got.size(), 68, 10, &rows) == KDC_TRUNCATED);
        CHECK(rows == 10); // the 10 region rows all overlap the 31 decoded ones
        CHECK(std::memcmp(got.data(), whole.data(), got.size()) == 0);
        kdc_decoder_free(d);
    }
    {
        kdc_decoder* d = open_image(path.c_str());
        const kdc_output below{0, 0, 0, 0, 0, 40, 17, 10};
        CHECK(kdc_decoder_configure(d, &below) == KDC_INFO_READY);
        std::vector<uint8_t> got(10 * 68, 0x5a);
        CHECK(kdc_decoder_read(d, got.data(), got.size(), 68, 10, &rows) == KDC_TRUNCATED);
        CHECK(rows == 0); // below the suspension: no decoded row overlaps
        CHECK(got == std::vector<uint8_t>(got.size(), 0)); // the delivery's zero fill
        kdc_decoder_free(d);
    }
}

/* Native scaling (task 4): JPEG scale_num/scale_denom between read_header
 * and start_decompress, WebP use_scaling — the facade resolves the LARGEST
 * native scale whose output fits the request (JPEG: the fractions n/8 of
 * libjpeg, n 1..8; WebP: the exact proportional target via use_scaling);
 * output_size reports that engine geometry, and two sessions decode
 * byte-identically. No oracle exists for scale pixels here: coherence
 * (output fits the request) and determinism are the contract — the
 * solid-colour oracle is its own test below. PNG and animated WebP keep
 * refusing with KDC_UNSUPPORTED (both scaled WebP entries, premultiplied
 * or not: an animated canvas composites at fragment size). The combined
 * region+scaled request pins the proportional mapping: crop {1,0,2,2} of
 * the 6×2 source at 1/2 is the scaled image's pixel rect {0,0,1,1}. */
static void native_scaling_is_coherent(const char* test_data) {
    int32_t rows = 0;
    int32_t w = 0, h = 0;
    const kdc_output half{0, 3, 0, 0};
    // JPEG 6×2 at max_width 3: libjpeg 1/2 → 3×1.
    uint8_t jpeg_scaled[12] = {};
    {
        kdc_decoder* j = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
        CHECK(kdc_decoder_configure(j, &half) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(j, &w, &h) == KDC_INFO_READY && w == 3 && h == 1);
        CHECK(kdc_decoder_read(j, jpeg_scaled, sizeof jpeg_scaled, 12, 1, &rows) == KDC_FRAME_DONE);
        CHECK(rows == 1);
        kdc_decoder_free(j);
        // Determinism: a second session, byte-identical.
        kdc_decoder* j2 = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
        CHECK(kdc_decoder_configure(j2, &half) == KDC_INFO_READY);
        uint8_t again[12] = {};
        CHECK(kdc_decoder_read(j2, again, sizeof again, 12, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        CHECK(std::memcmp(jpeg_scaled, again, sizeof again) == 0);
        // max_width 6 leaves 6×2 encoded: the largest scale is 1/1.
        const kdc_output identity{0, 6, 2, 0};
        CHECK(kdc_decoder_configure(j2, &identity) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(j2, &w, &h) == KDC_INFO_READY && w == 6 && h == 2);
        kdc_decoder_free(j2);
    }
    // Progressive JPEG + scale: the buffered-image path under the sanitizer.
    {
        kdc_decoder* p = open_image((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str());
        CHECK(kdc_decoder_configure(p, &half) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(p, &w, &h) == KDC_INFO_READY && w == 3 && h == 1);
        uint8_t buf[12] = {};
        CHECK(kdc_decoder_read(p, buf, sizeof buf, 12, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        kdc_decoder_free(p);
    }
    // Combined region + scale: the crop is an OUTPUT-space rect (what
    // output_size reports after configure): columns 1..2 of the 3×1 scaled
    // output — the session scales first, then crops the scaled staging.
    {
        kdc_decoder* c = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
        const kdc_output crop_scaled{0, 3, 0, 0, 1, 0, 2, 1};
        CHECK(kdc_decoder_configure(c, &crop_scaled) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(c, &w, &h) == KDC_INFO_READY && w == 2 && h == 1);
        uint8_t cell[8] = {};
        CHECK(kdc_decoder_read(c, cell, sizeof cell, 8, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        CHECK(std::memcmp(cell, jpeg_scaled + 4, 8) == 0);
        // A rect outside the SCALED output is refused (output-space rule):
        // crop {0,0,4,1} exceeds the 3-wide scaled image.
        const kdc_output crop_past_scaled{0, 3, 0, 0, 0, 0, 4, 1};
        CHECK(kdc_decoder_configure(c, &crop_past_scaled) == KDC_INVALID_ARGUMENT);
        kdc_decoder_free(c);
    }
    // WebP use_scaling, lossy and lossless, 6×2 at max_width 3: 1/2 → 3×1,
    // determinism twice.
    for (const char* name : {"images/webp.lossy.webp", "images/webp.lossless.webp"}) {
        kdc_decoder* s = open_image((std::string(test_data) + "/" + name).c_str());
        CHECK(kdc_decoder_configure(s, &half) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(s, &w, &h) == KDC_INFO_READY && w == 3 && h == 1);
        uint8_t first[12] = {};
        CHECK(kdc_decoder_read(s, first, sizeof first, 12, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        kdc_decoder_free(s);
        kdc_decoder* s2 = open_image((std::string(test_data) + "/" + name).c_str());
        CHECK(kdc_decoder_configure(s2, &half) == KDC_INFO_READY);
        uint8_t again[12] = {};
        CHECK(kdc_decoder_read(s2, again, sizeof again, 12, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        CHECK(std::memcmp(first, again, sizeof again) == 0);
        kdc_decoder_free(s2);
    }
    // Refusals stay refusals: PNG has no engine scale; an animated WebP
    // composites at fragment size and refuses too.
    kdc_decoder* p = open_image((std::string(test_data) + "/images/png.rgba.png").c_str());
    CHECK(kdc_decoder_configure(p, &half) == KDC_UNSUPPORTED);
    kdc_decoder_free(p);
    kdc_decoder* a = open_image((std::string(test_data) + "/images/webp.animated.webp").c_str());
    CHECK(kdc_decoder_configure(a, &half) == KDC_UNSUPPORTED);
    kdc_decoder_free(a);
    // Both scaled paths refuse an animated canvas — premultiplied too.
    kdc_decoder* p2 = open_image((std::string(test_data) + "/images/webp.animated.webp").c_str());
    const kdc_output premul_scaled{0, 3, 0, 1};
    CHECK(kdc_decoder_configure(p2, &premul_scaled) == KDC_UNSUPPORTED);
    kdc_decoder_free(p2);
}

/* Scaled-pixels oracles (fix round): a solid-colour source decodes to ONE
 * constant at every scale — lossy JPEG: every 8×8 block shares a single DC
 * and every AC is zero, so the decoded field is exactly uniform at 1/1,
 * n/8 and 1/8 alike; lossless WebP: the exact encoded colour. Uniformity
 * plus constant equality catches the wrong-geometry writes and garbage
 * ASan misses on JPEG (row-loop overflow patterns). The JPEG requests also
 * pin the granularity and replay the review's den-16 overflow probe:
 * 20×20 at max_width 5 → 2/8 (libjpeg 1/4) → {5,5}; max_width 2 fits
 * nothing even at 1/8 (ceil(20/8) = 3 > 2), so the FINEST scale {3,3} is
 * DELIVERED (never KDC_INVALID_ARGUMENT — the caller downsamples further);
 * under the old enumeration that request resolved "1/16" (ceil(20/16) = 2
 * ≤ 2) and libjpeg's clamp silently decoded 1/8 into the 1/16-sized
 * staging — the heap buffer overflow this revision removes. */
static void scaled_pixels_stay_solid(const char* test_data) {
    int32_t rows = 0;
    int32_t w = 0, h = 0;
    const kdc_output base{0, 0, 0, 0};
    // Every pixel of the tight buffer equals its first: a solid colour is
    // never all-zero, so an untouched (zeroed) buffer cannot pass vacuously.
    auto uniform_constant = [](const std::vector<uint8_t>& buf, int width, int height,
                               uint8_t* out) {
        if (!(buf[0] || buf[1] || buf[2])) return false;
        std::memcpy(out, buf.data(), 4);
        for (int y = 0; y < height; ++y)
            for (int x = 0; x < width; ++x)
                if (std::memcmp(buf.data() + (static_cast<size_t>(y) * width + x) * 4, out, 4)) return false;
        return true;
    };
    // JPEG 20×20 solid: the identity constant is the oracle.
    uint8_t jpeg_constant[4] = {};
    {
        kdc_decoder* j = open_image((std::string(test_data) + "/images/jpeg.20x20.jpeg").c_str());
        CHECK(kdc_decoder_configure(j, &base) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(j, &w, &h) == KDC_INFO_READY && w == 20 && h == 20);
        std::vector<uint8_t> whole(20 * 80);
        CHECK(kdc_decoder_read(j, whole.data(), whole.size(), 80, 20, &rows) == KDC_FRAME_DONE && rows == 20);
        CHECK(uniform_constant(whole, 20, 20, jpeg_constant));
        kdc_decoder_free(j);
    }
    // max_width 5 on 20×20: n = 2 of 8 (libjpeg 1/4), ceil(20*2/8) = 5 →
    // {5,5}, the same constant — no overflow under sanitizers.
    {
        kdc_decoder* j = open_image((std::string(test_data) + "/images/jpeg.20x20.jpeg").c_str());
        const kdc_output quarter{0, 5, 0, 0};
        CHECK(kdc_decoder_configure(j, &quarter) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(j, &w, &h) == KDC_INFO_READY && w == 5 && h == 5);
        std::vector<uint8_t> scaled(5 * 20);
        CHECK(kdc_decoder_read(j, scaled.data(), scaled.size(), 20, 5, &rows) == KDC_FRAME_DONE && rows == 5);
        uint8_t c[4] = {};
        CHECK(uniform_constant(scaled, 5, 5, c));
        CHECK(std::memcmp(c, jpeg_constant, 4) == 0);
        kdc_decoder_free(j);
    }
    // max_width 2 on 20×20: the granularity floor — nothing fits even at
    // 1/8 (3 > 2), the finest scale {3,3} is delivered, same constant.
    {
        kdc_decoder* j = open_image((std::string(test_data) + "/images/jpeg.20x20.jpeg").c_str());
        const kdc_output tiny{0, 2, 0, 0};
        CHECK(kdc_decoder_configure(j, &tiny) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(j, &w, &h) == KDC_INFO_READY && w == 3 && h == 3);
        std::vector<uint8_t> scaled(3 * 12);
        CHECK(kdc_decoder_read(j, scaled.data(), scaled.size(), 12, 3, &rows) == KDC_FRAME_DONE && rows == 3);
        uint8_t c[4] = {};
        CHECK(uniform_constant(scaled, 3, 3, c));
        CHECK(std::memcmp(c, jpeg_constant, 4) == 0);
        kdc_decoder_free(j);
    }
    // WebP 20×20 solid lossless: use_scaling exact fit 1/2 → {10,10} — the
    // EXACT encoded colour — and premultiplied=1 through the same native
    // scaled path (opaque source: premultiplication is the identity).
    const uint8_t webp_constant[4] = {52, 130, 200, 255};
    for (int premul = 0; premul <= 1; ++premul) {
        kdc_decoder* s = open_image((std::string(test_data) + "/images/webp.20x20.webp").c_str());
        const kdc_output half{0, 10, 0, premul};
        CHECK(kdc_decoder_configure(s, &half) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(s, &w, &h) == KDC_INFO_READY && w == 10 && h == 10);
        std::vector<uint8_t> scaled(10 * 40);
        CHECK(kdc_decoder_read(s, scaled.data(), scaled.size(), 40, 10, &rows) == KDC_FRAME_DONE && rows == 10);
        uint8_t c[4] = {};
        CHECK(uniform_constant(scaled, 10, 10, c));
        CHECK(std::memcmp(c, webp_constant, 4) == 0);
        kdc_decoder_free(s);
    }
    {
        kdc_decoder* s = open_image((std::string(test_data) + "/images/webp.20x20.webp").c_str());
        CHECK(kdc_decoder_configure(s, &base) == KDC_INFO_READY);
        std::vector<uint8_t> whole(20 * 80);
        CHECK(kdc_decoder_read(s, whole.data(), whole.size(), 80, 20, &rows) == KDC_FRAME_DONE && rows == 20);
        uint8_t c[4] = {};
        CHECK(uniform_constant(whole, 20, 20, c));
        CHECK(std::memcmp(c, webp_constant, 4) == 0);
        kdc_decoder_free(s);
    }
}

/* Region and scale request validation (task 4): a rect outside the
 * encoded image, a non-positive rect, an origin without a rect and a
 * negative bound are refused with KDC_INVALID_ARGUMENT — and a refused
 * configure leaves the session usable for a whole-image read. */
static void region_requests_are_validated(const char* test_data) {
    // images/jpeg.rgb.jpeg: 6 × 2 encoded.
    kdc_decoder* d = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    const kdc_output past_width{0, 0, 0, 0, 5, 0, 2, 2};    // 5 + 2 > 6
    const kdc_output past_height{0, 0, 0, 0, 0, 1, 6, 2};   // 1 + 2 > 2
    const kdc_output negative_x{0, 0, 0, 0, -1, 0, 2, 2};
    const kdc_output negative_y{0, 0, 0, 0, 0, -1, 2, 2};
    const kdc_output zero_width{0, 0, 0, 0, 1, 0, 0, 2};
    const kdc_output zero_height{0, 0, 0, 0, 1, 0, 2, 0};
    const kdc_output origin_without_rect{0, 0, 0, 0, 1, 1, 0, 0};
    const kdc_output negative_bound{0, -1, 0, 0};
    CHECK(kdc_decoder_configure(d, &past_width) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &past_height) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &negative_x) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &negative_y) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &zero_width) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &zero_height) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &origin_without_rect) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(d, &negative_bound) == KDC_INVALID_ARGUMENT);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    uint8_t buf[48] = {};
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, buf, sizeof buf, 24, 2, &rows) == KDC_FRAME_DONE && rows == 2);
    kdc_decoder_free(d);
    // A read whose max_rows cannot cover the region height is refused and
    // leaves the caller's buffer (and *rows) untouched: no partial delivery.
    {
        kdc_decoder* r = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
        const kdc_output crop{0, 0, 0, 0, 0, 0, 6, 2};  // whole image as the region: height 2
        CHECK(kdc_decoder_configure(r, &crop) == KDC_INFO_READY);
        std::vector<uint8_t> untouched(48, 0x5a);
        rows = 99;
        CHECK(kdc_decoder_read(r, untouched.data(), untouched.size(), 24, 1, &rows) == KDC_INVALID_ARGUMENT);
        CHECK(rows == 99);
        CHECK(untouched == std::vector<uint8_t>(48, 0x5a));
        kdc_decoder_free(r);
    }
}

/* Pre-EOF row streaming (spec §6.2, decision D6: JPEG baseline oui, PNG
 * oui): a session fed byte-wise serves rows from the live decode BEFORE
 * eof — at most max_rows per read, resuming after the previous read, with
 * KDC_ROWS while rows flow, KDC_NEED_INPUT when the ring is exhausted and
 * the decode suspended, KDC_FRAME_DONE once the frame is complete and
 * fully delivered. The assembled bytes equal the whole-file one-pass
 * read, and the flow is genuinely incremental (a NEED_INPUT state is
 * observed before the final row). */
static void rows_stream_before_eof(const char* test_data) {
    for (const char* name : {"images/jpeg.rgb.jpeg", "images/png.rgba.png"}) {
        const std::string path = std::string(test_data) + "/" + name;
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(!file.empty());
        // Reference: whole file, one-pass read.
        kdc_decoder* ref = kdc_decoder_new();
        CHECK(ref != nullptr);
        CHECK(kdc_decoder_push(ref, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(ref);
        kdc_info ref_info{};
        CHECK(kdc_decoder_info(ref, &ref_info) == KDC_INFO_READY);
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(ref, &base) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(ref_info.width) * 4;
        std::vector<uint8_t> ref_pixels(stride * static_cast<size_t>(ref_info.height), 0);
        int32_t ref_rows = 0;
        CHECK(kdc_decoder_read(ref, ref_pixels.data(), ref_pixels.size(), stride,
                               ref_info.height, &ref_rows) == KDC_FRAME_DONE);
        kdc_decoder_free(ref);
        // Streaming: byte-wise pushes; once the info is READY, the session
        // is configured and reads deliver one row at a time, driven to the
        // dry state after every byte.
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        std::vector<uint8_t> streamed(stride * static_cast<size_t>(ref_info.height), 0);
        int32_t assembled_rows = 0;
        bool ready = false;
        bool saw_need_input = false;
        int32_t rows = -1;
        size_t offset = 0;
        while (offset < file.size()) {
            CHECK(kdc_decoder_push(d, file.data() + offset, 1) == KDC_NEED_INPUT);
            ++offset;
            kdc_info now{};
            if (!ready) {
                if (kdc_decoder_info(d, &now) == KDC_INFO_READY) {
                    ready = true;
                    CHECK(now.width == ref_info.width && now.height == ref_info.height);
                    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
                }
                continue;
            }
            for (int round = 0; round < 8; ++round) {
                rows = -1;
                const size_t done = stride * static_cast<size_t>(assembled_rows);
                const kdc_status st = kdc_decoder_read(d, streamed.data() + done,
                                                       streamed.size() - done, stride, 1, &rows);
                if (st == KDC_NEED_INPUT) {
                    CHECK(rows == 0);
                    saw_need_input = true;
                    break;
                }
                if (st == KDC_ROWS || st == KDC_FRAME_DONE) {
                    CHECK(rows == 1);  // one row per call, the verdict with the last
                    ++assembled_rows;
                    if (st == KDC_FRAME_DONE) { offset = file.size(); break; }
                    continue;
                }
                std::fprintf(stderr, "stream status %d rows %d assembled %d of %d\n",
                             st, rows, assembled_rows, ref_info.height);
                CHECK(false);  // no other status mid-stream
            }
        }
        CHECK(ready);             // the headers are READY well before EOF
        CHECK(saw_need_input);    // the incremental decode really suspends
        CHECK(assembled_rows == ref_info.height);  // the whole frame crossed pre-EOF
        CHECK(streamed == ref_pixels);  // byte-identical to the one-pass read
        // Terminal repetition at EOF: the completed frame repeats its
        // verdict with *rows = 0.
        kdc_decoder_eof(d);
        kdc_info at_eof{};
        CHECK(kdc_decoder_info(d, &at_eof) == KDC_INFO_READY);
        CHECK(at_eof.format == ref_info.format && at_eof.width == ref_info.width &&
              at_eof.height == ref_info.height);
        rows = -1;
        CHECK(kdc_decoder_read(d, streamed.data(), streamed.size(), stride, 1, &rows) ==
              KDC_FRAME_DONE);
        CHECK(rows == 0);
        kdc_decoder_free(d);
    }
}

/* Streaming at end of stream converges on the whole-frame read: a regime
 * entered before EOF (rows delivered pre-EOF) drains the remaining rows
 * after EOF with the same verdict and the same bytes as the whole-frame
 * one-pass read of the same file — for a truncated JPEG (engine rows
 * beyond the suspension are the zero fill), a truncated PNG (partial
 * Adam7 pixels included) and a complete PNG. */
static void streaming_at_eof_matches_whole_frame(const char* test_data) {
    int32_t rows = 0;
    const kdc_output base{0, 0, 0, 0};
    for (const char* name : {"images/jpeg.truncated.jpeg", "images/png.truncated.png",
                             "png-task5/interlace-truncate-43.png", "images/png.rgba.png",
                             "images/jpeg.progressive.jpeg"}) {
        const std::string path = std::string(test_data) + "/" + name;
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(!file.empty());
        // Regime A: whole file, one-pass read (the pre-streaming contract).
        kdc_status a_read = KDC_NEED_INPUT;
        kdc_info a_info{};
        std::vector<uint8_t> a_pixels;
        int32_t a_rows = 0;
        {
            kdc_decoder* a = kdc_decoder_new();
            CHECK(a != nullptr);
            CHECK(kdc_decoder_push(a, file.data(), file.size()) == KDC_NEED_INPUT);
            kdc_decoder_eof(a);
            a_read = kdc_decoder_info(a, &a_info);
            if (a_read == KDC_INFO_READY) {
                CHECK(kdc_decoder_configure(a, &base) == KDC_INFO_READY);
                const size_t stride = static_cast<size_t>(a_info.width) * 4;
                a_pixels.assign(stride * static_cast<size_t>(a_info.height), 0);
                a_read = kdc_decoder_read(a, a_pixels.data(), a_pixels.size(), stride,
                                          a_info.height, &a_rows);
            }
            kdc_decoder_free(a);
        }
        if (a_read != KDC_INFO_READY) continue;  // a failed open: regime B pins nothing here
        // Regime B: byte-wise feed, pre-EOF reads one row at a time, then
        // EOF and the remaining rows.
        kdc_decoder* b = kdc_decoder_new();
        CHECK(b != nullptr);
        const size_t stride = static_cast<size_t>(a_info.width) * 4;
        std::vector<uint8_t> b_pixels(stride * static_cast<size_t>(a_info.height), 0);
        int32_t delivered = 0;
        bool ready = false;
        size_t offset = 0;
        while (offset < file.size()) {
            const size_t take = offset + 7 <= file.size() ? 7 : file.size() - offset;
            CHECK(kdc_decoder_push(b, file.data() + offset, take) == KDC_NEED_INPUT);
            offset += take;
            kdc_info now{};
            if (!ready && kdc_decoder_info(b, &now) == KDC_INFO_READY) {
                ready = true;
                CHECK(kdc_decoder_configure(b, &base) == KDC_INFO_READY);
                for (int round = 0; round < 8; ++round) {
                    rows = -1;
                    const kdc_status st = kdc_decoder_read(b, b_pixels.data() + stride * static_cast<size_t>(delivered),
                                                           b_pixels.size() - stride * static_cast<size_t>(delivered),
                                                           stride, 1, &rows);
                    if (st == KDC_NEED_INPUT || st == KDC_FRAME_DONE) break;
                    CHECK(st == KDC_ROWS && rows == 1);
                    ++delivered;
                }
            }
        }
        CHECK(ready);
        kdc_decoder_eof(b);
        // Drain: reads deliver the remaining rows under the settled
        // verdict, then repeat it with *rows = 0.
        kdc_status b_read = KDC_NEED_INPUT;
        for (int round = 0; round <= a_info.height; ++round) {
            rows = -1;
            const int32_t before = delivered;
            b_read = kdc_decoder_read(b, b_pixels.data() + stride * static_cast<size_t>(delivered),
                                      b_pixels.size() - stride * static_cast<size_t>(delivered),
                                      stride, 1, &rows);
            if (rows > 0) {
                ++delivered;
                continue;
            }
            break;  // verdict settled and fully delivered
        }
        CHECK(delivered == a_info.height);  // the whole buffer crossed the regime
        CHECK(b_read == a_read);            // the same verdict as the whole-frame read
        CHECK(b_pixels == a_pixels);        // the same bytes
        kdc_decoder_free(b);
    }
}

/* A progressive JPEG truncated BEFORE the first completed scan (the first
 * scan's entropy data cut short after its complete header) settles
 * TRUNCATED at end of stream — the engine's own verdict over the same
 * prefix (no scan ever completed: nothing can render, zero rows over the
 * staging's zero fill). The streaming decode must not enter
 * jpeg_read_scanlines without a jpeg_start_output: libjpeg refuses the
 * buffered-image state there (JERR_BAD_STATE), which used to surface as a
 * CORRUPT the engine never gives. Pinned in regime B: the read entered
 * before end of stream (a suspension — no scan completes pre-EOF), EOF
 * settles the frame, and the settled delivery equals the whole-frame
 * read's bytes. */
static void progressive_truncated_pre_eof_is_truncated(const char* test_data) {
    const std::vector<uint8_t> file =
        read_file((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str());
    CHECK(file.size() > 300);
    /* The first scan's span: the first SOS marker and its segment, then
     * entropy data up to the next stand-alone marker. Cut one entropy byte
     * in — the SOS header is complete (the header verdict is READY, the
     * regime runs), no scan can complete (last_scan == 0 at end of
     * stream). */
    size_t sos = 0;
    for (size_t i = 2; i + 1 < file.size(); ++i)
        if (file[i] == 0xff && file[i + 1] == 0xda) { sos = i; break; }
    CHECK(sos != 0);
    size_t cut = 0;
    if (sos != 0) {
        const size_t length = static_cast<size_t>(file[sos + 2]) * 256u + file[sos + 3];
        const size_t entropy = sos + 2 + length;  // first entropy byte
        size_t j = entropy;
        while (j + 1 < file.size() &&
               !(file[j] == 0xff && file[j + 1] != 0x00 &&
                 !(file[j + 1] >= 0xd0 && file[j + 1] <= 0xd7)))
            ++j;
        CHECK(j > entropy);  // the scan carries entropy data at all
        cut = entropy + 1;
        CHECK(cut < j);      // inside the first scan, before its completion
    }
    if (cut == 0) return;    // marker walk failed above (CHECKs fired)
    const std::vector<uint8_t> prefix(file.begin(),
                                      file.begin() + static_cast<ptrdiff_t>(cut));
    // Regime A: the engine's verdict over the same prefix.
    kdc_status a_read = KDC_NEED_INPUT;
    kdc_info a_info{};
    std::vector<uint8_t> a_pixels;
    int32_t a_rows = -1;
    {
        kdc_decoder* a = kdc_decoder_new();
        CHECK(a != nullptr);
        CHECK(kdc_decoder_push(a, prefix.data(), prefix.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(a);
        const kdc_status open = kdc_decoder_info(a, &a_info);
        CHECK(open == KDC_INFO_READY);
        if (open == KDC_INFO_READY) {
            const kdc_output base{0, 0, 0, 0};
            CHECK(kdc_decoder_configure(a, &base) == KDC_INFO_READY);
            const size_t stride = static_cast<size_t>(a_info.width) * 4;
            a_pixels.assign(stride * static_cast<size_t>(a_info.height), 0);
            a_read = kdc_decoder_read(a, a_pixels.data(), a_pixels.size(), stride,
                                      a_info.height, &a_rows);
        }
        kdc_decoder_free(a);
    }
    CHECK(a_read == KDC_TRUNCATED);   // the engine: IncompleteInput, not a data error
    CHECK(a_rows == 0);               // zero rows rendered (no complete scan)
    if (a_read != KDC_TRUNCATED) return;
    // Regime B: byte-wise feed, the read entered BEFORE end of stream.
    kdc_decoder* b = kdc_decoder_new();
    CHECK(b != nullptr);
    const size_t stride = static_cast<size_t>(a_info.width) * 4;
    std::vector<uint8_t> b_pixels(stride * static_cast<size_t>(a_info.height), 0x5a);
    const kdc_output base{0, 0, 0, 0};
    size_t offset = 0;
    bool ready = false;
    while (offset < prefix.size()) {
        CHECK(kdc_decoder_push(b, prefix.data() + offset, 1) == KDC_NEED_INPUT);
        ++offset;
        kdc_info now{};
        if (!ready && kdc_decoder_info(b, &now) == KDC_INFO_READY) {
            ready = true;
            CHECK(kdc_decoder_configure(b, &base) == KDC_INFO_READY);
            int32_t rows = -1;
            // The progressive decode suspends before end of stream: no
            // scan has completed, so no row can render yet.
            CHECK(kdc_decoder_read(b, b_pixels.data(), b_pixels.size(),
                                   stride, 1, &rows) == KDC_NEED_INPUT);
            CHECK(rows == 0);
        }
    }
    CHECK(ready);
    kdc_decoder_eof(b);
    int32_t rows = -1;
    const kdc_status b_read = kdc_decoder_read(b, b_pixels.data(), b_pixels.size(),
                                               stride, a_info.height, &rows);
    CHECK(b_read == KDC_TRUNCATED);        // the engine's verdict — never CORRUPT
    CHECK(rows == a_info.height);          // the settled delivery writes the whole frame
    CHECK(b_pixels == a_pixels);           // the regime-A bytes (zero-filled staging)
    rows = -1;
    CHECK(kdc_decoder_read(b, b_pixels.data(), b_pixels.size(),
                           stride, 1, &rows) == KDC_TRUNCATED);  // verdict repeats
    CHECK(rows == 0);
    kdc_decoder_free(b);
}

/* The engine's color-space gate holds in the streaming decode: a CMYK/YCCK
 * JPEG passes the open verdict (the engine opens CMYK fine — KDC_INFO_READY)
 * but cannot convert to RGBA. The engine refuses it at read time with
 * InvalidConversion (KDC_UNSUPPORTED — cmyk_writes_nothing's regime-A pin);
 * the streaming decode must refuse identically, at the same point of the
 * protocol (between read_header and start_decompress): libjpeg's own
 * conversion refusal (JERR_CONVERSION_NOTIMPL) would otherwise surface as
 * a generic data error (KDC_CORRUPT). A refusal writes nothing, and the
 * same verdict leads through end of stream (the same bytes decide). */
static void cmyk_streams_as_unsupported(const char* test_data) {
    const std::vector<uint8_t> file =
        read_file((std::string(test_data) + "/images/jpeg.cmyk.jpeg").c_str());
    CHECK(!file.empty());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);  // the open verdict passes
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    std::vector<uint8_t> buf(48, 0x5a);
    const std::vector<uint8_t> intact(buf);
    int32_t rows = -1;
    // Regime B: the read runs BEFORE end of stream — the gate fires in the
    // streaming decode (KDC_UNSUPPORTED, nothing written).
    CHECK(kdc_decoder_read(d, buf.data(), buf.size(), 24, 2, &rows) == KDC_UNSUPPORTED);
    CHECK(rows == 0);
    CHECK(buf == intact);
    // The refusal leads through end of stream, unchanged.
    kdc_decoder_eof(d);
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    rows = -1;
    CHECK(kdc_decoder_read(d, buf.data(), buf.size(), 24, 2, &rows) == KDC_UNSUPPORTED);
    CHECK(rows == 0);
    CHECK(buf == intact);
    kdc_decoder_free(d);
}

/* End-of-stream calls that precede the first read (info here; profile/
 * configure/output_size/frame/planes go through the same ensure_open) must
 * not cost the streaming decode its input: the JPEG stream settles its
 * stable copy before the open releases the ring, so the post-EOF read
 * drains the complete frame — byte-identical to the whole-file one-pass
 * read. Without the settle, the release dropped the ring's unconsumed
 * bytes and the valid frame rendered TRUNCATED short of its rows. */
static void post_eof_info_and_read_agree(const char* test_data) {
    const std::vector<uint8_t> file =
        read_file((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    CHECK(!file.empty());
    // Reference: the whole-file one-pass read.
    std::vector<uint8_t> ref_pixels;
    int32_t width = 0, height = 0;
    {
        kdc_decoder* r = kdc_decoder_new();
        CHECK(r != nullptr);
        CHECK(kdc_decoder_push(r, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(r);
        kdc_info info{};
        CHECK(kdc_decoder_info(r, &info) == KDC_INFO_READY);
        width = info.width;
        height = info.height;
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(r, &base) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(info.width) * 4;
        ref_pixels.assign(stride * static_cast<size_t>(info.height), 0);
        int32_t rows = 0;
        CHECK(kdc_decoder_read(r, ref_pixels.data(), ref_pixels.size(), stride,
                               info.height, &rows) == KDC_FRAME_DONE);
        kdc_decoder_free(r);
    }
    // Regime B: byte-wise feed, entered before EOF with one read (the
    // frame cannot complete there: no entropy bytes have arrived at READY).
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    const size_t stride = static_cast<size_t>(width) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(height), 0);
    int32_t delivered = 0;
    bool ready = false;
    size_t offset = 0;
    while (offset < file.size()) {
        CHECK(kdc_decoder_push(d, file.data() + offset, 1) == KDC_NEED_INPUT);
        ++offset;
        kdc_info now{};
        if (!ready && kdc_decoder_info(d, &now) == KDC_INFO_READY) {
            ready = true;
            const kdc_output base{0, 0, 0, 0};
            CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
            int32_t rows = -1;
            const kdc_status st = kdc_decoder_read(d, pixels.data(), pixels.size(),
                                                   stride, 1, &rows);
            CHECK(st == KDC_NEED_INPUT && rows == 0);
        }
    }
    CHECK(ready);
    kdc_decoder_eof(d);
    // The post-EOF info runs ensure_open FIRST (the ring is released); the
    // read must still drain the complete frame.
    kdc_info at_eof{};
    CHECK(kdc_decoder_info(d, &at_eof) == KDC_INFO_READY);
    CHECK(at_eof.format == KDC_FORMAT_JPEG && at_eof.width == width &&
          at_eof.height == height);
    kdc_status read = KDC_NEED_INPUT;
    for (int round = 0; round <= height + 1 && read != KDC_FRAME_DONE; ++round) {
        int32_t rows = -1;
        read = kdc_decoder_read(d, pixels.data() + stride * static_cast<size_t>(delivered),
                                pixels.size() - stride * static_cast<size_t>(delivered),
                                stride, 1, &rows);
        CHECK(rows == 0 || rows == 1);
        delivered += rows;
    }
    CHECK(read == KDC_FRAME_DONE);
    CHECK(delivered == height);
    CHECK(pixels == ref_pixels);   // byte-identical to the whole-file read
    kdc_decoder_free(d);
}

/* A truncated INTERLACED PNG delivers the partial Adam7 pixels of every
 * touched row in the streaming regime: at end of stream the settled
 * TRUNCATED verdict leads the WHOLE canvas across (the whole-frame
 * contract — the decoded rows, the partial pixels of the touched rows and
 * the prefill beyond), instead of stopping at the final-pass row count.
 * The regime-A buffer below is the corpus's golden content for this
 * fixture (png/interlace-truncate-50, pinned byte-for-byte by the corpus
 * harness); the streaming delivery must equal it. */
static void truncated_png_delivers_partial_adam7(const char* test_data) {
    const std::string path =
        std::string(test_data) + "/png-task5/interlace-truncate-50.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(file.size() == 50);   // the name IS the size (the corpus family pin)
    // Regime A: the golden-pinned bytes.
    kdc_status a_read = KDC_NEED_INPUT;
    kdc_info a_info{};
    std::vector<uint8_t> a_pixels;
    int32_t a_rows = -1;
    {
        kdc_decoder* a = kdc_decoder_new();
        CHECK(a != nullptr);
        CHECK(kdc_decoder_push(a, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(a);
        const kdc_status open = kdc_decoder_info(a, &a_info);
        CHECK(open == KDC_INFO_READY);
        if (open == KDC_INFO_READY) {
            const kdc_output base{0, 0, 0, 0};
            CHECK(kdc_decoder_configure(a, &base) == KDC_INFO_READY);
            const size_t stride = static_cast<size_t>(a_info.width) * 4;
            a_pixels.assign(stride * static_cast<size_t>(a_info.height), 0);
            a_read = kdc_decoder_read(a, a_pixels.data(), a_pixels.size(), stride,
                                      a_info.height, &a_rows);
        }
        kdc_decoder_free(a);
    }
    CHECK(a_read == KDC_TRUNCATED);
    CHECK(a_rows == 0);   // no FINAL-pass row completed: the partial pixels
                          // are Adam7 pass data — exactly what must cross
    if (a_read != KDC_TRUNCATED) return;
    // Regime B: byte-wise feed, entered before EOF, then the settled drain.
    kdc_decoder* b = kdc_decoder_new();
    CHECK(b != nullptr);
    const size_t stride = static_cast<size_t>(a_info.width) * 4;
    std::vector<uint8_t> b_pixels(stride * static_cast<size_t>(a_info.height), 0x5a);
    const kdc_output base{0, 0, 0, 0};
    size_t offset = 0;
    bool ready = false;
    while (offset < file.size()) {
        const size_t take = offset + 7 <= file.size() ? 7 : file.size() - offset;
        CHECK(kdc_decoder_push(b, file.data() + offset, take) == KDC_NEED_INPUT);
        offset += take;
        kdc_info now{};
        if (!ready && kdc_decoder_info(b, &now) == KDC_INFO_READY) {
            ready = true;
            CHECK(kdc_decoder_configure(b, &base) == KDC_INFO_READY);
            int32_t rows = -1;
            // The IDAT payload has barely started: nothing to deliver yet.
            CHECK(kdc_decoder_read(b, b_pixels.data(), b_pixels.size(),
                                   stride, 1, &rows) == KDC_NEED_INPUT);
            CHECK(rows == 0);
        }
    }
    CHECK(ready);
    kdc_decoder_eof(b);
    int32_t rows = -1;
    const kdc_status b_read = kdc_decoder_read(b, b_pixels.data(), b_pixels.size(),
                                               stride, a_info.height, &rows);
    CHECK(b_read == KDC_TRUNCATED);
    CHECK(rows == a_info.height);   // the whole canvas crossed, partial rows included
    CHECK(b_pixels == a_pixels);    // the partial Adam7 pixels, byte for byte
    kdc_decoder_free(b);
}

/* A read rejected on its ARGUMENTS before end of stream must not flip the
 * end-of-stream regime: the streaming flag moves PAST the validation, so
 * the at-EOF read takes the whole-frame contract (max_rows must cover the
 * frame — KDC_INVALID_ARGUMENT otherwise), not a streaming drain of a
 * regime the caller never entered. */
static void rejected_read_keeps_whole_frame_at_eof(const char* test_data) {
    const std::vector<uint8_t> file =
        read_file((std::string(test_data) + "/images/png.rgba.png").c_str());
    CHECK(!file.empty());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    size_t offset = 0;
    bool ready = false;
    kdc_info info{};
    while (offset < file.size()) {
        CHECK(kdc_decoder_push(d, file.data() + offset, 1) == KDC_NEED_INPUT);
        ++offset;
        if (!ready && kdc_decoder_info(d, &info) == KDC_INFO_READY) {
            ready = true;
            const kdc_output base{0, 0, 0, 0};
            CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
            uint8_t scratch[4] = {};
            int32_t rows = -1;
            // Rejected on its stride (too small for one row) ...
            CHECK(kdc_decoder_read(d, scratch, sizeof scratch, 3, 1, &rows) ==
                  KDC_INVALID_ARGUMENT);
            // ... and on its size against max_rows (nothing written).
            CHECK(kdc_decoder_read(d, scratch, sizeof scratch, 24, 2, &rows) ==
                  KDC_INVALID_ARGUMENT);
        }
    }
    CHECK(ready);
    kdc_decoder_eof(d);
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    int32_t rows = -1;
    uint8_t one_row[24] = {};
    // The whole-frame contract, not a streaming drain of an unentered
    // regime: max_rows below the frame height is refused.
    CHECK(kdc_decoder_read(d, one_row, sizeof one_row, 24, 1, &rows) ==
          KDC_INVALID_ARGUMENT);
    kdc_decoder_free(d);
}

/* A corrupt HEADER settles the verdict BEFORE end of stream and the
 * verdict is sticky: a header libjpeg rejects (a corrupted SOF precision;
 * the corpus zero-width fixture, refused by the engine's open) reports
 * the same mapped status pre-EOF as the end-of-stream open of the same
 * bytes, on every later call. A truncated HEADER, by contrast, is a
 * suspension, not a verdict: pre-EOF the session keeps asking for input
 * (README's streaming claim, pinned both ways). */
static void jpeg_corrupt_header_is_sticky_pre_eof(const char* test_data) {
    const std::vector<uint8_t> clean = read_file((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    CHECK(clean.size() > 40);
    // Corrupt the SOF0 precision byte (FF C0 <len 2> <precision>): 12-bit
    // precision parses fine (the 12-bit tables are linked) but the engine's
    // open refuses it — the definitive InvalidInput lands at the verdict,
    // before end of stream, byte-wise.
    std::vector<uint8_t> corrupt = clean;
    size_t sof = 0;
    for (size_t i = 2; i + 1 < clean.size(); ++i)
        if (clean[i] == 0xff && clean[i + 1] == 0xc0) { sof = i; break; }
    CHECK(sof != 0);
    corrupt[sof + 4] = 12;
    kdc_decoder* ref = kdc_decoder_new();
    CHECK(ref != nullptr);
    CHECK(kdc_decoder_push(ref, corrupt.data(), corrupt.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(ref);
    kdc_info info{};
    const kdc_status at_eof = kdc_decoder_info(ref, &info);
    CHECK(at_eof == KDC_CORRUPT);
    kdc_decoder_free(ref);
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    bool pre_eof_verdict = false;
    kdc_status pre_status = KDC_NEED_INPUT;
    for (size_t i = 0; i < corrupt.size(); ++i) {
        CHECK(kdc_decoder_push(d, corrupt.data() + i, 1) == KDC_NEED_INPUT);
        kdc_status st = kdc_decoder_info(d, &info);
        if (st != KDC_NEED_INPUT) {
            pre_eof_verdict = true;
            pre_status = st;
            break;
        }
    }
    CHECK(pre_eof_verdict);
    CHECK(pre_status == at_eof);  // the same bytes decide both
    kdc_info again{};
    CHECK(kdc_decoder_info(d, &again) == pre_status);      // sticky
    uint8_t scratch[16] = {};
    size_t written = 0;
    CHECK(kdc_decoder_profile(d, scratch, sizeof scratch, &written) == pre_status);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == pre_status);
    int32_t rows = -1;
    CHECK(kdc_decoder_read(d, scratch, sizeof scratch, 16, 1, &rows) == pre_status);
    // And the end-of-stream verdict is the same one.
    kdc_decoder_eof(d);
    CHECK(kdc_decoder_info(d, &info) == pre_status);
    kdc_decoder_free(d);
    // The corpus's own zero-width fixture: refused at the open verdict,
    // sticky before EOF alike.
    const std::vector<uint8_t> zero = read_file((std::string(test_data) + "/jpeg-task6/zero-width.jpg").c_str());
    CHECK(!zero.empty());
    kdc_decoder* z = kdc_decoder_new();
    CHECK(z != nullptr);
    pre_eof_verdict = false;
    for (size_t i = 0; i < zero.size(); ++i) {
        CHECK(kdc_decoder_push(z, zero.data() + i, 1) == KDC_NEED_INPUT);
        kdc_status st = kdc_decoder_info(z, &info);
        if (st != KDC_NEED_INPUT) { pre_eof_verdict = true; pre_status = st; break; }
    }
    CHECK(pre_eof_verdict);
    CHECK(pre_status == KDC_CORRUPT);
    kdc_decoder_eof(z);
    CHECK(kdc_decoder_info(z, &info) == pre_status);
    kdc_decoder_free(z);
    // Contrast: a truncated HEADER is a suspension, never a verdict — the
    // session keeps asking for input until EOF, which settles TRUNCATED.
    const std::vector<uint8_t> cut(corrupt.begin(), corrupt.begin() + 20);  // mid APP0
    kdc_decoder* t = kdc_decoder_new();
    CHECK(t != nullptr);
    CHECK(kdc_decoder_push(t, cut.data(), cut.size()) == KDC_NEED_INPUT);
    for (int i = 0; i < 3; ++i)
        CHECK(kdc_decoder_info(t, &info) == KDC_NEED_INPUT);
    kdc_decoder_eof(t);
    CHECK(kdc_decoder_info(t, &info) == KDC_TRUNCATED);
    kdc_decoder_free(t);
}

/* Lossless JPEG (SOF3) has no native scale: a scaled configure is refused
 * with KDC_UNSUPPORTED at configure (mirroring animated WebP), the
 * identity delivery stays 1/1, and the lossless decode is exact. */
static void lossless_jpeg_refuses_scale(const char* test_data) {
    const std::string path = std::string(test_data) + "/images/jpeg.lossless.jpeg";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    // SOF3 (lossless, Huffman) in the fixture.
    bool sof3 = false;
    for (size_t i = 0; i + 1 < file.size(); ++i)
        if (file[i] == 0xff && file[i + 1] == 0xc3) sof3 = true;
    CHECK(sof3);
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.format == KDC_FORMAT_JPEG && info.width == 20 && info.height == 20);
    const kdc_output half{0, 10, 0, 0};
    CHECK(kdc_decoder_configure(d, &half) == KDC_UNSUPPORTED);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    int32_t w = 0, h = 0;
    CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY && w == 20 && h == 20);
    const size_t stride = static_cast<size_t>(info.width) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(info.height), 0);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), stride, info.height, &rows) ==
          KDC_FRAME_DONE);
    CHECK(rows == 20);
    // Lossless is exact: the solid fixture decodes to its encoded colour.
    for (size_t i = 0; i < pixels.size(); i += 4)
        CHECK(pixels[i] == 52 && pixels[i + 1] == 130 && pixels[i + 2] == 200 && pixels[i + 3] == 255);
    kdc_decoder_free(d);
}

/* The profile is stream metadata (spec §6.2): served BEFORE end of stream
 * once its bytes are complete in the stream — the JPEG APP2 set at SOS
 * (jpeg.icc.split.jpeg: the profile spans APP2 segments), the PNG iCCP
 * before the first IDAT — and byte-identical to the end-of-stream
 * profile. Before the headers: KDC_NEED_INPUT; frame/planes stay
 * EOF-gated. */
static void profile_is_stream_metadata(const char* test_data) {
    const std::string path = std::string(test_data) + "/images/jpeg.icc.split.jpeg";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    // Reference bytes: the end-of-stream profile.
    kdc_decoder* ref = kdc_decoder_new();
    CHECK(ref != nullptr);
    CHECK(kdc_decoder_push(ref, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(ref);
    kdc_info ref_info{};
    CHECK(kdc_decoder_info(ref, &ref_info) == KDC_INFO_READY);
    CHECK(ref_info.profile_kind == KDC_PROFILE_ICC && ref_info.profile_size > 0);
    std::vector<uint8_t> ref_icc(static_cast<size_t>(ref_info.profile_size), 0);
    size_t written = 0;
    CHECK(kdc_decoder_profile(ref, ref_icc.data(), ref_icc.size(), &written) == KDC_INFO_READY);
    CHECK(written == ref_icc.size());
    kdc_decoder_free(ref);
    // Byte-wise: the profile serves at the first READY (pre-EOF), the same
    // bytes; before the READY it is KDC_NEED_INPUT.
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    uint8_t scratch[8] = {};
    size_t probe_written = 0;
    CHECK(kdc_decoder_profile(d, scratch, sizeof scratch, &probe_written) == KDC_NEED_INPUT);
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_NEED_INPUT);  // EOF-gated by contract
    kdc_info info{};
    bool ready = false;
    for (size_t i = 0; i < file.size() && !ready; ++i) {
        CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
        if (kdc_decoder_info(d, &info) == KDC_INFO_READY) ready = true;
    }
    CHECK(ready);
    CHECK(info.profile_kind == KDC_PROFILE_ICC && info.profile_size == ref_info.profile_size);
    std::vector<uint8_t> pre_icc(static_cast<size_t>(info.profile_size), 0);
    CHECK(kdc_decoder_profile(d, pre_icc.data(), pre_icc.size(), &written) == KDC_INFO_READY);
    CHECK(written == pre_icc.size());
    CHECK(pre_icc == ref_icc);
    kdc_decoder_eof(d);
    std::vector<uint8_t> post_icc(static_cast<size_t>(info.profile_size), 0);
    CHECK(kdc_decoder_profile(d, post_icc.data(), post_icc.size(), &written) == KDC_INFO_READY);
    CHECK(post_icc == ref_icc);
    kdc_decoder_free(d);
    // PNG: the iCCP is complete before the first IDAT [D6] — the profile
    // serves at the IDAT-header READY, pre-EOF.
    const std::vector<uint8_t> png_file = read_file((std::string(test_data) + "/images/png.icc.png").c_str());
    CHECK(png_file.size() > 41);
    kdc_decoder* p = kdc_decoder_new();
    CHECK(p != nullptr);
    size_t idat = 8;
    while (idat + 8 <= png_file.size()) {
        const uint32_t length = uint32_t(png_file[idat]) << 24 | uint32_t(png_file[idat + 1]) << 16 |
                                uint32_t(png_file[idat + 2]) << 8 | png_file[idat + 3];
        if (std::memcmp(png_file.data() + idat + 4, "IDAT", 4) == 0) break;
        idat += 12 + length;
    }
    CHECK(kdc_decoder_push(p, png_file.data(), idat + 8) == KDC_NEED_INPUT);
    kdc_info pinfo{};
    CHECK(kdc_decoder_info(p, &pinfo) == KDC_INFO_READY);
    CHECK(pinfo.profile_kind == KDC_PROFILE_ICC && pinfo.profile_size == 488);
    std::vector<uint8_t> png_icc(488, 0);
    CHECK(kdc_decoder_profile(p, png_icc.data(), png_icc.size(), &written) == KDC_INFO_READY);
    CHECK(written == 488 && png_icc[0] == 0 && png_icc[1] == 0 && png_icc[2] == 1 && png_icc[3] == 0xe8);
    kdc_decoder_free(p);
}

/* The configure is served BEFORE end of stream once the info is READY
 * (spec §6.2): scale resolution and output_size work off the stream's
 * metadata, and the first pre-EOF read delivers the scaled geometry.
 * WebP keeps the whole-input path: its configure stays KDC_NEED_INPUT
 * before EOF [D6]. */
static void configure_served_before_eof(const char* test_data) {
    const std::string path = std::string(test_data) + "/images/jpeg.rgb.jpeg";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    const kdc_output half{0, 3, 0, 0}, base{0, 0, 0, 0};
    int32_t w = 0, h = 0;
    CHECK(kdc_decoder_configure(d, &base) == KDC_NEED_INPUT);  // not READY yet
    bool ready = false;
    kdc_info info{};
    for (size_t i = 0; i < file.size(); ++i) {
        CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
        if (!ready && kdc_decoder_info(d, &info) == KDC_INFO_READY) {
            ready = true;
            // The configure is served from the stream's metadata: the
            // rest of the stream is still unpushed.
            CHECK(kdc_decoder_configure(d, &half) == KDC_INFO_READY);  // scaled, pre-EOF
            CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY && w == 3 && h == 1);
            int32_t rows = -1;
            std::vector<uint8_t> nothing(12, 0);
            CHECK(kdc_decoder_read(d, nothing.data(), nothing.size(), 12, 1, &rows) == KDC_NEED_INPUT);
        }
    }
    CHECK(ready);
    std::vector<uint8_t> scaled(12, 0);
    int32_t rows = 0;
    // The whole file is now pushed: the pre-EOF read delivers the scaled
    // frame (a 6×2 at 1/2 — everything crosses before EOF).
    kdc_status st = kdc_decoder_read(d, scaled.data(), scaled.size(), 12, 1, &rows);
    while (st == KDC_NEED_INPUT) st = kdc_decoder_read(d, scaled.data(), scaled.size(), 12, 1, &rows);
    CHECK(st == KDC_FRAME_DONE && rows == 1);
    // Determinism: the same scaled bytes as a whole-file session.
    kdc_decoder* r = kdc_decoder_new();
    CHECK(r != nullptr);
    CHECK(kdc_decoder_push(r, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(r);
    kdc_info rinfo{};
    CHECK(kdc_decoder_info(r, &rinfo) == KDC_INFO_READY);
    CHECK(kdc_decoder_configure(r, &half) == KDC_INFO_READY);
    std::vector<uint8_t> again(12, 0);
    int32_t rrows = 0;
    CHECK(kdc_decoder_read(r, again.data(), again.size(), 12, rinfo.height, &rrows) == KDC_FRAME_DONE);
    CHECK(scaled == again);
    kdc_decoder_free(r);
    kdc_decoder_free(d);
    // WebP: whole input at open [D6] — the configure waits for EOF.
    const std::vector<uint8_t> webp_file = read_file((std::string(test_data) + "/images/webp.lossy.webp").c_str());
    kdc_decoder* v = kdc_decoder_new();
    CHECK(v != nullptr);
    CHECK(kdc_decoder_push(v, webp_file.data(), webp_file.size()) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_configure(v, &base) == KDC_NEED_INPUT);
    kdc_decoder_eof(v);
    CHECK(kdc_decoder_configure(v, &base) == KDC_INFO_READY);
    kdc_decoder_free(v);
}

int main(int argc, char** argv) {
    const char* test_data = argc > 1 ? argv[1] : ".";
    lifetime_is_safe();
    arguments_are_validated();
    null_arguments_are_rejected();
    frame_table_and_configure(test_data);
    profile_roundtrip(test_data);
    jpeg_planes_are_exposed(test_data);
    sessions_are_independent(test_data);
    read_repeats_terminal_status(test_data);
    webp_error_keeps_padding(test_data);
    cmyk_writes_nothing(test_data);
    animated_premul_maps_unsupported(test_data);
    reconfigure_redecodes(test_data);
    webp_resume_and_frameswitch_no_crash(test_data);
    webp_retained_rearm_is_deterministic(test_data);
    jpeg_streaming_matches_whole(test_data);
    png_streaming_matches_whole(test_data);
    png_info_arrives_at_first_idat(test_data);
    png_late_exif_is_ignored(test_data);
    png_truncation_matches_whole(test_data);
    region_crop_matches_full_decode(test_data);
    native_scaling_is_coherent(test_data);
    scaled_pixels_stay_solid(test_data);
    region_requests_are_validated(test_data);
    rows_stream_before_eof(test_data);
    streaming_at_eof_matches_whole_frame(test_data);
    progressive_truncated_pre_eof_is_truncated(test_data);
    cmyk_streams_as_unsupported(test_data);
    post_eof_info_and_read_agree(test_data);
    truncated_png_delivers_partial_adam7(test_data);
    rejected_read_keeps_whole_frame_at_eof(test_data);
    jpeg_corrupt_header_is_sticky_pre_eof(test_data);
    lossless_jpeg_refuses_scale(test_data);
    profile_is_stream_metadata(test_data);
    configure_served_before_eof(test_data);
    if (failures) std::printf("kodec_api: %d failure(s)\n", failures);
    else std::printf("kodec_api: OK\n");
    return failures ? 1 : 0;
}
