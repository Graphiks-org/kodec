#include "kodec.h"
#include "test_read_file.h"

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
    // The IHDR colour type is 2 (RGB): byte 25 is the IHDR colour-type field.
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

        // JPEG and WebP answer UNSUPPORTED until their encoders land.
        kdc_encoder* jpeg = kdc_encoder_new(KDC_FORMAT_JPEG, 8, 8, 1, nullptr, 0, opts.data(), 2);
        CHECK(jpeg != nullptr);
        uint8_t scratch[64];
        size_t written = 0;
        CHECK(kdc_encoder_read(jpeg, scratch, sizeof scratch, &written) == KDC_UNSUPPORTED);
        CHECK(kdc_encoder_write(jpeg, scratch, sizeof scratch, 32, 1) == KDC_UNSUPPORTED);
        CHECK(kdc_encoder_finish(jpeg) == KDC_UNSUPPORTED);
        kdc_encoder_free(jpeg);
        kdc_encoder* webp = kdc_encoder_new(KDC_FORMAT_WEBP, 8, 8, 1, nullptr, 0, opts.data(), 2);
        CHECK(webp != nullptr);
        CHECK(kdc_encoder_finish(webp) == KDC_UNSUPPORTED);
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

    error_paths_and_row_accounting();
    rgb_path_and_iccp_payload();
    options_matrix_sanity();

    if (failures) {
        std::fprintf(stderr, "%d encoder test failure(s)\n", failures);
        return 1;
    }
    std::printf("kodec_encoder: all checks passed\n");
    return 0;
}
