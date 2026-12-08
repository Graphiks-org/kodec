#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

namespace kodec {

/* CMYK→RGBA, the original oracle's convention (the corpus goldens pin it
 * byte-for-byte): libjpeg's CMYK output is interpreted as INVERTED CMYK
 * unconditionally — the APP14 Adobe marker changes nothing at this layer
 * (the oracle's encoded color is inverted CMYK for every four-component
 * file, Adobe or not), so the conversion is marker-blind:
 *   R = round(C·K/255), G = round(M·K/255), B = round(Y·K/255), A = 255
 * with the oracle's exact rounding form. The Adobe twin fixtures
 * (jpeg.cmyk.adobe0 / jpeg.cmyk.raw — identical component bytes, one with
 * the marker and one without) capture identical RGBA: a marker-conditioned
 * inversion here would break the pin. Shared by the engine's pixel leaf
 * and the streaming adapter's row path. */
inline uint8_t muldiv255round(uint32_t a, uint32_t b) {
    uint32_t prod = a * b + 128u;
    prod = (prod + (prod >> 8)) >> 8;
    return static_cast<uint8_t>(prod);
}

inline void cmyk_row_to_rgba(uint8_t* dst, const uint8_t* src, int width) {
    for (int x = 0; x < width; ++x) {
        dst[0] = muldiv255round(src[0], src[3]);
        dst[1] = muldiv255round(src[1], src[3]);
        dst[2] = muldiv255round(src[2], src[3]);
        dst[3] = 0xFF;
        src += 4;
        dst += 4;
    }
}

enum class Status : int {
    Success = 0, IncompleteInput = 1, ErrorInInput = 2,
    InvalidConversion = 3, InvalidScale = 4, InvalidParameters = 5,
    InvalidInput = 6, CouldNotRewind = 7, InternalError = 8,
    Unimplemented = 9, OutOfMemory = 10,
    // The image exceeds an engine's open-time dimension guard (libjpeg's
    // JPEG_MAX_DIMENSION, WebP's WEBP_MAX_DIMENSION canvas, the PNG
    // envelope): mapped to KDC_LIMIT on the C surface — never a data error.
    LimitExceeded = 11,
    // The encoder's per-format options vector does not match its documented
    // layout (count or range): mapped to KDC_INVALID_OPTIONS on the C surface.
    InvalidOptions = 12
};

struct Metadata {
    // format: PNG=0/JPEG=1/WEBP=2; origin: EXIF 1..8;
    // color_kind: untagged=0/sRGB=1/ICC=2. decode_rgba: opaque or unpremul.
    int width, height, format, origin, opaque, color_kind;
    std::vector<uint8_t> icc;
};

struct FrameMeta {
    // requiredFrame: -1 = kNoFrame; duration in ms; disposal 1=keep 2=bg 3=prev;
    // blend 0=srcOver 1=src; frame rect x,y,w,h on the canvas.
    int required_frame, duration_ms, disposal, blend, x, y, w, h;
    bool fully_received;
};

class Decoder {
public:
    virtual ~Decoder() = default;
    virtual const Metadata& metadata() const = 0;
    virtual Status decode_rgba(uint8_t* dst, size_t size, size_t stride) = 0;
    // Completed rows retained on a WebP bitstream error; internal only.
    virtual int decoded_rows() const { return 0; }
    virtual Status decode_premul(uint8_t*, size_t, size_t) { return Status::Unimplemented; }
    // Animation: 1 frame for a static image.
    virtual int frame_count() const { return 1; }
    virtual int repetition_count() const { return 0; }
    virtual bool frame_info(int index, FrameMeta* out) const { return false; }
    // Decodes frame [index] by full composition onto the canvas (dst = the whole canvas).
    virtual Status decode_frame_rgba(uint8_t* dst, size_t size, size_t stride, int index) {
        return index == 0 ? decode_rgba(dst, size, stride) : Status::InvalidParameters;
    }
    // Native downscale (JPEG scale_num/scale_denom between read_header and
    // start_decompress, WebP use_scaling), static images only. The facade
    // resolves the request to num/den and to the exact output size — JPEG:
    // the fraction n/8 (num n 1..8, den 8; libjpeg's own ceil(dim*n/8)
    // output formula; the engine verifies output_width/height against the
    // facade's numbers before writing a row, since libjpeg-turbo clamps
    // every request below 1/8 up to 1/8); WebP: num 1, den 0 as the
    // exact-target marker (any den other than 1 — WebP has no fraction),
    // out_width/out_height are the target. dst is sized for the resolved
    // output (row = out_width*4). Engines without a native scale keep these
    // defaults: the facade refuses a scaled configure with KDC_UNSUPPORTED,
    // never reaching the engine.
    virtual Status decode_scaled_rgba(uint8_t* dst, size_t size, size_t stride,
                                      int num, int den, int out_width, int out_height) {
        return Status::Unimplemented;
    }
    virtual Status decode_scaled_premul(uint8_t* dst, size_t size, size_t stride,
                                        int num, int den, int out_width, int out_height) {
        return Status::Unimplemented;
    }
    // Whether a scaled configure may succeed (static images of engines with
    // a native scale; false: animated WebP composites at fragment size, PNG
    // has no engine scale).
    virtual bool supports_scale() const { return false; }
    // YUVA (JPEG): subsampling 0=444 1=422 2=420 3=440 4=411 5=410 ; -1 = unsupported.
    // rowBytesY/U/V = comp_info[i].width_in_blocks * 8 (DCTSIZE).
    virtual int query_yuva(int* rowBytesY, int* rowBytesU, int* rowBytesV) const { return -1; }
    // Decodes the 3 Y/U/V (A8) planes into dstY/dstU/dstV with the given strides.
    virtual Status decode_yuva(uint8_t* dstY, size_t sizeY, size_t strideY,
                               uint8_t* dstU, size_t sizeU, size_t strideU,
                               uint8_t* dstV, size_t sizeV, size_t strideV) { return Status::Unimplemented; }
};

struct OpenResult { Status status; std::unique_ptr<Decoder> decoder; };
struct EncodeOptions {
    int quality, downsample, alpha_option, png_filters, zlib_level, lossless;
    float webp_quality;
};
struct EncodeResult { Status status; std::vector<uint8_t> bytes; };

OpenResult open(const uint8_t* data, size_t size);
EncodeResult encode(int format, const Metadata&, const uint8_t* rgba,
                    size_t size, size_t stride, const EncodeOptions&);
OpenResult open_png(const uint8_t*, size_t);
EncodeResult encode_png(const Metadata&, const uint8_t*, size_t, const EncodeOptions&);
OpenResult open_jpeg(const uint8_t*, size_t);
EncodeResult encode_jpeg(const Metadata&, const uint8_t*, size_t, const EncodeOptions&);
OpenResult open_webp(const uint8_t*, size_t);
EncodeResult encode_webp(const Metadata&, const uint8_t*, size_t, const EncodeOptions&);
}  // namespace kodec
