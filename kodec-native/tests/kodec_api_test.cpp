#include "kodec.h"
#include "sampled_grid.h"
#include "test_read_file.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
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

static void jpeg_planes_minimum_is_rows_times_stride(const char* test_data) {
    // <test_data>/images/jpeg.rgb.jpeg: 6 × 2, 4:2:0 — NOT a multiple of 8:
    // the strides (width_in_blocks · 8 = 8 here) exceed the line widths
    // (6 for Y, 3 for chroma), so the exact last-line minimum
    // ((rows − 1) · stride + lineWidth) and the rows · stride rule differ.
    // libjpeg IDCTs the whole 8-wide block of width_in_blocks on EVERY
    // produced row, the last valid one included, so every written row
    // occupies the whole stride: the minima are rows · stride (the plan-5
    // §12 obligation — the exact-line minimum let the last row's block
    // padding land stride − lineWidth bytes past the caller's buffer;
    // the backend's scratch row only shields rows below the image).
    kdc_decoder* d = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    kdc_planes planes{};
    CHECK(kdc_decoder_planes(d, &planes) == KDC_INFO_READY);
    CHECK(planes.stride_y == 8 && planes.stride_u == 8 && planes.stride_v == 8);
    // The exact last-line minimum — the shape the plan-5 review measured
    // overflowing (2 bytes past Y, 5 bytes past each chroma plane) — is
    // REFUSED, never silently overrun.
    {
        std::vector<uint8_t> y((static_cast<size_t>(2) - 1) * planes.stride_y + 6);
        std::vector<uint8_t> u((static_cast<size_t>(1) - 1) * planes.stride_u + 3);
        std::vector<uint8_t> v((static_cast<size_t>(1) - 1) * planes.stride_v + 3);
        CHECK(kdc_decoder_read_planes(d, y.data(), y.size(), u.data(), u.size(), v.data(), v.size()) ==
              KDC_INVALID_ARGUMENT);
    }
    // One byte short of rows · stride on any plane: refused.
    {
        std::vector<uint8_t> y(static_cast<size_t>(planes.stride_y) * 2 - 1);
        std::vector<uint8_t> u(static_cast<size_t>(planes.stride_u));
        std::vector<uint8_t> v(static_cast<size_t>(planes.stride_v));
        CHECK(kdc_decoder_read_planes(d, y.data(), y.size(), u.data(), u.size(), v.data(), v.size()) ==
              KDC_INVALID_ARGUMENT);
    }
    {
        std::vector<uint8_t> y(static_cast<size_t>(planes.stride_y) * 2);
        std::vector<uint8_t> u(static_cast<size_t>(planes.stride_u) - 1);
        std::vector<uint8_t> v(static_cast<size_t>(planes.stride_v));
        CHECK(kdc_decoder_read_planes(d, y.data(), y.size(), u.data(), u.size(), v.data(), v.size()) ==
              KDC_INVALID_ARGUMENT);
    }
    // One byte short of rows · stride on V: refused (the V refuse pin —
    // each plane's minimum is checked on its own).
    {
        std::vector<uint8_t> y(static_cast<size_t>(planes.stride_y) * 2);
        std::vector<uint8_t> u(static_cast<size_t>(planes.stride_u));
        std::vector<uint8_t> v(static_cast<size_t>(planes.stride_v) - 1);
        CHECK(kdc_decoder_read_planes(d, y.data(), y.size(), u.data(), u.size(), v.data(), v.size()) ==
              KDC_INVALID_ARGUMENT);
    }
    // rows · stride exactly: served, with NO write beyond it (the last
    // row's block padding lives INSIDE the strides).
    {
        std::vector<uint8_t> y(static_cast<size_t>(planes.stride_y) * 2);
        std::vector<uint8_t> u(static_cast<size_t>(planes.stride_u));
        std::vector<uint8_t> v(static_cast<size_t>(planes.stride_v));
        CHECK(kdc_decoder_read_planes(d, y.data(), y.size(), u.data(), u.size(), v.data(), v.size()) ==
              KDC_FRAME_DONE);
    }
    kdc_decoder_free(d);
}

static void jpeg_planes_ignore_scale_and_region(const char* test_data) {
    // The raw planes are FULL-FRAME by contract (kodec.h): the configured
    // scale and region do NOT apply — the planes always cover the whole
    // encoded image, and their geometry is the encoded size's rows · stride
    // whatever the session's output options say. Pinned: a 1/2-scale + crop
    // configure still serves the 6 × 2 plane layout.
    kdc_decoder* d = open_image((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    const kdc_output scaled_and_cropped{0, 3, 1, 0, 1, 0, 2, 1};  // 1/2 scale, crop 2 × 1 at (1, 0)
    CHECK(kdc_decoder_configure(d, &scaled_and_cropped) == KDC_INFO_READY);
    kdc_planes planes{};
    CHECK(kdc_decoder_planes(d, &planes) == KDC_INFO_READY);
    CHECK(planes.chroma == KDC_CHROMA_420 && planes.chroma_width == 3 && planes.chroma_height == 1);
    CHECK(planes.stride_y == 8 && planes.stride_u == 8 && planes.stride_v == 8);
    std::vector<uint8_t> y(static_cast<size_t>(planes.stride_y) * 2);
    std::vector<uint8_t> u(static_cast<size_t>(planes.stride_u));
    std::vector<uint8_t> v(static_cast<size_t>(planes.stride_v));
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

/* ---- CMYK/YCCK (K1): four-component JPEG decodes to RGBA through the
 * session, byte-parity with the original-oracle captures embedded below
 * (the corpus replays the same captures through expected.json). ---- */

/* The corpus row bytes of the 32x32 fixtures: 32*4 pixel bytes + the 3
 * padding bytes every non-final row carries (0x5a, like the capture). */
static constexpr size_t kCmykRowBytes = 32 * 4 + 3;
static constexpr size_t kCmykBufferSize = kCmykRowBytes * 32;

static std::vector<uint8_t> hex_golden(const char* hex, size_t full_size) {
    const size_t hex_bytes = std::strlen(hex) / 2;
    std::vector<uint8_t> out(full_size, 0x5a);
    for (size_t i = 0; i < hex_bytes; ++i) {
        const char pair[3] = {hex[2 * i], hex[2 * i + 1], 0};
        out[i] = static_cast<uint8_t>(std::strtoul(pair, nullptr, 16));
    }
    return out;  // the stripped final-row padding stays at the capture's fill
}

/* The original-oracle capture of jpeg.cmyk.adobe0 (test-data/expected.json): 4189 bytes, Success — 32 rows x 131, the last row's 0x5a padding stripped by the corpus convention. */
static const char kGoldenJpegCmykAdobe0[] =
    "5d3027ff13090dff43252fff010001ff769b88ff210f03ff231e3effcfa18fff"
    "163787ff065897ff14584fff4d0d1aff294a5eff0f3849ff4f3a8cff040302ff"
    "ce1731ff069a05ff0e2e32ff050f27ff110321ffafa68aff15081dff14130aff"
    "021516ff1c6c0fff75255cff24859eff796bb6ff200f16ffa82a41ff18180cff"
    "5a5a5a113646ff114125ff2c5b32ff3a323cff400b3dff255571ff091d1fff17"
    "0331ff00484fff29404aff757d24ffccebb4ff2d272fffbd68b8ff201b23ff2a"
    "025eff2a02aeff140a12ff565527ff6d362bff0b0103ff222929ff0b0901ff0e"
    "7f3fff000204ffc8a44bff0d632eff112524ff83a634ff614824ff717927ff06"
    "1369ff5a5a5a362623ff101490ff144a21ff6e1f97ff221c3affa37260ff0000"
    "00ff586b9bff6a7458ff7a6e06ff231e03ff1c1e1fff1c152dff2d122eff5d63"
    "4bff3a315dff122b9fff1a7162ff1a2e1cff28160cff882811ff786e62ffd59f"
    "63ff66b3b3ff502604ff030b0fff2d4c09ff216815ff5c8521ffda5173ff6516"
    "14ff279742ff5a5a5a010d1aff0a0f27ff393914ff160104ff3f2e00ff1d2325"
    "ff249ea9ff010103ff432320ff070107ff1e142bff884e30ff080806ff957f3a"
    "ff1e0954ff170506ff4d5040ffa6aa8cff16040bff1b3352ff596a45ff667b3c"
    "ffa184a5ff242e13ff70aeacff0a4b90ff212020ff103995ff07744bff1b3221"
    "ff051045ff522b09ff5a5a5abba99cff404740ff121005ff061d57ff010734ff"
    "2d8754ff271066ff4c6762ff19241dff233813ff1a0808ff120308ff7d587cff"
    "3fcab7ff02050fff7d1b09ff2d4327ff311c10ff071001ff37000fff5a2601ff"
    "373b23ff2e4406ff544702ffa5271fff041500ff030803ff082a15ff175320ff"
    "525d13ff00261fff014710ff5a5a5a5406abff370ddfff040004ff6ab849ff0a"
    "090bffc32013ff25702affcaad90ff010500ff6c3c36ffa9b6d5ff345946ff5b"
    "b507ff540d3dff12150eff620a24ff4a0f3eff91034fffdc59caff0a0505ff6a"
    "6814ff505447ff537f21ff026fe2ff2b6f7aff2e5a75ff9c75bfff2e7415ff30"
    "192aff000201ff010205ff070e04ff5a5a5a422c45ff142001ff6110a2ff2f43"
    "0effd65241ff4b1723ff6e4774ff1f101eff8605f2ff0a1f01ff4c1844ff222e"
    "02ff7f3f01ff3a7c4fff88d795ff2f1821ff0d2d1cff000000ff331079ff2459"
    "5fff48014aff030810ff030d28ff13235eff0a330cffbc7681ff565134ff0406"
    "01ff0a0d09ff645434ff88010aff70434dff5a5a5a1d0343ff878794ff790646"
    "ff067131ff464774ff4a0a3dff594035ff460976ff5c914eff091e4cff9ca581"
    "ff342b27ff1b8e39ff010612ff34899fff915d93ff0b0a0cff18570aff164b1f"
    "ff1e4a74ff0a2335ff64431fff1c5125ff0c952cff1b3a32ff192036ff0ea470"
    "ff196529ff010101ff6cc22cff2b5876ffa2032aff5a5a5a3e0871ff080b06ff"
    "7b41a2ff010001ff6f672eff1d0e20ff0c3606ff4d8f2bff8bab26ffb9059fff"
    "8b5c08ff1c2c46ff02051aff455562ff69ab8eff030202ffd60985ff1e8954ff"
    "6e8b74ff1c0814ff0f0a06ff828e3aff0f1a16ff130912ff1c191eff0b048cff"
    "1e5a88ffbe31a2ff200ed7ff1c2015ff763d15ff242f33ff5a5a5a09114fff15"
    "0438ff49564aff5b2000ff221c46ff431822ff040612ff472835ff2d4c48ff43"
    "2d29ff24532fffb0136fff3c3a28ff22ba80ff2b6a69ff5f2728ff27a68dff1b"
    "1f0fff566d23ff272f40ff090700ff1d1c2dff000c07ff1f4628ff040502ff73"
    "719aff1f6016ff222110ffb41cbaff43465fff2e654aff016584ff5a5a5a2e3c"
    "0cff828641ff0c1201ff525483ff574000ff122b42ff000000ff3d5152ff2c0e"
    "18ff011a0eff382a31ff450c37ff0e0f0bff1a2401ff6b7349ffb92150ff3069"
    "2fff120513ff1e083fff37d8a6ff79aa55ff240e2bffd57148ffbe0d1bff9180"
    "35ff2f055cff381221ff6b5a15ff9d6d38ffdb8b78ff1a4765ff9906f2ff5a5a"
    "5a0f071cff1e242fff0c2222ff151412ff294003ff070c39ffa82f51ff040a03"
    "ff45271dff050203ff342830ff636e01ff090b05ff007214ff333d29ff080916"
    "ff021f25ff632082ff092908ff3f0408ff80a318ff18224aff52a422ff2e1c08"
    "ff590c73ff85330cff010317ff95d925ff76791aff130240ff0f3e11ff012e19"
    "ff5a5a5a6fa532ff314e13ff1c041dff1c6046ff20021cff641f3eff18a085ff"
    "114732ff141239ff485e17ff0b0f18ff150e0fffd3a6e5fff123ecff0e2e0eff"
    "6a2e00ff15294dff24352cff060809ff34867eff8f182fff472607ff4f719dff"
    "2c3436ff1b9744ff110914ff060906ff013918ff435830ff216511ff211b15ff"
    "0d9b90ff5a5a5a9ed4bbffa87713ff030201ff1c0da0ff05100bffb7eb6dff32"
    "388aff8519a0ff150716ffc2919bff20ade2ff3a7828ff6f0bc2ff093726ff13"
    "0a1eff1ed88fff463d31ff5f1647ff8090bdff0b0306ff0f7d88ff7e0959ff01"
    "8954ffa545b8ff326557ff6f5a1fffde2e97ff22216dff3a0910ff000103ff03"
    "0708ff060707ff5a5a5a6ca8b5ff3c4a39ffdee652ff2d2c07ff37cfc5ff3819"
    "14ff697d06ff2a2b0bff6e3866ff112905ff976dbfffc92138ff171349ffac07"
    "79ff092995ff14371aff04062aff000000ffa083d1ff30383bff5a1c66ff070a"
    "0aff26551cff1d581bff392c21ffaf9c4fff525173ff030201ff04150eff0544"
    "33ffa708b9ff6c032bff5a5a5a550f51ff1919b0ff152a6bff406472ff559b79"
    "ff7f0681ff163211ff1d667eff2ca747ff258e0bff78538cff210319ff2c182a"
    "ff0e060cff8d472eff89253aff02020aff324702ff741911ff818e94ff2f2423"
    "ff31082cff040144ff7a8e0aff21261fff2b250cff3f034eff401c61ff010200"
    "ffaaa78cff9591a8ff501354ff5a5a5a01303dff110a14ff305d69ff000000ff"
    "4a7392ff14041bff193b0eff8f0fb3ff2f787bff6a22adff780f5eff3d7a6bff"
    "092248ff760e08ff428e8bff040002ff3f8fd4ffaa6aa7ff2e4a20ff042801ff"
    "1c1f11ff2132b8ff241f10ff030d00ff1d2100ff897e6fff264626ff6f17a0ff"
    "7b8115ff1d1315ff057793ff2f1123ff5a5a5a412857ff1a2f4bff0a4964ff03"
    "5d26ff696947ff122549ff0e0907ff1d2c3bff0e6343ff023606ff496737ff75"
    "7533ff484721ff765a47ff6c441cff115456ffc61f6eff07120cff1c111aff84"
    "0e56ff040509ff082e02ff090b0dff165611ff040100ff729ad6ff2f2704ff20"
    "2726ff133f72ff155e1bff59776cff12260bff5a5a5a0f392eff371e01ff353a"
    "47ff61696aff4d1744ff357b22ff000000ff918c05ff012d52ff901212ff400d"
    "0cff20134eff1a3623ff1c040dff132e4dffb20e47ff716069ff71094dff2e3b"
    "11ff677c4fff74918eff220e82ff7f002cff6ac062ff800d66ff3b2a49ff154a"
    "3aff587319ff293e4eff840b6cff441b49ff6a7cabff5a5a5a101201ff060204"
    "ff050b2dff0c1f1eff2a1c06ff371d13ffbe67e1ff030404ff3e3519ff070709"
    "ff341b33ff7e0e90ff0c0c03ff5a8187ff382e53ff1d1002ff11490fff72656c"
    "ff241904ff1b1414ff0d65b7ff666e6aff248f6fff21293aff223f3dff366e3f"
    "ff01250eff57d69aff5b6a73ff1f1f1fff303c21ff26382aff5a5a5a9e43c7ff"
    "464572ff1f1c12ff510238ff0f0e02ff712525ff6a2f9bff046103ff2c0518ff"
    "264a1bff0b090cff120315ffbcda55ff6a9f2dff072b0cff244884ff044d07ff"
    "150604ff0d0010ff4a3d3fff89425eff344435ff2a6a82ff0c7b69ff377069ff"
    "0d090fff01050aff3f1618ff104d3dffa29011ff071809ff83355cff5a5a5a5e"
    "73d1ff7ec538ff010301ff8c1217ff17080cffc961cbff8f7f4fff85c0afff01"
    "0b15ff5a6f41ff0119efff37450bffac15b0ff131811ff1e060fff21cf09ff18"
    "4d23ff861e38ff1ec1acff010b08ff3a3766ff573169ff4d6d8bffb3a98bff55"
    "6b2eff061341ffad5862ff85001cff07343eff030301ff03040aff10020bff5a"
    "5a5a1e1866ff3c1d1fff5ad008ff410a44ff499e50ff5d5a04ff200d16ff1403"
    "25ff3287dbff1a1c06ff364d5bffbf5374ff368e8fff8b6b9eff83a696ff400d"
    "19ff29290dff000000ffb42a54ff570111ff17571bff020703ff22130dff155e"
    "3cff243238ffa43f2bff28b6b2ff060101ff011a13ff3c4531ffd04d84ff5a3a"
    "05ff5a5a5a128160ff0b5219ff7e488fff61330affd2687fff008707ff05094e"
    "ff028389ff810141ff1f1a56ff6f619aff2c2a09ff63141cff0e0b06ffc6369c"
    "ff379e81ff0c0307ff353062ff468d08ff46a3afff324014ff2d1937ff463e10"
    "ff5035a4ff09190cff14081dff93632cff14622eff030002ff37b324ff7f3411"
    "ff023082ff5a5a5a572408ff12090dff017438ff010100ff60033bff1d1016ff"
    "033115ffde154dffb25e19ffb698b6ff610b1aff3b5c94ff723104ff005223ff"
    "85a188ff000302ff68b637ffa83b34ff6b0261ff2d0f21ff221c1bff0b6264ff"
    "29180aff020508ff130808ff38024eff7e7951ff1a38a5ff31c835ff190d14ff"
    "9f2c67ff0e2c13ff5a5a5a26185fff03525fff7d3779ff5c254cff265a4eff54"
    "0c78ff08011aff380c41ff84873fff2e142eff664141ff3431f1ff244117ffa8"
    "260aff4a426bff1b1e1cffba2048ff11020aff172511ff7b5d6bff000706ff05"
    "0208ff010503ff11287cff040606ff6c412aff3f1b59ff151012ff66552bff39"
    "0160ff6d2107ff568427ff5a5a5a2e1e16ff946e8bff196428ff045456ff3918"
    "06ffba7ee4ff000000ff1b7f6aff215b11ffa1501aff33143cff153410ff241f"
    "00ff1e281cff37034aff48113dff7610a6ff050a83ff441436ffe4e3e4ffcece"
    "d9ff556946ffaf4207ff722fadff7f9394ff041937ff0a1001ff0d2e20ff9291"
    "66ff619265ff0e102dffa00660ff5a5a5a121304ff1d110cff223739ff04230a"
    "ff101508ff2b1e2aff4d5f83ff090405ff4f4b17ff010604ff1d2d37ff489f60"
    "ff090b02ff42165aff2e3027ff141813ff293a88ff879e5aff300700ff121420"
    "ff377486ffed6f84ff0435beff071e2fff1b8b05ff70357cff1f0607ff583221"
    "ff7a4b49ff27093dff1f0134ff30423bff5a5a5ab1755aff543745ff110f07ff"
    "480e25ff162f20ff0c8c0bff5657b4ff404b46ff080034ff696021ff180f1bff"
    "090303ffbbe4b4ff614d67ff19380eff4e6677ff284a2bff331322ff070a06ff"
    "a779aeff8ba08dff324a14ff6b3473ff0b789dffa55d8bff08140aff060602ff"
    "380819ff0c384cff442410ff021f28ff199923ff5a5a5ad6960bff6a0c63ff02"
    "0102ff14c76fff19090cffbc8928ff919814ff203cb7ff121214ff98a5acff44"
    "05fdff3f3267ff960099ff55074dff12091eff8fcf76ff343d18ff351b24ff9d"
    "e5a0ff0a050aff052945ff4a2081ff132c32ff5b985cff457c0bff417665ffdb"
    "0637ff241273ff3b1224ff000303ff000402ff090c0eff5a5a5a61bb18ff433c"
    "01ffa0b5aaff321e3dff74cfceff431c58ff0c7827ff112312ff57f458ff101f"
    "08ff0b9edbff2fbfa8ff77382aff553712ff176e93ff293415ff000b1bff0000"
    "00ff6ba0b3ff372557ff194e3aff000f0dff58246aff0f375cff644250ff4f45"
    "d6ffa8b124ff060201ff111818ff145b2dff1abd43ff510457ff5a5a5a481370"
    "ff1c7838ff2361b4ff918a48ff62818bff13c146ff1d2d2aff186007ff014638"
    "ff597417ff7e0ba1ff202738ff75030fff111316ffc05e2dff697329ff050d05"
    "ff5c1056ff3552acff6a92cdff312c03ff360744ff3b112fff6e4283ff36133c"
    "ff38042eff556a0cff135663ff000101ff761484ff930846ffbc56aaff";

/* The original-oracle capture of jpeg.cmyk.ycck (test-data/expected.json): 4189 bytes, Success — 32 rows x 131, the last row's 0x5a padding stripped by the corpus convention. */
static const char kGoldenJpegCmykYcck[] =
    "254f5aff0f8153ff374942ff3bf452ff190d11ff027cc8ff5a6208ff020607ff"
    "413412ff140d07ff542933ff315d52ff5d3018ff754a38ff283212ff1b3464ff"
    "020f0dff390e3cff5f4643ffb6922eff77c81aff07090fff76ac4fff3b4597ff"
    "d1645eff501c57ff125827ff2e120aff0c0d06ff0e744aff024136ff6b6b97ff"
    "5a5a5a834a30ff783c5cff50284cff384d39ff3a5a3dff5e280bffa11809ff7e"
    "af35ff663435ff511904ff0f0957ff010002ff506146ff041304ff575756ff57"
    "970aff252d06ff5c9d69ff22215cff1a474eff06d9b0ff3f2626ff4c69ddff6f"
    "0341fff1a668ff010306ff82035aff7c0d17ff140d2cff243458ff150d59ff66"
    "5e20ff5a5a5a114851ff2c2a0dff81246eff1c370dff616843ff070b0eff2063"
    "1cff2a1c0cff140b20ff141b53ff6769a7ff757063ff617729ff2c8331ff1d1b"
    "2eff25291dff4a3f0bff60111aff6f5277ff0d0d0eff091315ff121722ff0205"
    "09ff140807ff11171aff998b83ff490898ff5d1b65ff240d46ff01110dff0d77"
    "78ff090408ff5a5a5ad97a1cffa29639ff1d217fff52cdcaff3557a5ff624d45"
    "ff180807ffdfe8b2ff21626eff48e136ff688843ff102a36ff645e82ff02143b"
    "ff6f9803ff55b7b7ff36303fff09070bff7cbd9cff7a4709ff1d1921ff070609"
    "ff0b110aff4a2c87ff190507ff3f2512ff2f3932ff171309ff73163cff6f3168"
    "ffab8b00ff01579dff5a5a5a000000ff403840ff6f7fc0ff735f29ffc4ad05ff"
    "440e2fff30351cff2c070eff6b4863ff6c4c7fff049c94ff54c29aff050706ff"
    "060102ffbdad9aff026870ff533559ff337b97ff951fdbff374e4bff2a4458ff"
    "2f2859ff392f4fff30375fff024145ffbd32dbffb23fb1ffa44c7aff730f61ff"
    "2d2548ffd11b32ff482a44ff5a5a5a152109ff060701ff0af50cff120615ff88"
    "9482ff000000ff472048ff020710ffd9b7e9ff19272aff010100ff4b263bff1d"
    "062eff069231ff544e6cff141d1bff089029ff105a2fff010401ff3da19cff1c"
    "2260ff2d2532ff341054ff040200ff541506ff511f0bff060904ff3a1b48ff3b"
    "7755ffec598bffccce86ff8518a6ff5a5a5a2b332bff826ea4ff101809ff3203"
    "96ff010405ff207f67ff133508ff458a42ff050b00ffaf37c7ff131c17ff2120"
    "28ff17314bff2e1527ff070106ff397d65ff9d0358ff86e786ff1d2512ff5e22"
    "12ff2d942affc37f00ff888059ff846909ff7f4a82ff05100eff202025ff7c2f"
    "d3ff9b869bff041c4cff081211ff073932ff5a5a5a4f6037ff13110fff163b28"
    "ff5b1d3dff191912ff273b2cff113a44ff386d15ff180c1bff655a32ff0b0715"
    "ff24364aff590341ffe8aa3aff1b0e09ff0d2709ff314c1bff791b8cff472c44"
    "ff231b12ff9b5f34ff0e3b66ff770061ff3d0d33ff761e34ff705d11ff49031c"
    "ff73085bffbcc09dff18012aff322318ff09271fff5a5a5a43780eff886f9eff"
    "173901ff27e26bff1e2035ff188306ff9d1ab1ff0c070fff10053aff051306ff"
    "0d2863ff544837ff8a876cff362615ff1e0611ff1f9776ff021008ff331122ff"
    "1d0c18ff59a77cff7e9eaeff110f22ff945e68ff409a4bff33482eff5d5f0bff"
    "562902ff032a0bff161701ff2b0d55ff1a374bff411a08ff5a5a5a8b8519ff76"
    "894dff332d39ff08679bff4f4c37ff3d6961ffc9b65fff04552dff4a3536ff0c"
    "4955ff5e314cff020704ff32325dff210510ff4d1e1dff085f5cff260a0dff2b"
    "0a83ff220363ff4f4d3dff2a5ff0ff4f5507ffe64684ff653b57ff754db4ff04"
    "0403ff700f77ff2c3181ff023005ff3c391fff511c34ff6a240eff5a5a5a3104"
    "a5ff12101eff8f7e93ff262515ff224285ff151311ffef4effff362b2dff5c78"
    "72ff554750ff3d5448ff1d8e37ff96969cff704cc5ff090035ff042d1eff3c22"
    "3eff6d7b63ff67942bff0c0104ff0a0710ff566653ff02080bff052221ff0a0c"
    "13ff509711ff2b845fff1a2760ff042242ff000a0dff713309ff040b00ff5a5a"
    "5a70b111ff4f3602ff9c646bff51616dff5b289affae9b02ff081712ff8e0899"
    "ff145d69ff84cda7ff2a4a3dff221c43ff412798ff661a59ff473456ffa9a556"
    "ff6c5653ff121a0fffa932a8ff2fa89eff14092bff0b0a08ff1b0928ff2c66a1"
    "ff21371aff15313bffd2c963ff080115ff110e5eff8bb807ff951390ffa84c76"
    "ff5a5a5a000000ff513663ff25c12aff65263cff55c368ff1d4e38ff350a14ff"
    "7d3353ff918711ff270d73ff856723ff26725fff020301ff000600ff902090ff"
    "1a5179ff776029ff5a303eff97837eff391216ff0e4d40ff005ba2ff2c200aff"
    "454141ff4a0934ff4b8b2fff5b1852ffb22f7eff2b034bff41214cff2f4b6aff"
    "430c10ff5a5a5a0a0105ff020407ff4386d6ff1c1e09ffb34e7cff000000ff3f"
    "3f0aff132c0cff02a400ff04110eff020100ff47045aff152c01ff9a3b63ff5c"
    "a400ff1c000dff11264aff275132ff030302ff33b675ff65120aff174829ff72"
    "0029ff010301ff4a1f2bff0f2468ff010e06ff464421ff15a18bffe0c40affb1"
    "5a48ff9f7f7eff5a5a5a1d0803ff291142ff020010ff3a40a2ff050102ff447a"
    "74ff15027aff0d099dff060806ff7c00b5ff0a1104ff00231eff45422fff0243"
    "17ff0e0c05ff83306fffc0b80affca5426ff090d01ff4f4c45ff0d7100ff885b"
    "68ff612470ff6c116dff435068ff070b14ff1e1f16ff8da9caffce497aff9135"
    "56ff051103ff0b895bff5a5a5a2d582eff413f00ff36311eff38241eff160b0f"
    "ff173d17ff754f7dff60200eff20091bff530169ff1a2510ff5abd7bff4e5f4c"
    "ff55a673ff0d181dff0f473bffcdcb4cff4b2a95ff1b4947ff110e0eff425b5f"
    "ff518452ffa1ad20ff190f41ff615764ff3948a2ff35532fff38690eff8144ed"
    "ff080912ff100f09ff182317ff5a5a5a7e5040ff2f6f0aff3f2820ffe2fd8aff"
    "2a1a10ff5ac431ff780b94ff071105ff3a1617ff0b1206ff175b27ff3c141cff"
    "856136ff007b82ff2e1010ff1ae982ff0d0702ff061b09ff483650ffbe23c6ff"
    "322782ff272205ff2f4587ffd275e3ff3115d3ff0b1620ff573554ff19310aff"
    "0b0b17ff225f5bff531a0dff1b8843ff5a5a5a335e13ff65532eff6d3919ffa0"
    "035dff201f36ff725a2dff7fa3bdff6f4b1dff56263cffb431a7ff331549ff04"
    "0406ff141b6aff11161aff1a3959ff821d18ff022616ffac658aff6b7870ff06"
    "622affa38628ffab02c3ff735933ff682b71ff76d1f7ff040201ff4b6483ff33"
    "1218ff352619ff632560ff260f12ff5a4e66ff5a5a5a990c2bff23292eff5042"
    "38ff1f1b1dff326f3dff110a13ff4695e4ff0b0d4cff87522cff0b4f48ff2d97"
    "96ff658017ff69064dff6db391ff725232ff063124ff1b2423ff187335ff4a38"
    "83ff09070aff0c0909ff54680dff07100dff140514ff0b190eff3b5a24ff8708"
    "37ff25125fff463b30ff0c190dff326c32ff070603ff5a5a5a5552daffb7c1bc"
    "ffa8a13dff881d15ff567397ff105d87ff041000ffbe9a95ff2b407eff405327"
    "ff266b21ff18410dff0a18b8ff2e120eff385206ff2b76c6ff603760ff0e1111"
    "ff456dc4ff778281ff301906ff070607ff250f15ff583a0aff33282bff2e1d2c"
    "ffd21886ff100109ff291c11ff646061ff3a1c66ff583854ff5a5a5a000000ff"
    "3d3818ff29306cff2c774cff9d96c0ff1f494cff192a0dff870e89ff35ad6fff"
    "5b2c6cff90a68dff4dc12fff020108ff040306ffb42c92ff573604ff92278fff"
    "8aacaeff38ed04ff303838ff0f3625ff340f34ff412113ff581721ff3b1d21ff"
    "73945dffda7f06ff1d8480ff83133bff02114bffb259a7ff163124ff5a5a5a14"
    "1102ff030106ffb529adff0e1d1dff089e7cff000000ff0b1335ff130408ffde"
    "7d0eff1c1623ff020200ff473c75ff082b07ff8e7b8dff05b870ff1c031fff75"
    "0c5cff104b42ff050102ffe21b4fff414324ff2a3921ff2e1900ff010102ff25"
    "184eff816d3aff060b0bff12564affab290aff230693ffb59a0eff00e04dff5a"
    "5a5a393b1eff357771ff100218ff01a105ff040204ff100496ff5d746bff74c2"
    "2aff080501ff5d50b5ff161413ff041b12ff370f0dff0d1b09ff060506ff1690"
    "75ff1f1598ffded0adff062018ff218b7dff751b6bffc97fbbff677886ff7a05"
    "3bff644d43ff09191cff250605ff33c9c5ffdb335fff392b53ff020c08ff1d45"
    "85ff5a5a5a541326ff482741ff152810ff253e54ff021310ff3e153fff918b1c"
    "ff720804ff10291cff575a2cff1e220cff353fa3ff1f5d5aff5f7eb1ff031b09"
    "ff3d0514ff1eb770ff4f4e0bff30104dff1b0a07ff3e128cff537247ff1a298c"
    "ff263009ff9e769bff88ab68ff0f243eff720c56ff15ee50ff27062dff152e37"
    "ff271e10ff5a5a5a285d79ff1c8355ff581a3cff444aa7ff21412eff217650ff"
    "b22f78ff02100dff012241ff050804ff245c55ff402905ff015084ff862962ff"
    "150813ffdd3789ff0a040eff052a2cff226424ff199248ff10373bff2b1717ff"
    "1f6aa3ffcdb998ff6aadadff3d6232ff0d0e2fff30290bff140213ff3a8753ff"
    "074123ff942385ff5a5a5a617400ff89281bff10460eff01641cff4b2f39ff26"
    "7200ffabd82aff2f9614ff0b0a3dff4b7f4aff19413eff060600ff641c7cff09"
    "2025ff363d19ff726d72ff03271bff79d7aaff6e5a7cff0f261cffe9535cffbb"
    "c5adffdba2caff705807ff91373fff050607ff3e6c14ff6e8479ff1c2330ff48"
    "7526ff165b71ff2c0d4dff5a5a5a2d6886ff0f160dff70045eff402425ff466a"
    "78ff040a00ff2910ccff3f161dff632174ff012e4aff477e33ff814896ff4259"
    "bdff5b3c6cff4e8133ff213125ff1b4b06ff747200ff258538ff010101ff0203"
    "03ff331d37ff040c0fff121c08ff0b0909ff977a40ff998eb0ff6c5057ff0707"
    "1fff0f090fff807d52ff040b07ff5a5a5a5b49bbff5b8ba6ff5f2520ffca00a7"
    "ff887e95ff2d6637ff13100bff289980ff05107effeb679fff683616ff2b071b"
    "ff5625d7ff395c26ff514859ff624771ff524307ff0b0913ff11aacaff868170"
    "ff26160fff000705ff2d2206ffab6428ff35123cff1c2e18ff43b1a8ff0f1315"
    "ff0d383cff4aa70dff70ba2fff462038ff5a5a5a000000ff2e463eff7181b2ff"
    "396f54ff741a58ff570959ff212104ff392e34ffa9c017ff000a65ff167007ff"
    "94cecdff020003ff040504ff650196ff361b09ff583058ff348560ff906994ff"
    "051a00ff0c0210ff40017dff20381aff591702ff042710ff943f8dff5f5dbcff"
    "33a47fff8f3d18ff30434bffc42d06ff3e0c3cff5a5a5a010b21ff050704ff5f"
    "c27bff1e0311ff0f946cff000000ff050359ff2a2306ff2b3011ff0f0908ff02"
    "0200ff425019ff0b300cff079c10ff63a20eff0b020fff3d2a7eff425049ff02"
    "0002ff51a144ff655035ff2b4018ff624a4bff030203ff36056fff3f0012ff02"
    "120eff414e1cff178e59fffd2216ffe99eccff69451eff5a5a5a1f003aff2338"
    "adff080506ff296618ff030101ff336b0bff75035dff81307aff070007ff833d"
    "a1ff1c0902ff200407ff1d343bff222f3fff0c0805ff523984ffcea151ff3a4f"
    "3eff130b07ff3e601cff7a2446ffee0f2fff1f6903ff824104ff083227ff1619"
    "02ff080829ff2aabbcff6c343bff6f0f53ff11030cff2a8426ff5a5a5a38561f"
    "ff3b1530ff322007ff0d0e2eff140f0eff38012aff6f5657ff60256fff291b1e"
    "ff2b1363ff174507ff5b4c12ff126d63ff442b07ff05151dff1f1a44ff9d0c9a"
    "ff118015ff392c03ff150d03ff3c48acff488739ff2d8449ff1d2b16ff268815"
    "ff0fb227ff2a224fff7a190efff2b8a6ff193212ff0e3d2bff051707ff";

/* The original-oracle capture of jpeg.cmyk.raw (test-data/expected.json): 4189 bytes, Success — 32 rows x 131, the last row's 0x5a padding stripped by the corpus convention. */
static const char kGoldenJpegCmykRaw[] =
    "5d3027ff13090dff43252fff010001ff769b88ff210f03ff231e3effcfa18fff"
    "163787ff065897ff14584fff4d0d1aff294a5eff0f3849ff4f3a8cff040302ff"
    "ce1731ff069a05ff0e2e32ff050f27ff110321ffafa68aff15081dff14130aff"
    "021516ff1c6c0fff75255cff24859eff796bb6ff200f16ffa82a41ff18180cff"
    "5a5a5a113646ff114125ff2c5b32ff3a323cff400b3dff255571ff091d1fff17"
    "0331ff00484fff29404aff757d24ffccebb4ff2d272fffbd68b8ff201b23ff2a"
    "025eff2a02aeff140a12ff565527ff6d362bff0b0103ff222929ff0b0901ff0e"
    "7f3fff000204ffc8a44bff0d632eff112524ff83a634ff614824ff717927ff06"
    "1369ff5a5a5a362623ff101490ff144a21ff6e1f97ff221c3affa37260ff0000"
    "00ff586b9bff6a7458ff7a6e06ff231e03ff1c1e1fff1c152dff2d122eff5d63"
    "4bff3a315dff122b9fff1a7162ff1a2e1cff28160cff882811ff786e62ffd59f"
    "63ff66b3b3ff502604ff030b0fff2d4c09ff216815ff5c8521ffda5173ff6516"
    "14ff279742ff5a5a5a010d1aff0a0f27ff393914ff160104ff3f2e00ff1d2325"
    "ff249ea9ff010103ff432320ff070107ff1e142bff884e30ff080806ff957f3a"
    "ff1e0954ff170506ff4d5040ffa6aa8cff16040bff1b3352ff596a45ff667b3c"
    "ffa184a5ff242e13ff70aeacff0a4b90ff212020ff103995ff07744bff1b3221"
    "ff051045ff522b09ff5a5a5abba99cff404740ff121005ff061d57ff010734ff"
    "2d8754ff271066ff4c6762ff19241dff233813ff1a0808ff120308ff7d587cff"
    "3fcab7ff02050fff7d1b09ff2d4327ff311c10ff071001ff37000fff5a2601ff"
    "373b23ff2e4406ff544702ffa5271fff041500ff030803ff082a15ff175320ff"
    "525d13ff00261fff014710ff5a5a5a5406abff370ddfff040004ff6ab849ff0a"
    "090bffc32013ff25702affcaad90ff010500ff6c3c36ffa9b6d5ff345946ff5b"
    "b507ff540d3dff12150eff620a24ff4a0f3eff91034fffdc59caff0a0505ff6a"
    "6814ff505447ff537f21ff026fe2ff2b6f7aff2e5a75ff9c75bfff2e7415ff30"
    "192aff000201ff010205ff070e04ff5a5a5a422c45ff142001ff6110a2ff2f43"
    "0effd65241ff4b1723ff6e4774ff1f101eff8605f2ff0a1f01ff4c1844ff222e"
    "02ff7f3f01ff3a7c4fff88d795ff2f1821ff0d2d1cff000000ff331079ff2459"
    "5fff48014aff030810ff030d28ff13235eff0a330cffbc7681ff565134ff0406"
    "01ff0a0d09ff645434ff88010aff70434dff5a5a5a1d0343ff878794ff790646"
    "ff067131ff464774ff4a0a3dff594035ff460976ff5c914eff091e4cff9ca581"
    "ff342b27ff1b8e39ff010612ff34899fff915d93ff0b0a0cff18570aff164b1f"
    "ff1e4a74ff0a2335ff64431fff1c5125ff0c952cff1b3a32ff192036ff0ea470"
    "ff196529ff010101ff6cc22cff2b5876ffa2032aff5a5a5a3e0871ff080b06ff"
    "7b41a2ff010001ff6f672eff1d0e20ff0c3606ff4d8f2bff8bab26ffb9059fff"
    "8b5c08ff1c2c46ff02051aff455562ff69ab8eff030202ffd60985ff1e8954ff"
    "6e8b74ff1c0814ff0f0a06ff828e3aff0f1a16ff130912ff1c191eff0b048cff"
    "1e5a88ffbe31a2ff200ed7ff1c2015ff763d15ff242f33ff5a5a5a09114fff15"
    "0438ff49564aff5b2000ff221c46ff431822ff040612ff472835ff2d4c48ff43"
    "2d29ff24532fffb0136fff3c3a28ff22ba80ff2b6a69ff5f2728ff27a68dff1b"
    "1f0fff566d23ff272f40ff090700ff1d1c2dff000c07ff1f4628ff040502ff73"
    "719aff1f6016ff222110ffb41cbaff43465fff2e654aff016584ff5a5a5a2e3c"
    "0cff828641ff0c1201ff525483ff574000ff122b42ff000000ff3d5152ff2c0e"
    "18ff011a0eff382a31ff450c37ff0e0f0bff1a2401ff6b7349ffb92150ff3069"
    "2fff120513ff1e083fff37d8a6ff79aa55ff240e2bffd57148ffbe0d1bff9180"
    "35ff2f055cff381221ff6b5a15ff9d6d38ffdb8b78ff1a4765ff9906f2ff5a5a"
    "5a0f071cff1e242fff0c2222ff151412ff294003ff070c39ffa82f51ff040a03"
    "ff45271dff050203ff342830ff636e01ff090b05ff007214ff333d29ff080916"
    "ff021f25ff632082ff092908ff3f0408ff80a318ff18224aff52a422ff2e1c08"
    "ff590c73ff85330cff010317ff95d925ff76791aff130240ff0f3e11ff012e19"
    "ff5a5a5a6fa532ff314e13ff1c041dff1c6046ff20021cff641f3eff18a085ff"
    "114732ff141239ff485e17ff0b0f18ff150e0fffd3a6e5fff123ecff0e2e0eff"
    "6a2e00ff15294dff24352cff060809ff34867eff8f182fff472607ff4f719dff"
    "2c3436ff1b9744ff110914ff060906ff013918ff435830ff216511ff211b15ff"
    "0d9b90ff5a5a5a9ed4bbffa87713ff030201ff1c0da0ff05100bffb7eb6dff32"
    "388aff8519a0ff150716ffc2919bff20ade2ff3a7828ff6f0bc2ff093726ff13"
    "0a1eff1ed88fff463d31ff5f1647ff8090bdff0b0306ff0f7d88ff7e0959ff01"
    "8954ffa545b8ff326557ff6f5a1fffde2e97ff22216dff3a0910ff000103ff03"
    "0708ff060707ff5a5a5a6ca8b5ff3c4a39ffdee652ff2d2c07ff37cfc5ff3819"
    "14ff697d06ff2a2b0bff6e3866ff112905ff976dbfffc92138ff171349ffac07"
    "79ff092995ff14371aff04062aff000000ffa083d1ff30383bff5a1c66ff070a"
    "0aff26551cff1d581bff392c21ffaf9c4fff525173ff030201ff04150eff0544"
    "33ffa708b9ff6c032bff5a5a5a550f51ff1919b0ff152a6bff406472ff559b79"
    "ff7f0681ff163211ff1d667eff2ca747ff258e0bff78538cff210319ff2c182a"
    "ff0e060cff8d472eff89253aff02020aff324702ff741911ff818e94ff2f2423"
    "ff31082cff040144ff7a8e0aff21261fff2b250cff3f034eff401c61ff010200"
    "ffaaa78cff9591a8ff501354ff5a5a5a01303dff110a14ff305d69ff000000ff"
    "4a7392ff14041bff193b0eff8f0fb3ff2f787bff6a22adff780f5eff3d7a6bff"
    "092248ff760e08ff428e8bff040002ff3f8fd4ffaa6aa7ff2e4a20ff042801ff"
    "1c1f11ff2132b8ff241f10ff030d00ff1d2100ff897e6fff264626ff6f17a0ff"
    "7b8115ff1d1315ff057793ff2f1123ff5a5a5a412857ff1a2f4bff0a4964ff03"
    "5d26ff696947ff122549ff0e0907ff1d2c3bff0e6343ff023606ff496737ff75"
    "7533ff484721ff765a47ff6c441cff115456ffc61f6eff07120cff1c111aff84"
    "0e56ff040509ff082e02ff090b0dff165611ff040100ff729ad6ff2f2704ff20"
    "2726ff133f72ff155e1bff59776cff12260bff5a5a5a0f392eff371e01ff353a"
    "47ff61696aff4d1744ff357b22ff000000ff918c05ff012d52ff901212ff400d"
    "0cff20134eff1a3623ff1c040dff132e4dffb20e47ff716069ff71094dff2e3b"
    "11ff677c4fff74918eff220e82ff7f002cff6ac062ff800d66ff3b2a49ff154a"
    "3aff587319ff293e4eff840b6cff441b49ff6a7cabff5a5a5a101201ff060204"
    "ff050b2dff0c1f1eff2a1c06ff371d13ffbe67e1ff030404ff3e3519ff070709"
    "ff341b33ff7e0e90ff0c0c03ff5a8187ff382e53ff1d1002ff11490fff72656c"
    "ff241904ff1b1414ff0d65b7ff666e6aff248f6fff21293aff223f3dff366e3f"
    "ff01250eff57d69aff5b6a73ff1f1f1fff303c21ff26382aff5a5a5a9e43c7ff"
    "464572ff1f1c12ff510238ff0f0e02ff712525ff6a2f9bff046103ff2c0518ff"
    "264a1bff0b090cff120315ffbcda55ff6a9f2dff072b0cff244884ff044d07ff"
    "150604ff0d0010ff4a3d3fff89425eff344435ff2a6a82ff0c7b69ff377069ff"
    "0d090fff01050aff3f1618ff104d3dffa29011ff071809ff83355cff5a5a5a5e"
    "73d1ff7ec538ff010301ff8c1217ff17080cffc961cbff8f7f4fff85c0afff01"
    "0b15ff5a6f41ff0119efff37450bffac15b0ff131811ff1e060fff21cf09ff18"
    "4d23ff861e38ff1ec1acff010b08ff3a3766ff573169ff4d6d8bffb3a98bff55"
    "6b2eff061341ffad5862ff85001cff07343eff030301ff03040aff10020bff5a"
    "5a5a1e1866ff3c1d1fff5ad008ff410a44ff499e50ff5d5a04ff200d16ff1403"
    "25ff3287dbff1a1c06ff364d5bffbf5374ff368e8fff8b6b9eff83a696ff400d"
    "19ff29290dff000000ffb42a54ff570111ff17571bff020703ff22130dff155e"
    "3cff243238ffa43f2bff28b6b2ff060101ff011a13ff3c4531ffd04d84ff5a3a"
    "05ff5a5a5a128160ff0b5219ff7e488fff61330affd2687fff008707ff05094e"
    "ff028389ff810141ff1f1a56ff6f619aff2c2a09ff63141cff0e0b06ffc6369c"
    "ff379e81ff0c0307ff353062ff468d08ff46a3afff324014ff2d1937ff463e10"
    "ff5035a4ff09190cff14081dff93632cff14622eff030002ff37b324ff7f3411"
    "ff023082ff5a5a5a572408ff12090dff017438ff010100ff60033bff1d1016ff"
    "033115ffde154dffb25e19ffb698b6ff610b1aff3b5c94ff723104ff005223ff"
    "85a188ff000302ff68b637ffa83b34ff6b0261ff2d0f21ff221c1bff0b6264ff"
    "29180aff020508ff130808ff38024eff7e7951ff1a38a5ff31c835ff190d14ff"
    "9f2c67ff0e2c13ff5a5a5a26185fff03525fff7d3779ff5c254cff265a4eff54"
    "0c78ff08011aff380c41ff84873fff2e142eff664141ff3431f1ff244117ffa8"
    "260aff4a426bff1b1e1cffba2048ff11020aff172511ff7b5d6bff000706ff05"
    "0208ff010503ff11287cff040606ff6c412aff3f1b59ff151012ff66552bff39"
    "0160ff6d2107ff568427ff5a5a5a2e1e16ff946e8bff196428ff045456ff3918"
    "06ffba7ee4ff000000ff1b7f6aff215b11ffa1501aff33143cff153410ff241f"
    "00ff1e281cff37034aff48113dff7610a6ff050a83ff441436ffe4e3e4ffcece"
    "d9ff556946ffaf4207ff722fadff7f9394ff041937ff0a1001ff0d2e20ff9291"
    "66ff619265ff0e102dffa00660ff5a5a5a121304ff1d110cff223739ff04230a"
    "ff101508ff2b1e2aff4d5f83ff090405ff4f4b17ff010604ff1d2d37ff489f60"
    "ff090b02ff42165aff2e3027ff141813ff293a88ff879e5aff300700ff121420"
    "ff377486ffed6f84ff0435beff071e2fff1b8b05ff70357cff1f0607ff583221"
    "ff7a4b49ff27093dff1f0134ff30423bff5a5a5ab1755aff543745ff110f07ff"
    "480e25ff162f20ff0c8c0bff5657b4ff404b46ff080034ff696021ff180f1bff"
    "090303ffbbe4b4ff614d67ff19380eff4e6677ff284a2bff331322ff070a06ff"
    "a779aeff8ba08dff324a14ff6b3473ff0b789dffa55d8bff08140aff060602ff"
    "380819ff0c384cff442410ff021f28ff199923ff5a5a5ad6960bff6a0c63ff02"
    "0102ff14c76fff19090cffbc8928ff919814ff203cb7ff121214ff98a5acff44"
    "05fdff3f3267ff960099ff55074dff12091eff8fcf76ff343d18ff351b24ff9d"
    "e5a0ff0a050aff052945ff4a2081ff132c32ff5b985cff457c0bff417665ffdb"
    "0637ff241273ff3b1224ff000303ff000402ff090c0eff5a5a5a61bb18ff433c"
    "01ffa0b5aaff321e3dff74cfceff431c58ff0c7827ff112312ff57f458ff101f"
    "08ff0b9edbff2fbfa8ff77382aff553712ff176e93ff293415ff000b1bff0000"
    "00ff6ba0b3ff372557ff194e3aff000f0dff58246aff0f375cff644250ff4f45"
    "d6ffa8b124ff060201ff111818ff145b2dff1abd43ff510457ff5a5a5a481370"
    "ff1c7838ff2361b4ff918a48ff62818bff13c146ff1d2d2aff186007ff014638"
    "ff597417ff7e0ba1ff202738ff75030fff111316ffc05e2dff697329ff050d05"
    "ff5c1056ff3552acff6a92cdff312c03ff360744ff3b112fff6e4283ff36133c"
    "ff38042eff556a0cff135663ff000101ff761484ff930846ffbc56aaff";

/* The original-oracle capture of jpeg.cmyk.truncated (test-data/expected.json): 4189 bytes, IncompleteInput — 32 rows x 131, the last row's 0x5a padding stripped by the corpus convention. */
static const char kGoldenJpegCmykTruncated[] =
    "5d3027ff13090dff43252fff010001ff769b88ff210f03ff231e3effcfa18fff"
    "163787ff065897ff14584fff4d0d1aff294a5eff0f3849ff4f3a8cff040302ff"
    "ce1731ff069a05ff0e2e32ff050f27ff110321ffafa68aff15081dff14130aff"
    "021516ff1c6c0fff75255cff24859eff796bb6ff200f16ffa82a41ff18180cff"
    "5a5a5a113646ff114125ff2c5b32ff3a323cff400b3dff255571ff091d1fff17"
    "0331ff00484fff29404aff757d24ffccebb4ff2d272fffbd68b8ff201b23ff2a"
    "025eff2a02aeff140a12ff565527ff6d362bff0b0103ff222929ff0b0901ff0e"
    "7f3fff000204ffc8a44bff0d632eff112524ff83a634ff614824ff717927ff06"
    "1369ff5a5a5a362623ff101490ff144a21ff6e1f97ff221c3affa37260ff0000"
    "00ff586b9bff6a7458ff7a6e06ff231e03ff1c1e1fff1c152dff2d122eff5d63"
    "4bff3a315dff122b9fff1a7162ff1a2e1cff28160cff882811ff786e62ffd59f"
    "63ff66b3b3ff502604ff030b0fff2d4c09ff216815ff5c8521ffda5173ff6516"
    "14ff279742ff5a5a5a010d1aff0a0f27ff393914ff160104ff3f2e00ff1d2325"
    "ff249ea9ff010103ff432320ff070107ff1e142bff884e30ff080806ff957f3a"
    "ff1e0954ff170506ff4d5040ffa6aa8cff16040bff1b3352ff596a45ff667b3c"
    "ffa184a5ff242e13ff70aeacff0a4b90ff212020ff103995ff07744bff1b3221"
    "ff051045ff522b09ff5a5a5abba99cff404740ff121005ff061d57ff010734ff"
    "2d8754ff271066ff4c6762ff19241dff233813ff1a0808ff120308ff7d587cff"
    "3fcab7ff02050fff7d1b09ff2d4327ff311c10ff071001ff37000fff5a2601ff"
    "373b23ff2e4406ff544702ffa5271fff041500ff030803ff082a15ff175320ff"
    "525d13ff00261fff014710ff5a5a5a5406abff370ddfff040004ff6ab849ff0a"
    "090bffc32013ff25702affcaad90ff010500ff6c3c36ffa9b6d5ff345946ff5b"
    "b507ff540d3dff12150eff620a24ff4a0f3eff91034fffdc59caff0a0505ff6a"
    "6814ff505447ff537f21ff026fe2ff2b6f7aff2e5a75ff9c75bfff2e7415ff30"
    "192aff000201ff010205ff070e04ff5a5a5a422c45ff142001ff6110a2ff2f43"
    "0effd65241ff4b1723ff6e4774ff1f101eff8605f2ff0a1f01ff4c1844ff222e"
    "02ff7f3f01ff3a7c4fff88d795ff2f1821ff0d2d1cff000000ff331079ff2459"
    "5fff48014aff030810ff030d28ff13235eff0a330cffbc7681ff565134ff0406"
    "01ff0a0d09ff645434ff88010aff70434dff5a5a5a1d0343ff878794ff790646"
    "ff067131ff464774ff4a0a3dff594035ff460976ff5c914eff091e4cff9ca581"
    "ff342b27ff1b8e39ff010612ff34899fff915d93ff0b0a0cff18570aff164b1f"
    "ff1e4a74ff0a2335ff64431fff1c5125ff0c952cff1b3a32ff192036ff0ea470"
    "ff196529ff010101ff6cc22cff2b5876ffa2032aff5a5a5a3e0871ff080b06ff"
    "7b41a2ff010001ff6f672eff1d0e20ff0c3606ff4d8f2bff8bab26ffb9059fff"
    "8b5c08ff1c2c46ff02051aff455562ff69ab8eff030202ffd60985ff1e8954ff"
    "6e8b74ff1c0814ff0f0a06ff828e3aff0f1a16ff130912ff1c191eff0b048cff"
    "1e5a88ffbe31a2ff200ed7ff1c2015ff763d15ff242f33ff5a5a5a09114fff15"
    "0438ff49564aff5b2000ff221c46ff431822ff040612ff472835ff2d4c48ff43"
    "2d29ff24532fffb0136fff3c3a28ff22ba80ff2b6a69ff5f2728ff27a68dff1b"
    "1f0fff566d23ff272f40ff090700ff1d1c2dff000c07ff1f4628ff040502ff73"
    "719aff1f6016ff222110ffb41cbaff43465fff2e654aff016584ff5a5a5a2e3c"
    "0cff828641ff0c1201ff525483ff574000ff122b42ff000000ff3d5152ff2c0e"
    "18ff011a0eff382a31ff450c37ff0e0f0bff1a2401ff6b7349ffb92150ff3069"
    "2fff120513ff1e083fff37d8a6ff79aa55ff240e2bffd57148ffbe0d1bff9180"
    "35ff2f055cff381221ff6b5a15ff9d6d38ffdb8b78ff1a4765ff9906f2ff5a5a"
    "5a0f071cff1e242fff0c2222ff151412ff294003ff070c39ffa82f51ff040a03"
    "ff45271dff050203ff342830ff636e01ff090b05ff007214ff333d29ff080916"
    "ff021f25ff632082ff092908ff3f0408ff80a318ff18224aff52a422ff2e1c08"
    "ff590c73ff85330cff010317ff95d925ff76791aff130240ff0f3e11ff012e19"
    "ff5a5a5a6fa532ff314e13ff1c041dff1c6046ff20021cff641f3eff18a085ff"
    "114732ff141239ff485e17ff0b0f18ff150e0fffd3a6e5fff123ecff0e2e0eff"
    "6a2e00ff15294dff24352cff060809ff34867eff8f182fff472607ff4f719dff"
    "2c3436ff1b9744ff110914ff060906ff013918ff435830ff216511ff211b15ff"
    "0d9b90ff5a5a5a9ed4bbffa87713ff030201ff1c0da0ff05100bffb7eb6dff32"
    "388aff8519a0ff150716ffc2919bff20ade2ff3a7828ff6f0bc2ff093726ff13"
    "0a1eff1ed88fff463d31ff5f1647ff8090bdff0b0306ff0f7d88ff7e0959ff01"
    "8954ffa545b8ff326557ff6f5a1fffde2e97ff22216dff3a0910ff000103ff03"
    "0708ff060707ff5a5a5a6ca8b5ff3c4a39ffdee652ff2d2c07ff37cfc5ff3819"
    "14ff697d06ff2a2b0bff6e3866ff112905ff976dbfffc92138ff171349ffac07"
    "79ff092995ff14371aff04062aff000000ffa083d1ff30383bff5a1c66ff070a"
    "0aff26551cff1d581bff392c21ffaf9c4fff525173ff030201ff04150eff0544"
    "33ffa708b9ff6c032bff5a5a5a550f51ff1919b0ff152a6bff406472ff559b79"
    "ff7f0681ff163211ff1d667eff2ca747ff258e0bff78538cff210319ff2c182a"
    "ff0e060cff8d472eff89253aff02020aff324702ff741911ff818e94ff2f2423"
    "ff31082cff040144ff7a8e0aff21261fff2b250cff3f034eff401c61ff010200"
    "ffaaa78cff9591a8ff501354ff5a5a5a00000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000005a5a5a00000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000005a5a5a00000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000005a5a5a00000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000005a5a5a00000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000000000005a5a5a00"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000005a"
    "5a5a000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00005a5a5a000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000005a5a5a000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000005a5a5a000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000005a5a5a000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000005a5a5a000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000005a5a5a000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000005a5a5a000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000005a5a5a000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000005a5a5a000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000";


/* One whole-file push, the first read before end of stream (the streaming
 * regime), then — unless the frame already settled — end of stream and the
 * settled read. The truncated fixture pins its truthful mid-flight delivery:
 * 16 fully decoded MCU rows cross before end of stream, the 16 zero-filled
 * remainder rows under the settled verdict. */
static void cmyk_decode_case(const char* test_data, const char* fixture,
                             const char* golden_hex, kdc_status expected_status,
                             int32_t expected_rows, int32_t midflight_rows) {
    const std::vector<uint8_t> file =
        read_file((std::string(test_data) + "/images/" + fixture).c_str());
    CHECK(!file.empty());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.format == KDC_FORMAT_JPEG && info.width == 32 && info.height == 32);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    std::vector<uint8_t> buf(kCmykBufferSize, 0x5a);
    int32_t rows = -1;
    kdc_status status = kdc_decoder_read(d, buf.data(), buf.size(), kCmykRowBytes, 32, &rows);
    if (midflight_rows >= 0) {
        CHECK(rows == midflight_rows);
        // Continue: end of stream settles the verdict and the remaining
        // rows cross (zero-filled beyond the decoded rows).
        kdc_decoder_eof(d);
        int32_t more = -1;
        status = kdc_decoder_read(d, buf.data() + static_cast<size_t>(rows) * kCmykRowBytes,
                                  kCmykBufferSize - static_cast<size_t>(rows) * kCmykRowBytes,
                                  kCmykRowBytes, 32 - rows, &more);
        CHECK(status == expected_status);
        CHECK(more == expected_rows);
        rows += more;
        CHECK(rows == 32);
    } else {
        CHECK(status == expected_status);
        CHECK(rows == expected_rows);
    }
    CHECK(buf == hex_golden(golden_hex, kCmykBufferSize));
    kdc_decoder_free(d);
}

/* Adobe APP14 transform=0 (raw CMYK components): the full RGBA conversion,
 * pixel-exact against the capture. */
static void cmyk_adobe_transform0_decodes_rgba(const char* test_data) {
    cmyk_decode_case(test_data, "jpeg.cmyk.adobe0.jpeg", kGoldenJpegCmykAdobe0,
                     KDC_FRAME_DONE, 32, -1);
}

/* Adobe transform=2 (YCCK components): libjpeg converts YCCK→CMYK, the
 * session converts CMYK→RGBA — pixel-exact against the capture. */
static void cmyk_ycck_decodes_rgba(const char* test_data) {
    cmyk_decode_case(test_data, "jpeg.cmyk.ycck.jpeg", kGoldenJpegCmykYcck,
                     KDC_FRAME_DONE, 32, -1);
}

/* The same component bytes without the APP14 marker: the oracle's
 * conversion is marker-blind (inverted CMYK assumed for every
 * four-component file), so the RGBA is IDENTICAL to the Adobe twin —
 * a marker-conditioned inversion would break this. */
static void cmyk_non_adobe_not_inverted(const char* test_data) {
    cmyk_decode_case(test_data, "jpeg.cmyk.raw.jpeg", kGoldenJpegCmykRaw,
                     KDC_FRAME_DONE, 32, -1);
    const std::vector<uint8_t> adobe = hex_golden(kGoldenJpegCmykAdobe0, kCmykBufferSize);
    const std::vector<uint8_t> raw = hex_golden(kGoldenJpegCmykRaw, kCmykBufferSize);
    CHECK(adobe == raw);
}

/* The Adobe fixture cut at 3/5 of the scan (headers complete, no EOI):
 * KDC_TRUNCATED with the truthful delivery — the 16 fully decoded MCU rows
 * as captured, the rest zero-filled, row pads untouched. */
static void cmyk_truncated_incomplete(const char* test_data) {
    cmyk_decode_case(test_data, "jpeg.cmyk.truncated.jpeg", kGoldenJpegCmykTruncated,
                     KDC_TRUNCATED, 16, 16);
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
 * EOF-gated (the one frame exception: the default-image declaration, the
 * C2 fill — pinned by apng_default_image_duration_pre_eof). */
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

/* ── APNG (acTL/fcTL/fdAT) through the frame surface ──
 *
 * The fixtures come from scripts/gen_apng_fixtures.py (hand-assembled
 * chunks; Pillow's independent APNG parser confirmed the structure at
 * generation time). The pixel pins below are that generator's exact
 * output: LCG(42) noise rows tinted per frame, committed bytes are the
 * pin. Every frame delivers its RAW rect pixels — the compositor is the
 * consumer's job (Phase B) — so a frame read writes the rect pixels into
 * the caller's canvas-size buffer at the frame's rect and leaves the rest
 * of the buffer alone (the facade zero-fills it). */

/* Hex pixels → bytes (the pasted generator pins). */
static std::vector<uint8_t> hex_pixels(const char* hex) {
    std::vector<uint8_t> out;
    for (const char* p = hex; p[0] && p[1]; p += 2) {
        auto nib = [](char c) -> uint8_t {
            if (c >= '0' && c <= '9') return static_cast<uint8_t>(c - '0');
            if (c >= 'a' && c <= 'f') return static_cast<uint8_t>(c - 'a' + 10);
            return static_cast<uint8_t>(c - 'A' + 10);
        };
        out.push_back(static_cast<uint8_t>(nib(p[0]) << 4 | nib(p[1])));
    }
    return out;
}

/* Places a frame's tight RGBA rows (fw-wide rows, as many as the buffer
 * holds) at the rect position of a w-wide canvas buffer, leaving the rest
 * untouched — a truncated pin pins exactly the rows it carries. */
static void place_rect(std::vector<uint8_t>& canvas, int w,
                       int x, int y, int fw, const std::vector<uint8_t>& pixels) {
    const size_t cell = static_cast<size_t>(fw) * 4;
    const size_t rows = pixels.size() / cell;
    for (size_t r = 0; r < rows; ++r)
        std::memcpy(canvas.data() + (static_cast<size_t>(y) + r) * w * 4 + x * 4,
                    pixels.data() + r * cell, cell);
}

static const char* kTwoF1Pixels =
    
    
    "40f684ff833df1ff9192baff1e174bff30c834ff6d687aff1b215dffd127e5ff567033ff27fc1aff"
    "0a586fffaaea00fff1da4aff8a955aff5a70e6ffbe71e8ffb9b1faff71c1fdff764426ffedd052ff"
    "1dd3dcff0d3809ffee8d76ff12fbbcffe2e7c6ff38f598ffa91fabfffb519dffaa3996ff47bc44ff"
    "4fda98ff0f767dff8491c1ffb97d26ff135d0bff25007dff6ea864ff8cfb05ffc3c418ff7faf87ff"
    "b58659ff7d5024ffd30290ffef77cfffc99773ffd6968bff776f03ff9d5076ff2f4339ffce584cff"
    "28d7c8ff4291aeff7d692effc6964fffbca4a3ff2fda27ffcc784dffeb8c9cff48cc7eff92ed76ff"
    "b1b641ff00430fff34fe86ff45e0b5ff"
;

static const char* kThreeF1Pixels =
    
    
    "7cad79ff52a324ffcfdc7bff740d18ff9c3f0cff42a5b0ffae95ceff5a672dff1bc609ff3ab422ff"
    "167f46ffbbfe98ffe06ef4ff189c2cffd4c606ff534f2eff5ff892ff2f4cc4ff28c372ff1fc804ff"
    "c802e5ff6a4a1dffc8e62eff7e5f6dff2d8433ff0e61abff63d51fff1067feffb39c00ff4b9e22ff"
    "41d368ffc59f89ff108c0eff147b77ffea646dff9d8d24ffd10163ffee5bddfff230d2fff30b22ff"
    "399742ffaf37c8ff55257cff6d2018ffae9b2fff5c97edff00e18effd312d8ff0911efff9fc43eff"
    "73506cff81b978ff40f684ff833df1ff9192baff1e174bff30c834ff6d687aff1b215dffd127e5ff"
    "924483ff8c8b8bff5d3178ff36f31bff567033ff27fc1aff0a586fffaaea00fff1da4aff8a955aff"
    "5a70e6ffbe71e8ff"
;

static const char* kThreeF2Pixels =
    
    
    "54fa84ff0a73c3ffb99889ff9a7501ffefe975ff9c7b54ff3fb056ffd7b278ff9ca064ffa08fcdff"
    "7678c3ff29a17aff5d15b9ff7a6f33ff7e4428ff7f1f78ffe139d2fff9346eff3aaf85ffe8ab43ff"
    "8cf5e4ff5f262eff952545ff2bd894ffcc0adaff0f5147ff1da610ffaa2ba1ffbcdc8afff97cd0ff"
    "a735b3ff5d3b3bffe945ceffc20771ffe28489ffb31070ff966cc5ff36fe56ff7deea0ff16a9b0ff"
    "e63461ff067f15ff62cd18ff7accbdff45c550fffdd553ff02587cff79e4a8ff7aa1ccff9e0f12ff"
    "2ef90affef5d6cffe87cadff52594fff6efb1cffc409eeff364decffd3d09affdbeeeeff9b8ad3ff"
    "c2b63eff94e162fff354d7ff2a1f01ff"
;

static const char* kPlays7F1Pixels =
    
    
    "63d51fff1067feffb39c00ff4b9e22ff41d368ffc59f89ffea646dff9d8d24ffd10163ffee5bddff"
    "f230d2fff30b22ff55257cff6d2018ffae9b2fff5c97edff00e18effd312d8ff73506cff81b978ff"
    "40f684ff833df1ff9192baff1e174bff1b215dffd127e5ff924483ff8c8b8bff5d3178ff36f31bff"
    "0a586fffaaea00fff1da4aff8a955aff5a70e6ffbe71e8ff"
;

static const char* kTruncatedF1Rows0To2 =
    
    
    "40f684ff833df1ff9192baff1e174bff30c834ff6d687aff1b215dffd127e5ff567033ff27fc1aff"
    "0a586fffaaea00fff1da4aff8a955aff5a70e6ffbe71e8ffb9b1faff71c1fdff764426ffedd052ff"
    "1dd3dcff0d3809ffee8d76ff12fbbcff"
;

static const char* kBaseFirstRowPixels =
    
    
    "4099b1ff168f5cff93c8b3ff38f950ff602b44ff0691e8ff728106ff1e5365ffdfb241fffea05aff"
    "da6b7eff7fead0ff"
;

/* png.anim.two.png: 12×12, 2 frames, num_plays 0. Frame 0 = the base IDAT
 * image (full canvas); frame 1 = the raw 8×8 rect at (4,4). The base image
 * is exactly png.anim.statictwin.png's decode, so the static twin doubles
 * as frame 0's pixel truth. */
static void apng_two_frame_decodes(const char* test_data) {
    const std::string path = std::string(test_data) + "/images/png.anim.two.png";
    const std::string twin = std::string(test_data) + "/images/png.anim.statictwin.png";
    kdc_decoder* d = open_image(path.c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.format == KDC_FORMAT_PNG && info.width == 12 && info.height == 12);
    CHECK(info.frame_count == 2);
    const size_t stride = 48, size = stride * 12;
    int32_t rows = 0;
    // Frame 0 (the default read): the base image, byte-identical to the
    // static twin's decode — Skia's whole-animation view is kodec's frame 0.
    const kdc_output f0{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> frame0(size, 0);
    CHECK(kdc_decoder_read(d, frame0.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 12);
    kdc_decoder* t = open_image(twin.c_str());
    kdc_info tinfo{};
    CHECK(kdc_decoder_info(t, &tinfo) == KDC_INFO_READY);
    CHECK(tinfo.frame_count == 1 && tinfo.repetition == 0);
    CHECK(kdc_decoder_configure(t, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> twin0(size, 0);
    CHECK(kdc_decoder_read(t, twin0.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(frame0 == twin0);
    kdc_decoder_free(t);
    // A few exact base pixels (the generator pin).
    const std::vector<uint8_t> base_row = hex_pixels(kBaseFirstRowPixels);
    CHECK(std::memcmp(frame0.data(), base_row.data(), base_row.size()) == 0);
    // Frame 1: the raw rect pixels at (4,4), zeros elsewhere.
    const kdc_output f1{1, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> frame1(size, 0), expected(size, 0);
    CHECK(kdc_decoder_read(d, frame1.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 12);
    place_rect(expected, 12, 4, 4, 8, hex_pixels(kTwoF1Pixels));
    CHECK(frame1 == expected);
    // Determinism: a solo session's frame 1 is byte-identical.
    kdc_decoder* s = open_image(path.c_str());
    CHECK(kdc_decoder_configure(s, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> solo(size, 0);
    CHECK(kdc_decoder_read(s, solo.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(solo == expected);
    kdc_decoder_free(s);
    kdc_decoder_free(d);
}

/* png.anim.three.png: the full per-frame metadata table — bounds, duration
 * (num/den·1000; the denominator 0 reads as 100), disposal and blend in the
 * kdc_disposal/kdc_blend tables, required_frame −1 (independent frames). */
static void apng_frame_metadata(const char* test_data) {
    kdc_decoder* d = open_image((std::string(test_data) + "/images/png.anim.three.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 3);
    struct Expected { int32_t x, y, w, h, duration, disposal, blend; };
    const Expected table[3] = {
        {0, 0, 12, 12, 100, KDC_DISPOSE_NONE, KDC_BLEND_SOURCE},      // delay 10/100
        {0, 0, 12, 6, 10, KDC_DISPOSE_BACKGROUND, KDC_BLEND_OVER},    // delay 1/0 -> den 100
        {2, 2, 8, 8, 70, KDC_DISPOSE_PREVIOUS, KDC_BLEND_OVER},       // delay 7/100
    };
    kdc_frame frame{};
    for (int32_t index = 0; index < 3; ++index) {
        CHECK(kdc_decoder_frame(d, index, &frame) == KDC_INFO_READY);
        const Expected& e = table[index];
        CHECK(frame.x == e.x && frame.y == e.y && frame.width == e.w && frame.height == e.h);
        CHECK(frame.duration_ms == e.duration);
        CHECK(frame.disposal == e.disposal);
        CHECK(frame.blend == e.blend);
        CHECK(frame.required_frame == -1);
    }
    CHECK(kdc_decoder_frame(d, 3, &frame) == KDC_INVALID_ARGUMENT); // no frame 3
    kdc_decoder_free(d);
    // plays7's frame table: a sub-rect frame with dispose 1, blend 1.
    kdc_decoder* p = open_image((std::string(test_data) + "/images/png.anim.plays7.png").c_str());
    kdc_frame plays_frame{};
    CHECK(kdc_decoder_frame(p, 1, &plays_frame) == KDC_INFO_READY);
    CHECK(plays_frame.x == 2 && plays_frame.y == 3 && plays_frame.width == 6 && plays_frame.height == 6);
    CHECK(plays_frame.duration_ms == 50);
    CHECK(plays_frame.disposal == KDC_DISPOSE_BACKGROUND && plays_frame.blend == KDC_BLEND_OVER);
    CHECK(plays_frame.required_frame == -1);
    kdc_decoder_free(p);
}

/* num_plays mapping (the controller ruling, WebP-consistent): num_plays is
 * the TOTAL number of plays per the APNG spec, and kodec's repetition is
 * EXTRA loop iterations — so 0 → −1 (infinite), N ≥ 1 → N−1. */
static void apng_repetition_mapping(const char* test_data) {
    struct Case { const char* file; int32_t repetition; };
    const Case cases[] = {
        {"png.anim.two.png", -1},   // num_plays 0: infinite
        {"png.anim.three.png", 1},  // num_plays 2: one extra loop
        {"png.anim.plays7.png", 6}, // num_plays 7: six extra loops
    };
    for (const Case& c : cases) {
        kdc_decoder* d = open_image((std::string(test_data) + "/images/").append(c.file).c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.repetition == c.repetition);
        kdc_decoder_free(d);
    }
}

/* The same image WITHOUT an acTL keeps every static verdict: one frame,
 * zero repetition, the synthesized full-canvas frame, identical pixels. */
static void apng_static_png_unchanged(const char* test_data) {
    const std::string twin = std::string(test_data) + "/images/png.anim.statictwin.png";
    kdc_decoder* d = open_image(twin.c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 1 && info.repetition == 0);
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_INFO_READY);
    CHECK(frame.x == 0 && frame.y == 0 && frame.width == 12 && frame.height == 12);
    CHECK(frame.duration_ms == 0 && frame.disposal == KDC_DISPOSE_NONE &&
          frame.blend == KDC_BLEND_SOURCE && frame.required_frame == -1);
    const kdc_output f0{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> pixels(48 * 12, 0);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), 48, 12, &rows) == KDC_FRAME_DONE);
    const std::vector<uint8_t> first_row = hex_pixels(kBaseFirstRowPixels);
    CHECK(std::memcmp(pixels.data(), first_row.data(), first_row.size()) == 0);
    const kdc_output f1{1, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f1) == KDC_INVALID_ARGUMENT);
    kdc_decoder_free(d);
}

/* The review-focus malformations: a declared animation without any fcTL, a
 * datastream sequence gap, and an acTL lying about num_frames in both
 * directions. All refuse at open with the malformed-data verdict
 * (KDC_CORRUPT — the C surface mapping of the engine's InvalidInput), the
 * verdict is sticky, and no frame is served. */
static void apng_malformed_shapes_refuse(const char* test_data) {
    const char* files[] = {
        "png.anim.nofctl.png",       // acTL, no fcTL anywhere
        "png.anim.seqgap.png",       // fdAT sequence number jumps
        "png.anim.lying.more.png",   // num_frames 2, three fcTLs
        "png.anim.lying.fewer.png",  // num_frames 3, two fcTLs, complete file
    };
    for (const char* name : files) {
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        push_file(d, (std::string(test_data) + "/images/").append(name).c_str());
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_CORRUPT);
        kdc_frame frame{};
        CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_CORRUPT);   // sticky, no frames
        const kdc_output f0{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(d, &f0) == KDC_CORRUPT);     // sticky
        uint8_t buf[64] = {};
        int32_t rows = -1;
        CHECK(kdc_decoder_read(d, buf, sizeof buf, 48, 1, &rows) == KDC_CORRUPT);
        kdc_decoder_free(d);
    }
}

/* png.anim.truncated.png (the container cut mid-fdAT of frame 1, no IEND):
 * the base frame still decodes complete; frame 1 delivers the truthful
 * partial rect — exactly the 3 rows the partial datastream inflates, zeros
 * beyond — under KDC_TRUNCATED (the §6.13 discipline). */
static void apng_truncated_mid_fdat_incomplete(const char* test_data) {
    const std::string path = std::string(test_data) + "/images/png.anim.truncated.png";
    kdc_decoder* d = open_image(path.c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 2);
    const size_t stride = 48, size = stride * 12;
    int32_t rows = 0;
    // Frame 0 (the base IDAT) is complete: FRAME_DONE, full canvas.
    const kdc_output f0{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> frame0(size, 0);
    CHECK(kdc_decoder_read(d, frame0.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 12);
    // Frame 1: the container ended inside its datastream — 3 truthful rows,
    // the truncated verdict, and the repetition on the next read.
    const kdc_output f1{1, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> frame1(size, 0x5a), expected(48 * 12, 0);
    CHECK(kdc_decoder_read(d, frame1.data(), size, stride, 12, &rows) == KDC_TRUNCATED);
    CHECK(rows == 3);
    place_rect(expected, 12, 4, 4, 8, hex_pixels(kTruncatedF1Rows0To2));
    CHECK(frame1 == expected);
    CHECK(kdc_decoder_read(d, frame1.data(), size, stride, 12, &rows) == KDC_TRUNCATED);
    CHECK(rows == 0);  // the terminal status repeats, nothing re-written
    kdc_decoder_free(d);
    // The verdict does not depend on the feeding: byte-wise pushes decide
    // the same way, byte for byte.
    const std::vector<uint8_t> file = read_file(path.c_str());
    kdc_decoder* w = kdc_decoder_new();
    CHECK(w != nullptr);
    for (size_t i = 0; i < file.size(); ++i)
        CHECK(kdc_decoder_push(w, file.data() + i, 1) == KDC_NEED_INPUT);
    kdc_decoder_eof(w);
    kdc_info winfo{};
    CHECK(kdc_decoder_info(w, &winfo) == KDC_INFO_READY && winfo.frame_count == 2);
    CHECK(kdc_decoder_configure(w, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> wframe(size, 0x5a);
    CHECK(kdc_decoder_read(w, wframe.data(), size, stride, 12, &rows) == KDC_TRUNCATED);
    CHECK(rows == 3 && wframe == frame1);
    kdc_decoder_free(w);
    // A cut inside frame 1's fcTL: the acTL still declares 2 frames (a
    // header fact) but only frame 0's declaration arrived — the frame
    // table read reports the truthful truncation, and so does a read.
    size_t fctl1 = 8;
    int seen_fcTL = 0;
    while (fctl1 + 8 <= file.size()) {
        const uint32_t length = uint32_t(file[fctl1]) << 24 | uint32_t(file[fctl1 + 1]) << 16 |
                                uint32_t(file[fctl1 + 2]) << 8 | file[fctl1 + 3];
        if (std::memcmp(file.data() + fctl1 + 4, "fcTL", 4) == 0 && ++seen_fcTL == 2) break;
        fctl1 += 12 + length;
    }
    CHECK(seen_fcTL == 2 && fctl1 + 12 + 10 < file.size());
    kdc_decoder* c = kdc_decoder_new();
    CHECK(c != nullptr);
    CHECK(kdc_decoder_push(c, file.data(), fctl1 + 12 + 10) == KDC_NEED_INPUT);
    kdc_decoder_eof(c);
    kdc_info cinfo{};
    CHECK(kdc_decoder_info(c, &cinfo) == KDC_INFO_READY);
    CHECK(cinfo.frame_count == 2);  // the acTL's declared count, a header fact
    kdc_frame cframe{};
    CHECK(kdc_decoder_frame(c, 0, &cframe) == KDC_INFO_READY);
    CHECK(kdc_decoder_frame(c, 1, &cframe) == KDC_TRUNCATED);  // its fcTL never arrived
    // I-6: the undelivered frame's read reports rows = 0 — never a stale
    // row count from the base frame's decode (read frame 0 first so the
    // stale value would be 12).
    CHECK(kdc_decoder_configure(c, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> cbase(size, 0);
    CHECK(kdc_decoder_read(c, cbase.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 12);
    CHECK(kdc_decoder_configure(c, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> cframe_pixels(size, 0);
    CHECK(kdc_decoder_read(c, cframe_pixels.data(), size, stride, 12, &rows) == KDC_TRUNCATED);
    CHECK(rows == 0);
    kdc_decoder_free(c);
}

/* The frame facts are header data: an APNG session reports frame_count and
 * repetition at the first IDAT header [D6] — BEFORE end of stream — and the
 * pre-EOF info equals the end-of-stream one field by field. The frame table
 * stays end-of-stream-gated with ONE headers-known exception (the C2 fill):
 * the default image's declaration (its fcTL precedes IDAT, exactly one may
 * exist, the spec pins it to frame 0) answers pre-EOF — a later fdAT
 * frame's row does not (its fcTL arrives after the IDAT header). */
static void apng_info_is_header_data(const char* test_data) {
    const std::vector<uint8_t> file =
        read_file((std::string(test_data) + "/images/png.anim.three.png").c_str());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    kdc_info pre{}, info{};
    bool ready = false;
    size_t ready_offset = 0;
    for (size_t i = 0; i < file.size() && !ready; ++i) {
        CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
        if (kdc_decoder_info(d, &pre) == KDC_INFO_READY) {
            ready = true;
            ready_offset = i + 1;
        }
    }
    CHECK(ready);
    // Pre-EOF: the animation's header facts; frame 0's declaration rides
    // them (the default image's fcTL — the C2 exception, FULL's 10/100
    // delay), frame 1's row stays gated (its fcTL comes later in the
    // stream).
    CHECK(pre.frame_count == 3 && pre.repetition == 1);
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_INFO_READY);
    CHECK(frame.x == 0 && frame.y == 0 && frame.width == 12 && frame.height == 12);
    CHECK(frame.duration_ms == 100);  // the pre-IDAT fcTL's 10/100 delay
    CHECK(kdc_decoder_frame(d, 1, &frame) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    // The at-EOF info equals the pre-EOF one, field by field (D6).
    CHECK(info.format == pre.format && info.width == pre.width && info.height == pre.height);
    CHECK(info.has_alpha == pre.has_alpha && info.orientation == pre.orientation);
    CHECK(info.profile_kind == pre.profile_kind && info.profile_size == pre.profile_size);
    CHECK(info.frame_count == pre.frame_count && info.repetition == pre.repetition);
    // And the byte offset of the first READY is the IDAT header: the facts
    // arrive with the headers, not with the pixels.
    size_t idat_offset = 8;
    while (idat_offset + 8 <= file.size()) {
        const uint32_t length = uint32_t(file[idat_offset]) << 24 | uint32_t(file[idat_offset + 1]) << 16 |
                                uint32_t(file[idat_offset + 2]) << 8 | file[idat_offset + 3];
        if (std::memcmp(file.data() + idat_offset + 4, "IDAT", 4) == 0) break;
        idat_offset += 12 + length;
    }
    CHECK(ready_offset == idat_offset + 8);
    kdc_decoder_free(d);
}

/* PNG has no engine scale, animated or not: a scaled configure on an APNG
 * session refuses with KDC_UNSUPPORTED (the static-PNG rule, unchanged). */
static void apng_scaled_configure_refused(const char* test_data) {
    kdc_decoder* d = open_image((std::string(test_data) + "/images/png.anim.two.png").c_str());
    const kdc_output scaled{0, 6, 6, 0}, premul{0, 0, 0, 1}, f1{1, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &scaled) == KDC_UNSUPPORTED);
    CHECK(kdc_decoder_configure(d, &premul) == KDC_INFO_READY);  // premul is not scaling
    CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> pixels(48 * 12, 0);
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(), 48, 12, &rows) == KDC_FRAME_DONE);
    kdc_decoder_free(d);
}

/* png.anim.interlaced.png: a VALID animation over an Adam7 base image —
 * outside the managed decode scope (the unmanaged-feature verdict,
 * KDC_UNSUPPORTED, sticky), never a decode and never a data error. */
static void apng_interlaced_animation_refused(const char* test_data) {
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    push_file(d, (std::string(test_data) + "/images/png.anim.interlaced.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_UNSUPPORTED);
    CHECK(kdc_decoder_info(d, &info) == KDC_UNSUPPORTED);  // sticky
    kdc_decoder_free(d);
}

/* I-1: the streaming regime entered pre-EOF must never serve the base
 * image for another frame. The exact sequence: byte-wise pushes, at READY
 * configure(frame 0) and read one row (the regime enters), push the rest,
 * EOF, configure(frame 1) and read — the read must decode frame 1's own
 * pixels (FRAME_DONE), never the base image; on the truncated fixture the
 * same sequence must settle frame 1 TRUNCATED with the truthful partial
 * rows, never FRAME_DONE. */
static void apng_pre_eof_read_then_frame_switch(const char* test_data) {
    struct Shape { const char* file; kdc_status verdict; int32_t rows; bool base_pixels; };
    const Shape shapes[] = {
        {"png.anim.two.png", KDC_FRAME_DONE, 12, false},
        {"png.anim.truncated.png", KDC_TRUNCATED, 3, false},
    };
    for (const Shape& shape : shapes) {
        const std::vector<uint8_t> file =
            read_file((std::string(test_data) + "/images/").append(shape.file).c_str());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        const kdc_output f0{0, 0, 0, 0}, f1{1, 0, 0, 0};
        // Push to the first READY, enter the streaming regime with frame 0.
        kdc_info info{};
        bool ready = false;
        size_t i = 0;
        for (; i < file.size() && !ready; ++i) {
            CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
            if (kdc_decoder_info(d, &info) == KDC_INFO_READY) ready = true;
        }
        CHECK(ready);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        const size_t stride = 48, size = stride * 12;
        std::vector<uint8_t> rowbuf(stride, 0);
        int32_t rows = -1;
        const kdc_status first = kdc_decoder_read(d, rowbuf.data(), rowbuf.size(), stride, 1, &rows);
        CHECK(first == KDC_NEED_INPUT || first == KDC_ROWS);
        // Push the rest, signal EOF, switch to frame 1.
        for (; i < file.size(); ++i)
            CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
        kdc_decoder_eof(d);
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
        std::vector<uint8_t> frame1(size, 0), expected(size, 0);
        CHECK(kdc_decoder_read(d, frame1.data(), size, stride, 12, &rows) == shape.verdict);
        CHECK(rows == shape.rows);
        // Each shape pins its own rect pixels: the complete frame's 8
        // rows, the truncated frame's 3 truthful rows.
        place_rect(expected, 12, 4, 4, 8,
                   hex_pixels(shape.rows == 12 ? kTwoF1Pixels : kTruncatedF1Rows0To2));
        CHECK(frame1 == expected);
        kdc_decoder_free(d);
    }
}

/* I-2 + I-3: palette frames. The fdAT datastreams inherit the base image's
 * PLTE (and tRNS), so every frame ≥ 1 decodes through the palette (never a
 * corrupt verdict) and carries the tRNS alpha per palette entry. */
static void apng_palette_and_trns_frames(const char* test_data) {
    // png.anim.palette.png: 12×12 palette base, 8×8 rect frame at (4,4).
    // The palette index rule is (x + y) % 4; the palette is
    // red/green/blue/yellow, all alphas 255.
    kdc_decoder* d = open_image((std::string(test_data) + "/images/png.anim.palette.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 2);
    const size_t stride = 48, size = stride * 12;
    int32_t rows = 0;
    const kdc_output f1{1, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> frame1(size, 0);
    CHECK(kdc_decoder_read(d, frame1.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 12);
    const auto px = [&frame1](int x, int y, int c) {
        return frame1[(static_cast<size_t>(y) * 12 + x) * 4 + c];
    };
    // Rect pixel (4,4): index (4+4)%4 = 0 → red, opaque.
    CHECK(px(4, 4, 0) == 250 && px(4, 4, 1) == 0 && px(4, 4, 2) == 0 && px(4, 4, 3) == 255);
    // (5,4): index 1 → green; (6,4): index 2 → blue; (11,11): index (22)%4=2 → blue.
    CHECK(px(5, 4, 0) == 0 && px(5, 4, 1) == 250 && px(5, 4, 3) == 255);
    CHECK(px(6, 4, 2) == 250 && px(6, 4, 3) == 255);
    CHECK(px(11, 11, 2) == 250 && px(11, 11, 3) == 255);
    kdc_decoder_free(d);
    // png.anim.trns.png: the same layout with tRNS alphas [0, 128, 255, 255].
    kdc_decoder* t = open_image((std::string(test_data) + "/images/png.anim.trns.png").c_str());
    CHECK(kdc_decoder_info(t, &info) == KDC_INFO_READY);
    CHECK(kdc_decoder_configure(t, &f1) == KDC_INFO_READY);
    std::vector<uint8_t> trns1(size, 0);
    CHECK(kdc_decoder_read(t, trns1.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    const auto tpx = [&trns1](int x, int y, int c) {
        return trns1[(static_cast<size_t>(y) * 12 + x) * 4 + c];
    };
    // (4,4): index 0 → alpha 0; (5,4): index 1 → alpha 128; (6,4): index 2 → 255.
    CHECK(tpx(4, 4, 0) == 250 && tpx(4, 4, 3) == 0);
    CHECK(tpx(5, 4, 1) == 250 && tpx(5, 4, 3) == 128);
    CHECK(tpx(6, 4, 3) == 255);
    kdc_decoder_free(t);
}

/* I-4: the spec's two single-frame layouts. The default image as the sole
 * frame (fcTL 0 before IDAT, no fdAT) is a valid single-frame APNG whose
 * frame 0 is the base image — with the spec's first-fcTL dispose
 * normalization (PREVIOUS treated as BACKGROUND). The default image NOT
 * part of the animation (the spec's second layout: IDAT, then fcTL 0 +
 * one fdAT) is equally valid, and its frame 0 is the fdAT image — never
 * the default image the old pre-IDAT requirement silently identified. */
static void apng_default_image_layouts(const char* test_data) {
    const size_t stride = 48, size = stride * 12;
    int32_t rows = 0;
    // stillonly: the default image is the sole frame; its fcTL says
    // dispose PREVIOUS — normalized to BACKGROUND per the spec.
    kdc_decoder* s = open_image((std::string(test_data) + "/images/png.anim.stillonly.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(s, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 1);
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(s, 0, &frame) == KDC_INFO_READY);
    CHECK(frame.width == 12 && frame.height == 12);
    CHECK(frame.disposal == KDC_DISPOSE_BACKGROUND);  // PREVIOUS normalized
    const kdc_output f0{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(s, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> base(size, 0);
    CHECK(kdc_decoder_read(s, base.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    kdc_decoder_free(s);
    // staticnotframe: the default image is NOT part of the animation; the
    // sole frame is the fdAT image (a 12×6 rect at (0,0)) — a frame-0 read
    // must deliver THAT image, never the default image.
    kdc_decoder* n = open_image((std::string(test_data) + "/images/png.anim.staticnotframe.png").c_str());
    CHECK(kdc_decoder_info(n, &info) == KDC_INFO_READY);
    CHECK(info.frame_count == 1);
    CHECK(kdc_decoder_frame(n, 0, &frame) == KDC_INFO_READY);
    CHECK(frame.x == 0 && frame.y == 0 && frame.width == 12 && frame.height == 6);
    CHECK(kdc_decoder_configure(n, &f0) == KDC_INFO_READY);
    std::vector<uint8_t> frame0(size, 0);
    CHECK(kdc_decoder_read(n, frame0.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
    // The frame's own pixels stand out against the default image: the
    // frame rows are the tinted rect rows (row 0 differs from the base's
    // row 0), and the frame rect covers the top half — row 6 is outside it.
    // (`base` above is stillonly's decode — the same generator base image
    // is staticnotframe's default image.)
    bool differs = false;
    for (int x = 0; x < 12; ++x)
        if (frame0[x * 4] != base[x * 4] || frame0[x * 4 + 1] != base[x * 4 + 1]) { differs = true; break; }
    CHECK(differs);  // frame 0's row 0 is the fdAT image's, not the base's
    for (int x = 0; x < 12; ++x) {
        CHECK(frame0[6 * stride + x * 4 + 3] == 0);   // outside the frame rect: zero fill
        CHECK(frame0[11 * stride + x * 4 + 3] == 0);
    }
    kdc_decoder_free(n);
}

/* The one-frame first layout's declared duration flows BEFORE end of stream
 * (the C2 fill): png.anim.defaultimage.png — num_frames 1, its fcTL before
 * IDAT declaring delay 1/1 (1000 ms) — answers frame 0 at the headers, the
 * same declaration the end-of-stream table read serves (the cannot-retract
 * rule: exactly one pre-IDAT fcTL may exist, the spec pins it to frame 0).
 * The gate holds everywhere else pre-EOF: a static image has no table, and
 * the second layout's fcTL sits after the IDAT header. */
static void apng_default_image_duration_pre_eof(const char* test_data) {
    const std::string path = std::string(test_data) + "/images/png.anim.defaultimage.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    // The first IDAT chunk header (a proper chunk walk — the byte prefix
    // through its length+type is where the header verdict settles [D6]).
    size_t idat = 0;
    for (size_t off = 8; off + 12 <= file.size();) {
        const uint32_t length = (uint32_t(file[off]) << 24) | (uint32_t(file[off + 1]) << 16) |
                                (uint32_t(file[off + 2]) << 8) | uint32_t(file[off + 3]);
        if (std::memcmp(&file[off + 4], "IDAT", 4) == 0) { idat = off; break; }
        off += 12 + length;
    }
    CHECK(idat > 8);
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), idat + 8) == KDC_NEED_INPUT);  // pre-EOF
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.format == KDC_FORMAT_PNG && info.frame_count == 1);
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_INFO_READY);  // the headers-known declaration
    CHECK(frame.x == 0 && frame.y == 0 && frame.width == 12 && frame.height == 12);
    CHECK(frame.duration_ms == 1000);  // the fcTL's 1/1 delay
    CHECK(frame.disposal == KDC_DISPOSE_NONE && frame.blend == KDC_BLEND_SOURCE);
    CHECK(frame.required_frame == -1);
    // The static twin (no acTL, no table) keeps the gate: NEED_INPUT.
    kdc_decoder* s = kdc_decoder_new();
    CHECK(s != nullptr);
    const std::vector<uint8_t> twin = read_file((std::string(test_data) + "/images/png.anim.statictwin.png").c_str());
    CHECK(!twin.empty());
    CHECK(kdc_decoder_push(s, twin.data(), twin.size()) == KDC_NEED_INPUT);
    kdc_frame sframe{};
    CHECK(kdc_decoder_frame(s, 0, &sframe) == KDC_NEED_INPUT);
    kdc_decoder_free(s);
    // The withholding discipline (the F-1 gate): the exception answers only
    // once the HEADERS settled READY — never pre-IDAT, never on a refused
    // scan. The acTL and the pre-IDAT fcTL feed BEFORE the IDAT header, so
    // the declaration's facts exist while the header verdict is still
    // withheld: a prefix through the fcTL chunk must NOT answer READY (the
    // info still asks for input, the frame read never outruns it).
    kdc_decoder* p = kdc_decoder_new();
    CHECK(p != nullptr);
    size_t prefix = 0;
    for (size_t off = 8; off + 12 <= file.size();) {
        const uint32_t length = (uint32_t(file[off]) << 24) | (uint32_t(file[off + 1]) << 16) |
                                (uint32_t(file[off + 2]) << 8) | uint32_t(file[off + 3]);
        if (std::memcmp(&file[off + 4], "fcTL", 4) == 0) { prefix = off + 12 + length; break; }
        off += 12 + length;
    }
    CHECK(prefix > 8);  // the fcTL is in, the IDAT header is not
    CHECK(kdc_decoder_push(p, file.data(), prefix) == KDC_NEED_INPUT);
    kdc_info early_info{};
    CHECK(kdc_decoder_info(p, &early_info) == KDC_NEED_INPUT);  // the info withholds
    kdc_frame early{};
    CHECK(kdc_decoder_frame(p, 0, &early) == KDC_NEED_INPUT);   // the frame read withholds too
    kdc_decoder_free(p);
    // A refused APNG scan (the interlaced fixture refuses at the IDAT
    // header — the unmanaged-feature verdict) refuses through the frame
    // read as well: the sticky mapped status, never a READY serving the
    // declaration of a session whose headers did not settle.
    kdc_decoder* x = kdc_decoder_new();
    CHECK(x != nullptr);
    const std::vector<uint8_t> interlaced = read_file((std::string(test_data) + "/images/png.anim.interlaced.png").c_str());
    CHECK(!interlaced.empty());
    size_t idat_at = 0;
    for (size_t off = 8; off + 12 <= interlaced.size();) {
        const uint32_t length = (uint32_t(interlaced[off]) << 24) | (uint32_t(interlaced[off + 1]) << 16) |
                                (uint32_t(interlaced[off + 2]) << 8) | uint32_t(interlaced[off + 3]);
        if (std::memcmp(&interlaced[off + 4], "IDAT", 4) == 0) { idat_at = off; break; }
        off += 12 + length;
    }
    CHECK(idat_at > 8);
    CHECK(kdc_decoder_push(x, interlaced.data(), idat_at + 8) == KDC_NEED_INPUT);
    // The frame read never drives the walk: without the info poll nothing
    // has settled — NEED_INPUT, never a READY.
    kdc_frame refused{};
    CHECK(kdc_decoder_frame(x, 0, &refused) == KDC_NEED_INPUT);
    // The info refuses the interlaced scan (the unmanaged-feature verdict,
    // sticky); the frame read then returns the SAME mapped status — kodec.h's
    // every-function rule — never a READY serving a refused session.
    kdc_info refused_info{};
    CHECK(kdc_decoder_info(x, &refused_info) == KDC_UNSUPPORTED);
    CHECK(kdc_decoder_frame(x, 0, &refused) == KDC_UNSUPPORTED);
    kdc_decoder_free(x);
    // End of stream: the same declaration through the table read.
    CHECK(kdc_decoder_push(d, file.data() + idat + 8, file.size() - idat - 8) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    kdc_frame eof_frame{};
    CHECK(kdc_decoder_frame(d, 0, &eof_frame) == KDC_INFO_READY);
    CHECK(eof_frame.duration_ms == 1000);
    CHECK(eof_frame.x == frame.x && eof_frame.y == frame.y);
    CHECK(eof_frame.width == frame.width && eof_frame.height == frame.height);
    kdc_decoder_free(d);
}

/* I-5: num_frames above the spec's unsigned-int range (0..2^31-1) and the
 * ABI's int32 field refuses as malformed (a count the session cannot
 * represent truthfully), sticky, never a negative frame_count. */
static void apng_huge_frame_count_refused(const char* test_data) {
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    push_file(d, (std::string(test_data) + "/images/png.anim.hugeframes.png").c_str());
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_CORRUPT);
    CHECK(info.frame_count == 0);  // no info on a failed open — never a negative count
    kdc_frame frame{};
    CHECK(kdc_decoder_frame(d, 0, &frame) == KDC_CORRUPT);
    kdc_decoder_free(d);
}

/* FIX ROUND 2 — the three re-review findings, pinned at the session level.

 * I-4 RESIDUE: the static-image-as-frame-0 animation (stillonly) must not
 * settle its frame pre-EOF — the spec's determination (num_frames vs the
 * final fcTL count) lands at stream end. Pre-EOF reads deliver canvas rows
 * but stay NEED_INPUT; FRAME_DONE lands at EOF.
 * N-1: a fcTL-designated frame 0 whose data is pending (layout 2, the fcTL
 * after IDAT) must never stream the default image as its pixels — pre-EOF
 * reads stay NEED_INPUT until the whole-frame path decodes the frame at
 * end of stream; every readFrame(0) call delivers identical true pixels.
 * N-2: an acTL with no fcTL (num_frames >= 1) is legally indeterminate
 * pre-EOF (the info stays unreported — NEED_INPUT) and CORRUPT at end of
 * stream — never "complete then corrupt". */
static void apng_fix_round2_eof_truthfulness(const char* test_data) {
    const size_t stride = 48, size = stride * 12;
    int32_t rows = -1;
    // I-4 residue: stillonly pre-EOF — rows stream, the frame never
    // settles before end of stream.
    {
        const std::vector<uint8_t> file =
            read_file((std::string(test_data) + "/images/png.anim.stillonly.png").c_str());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        const kdc_output f0{0, 0, 0, 0};
        kdc_info info{};
        bool ready = false;
        size_t i = 0;
        for (; i < file.size() && !ready; ++i) {
            CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
            if (kdc_decoder_info(d, &info) == KDC_INFO_READY) ready = true;
        }
        CHECK(ready);  // the layout-1 fcTL precedes IDAT: the headers are complete
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        std::vector<uint8_t> all(size, 0);
        // Push the rest chunk-wise, reading between pushes: every pre-EOF
        // read must stay NEED_INPUT (or deliver rows under KDC_ROWS) —
        // never FRAME_DONE, never a settled verdict. The streaming
        // contract: each read writes THIS call's rows at dst[0..rows) —
        // the caller advances the window (offset = delivered × stride).
        bool saw_rows = false;
        bool settled_pre_eof = false;
        int32_t delivered = 0;
        while (i < file.size()) {
            size_t chunk = 64;
            if (chunk > file.size() - i) chunk = file.size() - i;
            CHECK(kdc_decoder_push(d, file.data() + i, chunk) == KDC_NEED_INPUT);
            i += chunk;
            if (delivered < 12) {
                const kdc_status st = kdc_decoder_read(
                    d, all.data() + static_cast<size_t>(delivered) * stride,
                    size - static_cast<size_t>(delivered) * stride, stride, 12 - delivered, &rows);
                if (st == KDC_ROWS) { saw_rows = true; delivered += rows; }
                if (st == KDC_FRAME_DONE) settled_pre_eof = true;
                CHECK(st == KDC_NEED_INPUT || st == KDC_ROWS);
            }
        }
        CHECK(saw_rows);  // canvas rows streamed
        CHECK(!settled_pre_eof);  // the acceptance never lands before EOF
        CHECK(delivered == 12);  // every row crossed (truthful streaming rows)
        kdc_decoder_eof(d);
        // The acceptance lands at EOF only: the verdict settles over the
        // rows that already crossed (the EOF read itself writes no new
        // rows — the frame was fully delivered pre-EOF).
        CHECK(kdc_decoder_read(d, all.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
        CHECK(rows == 0);
        const std::vector<uint8_t> base_first_row = hex_pixels(kBaseFirstRowPixels);
        CHECK(std::memcmp(all.data(), base_first_row.data(), base_first_row.size()) == 0);
        kdc_decoder_free(d);
    }
    // N-1: layout 2 pre-EOF — the fcTL-designated frame 0 has no pixels to
    // stream; the read stays NEED_INPUT (never the default image), and at
    // EOF the whole-frame path decodes the frame's own pixels.
    {
        const std::vector<uint8_t> file =
            read_file((std::string(test_data) + "/images/png.anim.staticnotframe.png").c_str());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        const kdc_output f0{0, 0, 0, 0};
        kdc_info info{};
        bool ready = false;
        size_t i = 0;
        for (; i < file.size(); ++i) {
            CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
            if (kdc_decoder_info(d, &info) == KDC_INFO_READY) { ready = true; break; }
        }
        CHECK(!ready);  // the frame-0 declaration is pending: no READY yet
        // The suspended session: the info does not report and a read
        // answers NEED_INPUT without a configure (nothing delivered,
        // nothing written).
        std::vector<uint8_t> nothing(size, 0x5a);
        const std::vector<uint8_t> intact(nothing);
        CHECK(kdc_decoder_read(d, nothing.data(), size, stride, 12, &rows) == KDC_NEED_INPUT);
        CHECK(rows == 0 && nothing == intact);  // suspended: nothing delivered, nothing written
        kdc_decoder_eof(d);
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, nothing.data(), size, stride, 12, &rows) == KDC_FRAME_DONE);
        CHECK(rows == 12);
        // The frame's own pixels: the tinted rect rows — NOT the default image.
        CHECK(nothing[0] == 0x9a && nothing[1] == 0x2f && nothing[2] == 0xcf);
        for (int x = 0; x < 12; ++x)
            CHECK(nothing[6 * stride + x * 4 + 3] == 0);  // outside the rect: zero fill
        kdc_decoder_free(d);
    }
    // N-2: an acTL with no fcTL — legally indeterminate pre-EOF (the info
    // stays unreported), CORRUPT at end of stream. One verdict, never
    // "complete then corrupt".
    {
        const std::vector<uint8_t> file =
            read_file((std::string(test_data) + "/images/png.anim.nofctl.png").c_str());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        const kdc_output f0{0, 0, 0, 0};
        kdc_info info{};
        bool ready = false;
        for (size_t i = 0; i < file.size(); ++i) {
            CHECK(kdc_decoder_push(d, file.data() + i, 1) == KDC_NEED_INPUT);
            if (kdc_decoder_info(d, &info) == KDC_INFO_READY) ready = true;
        }
        CHECK(!ready);  // "no fcTL yet" is legally indeterminate: no READY pre-EOF
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, 12, &rows) == KDC_NEED_INPUT);
        CHECK(buf == intact);  // nothing delivered pre-EOF
        kdc_decoder_eof(d);
        CHECK(kdc_decoder_info(d, &info) == KDC_CORRUPT);
        CHECK(kdc_decoder_configure(d, &f0) == KDC_CORRUPT);   // sticky
        CHECK(kdc_decoder_read(d, buf.data(), size, stride, 12, &rows) == KDC_CORRUPT);
        kdc_decoder_free(d);
    }
}

/* ── The sampled row-skip surface (kdc_output.sample_size) ────────────────
 * The plan's task 1: the ABI field + the PngStream non-interlaced row-skip
 * + the settle matrix §5.3. The canonical sampled flow configures BEFORE
 * end of stream (the transmission order the design §4.6 pins: the factor
 * reaches the stream before the staging canvas arms, so the sampled
 * session never materializes the full w*4*h staging). */

static kdc_output sampled_output(int32_t n) {
    kdc_output out{};
    out.sample_size = n;
    return out;
}

/* The test's oracle: the independent reference port of the Kotlin walk's
 * formulas (Resampler.roundedDimension, SampledDecode.phaseCoord) —
 * deliberately NOT an alias of the production sampled_grid.h definitions,
 * so a production drift cannot hide behind its own arithmetic. */
static int32_t ref_rounded_dimension(int32_t dim, int32_t n) {
    const int32_t quotient = dim / n;
    const int32_t remainder = dim % n;
    const int32_t v = remainder >= n - remainder ? quotient + 1 : quotient;
    return v < 1 ? 1 : v;
}

static int32_t ref_phase_coord(int32_t i, int32_t n, int32_t source_extent) {
    const int64_t raw = static_cast<int64_t>(i) * n + n / 2;
    const int64_t last = static_cast<int64_t>(source_extent) - 1;
    return static_cast<int32_t>(raw < last ? raw : last);
}

/* The inverse-grid reference port (the APNG fdAT mapping's rect test):
 * the unique i with phase_coord(i, n, dim) == c, else −1 — written
 * independently of production (a full scan) so a drift cannot hide. The
 * DOMAIN is a contract both ports state: c is a canvas coordinate
 * (0 <= c < dim), everything else is off-domain −1. */
static int32_t ref_phase_inverse(int32_t c, int32_t n, int32_t source_extent) {
    if (c < 0 || c >= source_extent) return -1;
    const int32_t out = ref_rounded_dimension(source_extent, n);
    for (int32_t i = 0; i < out; ++i)
        if (ref_phase_coord(i, n, source_extent) == c) return i;
    return -1;
}

/* The C++ port equivalence (the plan's step 1): the production definitions
 * against the independent reference over the small-domain sweep AND the
 * production envelope corners, plus the Kotlin walk's recorded decode
 * sizes (ResamplerWalkTest's pins — 320×240 toward 27×19 decodes 27×20,
 * 640×479 toward 320×239 decodes 320×240, the rounded-tail +1h class of
 * baby_tux 240×246 at n = 8). */
static void sampled_formulas_port_the_kotlin_walk() {
    for (int32_t n = 1; n <= 64; ++n) {
        for (int32_t dim = 0; dim <= 2048; ++dim) {
            CHECK(kodec::rounded_dim(dim, n) == ref_rounded_dimension(dim, n));
            for (int32_t i = 0; i < 3 * n + 4; ++i)  // well past the clamp
                CHECK(kodec::phase_coord(i, n, dim) == ref_phase_coord(i, n, dim));
        }
        for (int32_t dim : {1, 2, 65534, 65535, 1 << 22, (1 << 23) - 1}) {
            CHECK(kodec::rounded_dim(dim, n) == ref_rounded_dimension(dim, n));
            const int32_t last = kodec::rounded_dim(dim, n) - 1;
            CHECK(kodec::phase_coord(last, n, dim) == ref_phase_coord(last, n, dim));
            CHECK(kodec::phase_coord(last + 1, n, dim) == dim - 1);  // the tail edge gather
        }
        // The inverse (the APNG rect mapping): every grid coordinate
        // inverts to its index, every off-grid coordinate to −1 — n >= 2
        // only (the grid does not exist below that). The clamp classes
        // fit in the small domain.
        if (n >= 2) {
            for (int32_t dim = 0; dim <= 64; ++dim) {
                const int32_t out = ref_rounded_dimension(dim, n);
                for (int32_t c = 0; c < dim; ++c)
                    CHECK(kodec::phase_inverse(c, n, dim) == ref_phase_inverse(c, n, dim));
                if (dim > 0) {  // dim == 0 has no canvas coordinates to round-trip
                    for (int32_t i = 0; i < out; ++i)
                        CHECK(kodec::phase_inverse(kodec::phase_coord(i, n, dim), n, dim) == i);
                    // The off-domain edges: refused, never wrapped.
                    CHECK(kodec::phase_inverse(-1, n, dim) == -1);
                    CHECK(kodec::phase_inverse(dim, n, dim) == -1);
                    CHECK(kodec::phase_inverse(dim + 7, n, dim) == -1);
                }
            }
        }
    }
    // The walk's recorded decode sizes (the Kotlin pins, byte-exact):
    CHECK(kodec::rounded_dim(320, 12) == 27 && kodec::rounded_dim(240, 12) == 20);
    CHECK(kodec::rounded_dim(640, 2) == 320 && kodec::rounded_dim(479, 2) == 240);
    CHECK(kodec::rounded_dim(100, 3) == 33 && kodec::rounded_dim(80, 3) == 27);
    CHECK(kodec::rounded_dim(100, 2) == 50 && kodec::rounded_dim(80, 2) == 40);
    CHECK(kodec::rounded_dim(240, 8) == 30 && kodec::rounded_dim(246, 8) == 31);
    CHECK(kodec::rounded_dim(240, 4) == 60 && kodec::rounded_dim(246, 4) == 62);
    CHECK(kodec::rounded_dim(512, 8) == 64 && kodec::rounded_dim(512, 2) == 256);
    CHECK(kodec::rounded_dim(640, 1) == 640 && kodec::rounded_dim(479, 1) == 479);
}

/* A sampled session driven the canonical way: the whole file pushed, the
 * info polled pre-EOF (the streaming verdict), the configure transmitted,
 * then end of stream and the whole-frame read. Returns the pixel buffer. */
static std::vector<uint8_t> sampled_whole_read(const std::string& path, int32_t n,
                                               kdc_status* status, int32_t* rows,
                                               int32_t* out_w, int32_t* out_h) {
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);  // pre-EOF: the streaming verdict
    const kdc_output sampled = sampled_output(n);
    const kdc_status configured = kdc_decoder_configure(d, &sampled);
    CHECK(configured == KDC_INFO_READY);
    if (configured != KDC_INFO_READY) {
        kdc_decoder_free(d);
        return {};
    }
    CHECK(kdc_decoder_output_size(d, out_w, out_h) == KDC_INFO_READY);
    kdc_decoder_eof(d);
    const size_t stride = static_cast<size_t>(*out_w) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(*out_h), 0xab);
    *status = kdc_decoder_read(d, pixels.data(), pixels.size(), stride, *out_h, rows);
    kdc_decoder_free(d);
    return pixels;
}

/* The surface contract: the refusals (a negative value, the mutual
 * exclusivity with max_width/max_height and crop_*), the identity classes
 * (absent = 0 = 1: the exact current behavior), the sampled geometry and
 * its grid-extraction parity against the unsampled decode, the format
 * scope (JPEG/WebP/animated/interlaced → KDC_UNSUPPORTED), and the
 * end-of-stream re-configure rule (the same factor re-configures freely; a
 * changed factor is refused — the settled canvas cannot re-materialize the
 * skipped rows). */
static void sampled_surface_contract(const char* test_data) {
    int32_t rows = 0, w = 0, h = 0;
    const std::string rgba = std::string(test_data) + "/images/png.rgba.png";  // 6×2
    // The reference: the unsampled decode, whole frame.
    std::vector<uint8_t> full;
    {
        kdc_decoder* d = open_image(rgba.c_str());
        const kdc_output base{};
        CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
        full.assign(24 * 2, 0);
        CHECK(kdc_decoder_read(d, full.data(), full.size(), 24, 2, &rows) == KDC_FRAME_DONE);
        kdc_decoder_free(d);
    }
    // The identity classes: absent == 0 == 1 (output_size and bytes).
    for (const kdc_output identity : {kdc_output{}, sampled_output(0), sampled_output(1)}) {
        kdc_decoder* d = kdc_decoder_new();
        const std::vector<uint8_t> file = read_file(rgba.c_str());
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(kdc_decoder_configure(d, &identity) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY && w == 6 && h == 2);
        kdc_decoder_eof(d);
        uint8_t buf[48] = {};
        CHECK(kdc_decoder_read(d, buf, sizeof buf, 24, 2, &rows) == KDC_FRAME_DONE && rows == 2);
        CHECK(std::memcmp(buf, full.data(), 48) == 0);
        kdc_decoder_free(d);
    }
    // The argument refusals, each leaving the session configurable.
    {
        kdc_decoder* d = kdc_decoder_new();
        const std::vector<uint8_t> file = read_file(rgba.c_str());
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        kdc_output negative = sampled_output(-1);
        CHECK(kdc_decoder_configure(d, &negative) == KDC_INVALID_ARGUMENT);
        kdc_output with_max = sampled_output(2);
        with_max.max_width = 3;
        CHECK(kdc_decoder_configure(d, &with_max) == KDC_INVALID_ARGUMENT);
        kdc_output with_max_h = sampled_output(2);
        with_max_h.max_height = 1;
        CHECK(kdc_decoder_configure(d, &with_max_h) == KDC_INVALID_ARGUMENT);
        kdc_output with_crop = sampled_output(2);
        with_crop.crop_width = 2;
        CHECK(kdc_decoder_configure(d, &with_crop) == KDC_INVALID_ARGUMENT);
        kdc_output with_origin = sampled_output(2);
        with_origin.crop_x = 1;
        CHECK(kdc_decoder_configure(d, &with_origin) == KDC_INVALID_ARGUMENT);
        // After every refusal the valid sampled configure still lands.
        kdc_output valid = sampled_output(2);
        CHECK(kdc_decoder_configure(d, &valid) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY && w == 3 && h == 1);
        kdc_decoder_eof(d);
        uint8_t buf[12] = {};
        CHECK(kdc_decoder_read(d, buf, sizeof buf, 12, 1, &rows) == KDC_FRAME_DONE && rows == 1);
        // The grid parity: row phase_coord(0,2,2) = 1, cols 1/3/5.
        const uint8_t* src = full.data() + 24 * ref_phase_coord(0, 2, 2);
        for (int32_t x = 0; x < 3; ++x)
            CHECK(std::memcmp(buf + x * 4, src + ref_phase_coord(x, 2, 6) * 4, 4) == 0);
        kdc_decoder_free(d);
    }
    // The format scope (the task-2 shape): JPEG (the native scale is the
    // max_* route) and WebP (never samples) refuse — through the at-EOF
    // open, the scope check precedes any transmission. An animation over
    // an interlaced base refuses through its own sticky open verdict.
    // The animated (non-interlaced) and the static interlaced PNGs are
    // now SERVED (the task-2 lift): their canonical pre-EOF configures
    // land, and their pixel parity lives in the tests below.
    {
        struct Case { const char* file; };
        // JPEG (the native scale is the max_* route) and WebP (never
        // samples) refuse through the at-EOF open — the scope check
        // precedes any transmission.
        for (const Case& c : {Case{"images/jpeg.rgb.jpeg"}, Case{"images/webp.lossy.webp"}}) {
            const std::string path = std::string(test_data) + "/" + c.file;
            kdc_decoder* d = open_image(path.c_str());
            const kdc_output sampled = sampled_output(2);
            CHECK(kdc_decoder_configure(d, &sampled) == KDC_UNSUPPORTED);
            kdc_decoder_free(d);
        }
        // An animation over an interlaced base: the sticky UNSUPPORTED
        // open verdict answers the info and every configure (the scope
        // never reaches a sampled transmission).
        {
            const std::string path = std::string(test_data) + "/images/png.anim.interlaced.png";
            const std::vector<uint8_t> file = read_file(path.c_str());
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_UNSUPPORTED);
            const kdc_output sampled = sampled_output(2);
            CHECK(kdc_decoder_configure(d, &sampled) == KDC_UNSUPPORTED);
            kdc_decoder_free(d);
        }
        // The animated (non-interlaced) and the static interlaced PNGs
        // are now SERVED (the task-2 lift): their canonical pre-EOF
        // configures land; the pixel parity lives in the tests below.
        for (const Case& c : {Case{"images/png.anim.two.png"}, Case{"images/png.interlaced.png"}}) {
            const std::string path = std::string(test_data) + "/" + c.file;
            const std::vector<uint8_t> file = read_file(path.c_str());
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            const kdc_output sampled = sampled_output(2);
            CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
            kdc_decoder_free(d);
        }
    }
    // The end-of-stream re-configure rule: the EOF-open armed the identity
    // canvas (no configure had a chance pre-EOF), so the same factor
    // (identity) re-configures freely and a changed factor is refused.
    {
        kdc_decoder* d = kdc_decoder_new();
        const std::vector<uint8_t> file = read_file(rgba.c_str());
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(d);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        const kdc_output base{};
        CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);  // identity: free
        const kdc_output sampled = sampled_output(2);
        CHECK(kdc_decoder_configure(d, &sampled) == KDC_INVALID_ARGUMENT);
        // The refusal left the session untouched: the identity read still lands.
        uint8_t buf[48] = {};
        CHECK(kdc_decoder_read(d, buf, sizeof buf, 24, 2, &rows) == KDC_FRAME_DONE && rows == 2);
        CHECK(std::memcmp(buf, full.data(), 48) == 0);
        kdc_decoder_free(d);
    }
}

/* The cross-implementation arbitration: the native row-skip decode against
 * the Kotlin gather's goldens (the v1 reference the sampled plan captured:
 * the full decode + SampledDecode's phase grid). Byte equality is the
 * formula equivalence proof at the pixel level. */
static void sampled_png_matches_the_kotlin_goldens(const char* test_data) {
    struct State {
        const char* file;
        int32_t n;
        int32_t out_w, out_h;  // states.tsv's recorded decode size
        const char* golden;    // the Kotlin-gathered pixels (null: checked via the sweep case below)
    };
    const State states[] = {
        {"sampled-decode/inputs/mandrill_512.png", 8, 64, 64,
         "sampled-decode/pixels/mandrill512png-f0-t64x64.rgba"},
        {"sampled-decode/inputs/mandrill_512.png", 2, 256, 256, nullptr},
        {"sampled-decode/inputs/baby_tux.png", 8, 30, 31,
         "sampled-decode/pixels/babyTux-f0-t30x30.rgba"},
        {"sampled-decode/inputs/baby_tux.png", 4, 60, 62,
         "sampled-decode/pixels/babyTux-f0-t60x61.rgba"},
    };
    for (const State& s : states) {
        kdc_status status = KDC_NEED_INPUT;
        int32_t rows = 0, w = 0, h = 0;
        std::vector<uint8_t> got;
        got = sampled_whole_read(std::string(test_data) + "/" + s.file, s.n,
                                 &status, &rows, &w, &h);
        CHECK(status == KDC_FRAME_DONE);
        CHECK(w == s.out_w && h == s.out_h);  // the walk's rounded size, Kotlin-exact
        const size_t expect = static_cast<size_t>(s.out_w) * 4 * static_cast<size_t>(s.out_h);
        CHECK(got.size() == expect);
        int32_t frows = 0;
        std::vector<uint8_t> full;  // the unsampled decode, the extraction oracle
        {
            const std::vector<uint8_t> file = read_file((std::string(test_data) + "/" + s.file).c_str());
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            kdc_output base{};
            CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
            CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY);
            kdc_decoder_eof(d);
            full.assign(static_cast<size_t>(w) * 4 * static_cast<size_t>(h), 0);
            CHECK(kdc_decoder_read(d, full.data(), full.size(), static_cast<size_t>(w) * 4, h, &frows) ==
                  KDC_FRAME_DONE);
            kdc_decoder_free(d);
        }
        // The native grid == the independent reference extraction of the full decode.
        for (int32_t y = 0; y < s.out_h; ++y) {
            const uint8_t* src = full.data() +
                static_cast<size_t>(ref_phase_coord(y, s.n, h)) * static_cast<size_t>(w) * 4;
            uint8_t* dst_row = got.data() + static_cast<size_t>(y) * static_cast<size_t>(s.out_w) * 4;
            for (int32_t x = 0; x < s.out_w; ++x)
                CHECK(std::memcmp(dst_row + static_cast<size_t>(x) * 4,
                                  src + static_cast<size_t>(ref_phase_coord(x, s.n, w)) * 4, 4) == 0);
        }
        // The Kotlin golden, when captured.
        if (s.golden) {
            const std::vector<uint8_t> golden = read_file((std::string(test_data) + "/" + s.golden).c_str());
            CHECK(golden.size() == expect);
            CHECK(golden == got);
        }
    }
}

/* The settle matrix §5.3 (PNG non-interlaced), on the byte-addressable
 * row fixtures: truncation before phaseCoord(0), mid-stream (between kept
 * rows), and the QUEUE TRUTH — a file cut after the last kept row but
 * before the tail source rows settles TRUNCATED, never a false DONE (a
 * skipped materialization is not a decoded row); plus the corruption class
 * and the bytewise-push determinism. Every fixture's decoded rows carry
 * the REAL grid pixels (vs the base extraction); everything beyond is the
 * opaque prefill. */
static void sampled_settle_matrix(const char* test_data) {
    const std::string base_path = std::string(test_data) + "/row-skip/tall-base.png";
    struct Case {
        const char* file;
        int32_t n;
        kdc_status status;
        int32_t rows;      // the settling read's *rows (the delivered count)
        int32_t out_w, out_h;
    };
    const Case cases[] = {
        {"row-skip/tall-base.png", 2, KDC_FRAME_DONE, 5, 23, 5},
        {"row-skip/tall-base.png", 3, KDC_FRAME_DONE, 3, 15, 3},
        {"row-skip/tall-base.png", 4, KDC_FRAME_DONE, 3, 12, 3},   // both tail clamps bite
        {"row-skip/tall-cut-r0.png", 2, KDC_TRUNCATED, 0, 23, 5},  // before phaseCoord(0)
        {"row-skip/tall-cut-r0.png", 3, KDC_TRUNCATED, 0, 15, 3},
        {"row-skip/tall-cut-r3.png", 2, KDC_TRUNCATED, 2, 23, 5},  // mid-stream: dy+1
        {"row-skip/tall-cut-r4.png", 3, KDC_TRUNCATED, 2, 15, 3},  // mid-stream: dy+1
        {"row-skip/tall-cut-r7.png", 3, KDC_TRUNCATED, 3, 15, 3},  // THE QUEUE TRUTH
        {"row-skip/tall-corrupt-mid.png", 3, KDC_CORRUPT, 2, 15, 3},  // the corruption class
    };
    // The base's sampled grids per divisor (the extraction oracle).
    std::vector<uint8_t> base_full;
    int32_t bw = 0, bh = 0;
    {
        kdc_status status = KDC_NEED_INPUT;
        int32_t brows = 0;
        base_full = sampled_whole_read(base_path, 0, &status, &brows, &bw, &bh);
        CHECK(status == KDC_FRAME_DONE && brows == 10 && bw == 46 && bh == 10);
    }
    for (const Case& c : cases) {
        const auto run = [&](bool bytewise) {
            const std::string path = std::string(test_data) + "/" + c.file;
            const std::vector<uint8_t> file = read_file(path.c_str());
            CHECK(!file.empty());
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            size_t offset = 0;
            do {
                const size_t step = bytewise ? 1 : file.size();
                const size_t take = step > file.size() - offset ? file.size() - offset : step;
                CHECK(kdc_decoder_push(d, file.data() + offset, take) == KDC_NEED_INPUT);
                offset += take;
            } while (offset < file.size());
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            const kdc_output sampled = sampled_output(c.n);
            CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
            int32_t w = 0, h = 0;
            CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY);
            CHECK(w == c.out_w && h == c.out_h);
            kdc_decoder_eof(d);
            const size_t stride = static_cast<size_t>(c.out_w) * 4;
            std::vector<uint8_t> pixels(stride * static_cast<size_t>(c.out_h), 0xab);
            int32_t rows = -1;
            const kdc_status status = kdc_decoder_read(d, pixels.data(), pixels.size(), stride,
                                                       c.out_h, &rows);
            CHECK(status == c.status);
            CHECK(rows == c.rows);
            kdc_decoder_free(d);
            return pixels;
        };
        const std::vector<uint8_t> whole = run(false);
        const std::vector<uint8_t> bytewise = run(true);
        CHECK(bytewise == whole);  // the push pattern never moves the verdict
        // The delivered rows are the REAL grid pixels (the base extraction);
        // everything beyond is the opaque prefill (0,0,0,255).
        const size_t stride = static_cast<size_t>(c.out_w) * 4;
        for (int32_t y = 0; y < c.out_h; ++y) {
            const uint8_t* row = whole.data() + static_cast<size_t>(y) * stride;
            if (y < c.rows) {
                const uint8_t* src = base_full.data() +
                    static_cast<size_t>(ref_phase_coord(y, c.n, bh)) * static_cast<size_t>(bw) * 4;
                for (int32_t x = 0; x < c.out_w; ++x)
                    CHECK(std::memcmp(row + static_cast<size_t>(x) * 4,
                                      src + static_cast<size_t>(ref_phase_coord(x, c.n, bw)) * 4, 4) == 0);
            } else {
                for (int32_t x = 0; x < c.out_w; ++x)
                    CHECK(row[x * 4] == 0 && row[x * 4 + 1] == 0 &&
                          row[x * 4 + 2] == 0 && row[x * 4 + 3] == 255);
            }
        }
    }
}

/* The streaming regime (the fix round's N-2 pin): a session fed
 * INCREMENTALLY — the info polled pre-EOF, the sampled configure served
 * pre-EOF, rows read before end of stream, the tail pushed between the
 * reads — delivers byte-identically to the at-EOF resolve (the two regimes
 * agree: the staging geometry is the transmitted factor's, whichever
 * regime arms it). */
static void sampled_streaming_matches_whole(const char* test_data) {
    const std::string path = std::string(test_data) + "/row-skip/tall-base.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(file.size() > 24);
    // The at-EOF resolve (the oracle).
    kdc_status status = KDC_NEED_INPUT;
    int32_t rows = 0, w = 0, h = 0;
    const std::vector<uint8_t> whole = sampled_whole_read(path, 3, &status, &rows, &w, &h);
    CHECK(status == KDC_FRAME_DONE && w == 15 && h == 3);
    // The streaming session: everything short of end of stream.
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    const size_t head = file.size() - 24;
    CHECK(kdc_decoder_push(d, file.data(), head) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);  // the pre-EOF verdict
    const kdc_output sampled = sampled_output(3);
    CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
    int32_t sw = 0, sh = 0;
    CHECK(kdc_decoder_output_size(d, &sw, &sh) == KDC_INFO_READY);
    CHECK(sw == 15 && sh == 3);  // the streaming geometry is the sampled one
    // Incremental single-row reads BEFORE end of stream: the tail pushes
    // happen between reads, exactly the binding's lazy-feed shape. The
    // frame may settle BEFORE the file ends (a static image's rows decide —
    // the corpus-pinned pre-EOF completion): the settling call may deliver
    // the last row itself (KDC_ROWS and KDC_FRAME_DONE both carry *rows).
    std::vector<uint8_t> streamed;
    uint8_t row[15 * 4];
    size_t fed = head;
    for (int guard = 0; guard < 64; ++guard) {
        const kdc_status st = kdc_decoder_read(d, row, sizeof row, sizeof row, 1, &rows);
        if (st == KDC_ROWS || st == KDC_FRAME_DONE) {
            CHECK(rows >= 0 && rows <= 1);
            streamed.insert(streamed.end(), row,
                            row + static_cast<size_t>(rows) * sizeof row);
            if (st == KDC_FRAME_DONE) break;
            continue;
        }
        CHECK(st == KDC_NEED_INPUT);
        if (fed < file.size()) {  // feed the rest, one 8-byte bite at a time
            const size_t bite = file.size() - fed < 8 ? file.size() - fed : 8;
            CHECK(kdc_decoder_push(d, file.data() + fed, bite) == KDC_NEED_INPUT);
            fed += bite;
            continue;
        }
        kdc_decoder_eof(d);
    }
    CHECK(streamed.size() == whole.size());
    CHECK(streamed == whole);  // the two regimes agree, byte-for-byte
    kdc_decoder_free(d);
}

/* ── Task 2: the Adam7 sampled decode (the partial-pass buffer) and the
 * APNG canvas-grid mapping ─────────────────────────────────────────────
 * The design's §4.4 (Adam7 DEFINED, not refused: the outH full-width kept
 * rows accumulate every pass's combine, the kept columns extract at the
 * delivery) and §4.5 (the APNG factor from the canvas IHDR, the fdAT
 * rects mapped onto the global grid, the counter in OUTPUT space). The
 * v1 parity oracle is the plan's executable reference: the FULL decode of
 * the same bytes, gathered by the test's independent phase port —
 * bit-for-bit, on the complete files AND on every truncation (the
 * partial-pass pixels of passes 0..5 included). */

/* A sampled FRAME read, the canonical flow: the whole file pushed, the
 * info polled, the FACTOR transmitted pre-EOF (the frame index itself
 * validates against the delivered frame count, which exists only at end
 * of stream — the I-1 contract), end of stream, the same-factor
 * configure carrying the frame (re-arms freely), the whole-canvas read
 * into a zero-filled buffer. */
static std::vector<uint8_t> sampled_frame_read(const std::string& path, int32_t n, int32_t frame,
                                               kdc_status* status, int32_t* rows,
                                               int32_t* out_w, int32_t* out_h) {
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(!file.empty());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    const kdc_output sampled = sampled_output(n);
    CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
    kdc_decoder_eof(d);
    kdc_output framed = sampled_output(n);
    framed.frame = frame;
    CHECK(kdc_decoder_configure(d, &framed) == KDC_INFO_READY);
    CHECK(kdc_decoder_output_size(d, out_w, out_h) == KDC_INFO_READY);
    const size_t stride = static_cast<size_t>(*out_w) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(*out_h), 0);
    *status = kdc_decoder_read(d, pixels.data(), pixels.size(), stride, *out_h, rows);
    kdc_decoder_free(d);
    return pixels;
}

/* The machine's sampled canvas against the reference gather of the SAME
 * bytes' full decode — every grid pixel, the delivered prefix and the
 * prefill beyond alike (the v1 parity is a whole-buffer property, not a
 * delivered-prefix one). */
static void check_grid_parity(const std::vector<uint8_t>& got, int32_t n, int32_t w, int32_t h,
                              const std::vector<uint8_t>& full, int32_t fw, int32_t fh,
                              int32_t out_w, int32_t out_h) {
    for (int32_t y = 0; y < out_h; ++y) {
        const uint8_t* src = full.data() +
            static_cast<size_t>(ref_phase_coord(y, n, fh)) * static_cast<size_t>(fw) * 4;
        const uint8_t* row = got.data() + static_cast<size_t>(y) * static_cast<size_t>(out_w) * 4;
        for (int32_t x = 0; x < out_w; ++x)
            CHECK(std::memcmp(row + static_cast<size_t>(x) * 4,
                              src + static_cast<size_t>(ref_phase_coord(x, n, fw)) * 4, 4) == 0);
    }
    (void)w; (void)h;
}

/* §5.3's Adam7 row, case by case, on the byte-addressable pass-row
 * fixtures: the truncation before the first pass-6 slot (decoded 0 with
 * the partial passes present), the mid-pass-6 cut, THE QUEUE TRUTH
 * (every kept row's pass-6 slot fired but rows_complete_ < H —
 * TRUNCATED, never a false DONE), the corruption class, and the
 * complete image with both tail clamps biting. Every case also pins the
 * byte parity against the same bytes' full decode (the partial-pass
 * pixels are the point), and the bytewise push determinism. */
static void sampled_adam7_settle_matrix(const char* test_data) {
    struct Case {
        const char* file;
        int32_t n;
        kdc_status status;
        int32_t rows;      // the settling read's *rows (the delivered count)
        int32_t out_w, out_h;
    };
    const Case cases[] = {
        {"row-skip/adam7-base.png", 2, KDC_FRAME_DONE, 5, 23, 5},
        {"row-skip/adam7-base.png", 3, KDC_FRAME_DONE, 3, 15, 3},
        {"row-skip/adam7-base.png", 4, KDC_FRAME_DONE, 3, 12, 3},      // both tail clamps bite
        {"row-skip/adam7-cut-p0.png", 3, KDC_TRUNCATED, 0, 15, 3},     // pass-6 slots: none
        {"row-skip/adam7-cut-p5.png", 3, KDC_TRUNCATED, 0, 15, 3},     // passes 0..5 partial
        {"row-skip/adam7-cut-p6-mid.png", 2, KDC_TRUNCATED, 2, 23, 5}, // fires 0..4
        {"row-skip/adam7-cut-p6-mid.png", 3, KDC_TRUNCATED, 2, 15, 3},
        {"row-skip/adam7-cut-p6-mid.png", 4, KDC_TRUNCATED, 1, 12, 3},
        {"row-skip/adam7-cut-p6-tail.png", 3, KDC_TRUNCATED, 3, 15, 3},  // THE QUEUE TRUTH
        {"row-skip/adam7-cut-p6-tail.png", 4, KDC_TRUNCATED, 2, 12, 3},
        {"row-skip/adam7-corrupt-mid.png", 3, KDC_CORRUPT, 2, 15, 3},    // the corruption class
    };
    for (const Case& c : cases) {
        const auto run = [&](bool bytewise) {
            const std::string path = std::string(test_data) + "/" + c.file;
            // The reference: the FULL decode of the same bytes (v1).
            kdc_status rstatus = KDC_NEED_INPUT;
            int32_t rrows = 0, fw = 0, fh = 0;
            const std::vector<uint8_t> full =
                sampled_whole_read(path, 0, &rstatus, &rrows, &fw, &fh);
            CHECK(fw == 46 && fh == 10);
            const std::vector<uint8_t> file = read_file(path.c_str());
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            size_t offset = 0;
            do {
                const size_t step = bytewise ? 1 : file.size();
                const size_t take = step > file.size() - offset ? file.size() - offset : step;
                CHECK(kdc_decoder_push(d, file.data() + offset, take) == KDC_NEED_INPUT);
                offset += take;
            } while (offset < file.size());
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            const kdc_output sampled = sampled_output(c.n);
            CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
            int32_t w = 0, h = 0;
            CHECK(kdc_decoder_output_size(d, &w, &h) == KDC_INFO_READY);
            CHECK(w == c.out_w && h == c.out_h);
            kdc_decoder_eof(d);
            const size_t stride = static_cast<size_t>(c.out_w) * 4;
            std::vector<uint8_t> pixels(stride * static_cast<size_t>(c.out_h), 0xab);
            int32_t rows = -1;
            const kdc_status status = kdc_decoder_read(d, pixels.data(), pixels.size(), stride,
                                                       c.out_h, &rows);
            CHECK(status == c.status);
            CHECK(rows == c.rows);
            kdc_decoder_free(d);
            // The v1 parity on the whole sampled canvas: the partial-pass
            // pixels of every touched row included, bit for bit. The
            // reference settles the SAME class (the source-row truth is
            // interlace-mode independent).
            CHECK(rstatus == c.status);
            check_grid_parity(pixels, c.n, 0, 0, full, fw, fh, c.out_w, c.out_h);
            return pixels;
        };
        const std::vector<uint8_t> whole = run(false);
        const std::vector<uint8_t> bytewise = run(true);
        CHECK(bytewise == whole);  // the push pattern never moves the verdict
    }
}

/* The Adam7 regime pins: the streaming read (the kept-column extraction
 * in read_streaming) delivers byte-identically to the at-EOF resolve; a
 * mid-stream factor change restarts over the retained input and lands
 * byte-identical to a fresh session; the corpus's own static Adam7 image
 * arbitrates against its full decode. */
static void sampled_adam7_regimes(const char* test_data) {
    const std::string path = std::string(test_data) + "/row-skip/adam7-base.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(file.size() > 24);
    // The oracles: fresh n=3 and n=2 sessions.
    kdc_status status = KDC_NEED_INPUT;
    int32_t rows = 0, w = 0, h = 0;
    const std::vector<uint8_t> fresh3 = sampled_whole_read(path, 3, &status, &rows, &w, &h);
    CHECK(status == KDC_FRAME_DONE && w == 15 && h == 3);
    int32_t rows2 = 0, w2 = 0, h2 = 0;
    kdc_status status2 = KDC_NEED_INPUT;
    const std::vector<uint8_t> fresh2 = sampled_whole_read(path, 2, &status2, &rows2, &w2, &h2);
    CHECK(status2 == KDC_FRAME_DONE && w2 == 23 && h2 == 5);
    // The streaming session: EVERY byte pushed individually, a read
    // between pushes — every intermediate decode state (each pass row's
    // fires, the kept-row cursor's every step) is observed by a read; the
    // streaming cursor may never serve a kept row whose final-pass slot
    // has not fired.
    {
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        kdc_info info{};
        size_t fed = 0;
        std::vector<uint8_t> streamed;
        uint8_t row[15 * 4];
        bool configured = false;
        for (int guard = 0; guard < 8192; ++guard) {
            if (!configured && kdc_decoder_info(d, &info) == KDC_INFO_READY) {
                const kdc_output sampled = sampled_output(3);
                CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
                int32_t sw = 0, sh = 0;
                CHECK(kdc_decoder_output_size(d, &sw, &sh) == KDC_INFO_READY);
                CHECK(sw == 15 && sh == 3);
                configured = true;
            }
            if (configured) {
                const kdc_status st = kdc_decoder_read(d, row, sizeof row, sizeof row, 1, &rows);
                if (st == KDC_ROWS || st == KDC_FRAME_DONE) {
                    CHECK(rows >= 0 && rows <= 1);
                    streamed.insert(streamed.end(), row,
                                    row + static_cast<size_t>(rows) * sizeof row);
                    if (st == KDC_FRAME_DONE) break;
                } else {
                    CHECK(st == KDC_NEED_INPUT);
                }
            }
            if (fed < file.size()) {
                CHECK(kdc_decoder_push(d, file.data() + fed, 1) == KDC_NEED_INPUT);
                fed += 1;
                continue;
            }
            kdc_decoder_eof(d);
        }
        CHECK(configured);
        CHECK(streamed == fresh3);  // the two regimes agree, byte-for-byte
        kdc_decoder_free(d);
    }
    // The mid-stream factor change: rows streamed at n=2, re-configured
    // to n=3 (the restart replays the parse, re-arms the partial-pass
    // buffer), drained — byte-identical to the fresh n=3 session.
    {
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        const size_t head = file.size() - 24;
        CHECK(kdc_decoder_push(d, file.data(), head) == KDC_NEED_INPUT);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        kdc_output n2 = sampled_output(2);
        CHECK(kdc_decoder_configure(d, &n2) == KDC_INFO_READY);
        int32_t cw = 0, ch = 0;
        CHECK(kdc_decoder_output_size(d, &cw, &ch) == KDC_INFO_READY && cw == 23 && ch == 5);
        uint8_t small[23 * 4];
        CHECK(kdc_decoder_read(d, small, sizeof small, sizeof small, 1, &rows) == KDC_ROWS);
        CHECK(rows == 1);
        kdc_output n3 = sampled_output(3);
        CHECK(kdc_decoder_configure(d, &n3) == KDC_INFO_READY);
        CHECK(kdc_decoder_push(d, file.data() + head, file.size() - head) == KDC_NEED_INPUT);
        kdc_decoder_eof(d);
        std::vector<uint8_t> drained(15 * 4 * 3, 0);
        CHECK(kdc_decoder_read(d, drained.data(), drained.size(), 15 * 4, 3, &rows) == KDC_FRAME_DONE);
        CHECK(rows == 3);
        CHECK(drained == fresh3);
        kdc_decoder_free(d);
    }
    // The corpus's static Adam7 image: the sampled decode arbitrates
    // against its own full decode at the matrix divisors.
    {
        const std::string ipath = std::string(test_data) + "/images/png.interlaced.png";
        kdc_status rstatus = KDC_NEED_INPUT;
        int32_t rrows = 0, iw = 0, ih = 0;
        const std::vector<uint8_t> full = sampled_whole_read(ipath, 0, &rstatus, &rrows, &iw, &ih);
        CHECK(rstatus == KDC_FRAME_DONE && iw == 6 && ih == 2);
        for (const int32_t n : {2, 3}) {
            const int32_t out_w = ref_rounded_dimension(iw, n);
            const int32_t out_h = ref_rounded_dimension(ih, n);
            kdc_status gstatus = KDC_NEED_INPUT;
            int32_t grows = 0, gw = 0, gh = 0;
            const std::vector<uint8_t> got =
                sampled_whole_read(ipath, n, &gstatus, &grows, &gw, &gh);
            CHECK(gstatus == KDC_FRAME_DONE && gw == out_w && gh == out_h);
            check_grid_parity(got, n, 0, 0, full, iw, ih, out_w, out_h);
        }
    }
}

/* §4.5 + §5.3's APNG row: the factor comes from the canvas IHDR
 * (outputSize(frame) is the sampled canvas for EVERY frame), the fdAT
 * rects map onto the global grid (the kept pixels land at (dx, dy)), the
 * delivered count lives in OUTPUT space (the kept grid rows of the rect —
 * never the rect's raw rows), the frame's verdict stays the rect's own
 * truncation truth, and the frame table stays canvas coordinates (the
 * composition is the consumer's). Byte parity on every frame against the
 * same bytes' full decode + gather. */
static void sampled_apng_canvas_geometry(const char* test_data) {
    // The generated two-frame fixture: frame 0 = the default image, frame
    // 1 = the fdAT rect (4,4,8,8). n=2 samples the canvas 12×12 → 6×6.
    const std::string base = std::string(test_data) + "/row-skip/apng-base.png";
    kdc_status rstatus = KDC_NEED_INPUT;
    int32_t rrows = 0, fw = 0, fh = 0;
    const std::vector<uint8_t> full = sampled_whole_read(base, 0, &rstatus, &rrows, &fw, &fh);
    CHECK(rstatus == KDC_FRAME_DONE && fw == 12 && fh == 12);
    {
        // The frame table stays canvas coordinates under sampling, and
        // outputSize(frame) is the sampled canvas for every frame.
        const std::vector<uint8_t> file = read_file(base.c_str());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.frame_count == 2);
        kdc_output sampled = sampled_output(2);
        CHECK(kdc_decoder_configure(d, &sampled) == KDC_INFO_READY);
        int32_t ow = 0, oh = 0;
        CHECK(kdc_decoder_output_size(d, &ow, &oh) == KDC_INFO_READY);
        CHECK(ow == 6 && oh == 6);
        kdc_decoder_eof(d);
        int32_t sw = 0, sh = 0;
        kdc_output f1 = sampled_output(2);
        f1.frame = 1;
        CHECK(kdc_decoder_configure(d, &f1) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(d, &sw, &sh) == KDC_INFO_READY);
        CHECK(sw == 6 && sh == 6);  // outputSize(frame): the sampled canvas, frame included
        kdc_frame rect{};
        CHECK(kdc_decoder_frame(d, 1, &rect) == KDC_INFO_READY);
        CHECK(rect.x == 4 && rect.y == 4 && rect.width == 8 && rect.height == 8);
        kdc_decoder_free(d);
    }
    struct Case {
        int32_t frame;
        int32_t n;
        kdc_status status;
        int32_t rows;  // the OUTPUT-space delivered count
        int32_t out_w, out_h;
    };
    const Case cases[] = {
        {0, 2, KDC_FRAME_DONE, 6, 6, 6},   // frame 0 = the default image (the task-1 path)
        {1, 2, KDC_FRAME_DONE, 6, 6, 6},   // frame 1 = the fdAT rect, mapped
        {1, 3, KDC_FRAME_DONE, 4, 4, 4},   // the same rect at the coarser grid
    };
    for (const Case& c : cases) {
        kdc_status status = KDC_NEED_INPUT;
        int32_t rows = 0, gw = 0, gh = 0;
        const std::vector<uint8_t> got =
            sampled_frame_read(base, c.n, c.frame, &status, &rows, &gw, &gh);
        CHECK(status == c.status && rows == c.rows);
        CHECK(gw == c.out_w && gh == c.out_h);
        // The reference: the unsampled FRAME decode of the same bytes,
        // gathered — bit for bit (the fdAT pixels identical in both).
        kdc_status fstatus = KDC_NEED_INPUT;
        int32_t frows = 0, rw = 0, rh = 0;
        const std::vector<uint8_t> ref =
            sampled_frame_read(base, 0, c.frame, &fstatus, &frows, &rw, &rh);
        CHECK(fstatus == KDC_FRAME_DONE && rw == 12 && rh == 12);
        check_grid_parity(got, c.n, 0, 0, ref, rw, rh, gw, gh);
    }
    // The corpus layouts (Phase K): the default-image frame 0, fdAT
    // frames over dispose/blend variants, palette frames — every frame's
    // sampled decode arbitrates against its own full decode at n=2.
    struct Layout { const char* file; int32_t frames; };
    const Layout layouts[] = {
        {"images/png.anim.two.png", 2},
        {"images/png.anim.three.png", 3},
        {"images/png.anim.defaultimage.png", 1},
        {"images/png.anim.palette.png", 2},
    };
    for (const Layout& lay : layouts) {
        const std::string path = std::string(test_data) + "/" + lay.file;
        for (int32_t index = 0; index < lay.frames; ++index) {
            kdc_status status = KDC_NEED_INPUT;
            int32_t rows = 0, gw = 0, gh = 0;
            const std::vector<uint8_t> got =
                sampled_frame_read(path, 2, index, &status, &rows, &gw, &gh);
            CHECK(status == KDC_FRAME_DONE);
            kdc_status fstatus = KDC_NEED_INPUT;
            int32_t frows = 0, rw = 0, rh = 0;
            const std::vector<uint8_t> ref =
                sampled_frame_read(path, 0, index, &fstatus, &frows, &rw, &rh);
            CHECK(fstatus == KDC_FRAME_DONE);
            check_grid_parity(got, 2, 0, 0, ref, rw, rh, gw, gh);
        }
    }
    // The fdAT truncation and corruption classes — §5.3's FOUR COLUMNS
    // for the fdAT frames, one pin per column: before phaseCoord(0)
    // (TRUNCATED, decoded 0 — the rect's first row sits off the grid),
    // mid-stream (TRUNCATED, decoded = the kept grid rows completed),
    // after the last kept row (TRUNCATED when the frame's source has not
    // reached fh — decoded already holds the rect's FULL kept count: the
    // queue truth), and CORRUPT (decoded = the kept grid rows completed).
    // The count is the kept GRID rows — never the rect's raw rows; the
    // verdict is the rect's own truncation/corruption truth; the default
    // image (an intact IDAT) stays FRAME_DONE; and every canvas matches
    // the reference's gather on the grid (a kept pixel exists exactly
    // when its rect row inflated — with the opaque base, an undecoded
    // kept pixel holds the OPAQUE PREFILL (0,0,0,255), exactly what the
    // reference's undecoded tight rows gather to).
    struct Cut {
        const char* file;
        int32_t n;
        kdc_status status;
        int32_t rows;  // the OUTPUT-space delivered count
        int32_t out_w, out_h;
    };
    const Cut cuts[] = {
        {"row-skip/apng-cut-fdat-0.png", 2, KDC_TRUNCATED, 0, 6, 6},
        {"row-skip/apng-cut-fdat-1.png", 2, KDC_TRUNCATED, 1, 6, 6},
        {"row-skip/apng-cut-fdat-3.png", 2, KDC_TRUNCATED, 2, 6, 6},
        {"row-skip/apng-cut-fdat-6.png", 2, KDC_TRUNCATED, 3, 6, 6},
        {"row-skip/apng-cut-fdat-6.png", 4, KDC_TRUNCATED, 2, 3, 3},  // the queue truth
        {"row-skip/apng-corrupt-fdat.png", 2, KDC_CORRUPT, 2, 6, 6},
    };
    for (const Cut& cut : cuts) {
        const std::string path = std::string(test_data) + "/" + cut.file;
        kdc_status status = KDC_NEED_INPUT;
        int32_t rows = 0, gw = 0, gh = 0;
        const std::vector<uint8_t> got =
            sampled_frame_read(path, cut.n, 1, &status, &rows, &gw, &gh);
        CHECK(status == cut.status && rows == cut.rows);
        CHECK(gw == cut.out_w && gh == cut.out_h);
        kdc_status fstatus = KDC_NEED_INPUT;
        int32_t frows = 0, rw = 0, rh = 0;
        const std::vector<uint8_t> ref =
            sampled_frame_read(path, 0, 1, &fstatus, &frows, &rw, &rh);
        CHECK(fstatus == cut.status);  // the reference settles the same class
        check_grid_parity(got, cut.n, 0, 0, ref, rw, rh, gw, gh);
        // The default image is untouched by the fdAT cut/corruption.
        kdc_status zstatus = KDC_NEED_INPUT;
        int32_t zrows = 0, zw = 0, zh = 0;
        const std::vector<uint8_t> zero =
            sampled_frame_read(path, 2, 0, &zstatus, &zrows, &zw, &zh);
        CHECK(zstatus == KDC_FRAME_DONE && zrows == 6);
        kdc_status dstatus = KDC_NEED_INPUT;
        int32_t drows = 0, dw = 0, dh = 0;
        const std::vector<uint8_t> dref =
            sampled_frame_read(path, 0, 0, &dstatus, &drows, &dw, &dh);
        CHECK(dstatus == KDC_FRAME_DONE);
        check_grid_parity(zero, 2, 0, 0, dref, dw, dh, zw, zh);
    }
    // The sampled APNG re-configure, REAL: rows of the n=2 grid stream
    // pre-EOF (the canvas arms at n=2), then the factor changes — the
    // restart replays the container over the retained input (the
    // animation scan re-assembles) and re-arms at n=3 — and the drained
    // read delivers the n=3 grid, byte-identical to a fresh n=3 session
    // and of a DIFFERENT geometry than the pre-restart rows (the two
    // grids differ: 6×6 vs 4×4, 24 vs 16 bytes per row).
    {
        const std::vector<uint8_t> file = read_file(base.c_str());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        // The head: through the IDAT chunk header plus half the payload —
        // past the IDAT header (READY) and far enough for the first kept
        // rows (n=2: canvas rows 1,3) to stream pre-EOF.
        size_t idat_header_end = 0, idat_len = 0;
        {
            size_t pos = 8;
            while (pos + 8 <= file.size()) {
                const uint32_t len = (uint32_t(file[pos]) << 24) | (uint32_t(file[pos + 1]) << 16) |
                                     (uint32_t(file[pos + 2]) << 8) | file[pos + 3];
                const bool complete = pos + 12 + len <= file.size();
                if (std::memcmp(&file[pos + 4], "IDAT", 4) == 0) {
                    idat_header_end = pos + 8;
                    idat_len = len;
                    break;
                }
                if (!complete) break;
                pos += 12 + len;
            }
        }
        CHECK(idat_header_end > 8 && idat_len > 0);
        const size_t head = idat_header_end + idat_len / 2;
        CHECK(head < file.size());
        CHECK(kdc_decoder_push(d, file.data(), head) == KDC_NEED_INPUT);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.frame_count == 2);
        kdc_output n2 = sampled_output(2);
        CHECK(kdc_decoder_configure(d, &n2) == KDC_INFO_READY);
        int32_t cw = 0, ch = 0;
        CHECK(kdc_decoder_output_size(d, &cw, &ch) == KDC_INFO_READY && cw == 6 && ch == 6);
        // The pre-restart read: the n=2 grid streams (the canvas arms).
        uint8_t row6[6 * 4];
        int32_t rows6 = 0;
        CHECK(kdc_decoder_read(d, row6, sizeof row6, sizeof row6, 1, &rows6) == KDC_ROWS);
        CHECK(rows6 == 1);
        const std::vector<uint8_t> n2_row(row6, row6 + sizeof row6);
        // The changed factor: the restart over the retained input.
        kdc_output n3 = sampled_output(3);
        CHECK(kdc_decoder_configure(d, &n3) == KDC_INFO_READY);
        CHECK(kdc_decoder_output_size(d, &cw, &ch) == KDC_INFO_READY && cw == 4 && ch == 4);
        CHECK(kdc_decoder_push(d, file.data() + head, file.size() - head) == KDC_NEED_INPUT);
        kdc_decoder_eof(d);
        std::vector<uint8_t> drained(4 * 4 * 4, 0);
        int32_t rows4 = 0;
        CHECK(kdc_decoder_read(d, drained.data(), drained.size(), 4 * 4, 4, &rows4) == KDC_FRAME_DONE);
        CHECK(rows4 == 4);
        // The re-configured session's frame 0 == a fresh n=3 session's,
        // and of a different geometry than the pre-restart row.
        kdc_status fstatus = KDC_NEED_INPUT;
        int32_t frows = 0, fw3 = 0, fh3 = 0;
        const std::vector<uint8_t> fresh3f0 =
            sampled_frame_read(base, 3, 0, &fstatus, &frows, &fw3, &fh3);
        CHECK(fstatus == KDC_FRAME_DONE && fw3 == 4 && fh3 == 4);
        CHECK(drained == fresh3f0);
        // The grids differ: the fresh n=3 grid's first row (canvas row 1
        // gathered at the n=3 columns) cannot equal the streamed n=2 row
        // (canvas row 1 at the n=2 columns) — different pixel picks.
        CHECK(fresh3f0.size() > n2_row.size());
        CHECK(std::memcmp(fresh3f0.data(), n2_row.data(), n2_row.size()) != 0);
        kdc_decoder_free(d);
    }
    // The fdAT-only layout (png.anim.staticnotframe — the default image
    // belongs to no frame): the sampled intent CANNOT be transmitted.
    // The feeding stops at the IDAT header until the canvas arms; the
    // layout's fcTLs sit after the IDAT, so the frame-0 identity stays
    // undetermined and the streaming session holds NEED_INPUT — the info
    // and the configure alike. At end of stream the identity open arms
    // with no factor, and the sampled intent then refuses with
    // KDC_INVALID_ARGUMENT (a changed factor at end of stream cannot
    // re-decode). The truthful contract, documented in kodec.h; serving
    // this layout sampled is the kodec carried ticket.
    {
        const std::string path = std::string(test_data) + "/images/png.anim.staticnotframe.png";
        const std::vector<uint8_t> file = read_file(path.c_str());
        CHECK(!file.empty());
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_NEED_INPUT);          // pre-EOF: the identity undetermined
        const kdc_output sampled = sampled_output(2);
        CHECK(kdc_decoder_configure(d, &sampled) == KDC_NEED_INPUT);  // the intent cannot be transmitted
        kdc_decoder_eof(d);
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);          // the identity open
        CHECK(kdc_decoder_configure(d, &sampled) == KDC_INVALID_ARGUMENT);  // the changed-factor refusal
        // The refusal left the session untouched: the identity read lands.
        const kdc_output identity{};
        std::vector<uint8_t> pixels(size_t(info.width) * 4 * size_t(info.height), 0);
        int32_t irows = 0;
        CHECK(kdc_decoder_configure(d, &identity) == KDC_INFO_READY);
        CHECK(kdc_decoder_read(d, pixels.data(), pixels.size(),
                               size_t(info.width) * 4, info.height, &irows) == KDC_FRAME_DONE);
        kdc_decoder_free(d);
    }
}

/* The re-configure paths: pre-EOF a changed factor after rows streamed
 * restarts the decode over the retained input (the replay re-arms with the
 * new factor) and lands byte-identical to a fresh session of that factor;
 * at end of stream the same factor re-configures freely and a changed one
 * is refused without disturbing the session. */
static void sampled_reconfigure_paths(const char* test_data) {
    const std::string path = std::string(test_data) + "/row-skip/tall-base.png";
    const std::vector<uint8_t> file = read_file(path.c_str());
    CHECK(file.size() > 24);
    // A fresh n=3 session (the oracle) and a fresh identity session.
    kdc_status status = KDC_NEED_INPUT;
    int32_t rows = 0, w = 0, h = 0;
    const std::vector<uint8_t> fresh3 = sampled_whole_read(path, 3, &status, &rows, &w, &h);
    CHECK(status == KDC_FRAME_DONE && w == 15 && h == 3);
    int32_t irows = 0, iw = 0, ih = 0;
    kdc_status istatus = KDC_NEED_INPUT;
    const std::vector<uint8_t> fresh_full = sampled_whole_read(path, 0, &istatus, &irows, &iw, &ih);
    CHECK(istatus == KDC_FRAME_DONE && iw == 46 && ih == 10);
    // The streaming session: rows delivered at n=2, then re-configured to
    // n=3 mid-stream (the restart), then drained to the end.
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    const size_t head = file.size() - 24;  // the IDAT header is well inside
    CHECK(kdc_decoder_push(d, file.data(), head) == KDC_NEED_INPUT);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    kdc_output n2 = sampled_output(2);
    CHECK(kdc_decoder_configure(d, &n2) == KDC_INFO_READY);
    int32_t w2 = 0, h2 = 0;
    CHECK(kdc_decoder_output_size(d, &w2, &h2) == KDC_INFO_READY && w2 == 23 && h2 == 5);
    uint8_t small[23 * 4];
    CHECK(kdc_decoder_read(d, small, sizeof small, sizeof small, 1, &rows) == KDC_ROWS);
    CHECK(rows == 1);
    // The changed factor mid-stream: the retained input replays.
    kdc_output n3 = sampled_output(3);
    CHECK(kdc_decoder_configure(d, &n3) == KDC_INFO_READY);
    CHECK(kdc_decoder_output_size(d, &w2, &h2) == KDC_INFO_READY && w2 == 15 && h2 == 3);
    CHECK(kdc_decoder_push(d, file.data() + head, file.size() - head) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    std::vector<uint8_t> drained(15 * 4 * 3, 0);
    CHECK(kdc_decoder_read(d, drained.data(), drained.size(), 15 * 4, 3, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 3);
    CHECK(drained == fresh3);  // the replay is byte-identical to a fresh session
    kdc_decoder_free(d);
    // At end of stream: the settled sampled canvas re-configures at the
    // same factor and refuses a changed one. A refusal leaves the frame's
    // terminal state intact (the read repeats it, zero rows); a SUCCESSFUL
    // configure re-arms (the any-frame-any-time contract) and the next
    // read re-delivers the frame byte-identically.
    kdc_decoder* e = kdc_decoder_new();
    CHECK(e != nullptr);
    CHECK(kdc_decoder_push(e, file.data(), file.size()) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_info(e, &info) == KDC_INFO_READY);
    kdc_output e3 = sampled_output(3);
    CHECK(kdc_decoder_configure(e, &e3) == KDC_INFO_READY);
    kdc_decoder_eof(e);
    std::vector<uint8_t> buf(15 * 4 * 3, 0);
    CHECK(kdc_decoder_read(e, buf.data(), buf.size(), 15 * 4, 3, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 3);
    CHECK(buf == fresh3);
    kdc_output e2 = sampled_output(2);
    CHECK(kdc_decoder_configure(e, &e2) == KDC_INVALID_ARGUMENT);
    kdc_output e0{};
    CHECK(kdc_decoder_configure(e, &e0) == KDC_INVALID_ARGUMENT);  // identity is a change too
    // The refusals left the terminal state intact: the read repeats it.
    CHECK(kdc_decoder_read(e, buf.data(), buf.size(), 15 * 4, 3, &rows) == KDC_FRAME_DONE && rows == 0);
    // The same factor re-configures freely — and re-arms.
    CHECK(kdc_decoder_configure(e, &e3) == KDC_INFO_READY);
    CHECK(kdc_decoder_read(e, buf.data(), buf.size(), 15 * 4, 3, &rows) == KDC_FRAME_DONE && rows == 3);
    CHECK(buf == fresh3);
    kdc_decoder_free(e);
    // The symmetric direction (N-3): a session whose settled canvas is the
    // n=2 sampled grid refuses a change to n=3 the same way — the regime
    // naming is the header's: the streaming regime's retained input is
    // released at the end-of-stream open, so no factor change can re-decode.
    kdc_decoder* g = kdc_decoder_new();
    CHECK(g != nullptr);
    CHECK(kdc_decoder_push(g, file.data(), file.size()) == KDC_NEED_INPUT);
    CHECK(kdc_decoder_info(g, &info) == KDC_INFO_READY);
    kdc_output g2 = sampled_output(2);
    CHECK(kdc_decoder_configure(g, &g2) == KDC_INFO_READY);
    kdc_decoder_eof(g);
    std::vector<uint8_t> gbuf(23 * 4 * 5, 0);
    CHECK(kdc_decoder_read(g, gbuf.data(), gbuf.size(), 23 * 4, 5, &rows) == KDC_FRAME_DONE);
    CHECK(rows == 5);
    kdc_output g3 = sampled_output(3);
    CHECK(kdc_decoder_configure(g, &g3) == KDC_INVALID_ARGUMENT);
    kdc_output g0{};
    CHECK(kdc_decoder_configure(g, &g0) == KDC_INVALID_ARGUMENT);
    // The refusals left the terminal state intact: the read repeats it.
    CHECK(kdc_decoder_read(g, gbuf.data(), gbuf.size(), 23 * 4, 5, &rows) == KDC_FRAME_DONE && rows == 0);
    kdc_decoder_free(g);
}

int main(int argc, char** argv) {
    const char* test_data = argc > 1 ? argv[1] : ".";    lifetime_is_safe();
    arguments_are_validated();
    null_arguments_are_rejected();
    frame_table_and_configure(test_data);
    profile_roundtrip(test_data);
    jpeg_planes_are_exposed(test_data);
    jpeg_planes_minimum_is_rows_times_stride(test_data);
    jpeg_planes_ignore_scale_and_region(test_data);
    sessions_are_independent(test_data);
    read_repeats_terminal_status(test_data);
    webp_error_keeps_padding(test_data);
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
    cmyk_adobe_transform0_decodes_rgba(test_data);
    cmyk_ycck_decodes_rgba(test_data);
    cmyk_non_adobe_not_inverted(test_data);
    cmyk_truncated_incomplete(test_data);
    post_eof_info_and_read_agree(test_data);
    truncated_png_delivers_partial_adam7(test_data);
    rejected_read_keeps_whole_frame_at_eof(test_data);
    jpeg_corrupt_header_is_sticky_pre_eof(test_data);
    lossless_jpeg_refuses_scale(test_data);
    profile_is_stream_metadata(test_data);
    configure_served_before_eof(test_data);
    apng_two_frame_decodes(test_data);
    apng_frame_metadata(test_data);
    apng_repetition_mapping(test_data);
    apng_static_png_unchanged(test_data);
    apng_malformed_shapes_refuse(test_data);
    apng_truncated_mid_fdat_incomplete(test_data);
    apng_info_is_header_data(test_data);
    apng_scaled_configure_refused(test_data);
    apng_interlaced_animation_refused(test_data);
    apng_pre_eof_read_then_frame_switch(test_data);
    apng_palette_and_trns_frames(test_data);
    apng_default_image_layouts(test_data);
    apng_default_image_duration_pre_eof(test_data);
    apng_huge_frame_count_refused(test_data);
    apng_fix_round2_eof_truthfulness(test_data);
    sampled_formulas_port_the_kotlin_walk();
    sampled_surface_contract(test_data);
    sampled_png_matches_the_kotlin_goldens(test_data);
    sampled_settle_matrix(test_data);
    sampled_reconfigure_paths(test_data);
    sampled_streaming_matches_whole(test_data);
    sampled_adam7_settle_matrix(test_data);
    sampled_adam7_regimes(test_data);
    sampled_apng_canvas_geometry(test_data);
    if (failures) std::printf("kodec_api: %d failure(s)\n", failures);
    else std::printf("kodec_api: OK\n");
    return failures ? 1 : 0;
}
