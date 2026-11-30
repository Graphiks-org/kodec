#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

namespace kodec {
enum class Status : int {
    Success = 0, IncompleteInput = 1, ErrorInInput = 2,
    InvalidConversion = 3, InvalidScale = 4, InvalidParameters = 5,
    InvalidInput = 6, CouldNotRewind = 7, InternalError = 8,
    Unimplemented = 9, OutOfMemory = 10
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
