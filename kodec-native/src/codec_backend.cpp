#include "codec_backend.h"

#include <cstring>
#include <limits>
#include <new>

namespace kodec {
namespace {
bool valid_rgba(const Metadata& metadata, const uint8_t* rgba, size_t size, size_t stride) {
    if (!rgba || metadata.width <= 0 || metadata.height <= 0 ||
        size > static_cast<size_t>(std::numeric_limits<std::ptrdiff_t>::max())) {
        return false;
    }
    const size_t width = static_cast<size_t>(metadata.width);
    const size_t height = static_cast<size_t>(metadata.height);
    const size_t maximum = std::numeric_limits<size_t>::max();
    if (width > maximum / 4) return false;
    const size_t row = width * 4;
    if (stride < row || (height - 1) > (maximum - row) / stride) return false;
    // No final-row padding is required or accessed.
    return (height - 1) * stride + row <= size;
}
}  // namespace

OpenResult open(const uint8_t* data, size_t size) {
    try {
        if (size == 0) return {Status::IncompleteInput, nullptr};
        if (!data || size > static_cast<size_t>(std::numeric_limits<std::ptrdiff_t>::max())) {
            return {Status::InvalidInput, nullptr};
        }
        constexpr uint8_t png[] = {137, 80, 78, 71, 13, 10, 26, 10};
        if (size < sizeof(png) && std::memcmp(data, png, size) == 0)
            return {Status::IncompleteInput, nullptr};
        const bool is_png = size >= sizeof(png) && std::memcmp(data, png, sizeof(png)) == 0;
        const bool is_jpeg = size >= 3 && data[0] == 0xff && data[1] == 0xd8 && data[2] == 0xff;
        const bool is_webp = size >= 14 && std::memcmp(data, "RIFF", 4) == 0 &&
                             std::memcmp(data + 8, "WEBPVP", 6) == 0;
        if (is_png) return open_png(data, size);
        if (is_jpeg) return open_jpeg(data, size);
        if (is_webp) return open_webp(data, size);
        // Original SkCodec's sniff window is 32 bytes: insufficient unrecognized
        // bytes are incomplete, a full unrecognized window is unimplemented.
        return {is_jpeg || is_webp || size >= 32 ? Status::Unimplemented : Status::IncompleteInput, nullptr};
    } catch (const std::bad_alloc&) {
        return {Status::OutOfMemory, nullptr};
    } catch (...) {
        return {Status::InternalError, nullptr};
    }
}

EncodeResult encode(int format, const Metadata& metadata, const uint8_t* rgba,
                    size_t size, size_t stride, const EncodeOptions& options) {
    try {
        if (!valid_rgba(metadata, rgba, size, stride)) return {Status::InvalidParameters, {}};
        if (format == 0) return encode_png(metadata, rgba, stride, options);
        if (format == 1) return encode_jpeg(metadata, rgba, stride, options);
        if (format == 2) return encode_webp(metadata, rgba, stride, options);
        return {Status::Unimplemented, {}};
    } catch (const std::bad_alloc&) {
        return {Status::OutOfMemory, {}};
    } catch (...) {
        return {Status::InternalError, {}};
    }
}
}  // namespace kodec
