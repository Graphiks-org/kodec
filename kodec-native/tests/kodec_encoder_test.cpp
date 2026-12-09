#include "kodec.h"
#include "test_read_file.h"

#if defined(__APPLE__)
#include <malloc/malloc.h>
#endif

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static int failures = 0;
#define CHECK(cond) do { if (!(cond)) { std::fprintf(stderr, "%s:%d CHECK(%s)\n", __FILE__, __LINE__, #cond); ++failures; } } while (0)

namespace {

/* The PNG options vector: [compression_level, filter]. */
std::vector<int32_t> png_options(int32_t compression, int32_t filter) {
    return {compression, filter};
}

/* Pulls the whole encoded stream through kdc_encoder_read in [chunk]-byte
 * reads; the successive pulls must concatenate exactly (the pull discipline). */
std::vector<uint8_t> drain(kdc_encoder* e, size_t chunk, kdc_status* last) {
    std::vector<uint8_t> out;
    uint8_t buf[4096];
    size_t written = 0;
    while (true) {
        const kdc_status status = kdc_encoder_read(e, buf, chunk < sizeof buf ? chunk : sizeof buf, &written);
        *last = status;
        if (status == KDC_INFO_READY) {
            out.insert(out.end(), buf, buf + written);
            continue;
        }
        if (status == KDC_NEED_INPUT) break;     // not finished: the caller pushes more
        if (status == KDC_FRAME_DONE) break;     // finished and drained
        out.clear();
        break;                                   // a refusal: surface it
    }
    return out;
}

const uint8_t* chunk_bytes(const std::vector<uint8_t>& data, size_t* size) {
    *size = data.size();
    return data.data();
}

/* A 4×4 RGBA gradient with alpha variance (rows via a padded stride). */
struct Pixels {
    std::vector<uint8_t> bytes;   // rows of stride*4, height rows
    size_t stride;
    int width, height;
};

Pixels gradient(int width, int height, size_t stride) {
    Pixels p;
    p.width = width;
    p.height = height;
    p.stride = stride;
    p.bytes.assign(stride * size_t(height), 0);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t o = size_t(y) * stride + size_t(x) * 4;
            p.bytes[o + 0] = uint8_t((x * 17 + y * 3) & 0xFF);
            p.bytes[o + 1] = uint8_t((x * 5 + y * 29) & 0xFF);
            p.bytes[o + 2] = uint8_t((x * 11 + y * 7) & 0xFF);
            p.bytes[o + 3] = uint8_t(x == 0 && y == 0 ? 128 : 255);
        }
    }
    return p;
}

/* The session's PNG signature (the first 8 bytes) + a chunk scan. */
bool has_chunk(const std::vector<uint8_t>& png, const char* type) {
    if (png.size() < 8) return false;
    size_t i = 8;
    while (i + 8 <= png.size()) {
        const uint32_t length = (uint32_t(png[i]) << 24) | (uint32_t(png[i + 1]) << 16) |
                                (uint32_t(png[i + 2]) << 8) | uint32_t(png[i + 3]);
        bool match = png[i + 4] == type[0] && png[i + 5] == type[1] && png[i + 6] == type[2] && png[i + 7] == type[3];
        if (match) return true;
        i += 12 + length; // length + type + data + crc
    }
    return false;
}

/* The iCCP chunk's profile NAME (the NUL-terminated field after the chunk type). */
std::string iccp_name(const std::vector<uint8_t>& png) {
    size_t i = 8;
    while (i + 8 <= png.size()) {
        const uint32_t length = (uint32_t(png[i]) << 24) | (uint32_t(png[i + 1]) << 16) |
                                (uint32_t(png[i + 2]) << 8) | uint32_t(png[i + 3]);
        if (png[i + 4] == 'i' && png[i + 5] == 'C' && png[i + 6] == 'C' && png[i + 7] == 'P') {
            size_t j = i + 8;
            std::string name;
            while (j < png.size() && png[j] != 0) {
                name.push_back(char(png[j]));
                ++j;
            }
            return name;
        }
        i += 12 + length;
    }
    return {};
}

} // namespace

static Pixels gradient_px(int width, int height, size_t stride) {
    Pixels p;
    p.width = width;
    p.height = height;
    p.stride = stride;
    p.bytes.assign(stride * size_t(height), 0);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t o = size_t(y) * stride + size_t(x) * 4;
            p.bytes[o + 0] = uint8_t((x * 17 + y * 3) & 0xFF);
            p.bytes[o + 1] = uint8_t((x * 5 + y * 29) & 0xFF);
            p.bytes[o + 2] = uint8_t((x * 11 + y * 7) & 0xFF);
            p.bytes[o + 3] = uint8_t(x == 0 && y == 0 ? 128 : 255);
        }
    }
    return p;
}

/* B1: the error paths do not abort — the SIGABRT probe of the review (2 of 4
 * rows then finish) now returns a truthful KDC_INVALID_ARGUMENT, and every
 * other rejected call answers its status. */
static void error_paths_and_row_accounting() {
    const auto opts = png_options(6, 6);
    const Pixels px = gradient_px(4, 4, 16);
    uint8_t scratch[16];
    size_t written = 0;

    kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, nullptr, 0, opts.data(), 2);
    CHECK(e != nullptr);
    CHECK(kdc_encoder_write(e, px.bytes.data(), 2 * 16, 16, 2) == KDC_INFO_READY); // 2 of 4 rows
    CHECK(kdc_encoder_finish(e) == KDC_INVALID_ARGUMENT); // short of height: nothing written
    CHECK(kdc_encoder_read(e, scratch, sizeof scratch, &written) == KDC_INFO_READY); // the shortfall refusal writes nothing; the produced bytes remain pullable
    kdc_encoder_free(e);

    // B4: rows past the declared height are refused (nothing read).
    kdc_encoder* over = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, nullptr, 0, opts.data(), 2);
    CHECK(over != nullptr);
    CHECK(kdc_encoder_write(over, px.bytes.data(), 4 * 16, 16, 4) == KDC_INFO_READY);
    CHECK(kdc_encoder_write(over, px.bytes.data(), 16, 16, 1) == KDC_INVALID_ARGUMENT); // 4+1 > 4
    CHECK(kdc_encoder_finish(over) == KDC_FRAME_DONE); // the 4 accounted rows still complete
    kdc_encoder_free(over);

    // The error-path coverage B1 unlocks: read before write, finish without
    // rows, capacity 0, negative options — none aborts.
    kdc_encoder* fresh = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, nullptr, 0, opts.data(), 2);
    CHECK(fresh != nullptr);
    CHECK(kdc_encoder_read(fresh, scratch, sizeof scratch, &written) == KDC_NEED_INPUT);
    CHECK(kdc_encoder_finish(fresh) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_encoder_read(fresh, scratch, 0, &written) == KDC_INVALID_ARGUMENT);
    kdc_encoder_free(fresh);
    const auto negative = png_options(-1, 5);
    kdc_encoder* neg = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, nullptr, 0, negative.data(), 2);
    CHECK(neg != nullptr);
    CHECK(kdc_encoder_finish(neg) == KDC_INVALID_OPTIONS);
    kdc_encoder_free(neg);
}

/* M4: the RGB (has_alpha = 0) path — the pushed alpha byte is dropped — and
 * the iCCP payload round trip (the embedded deflate stream inflates to the
 * exact caller bytes). */
static void rgb_path_and_iccp_payload() {
    const Pixels px = gradient_px(5, 3, 5 * 4 + 4); // a padded stride on the RGB path too
    const auto opts = png_options(4, 4);
    kdc_encoder* rgb = kdc_encoder_new(KDC_FORMAT_PNG, 5, 3, 0, nullptr, 0, opts.data(), 2);
    CHECK(rgb != nullptr);
    CHECK(kdc_encoder_write(rgb, px.bytes.data(), px.bytes.size(), px.stride, px.height) == KDC_INFO_READY);
    CHECK(kdc_encoder_finish(rgb) == KDC_FRAME_DONE);
    kdc_status last = KDC_NEED_INPUT;
    const std::vector<uint8_t> encoded = drain(rgb, 4096, &last);
    CHECK(last == KDC_FRAME_DONE);
    // The IHDR colour type is 2 (RGB): byte 25 is the IHDR colour-type field
    // (guarded: indexed only past a real encode).
    CHECK(encoded.size() > 25);
    CHECK(encoded[25] == 2);
    kdc_encoder_free(rgb);

    std::vector<uint8_t> icc(5000);
    for (size_t i = 0; i < icc.size(); ++i) icc[i] = uint8_t((i * 31 + 7) & 0xFF);
    const uint8_t rgba4[4 * 4 * 4] = {};
    kdc_encoder* icc_e = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, icc.data(), icc.size(), png_options(6, 0).data(), 2);
    CHECK(icc_e != nullptr);
    CHECK(kdc_encoder_write(icc_e, rgba4, sizeof rgba4, 16, 4) == KDC_INFO_READY);
    CHECK(kdc_encoder_finish(icc_e) == KDC_FRAME_DONE);
    kdc_status icc_last = KDC_NEED_INPUT;
    const std::vector<uint8_t> icc_png = drain(icc_e, 4096, &icc_last);
    // The iCCP chunk is present under kodec's own name.
    size_t i = 8;
    bool found = false;
    while (i + 8 <= icc_png.size()) {
        const uint32_t length = (uint32_t(icc_png[i]) << 24) | (uint32_t(icc_png[i + 1]) << 16) |
                                (uint32_t(icc_png[i + 2]) << 8) | uint32_t(icc_png[i + 3]);
        if (icc_png[i + 4] == 'i' && icc_png[i + 5] == 'C' && icc_png[i + 6] == 'C' && icc_png[i + 7] == 'P') {
            found = true;
            break;
        }
        i += 12 + length;
    }
    CHECK(found);
    // The payload round trip through the real consumer: kodec's decoder
    // inflates the iCCP bytes — they must equal the caller's, exactly.
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, icc_png.data(), icc_png.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    const kdc_output whole{};
    CHECK(kdc_decoder_configure(d, &whole) == KDC_INFO_READY);
    std::vector<uint8_t> profile(64 * 1024);
    size_t written = 0;
    const kdc_status ps = kdc_decoder_profile(d, profile.data(), profile.size(), &written);
    CHECK(ps == KDC_INFO_READY);
    profile.resize(written);
    CHECK(profile == icc);
    kdc_decoder_free(d);
    kdc_encoder_free(icc_e);
}

/* M2/M4: the options-matrix sanity — the compression levels order the sizes. */
static void options_matrix_sanity() {
    const Pixels px = gradient_px(17, 9, 17 * 4);
    size_t level0 = 0, level9 = 0;
    for (const int32_t level : {0, 9}) {
        kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_PNG, 17, 9, 1, nullptr, 0, png_options(level, 0).data(), 2);
        CHECK(e != nullptr);
        CHECK(kdc_encoder_write(e, px.bytes.data(), px.bytes.size(), px.stride, px.height) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
        kdc_status last = KDC_NEED_INPUT;
        const std::vector<uint8_t> bytes = drain(e, 4096, &last);
        CHECK(last == KDC_FRAME_DONE);
        if (level == 0) level0 = bytes.size(); else level9 = bytes.size();
        kdc_encoder_free(e);
    }
    CHECK(level0 >= level9);
}

static void jpeg_options_profiles_and_round_trip() {
    // A deterministic 32×24 RGBA gradient.
    const int w = 32, h = 24;
    const size_t stride = size_t(w) * 4;
    std::vector<uint8_t> rgba(stride * size_t(h));
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const size_t o = size_t(y) * stride + size_t(x) * 4;
        rgba[o + 0] = uint8_t(std::min(x * 7, 255));
        rgba[o + 1] = uint8_t(std::min(y * 9, 255));
        rgba[o + 2] = uint8_t(std::min((x + y) * 3, 255)); // monotone: no channel wrap
        rgba[o + 3] = 255;
    }
    // The options vector: [quality, chroma_subsampling, progressive, alpha_policy].
    auto jpeg_options = [](int32_t quality, int32_t sub, int32_t prog, int32_t alpha_policy) {
        return std::vector<int32_t>{quality, sub, prog, alpha_policy};
    };

    // The round trip at the defaults (quality 90, S420, baseline, composite —
    // the opaque input keeps its pixels within the lossy q90 tolerance).
    kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, jpeg_options(90, 2, 0, 0).data(), 4);
    CHECK(e != nullptr);
    CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
    CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
    kdc_status last = KDC_NEED_INPUT;
    std::vector<uint8_t> jpeg_bytes;
    {
        uint8_t buf[4096];
        size_t written = 0;
        while ((last = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY)
            jpeg_bytes.insert(jpeg_bytes.end(), buf, buf + written);
        CHECK(last == KDC_FRAME_DONE);
    }
    CHECK(jpeg_bytes.size() > 2 && jpeg_bytes[0] == 0xFF && jpeg_bytes[1] == 0xD8);
    kdc_encoder_free(e);

    // Re-decode: dims equal, the pixels close to the source (lossy q90).
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, jpeg_bytes.data(), jpeg_bytes.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.width == w && info.height == h);
    const kdc_output whole{};
    CHECK(kdc_decoder_configure(d, &whole) == KDC_INFO_READY);
    std::vector<uint8_t> back(stride * size_t(h));
    int32_t rows = 0;
    CHECK(kdc_decoder_read(d, back.data(), back.size(), stride, h, &rows) == KDC_FRAME_DONE);
    int max_delta = 0;
    for (size_t i = 0; i < rgba.size(); ++i)
        if (i % 4 != 3) {
            const int delta = std::abs((int(rgba[i]) & 0xFF) - (int(back[i]) & 0xFF));
            if (delta > max_delta) max_delta = delta;
        }
    CHECK(max_delta <= 24);
    kdc_decoder_free(d);

    // Determinism: the same encode twice → the same bytes.
    {
        kdc_encoder* e2 = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, jpeg_options(90, 2, 0, 0).data(), 4);
        CHECK(e2 != nullptr);
        CHECK(kdc_encoder_write(e2, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(e2) == KDC_FRAME_DONE);
        kdc_status l2 = KDC_NEED_INPUT;
        std::vector<uint8_t> bytes2;
        uint8_t buf[4096];
        size_t written = 0;
        while ((l2 = kdc_encoder_read(e2, buf, sizeof buf, &written)) == KDC_INFO_READY)
            bytes2.insert(bytes2.end(), buf, buf + written);
        CHECK(bytes2 == jpeg_bytes);
        kdc_encoder_free(e2);
    }

    // The subsampling coverage: all six wire values encode, and the decoded
    // chroma dimensions match the divisor formula (the sampling is REALLY applied).
    for (int32_t sub = 0; sub <= 5; ++sub) {
        const auto options = jpeg_options(90, sub, 0, 0);
        kdc_encoder* se = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, options.data(), 4);
        CHECK(se != nullptr);
        CHECK(kdc_encoder_write(se, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(se) == KDC_FRAME_DONE);
        kdc_status sl = KDC_NEED_INPUT;
        std::vector<uint8_t> sub_bytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((sl = kdc_encoder_read(se, buf, sizeof buf, &written)) == KDC_INFO_READY)
            sub_bytes.insert(sub_bytes.end(), buf, buf + written);
        kdc_encoder_free(se);
        kdc_decoder* sd = kdc_decoder_new();
        CHECK(sd != nullptr);
        CHECK(kdc_decoder_push(sd, sub_bytes.data(), sub_bytes.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(sd);
        kdc_info si{};
        CHECK(kdc_decoder_info(sd, &si) == KDC_INFO_READY);
        const kdc_output so{};
        CHECK(kdc_decoder_configure(sd, &so) == KDC_INFO_READY);
        kdc_planes planes{};
        CHECK(kdc_decoder_planes(sd, &planes) == KDC_INFO_READY);
        // Named tables (MSVC's C++ front end has no C99 compound literals).
        static const int32_t kHx[6] = {1, 2, 2, 1, 4, 4};
        static const int32_t kVy[6] = {1, 1, 2, 2, 1, 2};
        const int32_t hx = kHx[sub];
        const int32_t vy = kVy[sub];
        CHECK(planes.chroma_width == (w + hx - 1) / hx);
        CHECK(planes.chroma_height == (h + vy - 1) / vy);
        kdc_decoder_free(sd);
    }

    // Progressive: the encoded stream carries an SOF2 marker.
    {
        const auto options = jpeg_options(90, 2, 1, 0);
        kdc_encoder* pe = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, options.data(), 4);
        CHECK(pe != nullptr);
        CHECK(kdc_encoder_write(pe, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(pe) == KDC_FRAME_DONE);
        kdc_status pl = KDC_NEED_INPUT;
        std::vector<uint8_t> pbytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((pl = kdc_encoder_read(pe, buf, sizeof buf, &written)) == KDC_INFO_READY)
            pbytes.insert(pbytes.end(), buf, buf + written);
        bool sof2 = false;
        for (size_t i = 0; i + 1 < pbytes.size(); ++i)
            if (pbytes[i] == 0xFF && pbytes[i + 1] == 0xC2) sof2 = true;
        CHECK(sof2);
        kdc_encoder_free(pe);
    }

    // The alpha policies: composite flattens over black; REFUSE is sticky.
    {
        // A flat RGBA: R=200 G=100 B=50 A=128 → the composite (§6.6 #2
        // rounding (c*a+127)/255) is (100, 50, 25).
        std::vector<uint8_t> flat(stride * size_t(h));
        for (size_t i = 0; i < flat.size(); i += 4) {
            flat[i + 0] = 200;
            flat[i + 1] = 100;
            flat[i + 2] = 50;
            flat[i + 3] = 128;
        }
        const auto composite = jpeg_options(100, 0, 0, 0);
        kdc_encoder* ce = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, composite.data(), 4);
        CHECK(ce != nullptr);
        CHECK(kdc_encoder_write(ce, flat.data(), flat.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(ce) == KDC_FRAME_DONE);
        kdc_status cl = KDC_NEED_INPUT;
        std::vector<uint8_t> cbytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((cl = kdc_encoder_read(ce, buf, sizeof buf, &written)) == KDC_INFO_READY)
            cbytes.insert(cbytes.end(), buf, buf + written);
        kdc_encoder_free(ce);
        kdc_decoder* cd = kdc_decoder_new();
        CHECK(cd != nullptr);
        CHECK(kdc_decoder_push(cd, cbytes.data(), cbytes.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(cd);
        kdc_info ci{};
        CHECK(kdc_decoder_info(cd, &ci) == KDC_INFO_READY);
        const kdc_output co{};
        CHECK(kdc_decoder_configure(cd, &co) == KDC_INFO_READY);
        std::vector<uint8_t> cback(stride * size_t(h));
        CHECK(kdc_decoder_read(cd, cback.data(), cback.size(), stride, h, &rows) == KDC_FRAME_DONE);
        // The composite target ± the lossy noise on a flat q100 frame.
        const int expected[3] = {(200 * 128 + 127) / 255, (100 * 128 + 127) / 255, (50 * 128 + 127) / 255};
        int delta = 0;
        for (int i = 0; i < w * h; ++i) {
            for (int c = 0; c < 3; ++c) {
                const int d = std::abs((int(cback[size_t(i) * 4 + size_t(c)]) & 0xFF) - expected[c]);
                if (d > delta) delta = d;
            }
        }
        CHECK(delta <= 4);
        kdc_decoder_free(cd);
    }
    {
        // REFUSE: an alpha-bearing request latches UNSUPPORTED at new (the
        // sticky refusal; write and finish repeat it); a has_alpha = 0 request
        // with the same policy encodes.
        const auto refuse = jpeg_options(90, 2, 0, 1);
        kdc_encoder* re = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, refuse.data(), 4);
        CHECK(re != nullptr);
        CHECK(kdc_encoder_write(re, rgba.data(), rgba.size(), stride, h) == KDC_UNSUPPORTED);
        CHECK(kdc_encoder_finish(re) == KDC_UNSUPPORTED);
        kdc_encoder_free(re);
        kdc_encoder* opaque = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 0, nullptr, 0, refuse.data(), 4);
        CHECK(opaque != nullptr);
        CHECK(kdc_encoder_write(opaque, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        kdc_encoder_free(opaque);
    }

    // The profiles: ICC → the APP2 marker with the "ICC_PROFILE" signature;
    // sRGB and untagged → no ICC blob (the plain JFIF stream).
    const uint8_t icc[16] = {0, 0, 0, 16, 't', 'e', 's', 't', '-', 'i', 'c', 'c', 0, 0, 0, 0};
    {
        kdc_encoder* icc_e = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, icc, sizeof icc, jpeg_options(90, 2, 0, 0).data(), 4);
        CHECK(icc_e != nullptr);
        CHECK(kdc_encoder_write(icc_e, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(icc_e) == KDC_FRAME_DONE);
        kdc_status il = KDC_NEED_INPUT;
        std::vector<uint8_t> ibytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((il = kdc_encoder_read(icc_e, buf, sizeof buf, &written)) == KDC_INFO_READY)
            ibytes.insert(ibytes.end(), buf, buf + written);
        bool icc_marker = false;
        for (size_t i = 0; i + 13 < ibytes.size(); ++i)
            if (ibytes[i] == 0xFF && ibytes[i + 1] == 0xE2 &&
                std::memcmp(ibytes.data() + i + 4, "ICC_PROFILE", 11) == 0) icc_marker = true;
        CHECK(icc_marker);
        kdc_encoder_free(icc_e);

        // The two no-blob intents: untagged (NULL, 0) and sRGB (non-null, ZERO
        // size — the intent without bytes). Both carry NO ICC blob.
        for (const int intent : {0, 1}) {
            const uint8_t* profile = intent == 0 ? nullptr : icc;
            const size_t psize = 0; // the sRGB intent: the pointer WITHOUT bytes
            kdc_encoder* se = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, profile, psize, jpeg_options(90, 2, 0, 0).data(), 4);
            CHECK(se != nullptr);
            CHECK(kdc_encoder_write(se, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
            CHECK(kdc_encoder_finish(se) == KDC_FRAME_DONE);
            kdc_status sl = KDC_NEED_INPUT;
            std::vector<uint8_t> sbytes;
            uint8_t buf[4096];
            size_t written = 0;
            while ((sl = kdc_encoder_read(se, buf, sizeof buf, &written)) == KDC_INFO_READY)
                sbytes.insert(sbytes.end(), buf, buf + written);
            bool icc_blob = false;
            for (size_t i = 0; i + 13 < sbytes.size(); ++i)
                if (sbytes[i] == 0xFF && sbytes[i + 1] == 0xE2 &&
                    std::memcmp(sbytes.data() + i + 4, "ICC_PROFILE", 11) == 0) icc_blob = true;
            CHECK(!icc_blob);
            kdc_encoder_free(se);
        }
    }

    // The refusals: count and every documented range.
    {
        const auto bad_q = jpeg_options(-1, 2, 0, 0);
        kdc_encoder* bq = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, bad_q.data(), 4);
        CHECK(bq != nullptr);
        CHECK(kdc_encoder_finish(bq) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(bq);
        const auto bad_q2 = jpeg_options(101, 2, 0, 0);
        kdc_encoder* bq2 = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, bad_q2.data(), 4);
        CHECK(bq2 != nullptr);
        CHECK(kdc_encoder_finish(bq2) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(bq2);
        const auto bad_sub = jpeg_options(90, 6, 0, 0);
        kdc_encoder* bs = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, bad_sub.data(), 4);
        CHECK(bs != nullptr);
        CHECK(kdc_encoder_finish(bs) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(bs);
        const auto bad_prog = jpeg_options(90, 2, 2, 0);
        kdc_encoder* bp = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, bad_prog.data(), 4);
        CHECK(bp != nullptr);
        CHECK(kdc_encoder_finish(bp) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(bp);
        const auto bad_alpha = jpeg_options(90, 2, 0, 2);
        kdc_encoder* ba = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, bad_alpha.data(), 4);
        CHECK(ba != nullptr);
        CHECK(kdc_encoder_finish(ba) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(ba);
        kdc_encoder* count3 = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, nullptr, 3);
        CHECK(count3 != nullptr);
        CHECK(kdc_encoder_finish(count3) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(count3);
        // The dimension guard: libjpeg's 65500 → KDC_LIMIT.
        kdc_encoder* huge = kdc_encoder_new(KDC_FORMAT_JPEG, 70000, 10, 1, nullptr, 0, jpeg_options(90, 2, 0, 0).data(), 4);
        CHECK(huge != nullptr);
        CHECK(kdc_encoder_finish(huge) == KDC_LIMIT);
        kdc_encoder_free(huge);
    }

    // The quality floor: 0 is accepted (the scale's floor — libjpeg clamps it
    // to its own worst-quality rung internally) and produces a real stream.
    {
        const auto floor_q = jpeg_options(0, 2, 0, 0);
        kdc_encoder* fq = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, 1, nullptr, 0, floor_q.data(), 4);
        CHECK(fq != nullptr);
        CHECK(kdc_encoder_write(fq, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(fq) == KDC_FRAME_DONE);
        kdc_status fl = KDC_NEED_INPUT;
        std::vector<uint8_t> floor_bytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((fl = kdc_encoder_read(fq, buf, sizeof buf, &written)) == KDC_INFO_READY)
            floor_bytes.insert(floor_bytes.end(), buf, buf + written);
        CHECK(fl == KDC_FRAME_DONE);
        CHECK(floor_bytes.size() > 2 && floor_bytes[0] == 0xFF && floor_bytes[1] == 0xD8);
        kdc_encoder_free(fq);
    }
}

static void webp_options_profiles_and_round_trip() {
    const int w = 32, h = 24;
    const size_t stride = size_t(w) * 4;
    std::vector<uint8_t> rgba(stride * size_t(h));
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const size_t o = size_t(y) * stride + size_t(x) * 4;
        rgba[o + 0] = uint8_t((x * 8) & 0xFF);
        rgba[o + 1] = uint8_t((y * 10) & 0xFF);
        rgba[o + 2] = uint8_t((x + y) * 5 & 0xFF);
        rgba[o + 3] = uint8_t(x == 0 ? 128 : 255);
    }
    auto webp_options = [](int32_t lossless, int32_t quality) {
        return std::vector<int32_t>{lossless, quality};
    };

    // The lossless round trip: the pixels come back EXACTLY (straight alpha kept).
    {
        const auto options = webp_options(1, 80);
        kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, options.data(), 2);
        CHECK(e != nullptr);
        CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        // WebP's bytes become pullable at finish (the whole-frame encode).
        {
            uint8_t probe[16];
            size_t probe_written = 0;
            CHECK(kdc_encoder_read(e, probe, sizeof probe, &probe_written) == KDC_NEED_INPUT);
        }
        CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
        kdc_status last = KDC_NEED_INPUT;
        std::vector<uint8_t> webp_bytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((last = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY)
            webp_bytes.insert(webp_bytes.end(), buf, buf + written);
        CHECK(last == KDC_FRAME_DONE);
        CHECK(webp_bytes.size() > 12 && std::memcmp(webp_bytes.data(), "RIFF", 4) == 0);
        kdc_encoder_free(e);
        // Re-decode: the pixels identical (lossless), the alpha kept straight.
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        CHECK(kdc_decoder_push(d, webp_bytes.data(), webp_bytes.size()) == KDC_NEED_INPUT);
        kdc_decoder_eof(d);
        kdc_info info{};
        CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
        CHECK(info.width == w && info.height == h);
        const kdc_output whole{};
        CHECK(kdc_decoder_configure(d, &whole) == KDC_INFO_READY);
        std::vector<uint8_t> back(stride * size_t(h));
        int32_t rows = 0;
        CHECK(kdc_decoder_read(d, back.data(), back.size(), stride, h, &rows) == KDC_FRAME_DONE);
        CHECK(back == rgba);
        // The ICC bytes: none embedded (untagged).
        std::vector<uint8_t> profile(4096);
        size_t pwritten = 0;
        CHECK(kdc_decoder_profile(d, profile.data(), profile.size(), &pwritten) == KDC_INFO_READY);
        CHECK(pwritten == 0);
        kdc_decoder_free(d);
    }

    // The lossy + ICC: the ICCP chunk is present; the round trip keeps dims.
    {
        const uint8_t icc[16] = {0, 0, 0, 16, 't', 'e', 's', 't', '-', 'i', 'c', 'c', 0, 0, 0, 0};
        const auto options = webp_options(0, 80);
        kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, icc, sizeof icc, options.data(), 2);
        CHECK(e != nullptr);
        CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
        kdc_status last = KDC_NEED_INPUT;
        std::vector<uint8_t> webp_bytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((last = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY)
            webp_bytes.insert(webp_bytes.end(), buf, buf + written);
        bool iccp = false;
        for (size_t i = 0; i + 4 < webp_bytes.size(); ++i)
            if (std::memcmp(webp_bytes.data() + i, "ICCP", 4) == 0) iccp = true;
        CHECK(iccp);
        kdc_encoder_free(e);
        // The sRGB and untagged intents carry NO ICCP chunk (WebP has no sRGB
        // chunk — the documented per-format note).
        for (const int intent : {0, 1}) {
            const uint8_t* profile = intent == 0 ? nullptr : icc;
            const size_t psize = 0;
            kdc_encoder* se = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, profile, psize, options.data(), 2);
            CHECK(se != nullptr);
            CHECK(kdc_encoder_write(se, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
            CHECK(kdc_encoder_finish(se) == KDC_FRAME_DONE);
            kdc_status sl = KDC_NEED_INPUT;
            std::vector<uint8_t> sbytes;
            uint8_t buf[4096];
            size_t written = 0;
            while ((sl = kdc_encoder_read(se, buf, sizeof buf, &written)) == KDC_INFO_READY)
                sbytes.insert(sbytes.end(), buf, buf + written);
            bool iccp2 = false;
            for (size_t i = 0; i + 4 < sbytes.size(); ++i)
                if (std::memcmp(sbytes.data() + i, "ICCP", 4) == 0) iccp2 = true;
            CHECK(!iccp2);
            kdc_encoder_free(se);
        }
    }

    // Determinism + the quality edges + the refusals + the dimension guard +
    // the read-before-finish NEED_INPUT.
    {
        const auto options = webp_options(0, 80);
        kdc_encoder* a = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, options.data(), 2);
        CHECK(a != nullptr);
        CHECK(kdc_encoder_write(a, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(a) == KDC_FRAME_DONE);
        kdc_status la = KDC_NEED_INPUT;
        std::vector<uint8_t> bytes_a;
        uint8_t buf[4096];
        size_t written = 0;
        while ((la = kdc_encoder_read(a, buf, sizeof buf, &written)) == KDC_INFO_READY)
            bytes_a.insert(bytes_a.end(), buf, buf + written);
        kdc_encoder_free(a);
        kdc_encoder* b = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, options.data(), 2);
        CHECK(b != nullptr);
        CHECK(kdc_encoder_write(b, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(b) == KDC_FRAME_DONE);
        kdc_status lb = KDC_NEED_INPUT;
        std::vector<uint8_t> bytes_b;
        while ((lb = kdc_encoder_read(b, buf, sizeof buf, &written)) == KDC_INFO_READY)
            bytes_b.insert(bytes_b.end(), buf, buf + written);
        CHECK(bytes_a == bytes_b);
        kdc_encoder_free(b);

        for (const int32_t quality : {0, 100}) {
            kdc_encoder* qe = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, webp_options(0, quality).data(), 2);
            CHECK(qe != nullptr);
            CHECK(kdc_encoder_write(qe, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
            CHECK(kdc_encoder_finish(qe) == KDC_FRAME_DONE);
            kdc_encoder_free(qe);
        }
        const auto bad_lossless = webp_options(2, 80);
        kdc_encoder* bl = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, bad_lossless.data(), 2);
        CHECK(bl != nullptr);
        CHECK(kdc_encoder_finish(bl) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(bl);
        const auto bad_quality = webp_options(0, 101);
        kdc_encoder* bq = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, bad_quality.data(), 2);
        CHECK(bq != nullptr);
        CHECK(kdc_encoder_finish(bq) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(bq);
        kdc_encoder* count1 = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, nullptr, 1);
        CHECK(count1 != nullptr);
        CHECK(kdc_encoder_finish(count1) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(count1);
        kdc_encoder* huge = kdc_encoder_new(KDC_FORMAT_WEBP, 16384, 10, 1, nullptr, 0, webp_options(0, 80).data(), 2);
        CHECK(huge != nullptr);
        CHECK(kdc_encoder_finish(huge) == KDC_LIMIT);
        kdc_encoder_free(huge);
        kdc_encoder* nb = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, nullptr, 0, options.data(), 2);
        CHECK(nb != nullptr);
        CHECK(kdc_encoder_write(nb, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        uint8_t probe[16];
        size_t probe_written = 0;
        CHECK(kdc_encoder_read(nb, probe, sizeof probe, &probe_written) == KDC_NEED_INPUT);
        kdc_encoder_free(nb);
    }
}

static std::vector<int32_t> webp_none(int32_t lossless, int32_t quality) {
    return {lossless, quality};
}

static void has_alpha_zero_jpeg_and_webp() {
    // B2/B3: has_alpha = 0 means "the pushed rows' fourth byte is ignored" —
    // the RGB columns are exact for every filler byte, no alpha plane is
    // encoded (JPEG: no such concept; WebP: no ALPH chunk, lossless alpha 255).
    const int w = 16, h = 16;
    const size_t stride = size_t(w) * 4;
    std::vector<uint8_t> rgba(stride * size_t(h));
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const size_t o = size_t(y) * stride + size_t(x) * 4;
        rgba[o + 0] = uint8_t((x * 16) & 0xFF);
        rgba[o + 1] = uint8_t((y * 16) & 0xFF);
        rgba[o + 2] = uint8_t(0x40);
        rgba[o + 3] = uint8_t((x + y) % 2 ? 0 : 255); // the filler varies
    }
    const auto jpeg_options = [](int32_t quality, int32_t sub, int32_t prog, int32_t alpha_policy) {
        return std::vector<int32_t>{quality, sub, prog, alpha_policy};
    };

    // B2: the JPEG has_alpha = 0 twin matches the opaque truth (the filler byte
    // ignored, never shifted into a channel).
    std::vector<uint8_t> jpeg_opaque, jpeg_zero;
    for (const int has_alpha : {1, 0}) {
        const auto options = jpeg_options(100, 0, 0, 0);
        kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_JPEG, w, h, has_alpha, nullptr, 0, options.data(), 4);
        CHECK(e != nullptr);
        CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
        kdc_status last = KDC_NEED_INPUT;
        std::vector<uint8_t> bytes;
        uint8_t buf[4096];
        size_t written = 0;
        while ((last = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY)
            bytes.insert(bytes.end(), buf, buf + written);
        (has_alpha ? jpeg_opaque : jpeg_zero) = bytes;
        kdc_encoder_free(e);
    }
    kdc_decoder* jd = kdc_decoder_new();
    CHECK(jd != nullptr);
    CHECK(kdc_decoder_push(jd, jpeg_zero.data(), jpeg_zero.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(jd);
    kdc_info jinfo{};
    CHECK(kdc_decoder_info(jd, &jinfo) == KDC_INFO_READY);
    CHECK(jinfo.width == w && jinfo.height == h);
    const kdc_output jwhole{};
    CHECK(kdc_decoder_configure(jd, &jwhole) == KDC_INFO_READY);
    std::vector<uint8_t> jback(stride * size_t(h));
    int32_t rows = 0;
    CHECK(kdc_decoder_read(jd, jback.data(), jback.size(), stride, h, &rows) == KDC_FRAME_DONE);
    // The pixel truth: q100/S444 is near-exact — the RGB columns must match the
    // source within the lossy noise (the B2 corruption produced deltas > 200).
    int max_delta = 0;
    for (int i = 0; i < w * h; ++i) {
        const int expected[3] = {(i % w) * 16, (i / w) * 16, 0x40};
        for (int c = 0; c < 3; ++c) {
            const int d = std::abs((int(jback[size_t(i) * 4 + size_t(c)]) & 0xFF) - expected[c]);
            if (d > max_delta) max_delta = d;
        }
    }
    CHECK(max_delta <= 8);
    kdc_decoder_free(jd);

    // B3: the WebP has_alpha = 0 lossless encode has no ALPH chunk and decodes
    // to the exact RGB with alpha 255.
    const uint8_t icc[16] = {0, 0, 0, 16, 't', 'e', 's', 't', '-', 'i', 'c', 'c', 0, 0, 0, 0};
    (void)icc;
    kdc_encoder* we = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 0, nullptr, 0, webp_none(1, 80).data(), 2);
    CHECK(we != nullptr);
    CHECK(kdc_encoder_write(we, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
    CHECK(kdc_encoder_finish(we) == KDC_FRAME_DONE);
    kdc_status wl = KDC_NEED_INPUT;
    std::vector<uint8_t> wbytes;
    uint8_t wbuf[4096];
    size_t wwritten = 0;
    while ((wl = kdc_encoder_read(we, wbuf, sizeof wbuf, &wwritten)) == KDC_INFO_READY)
        wbytes.insert(wbytes.end(), wbuf, wbuf + wwritten);
    bool alph = false;
    for (size_t i = 0; i + 4 < wbytes.size(); ++i)
        if (std::memcmp(wbytes.data() + i, "ALPH", 4) == 0) alph = true;
    CHECK(!alph);
    kdc_encoder_free(we);
    kdc_decoder* wd = kdc_decoder_new();
    CHECK(wd != nullptr);
    CHECK(kdc_decoder_push(wd, wbytes.data(), wbytes.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(wd);
    kdc_info winfo{};
    CHECK(kdc_decoder_info(wd, &winfo) == KDC_INFO_READY);
    std::vector<uint8_t> wback(stride * size_t(h));
    const kdc_output wwhole{};
    int32_t wrows = 0;
    CHECK(kdc_decoder_configure(wd, &wwhole) == KDC_INFO_READY);
    CHECK(kdc_decoder_read(wd, wback.data(), wback.size(), stride, h, &wrows) == KDC_FRAME_DONE);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const size_t o = size_t(y) * stride + size_t(x) * 4;
        CHECK((wback[o + 0] & 0xFF) == uint8_t((x * 16) & 0xFF));
        CHECK((wback[o + 1] & 0xFF) == uint8_t((y * 16) & 0xFF));
        CHECK((wback[o + 3] & 0xFF) == 255); // no alpha plane: opaque
    }
    kdc_decoder_free(wd);
}

/* B4: an ICC WebP session reaches a truthful terminal verdict — the pull
 * drains to KDC_FRAME_DONE, a repeat finish answers KDC_FRAME_DONE, a write
 * after finish is KDC_INVALID_ARGUMENT, and the pulled bytes decode through
 * kodec with the embedded profile intact. */
static void icc_webp_reaches_terminal() {
    const int w = 16, h = 16;
    const size_t stride = size_t(w) * 4;
    std::vector<uint8_t> rgba(stride * size_t(h), 0);
    for (int i = 0; i < w * h; ++i) rgba[size_t(i) * 4 + 3] = 255;
    std::vector<uint8_t> icc(5000);
    for (size_t i = 0; i < icc.size(); ++i) icc[i] = uint8_t((i * 31 + 7) & 0xFF);
    const int32_t options[2] = {1, 80}; // lossless: the pixel truth is exact
    kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_WEBP, w, h, 1, icc.data(), icc.size(), options, 2);
    CHECK(e != nullptr);
    CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, h) == KDC_INFO_READY);
    CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
    // The pull drains to the terminal FRAME_DONE (B4: never NEED_INPUT after).
    std::vector<uint8_t> webp;
    uint8_t buf[4096];
    size_t written = 0;
    kdc_status last = KDC_NEED_INPUT;
    while ((last = kdc_encoder_read(e, buf, sizeof buf, &written)) == KDC_INFO_READY)
        webp.insert(webp.end(), buf, buf + written);
    CHECK(last == KDC_FRAME_DONE);
    CHECK(kdc_encoder_read(e, buf, sizeof buf, &written) == KDC_FRAME_DONE);
    // A repeat finish answers FRAME_DONE (never a false OOM).
    CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
    // A write after finish is KDC_INVALID_ARGUMENT.
    CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, 1) == KDC_INVALID_ARGUMENT);
    kdc_encoder_free(e);
    // The bytes decode through kodec: dims + the ICC payload identical.
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, webp.data(), webp.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.width == w && info.height == h);
    const kdc_output whole{};
    CHECK(kdc_decoder_configure(d, &whole) == KDC_INFO_READY);
    std::vector<uint8_t> back(stride * size_t(h));
    int32_t back_rows = 0;
    CHECK(kdc_decoder_read(d, back.data(), back.size(), stride, h, &back_rows) == KDC_FRAME_DONE);
    CHECK(back == rgba);
    std::vector<uint8_t> profile(64 * 1024);
    size_t pwritten = 0;
    CHECK(kdc_decoder_profile(d, profile.data(), profile.size(), &pwritten) == KDC_INFO_READY);
    profile.resize(pwritten);
    CHECK(profile == icc);
    kdc_decoder_free(d);
}

// ── R1: the leak accounting — healthy sessions free everything ──────────

#if defined(__APPLE__)
struct LeakWork {
    std::vector<uint8_t> rgba;
    size_t stride;
    int w, h;
    int32_t format;
    std::vector<int32_t> options;
};

static void leak_run_session(const LeakWork& wk) {
    kdc_encoder* e = kdc_encoder_new(wk.format, wk.w, wk.h, 1, nullptr, 0,
                                     wk.options.data(), int32_t(wk.options.size()));
    if (!e) return;
    if (kdc_encoder_write(e, wk.rgba.data(), wk.rgba.size(), wk.stride, wk.h) != KDC_INFO_READY) {
        kdc_encoder_free(e);
        return;
    }
    if (kdc_encoder_finish(e) != KDC_FRAME_DONE) {
        kdc_encoder_free(e);
        return;
    }
    uint8_t buf[4096];
    size_t written = 0;
    while (kdc_encoder_read(e, buf, sizeof buf, &written) == KDC_INFO_READY) {}
    kdc_encoder_free(e);
}

static long long leak_delta_for(const char* label, const LeakWork& wk) {
    malloc_statistics_t before{}, after{};
    malloc_zone_statistics(malloc_default_zone(), &before);
    for (int i = 0; i < 3; ++i) leak_run_session(wk);
    malloc_zone_statistics(malloc_default_zone(), &after);
    const long long delta = static_cast<long long>(after.size_in_use) - static_cast<long long>(before.size_in_use);
    const long long per_session = delta / 3;
    std::fprintf(stderr, "LEAKPROBE %s: %lld bytes over 3 healthy sessions (%lld/session)\n", label, delta, per_session);
    return per_session;
}
#endif

static void leak_accounting_probe() {
// GCC has no __has_feature and would lex the call anyway ("missing binary
// operator") — the canonical nested probe instead of a short-circuit chain.
#if defined(__SANITIZE_ADDRESS__)
#define KODEC_TEST_LEAKPROBE_ASAN 1
#elif defined(__has_feature)
#if __has_feature(address_sanitizer)
#define KODEC_TEST_LEAKPROBE_ASAN 1
#endif
#endif
#if KODEC_TEST_LEAKPROBE_ASAN
    // The sanitizer's own quarantine/redzone allocations dominate the zone
    // statistics — the leak accounting is a PLAIN-build check (CI audits the
    // non-sanitizer build, the same rule as the leak-check step).
    std::fprintf(stderr, "LEAKPROBE skipped (sanitizer build)\n");
#elif defined(__APPLE__)
    // R1's bar: ~0 bytes after kdc_encoder_free on the healthy path for every
    // format (the armed-allocator regression leaked 21 KiB (1x1) to 9.3 MB
    // (progressive 2000x1500) per JPEG session). The allocator slack on this
    // platform is bounded; the failed-encode paths are the sweep's concern.
    LeakWork png;
    png.rgba.assign(size_t(64) * 4 * 64, 0);
    png.stride = 64 * 4; png.w = 64; png.h = 64;
    png.format = KDC_FORMAT_PNG;
    png.options = {6, 5};
    for (size_t i = 0; i < png.rgba.size(); i += 4) png.rgba[i + 3] = 255;

    LeakWork jpg;
    jpg.rgba = png.rgba; jpg.stride = png.stride; jpg.w = 64; jpg.h = 64;
    jpg.format = KDC_FORMAT_JPEG;
    jpg.options = {90, 2, 0, 0};

    LeakWork webp;
    webp.rgba = png.rgba; webp.stride = png.stride; webp.w = 64; webp.h = 64;
    webp.format = KDC_FORMAT_WEBP;
    webp.options = {0, 80};

    // The gate is == 0 per healthy session (the PNG/WebP standard): the
    // loose < 65536 bound would have passed the armed-allocator regression
    // (21 696 B/session on this very shape → 65 088 < 65 536).
    CHECK(leak_delta_for("png", png) == 0);
    CHECK(leak_delta_for("jpeg", jpg) == 0);
    CHECK(leak_delta_for("webp", webp) == 0);
#endif
}

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: kodec_encoder_test <test-data>\n");
        return 2;
    }
    const std::string data = argv[1];

    // ── the refusals of kdc_encoder_new (sticky; the first finish answers) ──
    {
        const auto opts = png_options(6, 6);
        const uint8_t profile[8] = {1, 2, 3, 4, 5, 6, 7, 8};

        // JPEG and WebP enforce their own option-count layouts (the T2
        // encoders; the full coverage lives in their test groups below).
        uint8_t scratch[64];
        size_t written = 0;
        kdc_encoder* jpeg = kdc_encoder_new(KDC_FORMAT_JPEG, 8, 8, 1, nullptr, 0, opts.data(), 2);
        CHECK(jpeg != nullptr);
        CHECK(kdc_encoder_read(jpeg, scratch, sizeof scratch, &written) == KDC_INVALID_OPTIONS);
        CHECK(kdc_encoder_write(jpeg, scratch, sizeof scratch, 32, 1) == KDC_INVALID_OPTIONS);
        CHECK(kdc_encoder_finish(jpeg) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(jpeg);
        kdc_encoder* webp = kdc_encoder_new(KDC_FORMAT_WEBP, 8, 8, 1, nullptr, 0, opts.data(), 2);
        CHECK(webp != nullptr);
        CHECK(kdc_encoder_finish(webp) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(webp);

        // An unknown format is an argument rejection.
        kdc_encoder* unknown = kdc_encoder_new(9, 8, 8, 1, nullptr, 0, opts.data(), 2);
        CHECK(unknown != nullptr);
        CHECK(kdc_encoder_finish(unknown) == KDC_INVALID_ARGUMENT);
        kdc_encoder_free(unknown);

        // The options vector: the count must match, the ranges must hold.
        kdc_encoder* count0 = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 1, nullptr, 0, nullptr, 0);
        CHECK(count0 != nullptr);
        CHECK(kdc_encoder_finish(count0) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(count0);
        kdc_encoder* count3 = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 1, nullptr, 0, opts.data(), 3);
        CHECK(count3 != nullptr);
        CHECK(kdc_encoder_finish(count3) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(count3);
        const auto bad_level = png_options(10, 6);
        kdc_encoder* level = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 1, nullptr, 0, bad_level.data(), 2);
        CHECK(level != nullptr);
        CHECK(kdc_encoder_finish(level) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(level);
        const auto bad_filter = png_options(6, 7);
        kdc_encoder* filter = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 1, nullptr, 0, bad_filter.data(), 2);
        CHECK(filter != nullptr);
        CHECK(kdc_encoder_finish(filter) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(filter);
        kdc_encoder* null_opts = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 1, nullptr, 0, nullptr, 2);
        CHECK(null_opts != nullptr);
        CHECK(kdc_encoder_finish(null_opts) == KDC_INVALID_OPTIONS);
        kdc_encoder_free(null_opts);

        // Dimensions: non-positive is an argument rejection, huge is a limit.
        kdc_encoder* zero = kdc_encoder_new(KDC_FORMAT_PNG, 0, 8, 1, nullptr, 0, opts.data(), 2);
        CHECK(zero != nullptr);
        CHECK(kdc_encoder_finish(zero) == KDC_INVALID_ARGUMENT);
        kdc_encoder_free(zero);
        kdc_encoder* negative = kdc_encoder_new(KDC_FORMAT_PNG, 8, -4, 1, nullptr, 0, opts.data(), 2);
        CHECK(negative != nullptr);
        CHECK(kdc_encoder_finish(negative) == KDC_INVALID_ARGUMENT);
        kdc_encoder_free(negative);
        kdc_encoder* huge = kdc_encoder_new(KDC_FORMAT_PNG, 2000000, 2000000, 1, nullptr, 0, opts.data(), 2);
        CHECK(huge != nullptr);
        CHECK(kdc_encoder_finish(huge) == KDC_LIMIT);
        kdc_encoder_free(huge);

        // has_alpha beyond the 0/1 alphabet, and a NULL profile with a size.
        kdc_encoder* alpha = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 7, nullptr, 0, opts.data(), 2);
        CHECK(alpha != nullptr);
        CHECK(kdc_encoder_finish(alpha) == KDC_INVALID_ARGUMENT);
        kdc_encoder_free(alpha);
        kdc_encoder* profileless = kdc_encoder_new(KDC_FORMAT_PNG, 8, 8, 1, nullptr, 8, opts.data(), 2);
        CHECK(profileless != nullptr);
        CHECK(kdc_encoder_finish(profileless) == KDC_INVALID_ARGUMENT);
        kdc_encoder_free(profileless);

        // NULL is legal for free.
        kdc_encoder_free(nullptr);
    }

    // ── the profile triple (§6.6 #12) + the chunk presence/name ────────────
    {
        // A small synthetic ICC payload: the session embeds it as-is (the bytes
        // round-trip into the iCCP chunk's deflate stream — decoded by the
        // decoder's own iCCP reader in the round-trip case below; here the
        // chunk presence and the kodec-owned name are asserted).
        const uint8_t icc_bytes[16] = {0, 0, 0, 16, 't', 'e', 's', 't', '-', 'i', 'c', 'c', 0, 0, 0, 0};
        const uint8_t rgba[4 * 4 * 4] = {};
        const auto opts = png_options(6, 6);

        kdc_encoder* icc_session = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, icc_bytes, sizeof icc_bytes, opts.data(), 2);
        CHECK(icc_session != nullptr);
        CHECK(kdc_encoder_write(icc_session, rgba, sizeof rgba, 16, 4) == KDC_INFO_READY);
        kdc_status last = KDC_NEED_INPUT;
        std::vector<uint8_t> bytes = drain(icc_session, 4096, &last);
        CHECK(kdc_encoder_finish(icc_session) == KDC_FRAME_DONE);
        const std::vector<uint8_t> tail = drain(icc_session, 4096, &last);
        bytes.insert(bytes.end(), tail.begin(), tail.end());
        CHECK(last == KDC_FRAME_DONE);
        CHECK(has_chunk(bytes, "iCCP"));
        CHECK(iccp_name(bytes) == "kodec");
        CHECK(!has_chunk(bytes, "sRGB"));
        kdc_encoder_free(icc_session);

        // Srgb: the native sRGB chunk, no iCCP.
        kdc_encoder* srgb = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, icc_bytes, 0, opts.data(), 2);
        CHECK(srgb != nullptr);
        CHECK(kdc_encoder_write(srgb, rgba, sizeof rgba, 16, 4) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(srgb) == KDC_FRAME_DONE);
        kdc_status srgb_last = KDC_NEED_INPUT;
        const std::vector<uint8_t> srgb_bytes = drain(srgb, 4096, &srgb_last);
        CHECK(srgb_last == KDC_FRAME_DONE);
        CHECK(has_chunk(srgb_bytes, "sRGB"));
        CHECK(!has_chunk(srgb_bytes, "iCCP"));
        kdc_encoder_free(srgb);

        // Untagged: neither.
        kdc_encoder* untagged = kdc_encoder_new(KDC_FORMAT_PNG, 4, 4, 1, nullptr, 0, opts.data(), 2);
        CHECK(untagged != nullptr);
        CHECK(kdc_encoder_write(untagged, rgba, sizeof rgba, 16, 4) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(untagged) == KDC_FRAME_DONE);
        kdc_status untagged_last = KDC_NEED_INPUT;
        const std::vector<uint8_t> plain = drain(untagged, 4096, &untagged_last);
        CHECK(untagged_last == KDC_FRAME_DONE);
        CHECK(!has_chunk(plain, "sRGB"));
        CHECK(!has_chunk(plain, "iCCP"));
        kdc_encoder_free(untagged);
    }

    // ── write/stride discipline + the pull discipline + determinism ────────
    {
        const auto opts = png_options(6, 6);
        const Pixels padded = gradient(9, 5, 9 * 4 + 8); // stride > width*4

        kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_PNG, 9, 5, 1, nullptr, 0, opts.data(), 2);
        CHECK(e != nullptr);
        // The stride/size bounds: the last row only needs width*4 bytes.
        const size_t need = (size_t(padded.height) - 1) * padded.stride + size_t(padded.width) * 4;
        CHECK(kdc_encoder_write(e, padded.bytes.data(), need - 1, padded.stride, padded.height) == KDC_INVALID_ARGUMENT);
        CHECK(kdc_encoder_write(e, padded.bytes.data(), need, padded.stride, 0) == KDC_INVALID_ARGUMENT);
        CHECK(kdc_encoder_write(e, padded.bytes.data(), need, padded.width * 4 - 1, padded.height) == KDC_INVALID_ARGUMENT);
        CHECK(kdc_encoder_write(e, padded.bytes.data(), need, padded.stride, padded.height) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
        // Writes after finish are refused.
        CHECK(kdc_encoder_write(e, padded.bytes.data(), need, padded.stride, 1) == KDC_INVALID_ARGUMENT);
        kdc_status last = KDC_NEED_INPUT;
        std::vector<uint8_t> bytes = drain(e, 100, &last); // a small chunk: the pull discipline
        CHECK(last == KDC_FRAME_DONE);
        CHECK(bytes.size() > 8);
        // Determinism (§6.6 #10): the same input + options → the same bytes.
        kdc_encoder* again = kdc_encoder_new(KDC_FORMAT_PNG, 9, 5, 1, nullptr, 0, opts.data(), 2);
        CHECK(again != nullptr);
        CHECK(kdc_encoder_write(again, padded.bytes.data(), need, padded.stride, padded.height) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(again) == KDC_FRAME_DONE);
        kdc_status again_last = KDC_NEED_INPUT;
        const std::vector<uint8_t> bytes2 = drain(again, 4096, &again_last);
        CHECK(bytes2.size() == bytes.size());
        CHECK(bytes == bytes2);
        kdc_encoder_free(again);
        kdc_encoder_free(e);

        // The exact stride is accepted too.
        const Pixels exact = gradient(9, 5, 9 * 4);
        kdc_encoder* exact_stride = kdc_encoder_new(KDC_FORMAT_PNG, 9, 5, 1, nullptr, 0, png_options(3, 1).data(), 2);
        CHECK(exact_stride != nullptr);
        CHECK(kdc_encoder_write(exact_stride, exact.bytes.data(), exact.bytes.size(), exact.stride, exact.height) == KDC_INFO_READY);
        CHECK(kdc_encoder_finish(exact_stride) == KDC_FRAME_DONE);
        kdc_status exact_last = KDC_NEED_INPUT;
        CHECK(!drain(exact_stride, 4096, &exact_last).empty());
        kdc_encoder_free(exact_stride);
    }

    // ── the options matrix: every documented level/filter produces a stream ──
    {
        const Pixels px = gradient(17, 9, 17 * 4);
        for (int32_t level = 0; level <= 9; ++level) {
            kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_PNG, 17, 9, 1, nullptr, 0, png_options(level, 5).data(), 2);
            CHECK(e != nullptr);
            CHECK(kdc_encoder_write(e, px.bytes.data(), px.bytes.size(), px.stride, px.height) == KDC_INFO_READY);
            CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
            kdc_status last = KDC_NEED_INPUT;
            const std::vector<uint8_t> bytes = drain(e, 4096, &last);
            CHECK(last == KDC_FRAME_DONE);
            CHECK(bytes.size() > 8);
            kdc_encoder_free(e);
        }
        for (int32_t filter = 0; filter <= 6; ++filter) {
            kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_PNG, 17, 9, 1, nullptr, 0, png_options(6, filter).data(), 2);
            CHECK(e != nullptr);
            CHECK(kdc_encoder_write(e, px.bytes.data(), px.bytes.size(), px.stride, px.height) == KDC_INFO_READY);
            CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
            kdc_status last = KDC_NEED_INPUT;
            const std::vector<uint8_t> bytes = drain(e, 4096, &last);
            CHECK(last == KDC_FRAME_DONE);
            CHECK(bytes.size() > 8);
            kdc_encoder_free(e);
        }
    }

    // ── the round trip: decode a corpus PNG → encode → decode → identical ──
    {
        const char* pngs[] = {"png.icc.png", "png.interlaced.png", "png.gray.png"};
        bool roundTripped = false;
        for (const char* name : pngs) {
            const std::vector<uint8_t> file = read_file((data + "/images/" + name).c_str());
            if (file.empty()) continue; // a missing fixture: the others carry the case
            // Decode: full RGBA + the info surface.
            kdc_decoder* d = kdc_decoder_new();
            CHECK(d != nullptr);
            const kdc_status pushed = kdc_decoder_push(d, file.data(), file.size());
            CHECK(pushed == KDC_NEED_INPUT || pushed == KDC_INFO_READY);
            kdc_decoder_eof(d);
            kdc_info info{};
            CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
            const kdc_output whole{};
            CHECK(kdc_decoder_configure(d, &whole) == KDC_INFO_READY); // the native read refuses without a configure
            const size_t stride = size_t(info.width) * 4;
            std::vector<uint8_t> rgba(stride * size_t(info.height), 0);
            int32_t rows = 0;
            bool decoded = false;
            size_t offset = 0;
            while ((rows = 0), true) {
                const kdc_status status = kdc_decoder_read(d, rgba.data() + offset, rgba.size() - offset, stride,
                                                           int32_t(info.height) - int32_t(offset / stride), &rows);
                if (status == KDC_ROWS) {
                    offset += size_t(rows) * stride;
                    continue;
                }
                decoded = status == KDC_FRAME_DONE;
                break;
            }
            if (!decoded || info.height < 1) {
                kdc_decoder_free(d);
                continue;
            }
            // The ICC bytes (if any) ride the same session discipline.
            std::vector<uint8_t> icc;
            {
                std::vector<uint8_t> buf(4096);
                size_t written = 0;
                kdc_status status = kdc_decoder_profile(d, buf.data(), buf.size(), &written);
                while (status == KDC_NEED_INPUT) {
                    buf.resize(buf.size() * 2);
                    status = kdc_decoder_profile(d, buf.data(), buf.size(), &written);
                }
                if (status == KDC_INFO_READY && written > 0) icc.assign(buf.begin(), buf.begin() + long(written));
            }
            kdc_decoder_free(d);

            // Encode the decoded pixels: has_alpha per the info, the profile intent
            // per the decoded color kind (ICC bytes when present, else untagged).
            const int32_t has_alpha = 1;
            kdc_encoder* e = kdc_encoder_new(KDC_FORMAT_PNG, info.width, info.height, has_alpha,
                                             icc.empty() ? nullptr : icc.data(), icc.size(),
                                             png_options(6, 5).data(), 2);
            CHECK(e != nullptr);
            CHECK(kdc_encoder_write(e, rgba.data(), rgba.size(), stride, info.height) == KDC_INFO_READY);
            CHECK(kdc_encoder_finish(e) == KDC_FRAME_DONE);
            kdc_status last = KDC_NEED_INPUT;
            const std::vector<uint8_t> encoded = drain(e, 4096, &last);
            CHECK(last == KDC_FRAME_DONE);
            CHECK(encoded.size() > 8);
            kdc_encoder_free(e);

            // Re-decode: the pixels must be identical.
            kdc_decoder* d2 = kdc_decoder_new();
            CHECK(d2 != nullptr);
            CHECK(kdc_decoder_push(d2, encoded.data(), encoded.size()) == KDC_NEED_INPUT ||
                  kdc_decoder_push(d2, encoded.data(), encoded.size()) == KDC_INFO_READY);
            kdc_decoder_eof(d2);
            kdc_info info2{};
            CHECK(kdc_decoder_info(d2, &info2) == KDC_INFO_READY);
            const kdc_output whole2{};
            CHECK(kdc_decoder_configure(d2, &whole2) == KDC_INFO_READY);
            CHECK(info2.width == info.width);
            CHECK(info2.height == info.height);
            std::vector<uint8_t> rgba2(stride * size_t(info2.height), 0);
            offset = 0;
            bool decoded2 = false;
            while (true) {
                const kdc_status status = kdc_decoder_read(d2, rgba2.data() + offset, rgba2.size() - offset, stride,
                                                           int32_t(info2.height) - int32_t(offset / stride), &rows);
                if (status == KDC_ROWS) {
                    offset += size_t(rows) * stride;
                    continue;
                }
                decoded2 = status == KDC_FRAME_DONE;
                break;
            }
            CHECK(decoded2);
            CHECK(rgba == rgba2);
            kdc_decoder_free(d2);
            roundTripped = true;
        }
        CHECK(roundTripped);
    }

    std::fprintf(stderr, "stage: refusals\n"); std::fflush(stderr);
    error_paths_and_row_accounting();
    std::fprintf(stderr, "stage: rgb+iccp\n"); std::fflush(stderr);
    rgb_path_and_iccp_payload();
    std::fprintf(stderr, "stage: options sanity\n"); std::fflush(stderr);
    options_matrix_sanity();
    std::fprintf(stderr, "stage: jpeg\n"); std::fflush(stderr);
    jpeg_options_profiles_and_round_trip();
    std::fprintf(stderr, "stage: webp\n"); std::fflush(stderr);
    webp_options_profiles_and_round_trip();
    std::fprintf(stderr, "stage: has-alpha-zero\n"); std::fflush(stderr);
    has_alpha_zero_jpeg_and_webp();
    std::fprintf(stderr, "stage: icc-webp-terminal\n"); std::fflush(stderr);
    icc_webp_reaches_terminal();
    std::fprintf(stderr, "stage: leak-accounting\n"); std::fflush(stderr);
    leak_accounting_probe();
    std::fprintf(stderr, "stage: done\n"); std::fflush(stderr);

    if (failures) {
        std::fprintf(stderr, "%d encoder test failure(s)\n", failures);
        return 1;
    }
    std::printf("kodec_encoder: all checks passed\n");
    return 0;
}
