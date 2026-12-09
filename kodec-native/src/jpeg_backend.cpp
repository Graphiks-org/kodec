#include "codec_backend.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <climits>
#include <setjmp.h>
#include <utility>
extern "C" {
#include "jpeglib.h"
#include "jerror.h"
}

namespace kodec {
namespace {
struct JpegError { jpeg_error_mgr base; jmp_buf jump; };
void jpeg_failure(j_common_ptr c) { longjmp(reinterpret_cast<JpegError*>(c->err)->jump, 1); }
void jpeg_quiet(j_common_ptr) {}
Status failure(const JpegError& e) {
    if (e.base.msg_code == JERR_OUT_OF_MEMORY) return Status::OutOfMemory;
    /* The libjpeg open-time dimension guard (JPEG_MAX_DIMENSION, jdinput.c)
       is a limit, not a data error: the session maps it to KDC_LIMIT. */
    if (e.base.msg_code == JERR_IMAGE_TOO_BIG) return Status::LimitExceeded;
    return Status::InvalidInput;
}
void source_init(j_decompress_ptr) {}
boolean source_fill(j_decompress_ptr c) {
    c->src->next_input_byte = nullptr; c->src->bytes_in_buffer = 0;
    return FALSE; // Suspension, never invent an EOI or decoded scanlines.
}
void source_skip(j_decompress_ptr c, long count) {
    if (count <= 0) return;
    if (static_cast<size_t>(count) > c->src->bytes_in_buffer) {
        ERREXIT(c, JERR_INPUT_EOF);
    }
    c->src->next_input_byte += count; c->src->bytes_in_buffer -= count;
}
void source_term(j_decompress_ptr) {}
void jpeg_progress(j_common_ptr c) {
    // Pinned original aborts pathological progressive inputs at scan 100.
    if (reinterpret_cast<j_decompress_ptr>(c)->input_scan_number >= 100) jpeg_failure(c);
}

// Owners live in callers. Each setjmp leaf contains only trivial locals; neither
// library longjmp nor our callbacks cross a C++ destructor or escape this file.
struct ReadOwner {
    jpeg_decompress_struct c{}; JpegError e{}; jpeg_source_mgr source{}; jpeg_progress_mgr progress{};
    ReadOwner(const uint8_t* bytes, size_t size) {
        c.err = jpeg_std_error(&e.base); e.base.error_exit = jpeg_failure;
        e.base.output_message = jpeg_quiet;
        source.init_source = source_init; source.fill_input_buffer = source_fill;
        source.skip_input_data = source_skip; source.resync_to_restart = jpeg_resync_to_restart;
        source.term_source = source_term; source.next_input_byte = bytes; source.bytes_in_buffer = size;
    }
    ~ReadOwner() { if (c.mem) jpeg_destroy_decompress(&c); }
};
Status header_leaf(ReadOwner* o) {
    if (setjmp(o->e.jump)) return failure(o->e);
    jpeg_create_decompress(&o->c); o->c.src = &o->source;
    o->progress.progress_monitor = jpeg_progress; o->c.progress = &o->progress;
    jpeg_save_markers(&o->c, JPEG_APP0 + 1, 0xffff);
    jpeg_save_markers(&o->c, JPEG_APP0 + 2, 0xffff);
    return jpeg_read_header(&o->c, TRUE) == JPEG_HEADER_OK ? Status::Success : Status::IncompleteInput;
}
Status pixels_leaf(ReadOwner* o, uint8_t* dst, size_t stride, int* rows, int num, int den,
                   int expected_width, int expected_height,
                   bool cmyk, uint8_t* cmyk_row) {
    if (setjmp(o->e.jump)) return failure(o->e);
    auto* c = &o->c;
    // Four-component JPEG decodes since the K1 round (the corpus's CMYK
    // goldens arbitrate it): CMYK/YCCK map to the library's CMYK output —
    // libjpeg converts YCCK→CMYK itself (jdcolor's ycck_cmyk_convert) — and
    // the row loop converts to RGBA through the caller's scratch row. The
    // scratch is allocated OUTSIDE this leaf (in decode_scaled_rgba,
    // between the two leaves): a library longjmp crosses no destructor.
    // Every other unmanaged space still refuses (InvalidConversion).
    if (!cmyk && c->jpeg_color_space != JCS_RGB && c->jpeg_color_space != JCS_YCbCr &&
        c->jpeg_color_space != JCS_GRAYSCALE) return Status::InvalidConversion;
    c->out_color_space = cmyk ? JCS_CMYK : JCS_EXT_RGBA;
    // Native scale: set between read_header and start_decompress; num=den=1
    // is the library default, so the unscaled path is untouched. The facade
    // resolves n/8 (num n 1..8, den 8): libjpeg-turbo CLAMPS every request
    // with num*8 <= den up to 1/8 (jdmaster.c), so finer denominators would
    // silently decode at 1/8 — the expected geometry below is authoritative.
    c->scale_num = num; c->scale_denom = den;
    c->dct_method = JDCT_ISLOW; c->do_fancy_upsampling = TRUE;
    c->buffered_image = c->progressive_mode;
    if (!jpeg_start_decompress(c)) return Status::InvalidInput;
    // The engine's real output must equal the facade's resolved geometry
    // (ceil(dim*num/den), the jdiv_round_up formula the facade applies). Any
    // mismatch — a clamped or clamped-away fraction above all — would make
    // the row loop below overflow the tightly sized staging: refuse before
    // writing a single byte (the session maps to KDC_INVALID_ARGUMENT,
    // nothing written).
    if (c->output_width != expected_width || c->output_height != expected_height)
        return Status::InvalidParameters;
    if (c->progressive_mode) {
        int last = 0;
        while (!jpeg_input_complete(c)) {
            jpeg_progress(reinterpret_cast<j_common_ptr>(c));
            int result = jpeg_consume_input(c);
            if (result == JPEG_SUSPENDED) break;
            if (result == JPEG_SCAN_COMPLETED) last = c->input_scan_number;
        }
        if (!last) return Status::IncompleteInput;
        jpeg_start_output(c, last);
    }
    while (c->output_scanline < c->output_height) {
        const int y = c->output_scanline;  // the row this call writes
        JSAMPROW row = cmyk ? cmyk_row : dst + static_cast<size_t>(y) * stride;
        if (!jpeg_read_scanlines(c, &row, 1)) return Status::IncompleteInput;
        // c->output_scanline has advanced past y: convert into y, not into
        // the next row.
        if (cmyk) cmyk_row_to_rgba(dst + static_cast<size_t>(y) * stride,
                                   cmyk_row, c->output_width);
        ++*rows;
    }
    if (c->progressive_mode) jpeg_finish_output(c);
    // Original reads all rows but does not require finish_decompress/EOI.
    return Status::Success;
}
uint32_t exif_number(const uint8_t* p, int size, bool le) {
    uint32_t value = 0;
    for (int i = 0; i < size; ++i) value = (value << 8) | p[le ? size - i - 1 : i];
    return value;
}
int jpeg_exif_origin(const uint8_t* p, size_t size) {
    if (size < 8) return 1;
    bool le = p[0] == 'I' && p[1] == 'I';
    if (!le && !(p[0] == 'M' && p[1] == 'M')) return 1;
    if (exif_number(p + 2, 2, le) != 42) return 1;
    size_t offset = exif_number(p + 4, 4, le);
    struct Ifd { size_t offset = 0, count = 0, index = 0; };
    auto bounded_ifd = [p, size, le](size_t at, Ifd* frame) {
        if (at > size || size - at < 2) return false;
        size_t count = exif_number(p + at, 2, le); at += 2;
        const size_t available = (size - at) / 12;
        *frame = {at, count < available ? count : available, 0};
        return true;
    };
    // Original SkExif visits sub-IFDs only from root entries, in entry order.
    // Two explicit frames preserve that order without recursion/cycle following;
    // incomplete directories expose only their surviving fully bounded entries.
    Ifd frames[2];
    if (!bounded_ifd(offset, &frames[0])) return 1;
    int depth = 0;
    while (depth >= 0) {
        auto& frame = frames[depth];
        if (frame.index == frame.count) { --depth; continue; }
        const auto* entry = p + frame.offset + 12 * frame.index++;
        if (exif_number(entry, 2, le) == 0x112 && exif_number(entry + 2, 2, le) == 3 &&
            exif_number(entry + 4, 4, le) == 1) {
            int origin = exif_number(entry + 8, 2, le);
            if (origin >= 1 && origin <= 8) return origin;
        }
        if (depth == 0 && exif_number(entry, 2, le) == 0x8769 &&
            exif_number(entry + 2, 2, le) == 4 && exif_number(entry + 4, 4, le) == 1 &&
            bounded_ifd(exif_number(entry + 8, 4, le), &frames[1])) {
            depth = 1;
        }
    }
    return 1;
}
constexpr char icc_signature[] = "ICC_PROFILE";
/* Lossless SOF detection over the stable bytes: the first SOF marker
 * decides (a SOF always precedes SOS, so the header prefix the decoder
 * and the streaming verdict hold is enough). SOF3 (0xC3, Huffman) and
 * SOF11 (0xCB, arithmetic) are lossless — libjpeg ignores scale_num/
 * scale_denom there; the differential SOFs (0xC5/0xC6/0xC7/0xCD..) never
 * reach a decoder at all (libjpeg refuses them at open). A length-bearing
 * segment is skipped by its two-byte length; stand-alone markers without
 * one (TEM, RST, SOI, EOI) advance by their two bytes. Malformed input
 * degrades to "not lossless": the engine's expected-geometry guard still
 * refuses any scaled request a misdetection could let through. */
bool jpeg_lossless_sof(const uint8_t* data, size_t size) {
    if (size < 4 || data[0] != 0xff || data[1] != 0xd8) return false;
    size_t pos = 2;
    while (pos + 2 <= size) {
        if (data[pos] != 0xff) return false;
        const uint8_t marker = data[pos + 1];
        if (marker == 0xff) { ++pos; continue; }  // fill bytes
        if (marker == 0x00 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd9)) {
            pos += 2;
            continue;  // no length: TEM, RST0-7 (and a stuffed 0xFF 0x00)
        }
        if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc)
            return marker == 0xc3 || marker == 0xcb;  // the first SOF decides
        if (pos + 4 > size) return false;
        const size_t length = (size_t(data[pos + 2]) << 8) | data[pos + 3];
        if (length < 2) return false;
        pos += 2 + length;
    }
    return false;
}
Metadata jpeg_metadata(const ReadOwner& o) {
    Metadata m{static_cast<int>(o.c.image_width), static_cast<int>(o.c.image_height), 1, 1, 1, 0, {}};
    jpeg_saved_marker_ptr parts[256]{};
    int total = 0, found = 0; bool malformed = false, exif_seen = false;
    for (auto* marker = o.c.marker_list; marker; marker = marker->next) {
        const auto* p = marker->data; size_t n = marker->data_length;
        if (marker->marker == JPEG_APP0 + 1 && n > 6 && !std::memcmp(p, "Exif\0", 5) && !exif_seen) {
            m.origin = jpeg_exif_origin(p + 6, n - 6); exif_seen = true;
        }
        if (marker->marker != JPEG_APP0 + 2 || n < 12 || std::memcmp(p, icc_signature, 12)) continue;
        // Original read_metadata skips empty/short records, rejects bad parts
        // before completion, and accepts the FIRST complete set irrevocably.
        // Keep scanning APP1 independently after ICC completion/failure.
        if (n <= 14 || malformed || (total && found == total)) continue;
        int index = p[12], count = p[13];
        if (!index || !count || index > count || (total && total != count) || parts[index]) {
            malformed = true; continue;
        }
        total = count; parts[index] = marker; ++found;
    }
    if (!malformed && total && found == total) {
        size_t size = 0;
        for (int i = 1; i <= total; ++i) size += parts[i]->data_length - 14;
        m.icc.reserve(size); // Allocation errors propagate; never silently drop valid ICC.
        for (int i = 1; i <= total; ++i)
            m.icc.insert(m.icc.end(), parts[i]->data + 14, parts[i]->data + parts[i]->data_length);
        if (!m.icc.empty()) m.color_kind = 2;
    }
    return m;
}
class JpegDecoder final : public Decoder {
    std::vector<uint8_t> bytes_; Metadata metadata_;
    // Cached for query_yuva: -2 = not computed.
    mutable int yuva_subsampling_ = -2;
    mutable int yuva_row_bytes_[3] = {0, 0, 0};
    // Cached for supports_scale. Lossless JPEG (SOF3/SOF11, see
    // jpeg_lossless_sof) has no DCT scaling — libjpeg ignores scale_num/
    // scale_denom there, so a scaled request would silently decode at
    // full size into a scaled staging.
    mutable bool lossless_ = false;
    mutable bool lossless_computed_ = false;
    bool is_lossless() const {
        if (!lossless_computed_) {
            lossless_ = jpeg_lossless_sof(bytes_.data(), bytes_.size());
            lossless_computed_ = true;
        }
        return lossless_;
    }
    // Computes the YUVA subsampling like SkJpegCodec::is_yuv_supported (k444/422/420/440/411/410).
    int compute_yuva() const {
        ReadOwner owner(bytes_.data(), bytes_.size());
        if (header_leaf(&owner) != Status::Success) return -1;
        auto* c = &owner.c;
        if (c->jpeg_color_space != JCS_YCbCr || c->num_components != 3) return -1;
        if (c->comp_info[1].h_samp_factor != 1 || c->comp_info[1].v_samp_factor != 1 ||
            c->comp_info[2].h_samp_factor != 1 || c->comp_info[2].v_samp_factor != 1) return -1;
        const int hY = c->comp_info[0].h_samp_factor, vY = c->comp_info[0].v_samp_factor;
        int sub;
        if (hY == 1 && vY == 1) sub = 0;       // k444
        else if (hY == 2 && vY == 1) sub = 1;  // k422
        else if (hY == 2 && vY == 2) sub = 2;  // k420
        else if (hY == 1 && vY == 2) sub = 3;  // k440
        else if (hY == 4 && vY == 1) sub = 4;  // k411
        else if (hY == 4 && vY == 2) sub = 5;  // k410
        else return -1;
        for (int i = 0; i < 3; ++i)
            yuva_row_bytes_[i] = static_cast<int>(c->comp_info[i].width_in_blocks) * 8; // DCTSIZE
        return sub;
    }
public:
    JpegDecoder(const uint8_t* data, size_t size, Metadata metadata)
        : bytes_(data, data + size), metadata_(std::move(metadata)) {}
    const Metadata& metadata() const override { return metadata_; }
    /* Native scale exists only for lossy JPEG: lossless (SOF3/SOF11) is
       refused with KDC_UNSUPPORTED at configure, mirroring animated WebP
       (identity delivery 1/1). */
    bool supports_scale() const override { return !is_lossless(); }
    int query_yuva(int* rowBytesY, int* rowBytesU, int* rowBytesV) const override {
        if (yuva_subsampling_ == -2) yuva_subsampling_ = compute_yuva();
        if (yuva_subsampling_ < 0) return -1;
        if (rowBytesY) *rowBytesY = yuva_row_bytes_[0];
        if (rowBytesU) *rowBytesU = yuva_row_bytes_[1];
        if (rowBytesV) *rowBytesV = yuva_row_bytes_[2];
        return yuva_subsampling_;
    }
    Status decode_yuva(uint8_t* dstY, size_t sizeY, size_t strideY,
                       uint8_t* dstU, size_t sizeU, size_t strideU,
                       uint8_t* dstV, size_t sizeV, size_t strideV) override {
        if (query_yuva(nullptr, nullptr, nullptr) < 0) return Status::InvalidInput;
        ReadOwner owner(bytes_.data(), bytes_.size());
        if (setjmp(owner.e.jump)) return failure(owner.e);
        auto* c = &owner.c;
        jpeg_create_decompress(c);
        c->src = &owner.source;
        if (jpeg_read_header(c, TRUE) != JPEG_HEADER_OK) return Status::IncompleteInput;
        if (c->jpeg_color_space != JCS_YCbCr) return Status::InvalidConversion;
        // Raw mode: no scaling, no color conversion.
        c->out_color_space = JCS_YCbCr;
        c->raw_data_out = TRUE;
        c->do_fancy_upsampling = FALSE;
        c->dct_method = JDCT_ISLOW;
        if (!jpeg_start_decompress(c)) return Status::InvalidInput;
        const int w = metadata_.width, h = metadata_.height;
        // chroma plane heights per the subsampling (vertical = v_samp_factor)
        const int vSampY = c->comp_info[0].v_samp_factor;
        const int hSampY = c->comp_info[0].h_samp_factor;
        const int chromaH = (h + vSampY - 1) / vSampY;
        const int chromaW = (w + hSampY - 1) / hSampY;
        // minimum required sizes: rows × stride, NOT (rows − 1) × stride +
        // line width — the IDCT writes the whole 8-wide block of
        // width_in_blocks on every produced row, the last valid one included
        // (plan-5 §12 obligation; mirrors kdc_decoder_read_planes).
        const size_t minY = (size_t)h * strideY;
        const size_t minU = (size_t)chromaH * strideU;
        const size_t minV = (size_t)chromaH * strideV;
        if (strideY < (size_t)w || sizeY < minY || strideU < (size_t)chromaW || sizeU < minU ||
            strideV < (size_t)chromaW || sizeV < minV) {
            jpeg_abort_decompress(c);
            return Status::InvalidParameters;
        }
        // jpeg_read_raw_data reads v_samp_factor rows of Y per call, with the U/V planes aligned.
        // 22/11: mirrors SkJpegCodec::onGetYUVAPlanes — rows beyond the image
        // (final partial MCU block) point at a scratch row, NEVER at the
        // last valid row (otherwise MCU padding would overwrite it: ±1-2 deltas
        // on the planes' last row, e.g. GM yuv420_odd_dim 5x5).
        const size_t extraRowSize = strideY > strideU
            ? (strideY > strideV ? strideY : strideV)
            : (strideU > strideV ? strideU : strideV);
        std::vector<uint8_t> extraRow(extraRowSize);
        JSAMPARRAY planes[3];
        JSAMPROW rowsY[16], rowsU[8], rowsV[8]; // v_sampY <= 2 * DCTSIZE/... bounded by 2*8
        while (c->output_scanline < c->output_height) {
            const int y0 = c->output_scanline;
            // libjpeg writes whole blocks (vSampY*8 Y rows, 8 chroma rows):
            // the surplus of the final partial block lands in the scratch row.
            for (int i = 0; i < vSampY * 8; ++i)
                rowsY[i] = (y0 + i < h) ? dstY + (size_t)(y0 + i) * strideY : extraRow.data();
            planes[0] = rowsY;
            const int c0 = y0 / vSampY;
            for (int i = 0; i < 8; ++i)
                rowsU[i] = (c0 + i < chromaH) ? dstU + (size_t)(c0 + i) * strideU : extraRow.data();
            planes[1] = rowsU;
            for (int i = 0; i < 8; ++i)
                rowsV[i] = (c0 + i < chromaH) ? dstV + (size_t)(c0 + i) * strideV : extraRow.data();
            planes[2] = rowsV;
            if (jpeg_read_raw_data(c, planes, vSampY * 8) == 0) {
                jpeg_abort_decompress(c);
                return Status::IncompleteInput;
            }
        }
        jpeg_finish_decompress(c);
        return Status::Success;
    }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override {
        return decode_scaled_rgba(dst, size, stride, 1, 1, metadata_.width, metadata_.height);
    }
    // One scale path for both: num=den=1 keeps the unscaled decode byte-for-
    // byte (1/1 is libjpeg's default scale). dst is out_width × out_height.
    Status decode_scaled_rgba(uint8_t* dst, size_t size, size_t stride,
                              int num, int den, int out_width, int out_height) override {
        const size_t row = static_cast<size_t>(out_width) * 4;
        if (!dst || stride < row || static_cast<size_t>(out_height - 1) > (SIZE_MAX - row) / stride ||
            size < static_cast<size_t>(out_height - 1) * stride + row) return Status::InvalidParameters;
        ReadOwner owner(bytes_.data(), bytes_.size());
        Status result = header_leaf(&owner);
        if (result != Status::Success) return result;
        // Four-component decode: the scratch row is allocated HERE — between
        // the two setjmp leaves — so a library longjmp inside pixels_leaf
        // crosses no destructor (the leaf discipline), and a bad_alloc here
        // propagates before any library state advances.
        const bool cmyk = owner.c.jpeg_color_space == JCS_CMYK ||
                          owner.c.jpeg_color_space == JCS_YCCK;
        std::vector<uint8_t> scratch(cmyk ? static_cast<size_t>(out_width) * 4u : 0);
        int rows = 0;
        result = pixels_leaf(&owner, dst, stride, &rows, num, den, out_width, out_height,
                             cmyk, scratch.data());
        if (result == Status::IncompleteInput) {
            for (int y = rows; y < out_height; ++y) {
                auto* p = dst + static_cast<size_t>(y) * stride;
                std::memset(p, 0, row);
            }
        }
        return result;
    }
};
struct JpegDestination {
    jpeg_destination_mgr base{};
    uint8_t* bytes = nullptr;
    size_t capacity = 0, size = 0;
};
void destination_init(j_compress_ptr c) {
    auto* d = reinterpret_cast<JpegDestination*>(c->dest);
    if (!d->bytes) {
        d->bytes = static_cast<uint8_t*>(::realloc(nullptr, 4096));
        if (!d->bytes) ERREXIT1(c, JERR_OUT_OF_MEMORY, 10);
        d->capacity = 4096;
    }
    d->base.next_output_byte = d->bytes; d->base.free_in_buffer = d->capacity;
}
boolean destination_grow(j_compress_ptr c) {
    auto* d = reinterpret_cast<JpegDestination*>(c->dest);
    if (d->capacity > SIZE_MAX / 2) ERREXIT1(c, JERR_OUT_OF_MEMORY, 10);
    auto* bytes = static_cast<uint8_t*>(::realloc(d->bytes, d->capacity * 2));
    if (!bytes) ERREXIT1(c, JERR_OUT_OF_MEMORY, 10);
    // Keep the current allocation reachable even if a later libjpeg call jumps.
    d->bytes = bytes;
    d->base.next_output_byte = bytes + d->capacity; d->base.free_in_buffer = d->capacity;
    d->capacity *= 2;
    return TRUE;
}
void destination_term(j_compress_ptr c) {
    auto* d = reinterpret_cast<JpegDestination*>(c->dest);
    d->size = d->capacity - d->base.free_in_buffer;
}
struct WriteOwner {
    jpeg_compress_struct c{}; JpegError e{}; JpegDestination destination{};
    WriteOwner() { c.err = jpeg_std_error(&e.base); e.base.error_exit = jpeg_failure; e.base.output_message = jpeg_quiet; }
    ~WriteOwner() { if (c.mem) jpeg_destroy_compress(&c); std::free(destination.bytes); }
};
Status encode_leaf(WriteOwner* o, const Metadata* m, const uint8_t* rgba, size_t stride, const EncodeOptions* options) {
    if (setjmp(o->e.jump)) return failure(o->e);
    auto* c = &o->c;
    jpeg_create_compress(c);
    o->destination.base.init_destination = destination_init;
    o->destination.base.empty_output_buffer = destination_grow;
    o->destination.base.term_destination = destination_term;
    c->dest = &o->destination.base;
    c->image_width = m->width; c->image_height = m->height;
    c->input_components = 4; c->in_color_space = JCS_EXT_RGBA;
    jpeg_set_defaults(c);
    c->comp_info[0].h_samp_factor = options->downsample == 444 ? 1 : 2;
    c->comp_info[0].v_samp_factor = options->downsample == 420 ? 2 : 1;
    c->optimize_coding = TRUE; jpeg_set_quality(c, options->quality, TRUE);
    jpeg_start_compress(c, TRUE);
    constexpr size_t payload = 65533 - 14;
    const size_t count = (m->icc.size() + payload - 1) / payload;
    uint8_t marker[65533];
    std::memcpy(marker, icc_signature, 12); marker[13] = static_cast<uint8_t>(count);
    for (size_t i = 0; i < count; ++i) {
        size_t length = m->icc.size() - i * payload; if (length > payload) length = payload;
        marker[12] = static_cast<uint8_t>(i + 1);
        std::memcpy(marker + 14, m->icc.data() + i * payload, length);
        jpeg_write_marker(c, JPEG_APP0 + 2, marker, static_cast<unsigned int>(length + 14));
    }
    while (c->next_scanline < c->image_height) {
        JSAMPROW row = const_cast<uint8_t*>(rgba + static_cast<size_t>(c->next_scanline) * stride);
        jpeg_write_scanlines(c, &row, 1);
    }
    jpeg_finish_compress(c); return Status::Success;
}
} // namespace
OpenResult open_jpeg(const uint8_t* data, size_t size) {
    ReadOwner owner(data, size);
    Status status = header_leaf(&owner);
    if (status != Status::Success) return {status, nullptr};
    if (!owner.c.image_width || !owner.c.image_height || owner.c.image_width > INT_MAX || owner.c.image_height > INT_MAX ||
        owner.c.data_precision != 8) return {Status::InvalidInput, nullptr};
    switch (owner.c.jpeg_color_space) {
        case JCS_RGB: case JCS_YCbCr: case JCS_GRAYSCALE: case JCS_CMYK: case JCS_YCCK: break;
        default: return {Status::InvalidInput, nullptr};
    }
    return {Status::Success, std::make_unique<JpegDecoder>(data, size, jpeg_metadata(owner))};
}
EncodeResult encode_jpeg(const Metadata& m, const uint8_t* rgba, size_t stride, const EncodeOptions& options) {
    if (options.quality < 0 || options.quality > 100 ||
        (options.downsample != 420 && options.downsample != 422 && options.downsample != 444) ||
        (options.alpha_option != 0 && options.alpha_option != 1)) return {Status::InvalidParameters, {}};
    if (m.icc.size() > 255 * (65533u - 14)) return {Status::InvalidParameters, {}};
    if (m.color_kind < 0 || m.color_kind > 2 || (m.color_kind == 2 && m.icc.empty()))
        return {Status::InvalidParameters, {}};
    Metadata tagged = m;
    if (m.color_kind == 1) {
        // Fixed ICC v4 matrix/TRC representation of the API's explicit sRGB.
        // Verified against the original consumer's sRGB serialization (Task6).
        // Untagged input is never assigned this profile; raw ICC is never rewritten.
        constexpr char srgb[] =
            "000001c800000000043000006d6e74725247422058595a2007e00001000100000000000061637370000000000000000000000000000000000000000000000000000000010000f6d6000100000000d32d0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000964657363000000f0000000247258595a00000114000000146758595a00000128000000146258595a0000013c00000014777470740000015000000014725452430000016400000028675452430000016400000028625452430000016400000028637072740000018c0000003c6d6c756300000000000000010000000c656e5553000000080000001c007300520047004258595a200000000000006fa2000038f50000039058595a2000000000000062990000b785000018da58595a2000000000000024a000000f840000b6cf58595a20000000000000f6d6000100000000d32d706172610000000000040000000266660000f2a700000d59000013d000000a5b00000000000000006d6c756300000000000000010000000c656e5553000000200000001c0047006f006f0067006c006500200049006e0063002e00200032003000310036";
        tagged.icc.resize((sizeof(srgb) - 1) / 2);
        auto digit = [](char ch) { return ch <= '9' ? ch - '0' : ch - 'a' + 10; };
        for (size_t i = 0; i < tagged.icc.size(); ++i)
            tagged.icc[i] = static_cast<uint8_t>(digit(srgb[2 * i]) * 16 + digit(srgb[2 * i + 1]));
    }
    WriteOwner owner;
    Status status = encode_leaf(&owner, &tagged, rgba, stride, &options);
    if (status != Status::Success) return {status, {}};
    return {status, std::vector<uint8_t>(owner.destination.bytes, owner.destination.bytes + owner.destination.size)};
}
} // namespace kodec
