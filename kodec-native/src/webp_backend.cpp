#include "codec_backend.h"
#include "srgb_profile.h"

#include <algorithm>
#include <climits>
#include <cmath>
#include <cstring>
#include <utility>
#include "webp/decode.h"
#include "webp/demux.h"
#include "webp/encode.h"
#include "webp/mux.h"

namespace kodec {
namespace {
using Demux = std::unique_ptr<WebPDemuxer, decltype(&WebPDemuxDelete)>;
struct Frame {
    WebPIterator value{};
    ~Frame() { WebPDemuxReleaseIterator(&value); }
};
struct Chunk {
    WebPChunkIterator value{};
    ~Chunk() { WebPDemuxReleaseChunkIterator(&value); }
};
uint32_t number(const uint8_t* p, int n, bool le) {
    uint32_t value = 0;
    for (int i = 0; i < n; ++i) value = (value << 8) | p[le ? n - i - 1 : i];
    return value;
}
int origin(const uint8_t* p, size_t size) {
    // SkParseEncodedOrigin consumes TIFF directly, not an Exif\0\0 prefix.
    if (size < 8) return 1;
    const bool le = p[0] == 'I' && p[1] == 'I';
    if (!le && !(p[0] == 'M' && p[1] == 'M')) return 1;
    if (number(p + 2, 2, le) != 42) return 1;
    struct Ifd { size_t offset = 0, count = 0, index = 0; } frames[2];
    auto bounded = [p, size, le](size_t at, Ifd* f) {
        if (at > size || size - at < 2) return false;
        size_t count = number(p + at, 2, le); at += 2;
        *f = {at, std::min(count, (size - at) / 12), 0};
        return true;
    };
    if (!bounded(number(p + 4, 4, le), &frames[0])) return 1;
    int depth = 0;
    while (depth >= 0) {
        auto& f = frames[depth];
        if (f.index == f.count) { --depth; continue; }
        const auto* e = p + f.offset + 12 * f.index++;
        if (number(e, 2, le) == 0x112 && number(e + 2, 2, le) == 3 && number(e + 4, 4, le) == 1) {
            int o = number(e + 8, 2, le);
            if (o >= 1 && o <= 8) return o;
        }
        if (depth == 0 && number(e, 2, le) == 0x8769 && number(e + 2, 2, le) == 4 &&
            number(e + 4, 4, le) == 1 && bounded(number(e + 8, 4, le), &frames[1])) depth = 1;
    }
    return 1;
}
class WebpDecoder final : public Decoder {
    // Demux/iterator pointers refer to this stable copy, never caller memory.
    std::vector<uint8_t> bytes_;
    Demux demux_{nullptr, WebPDemuxDelete};
    Metadata metadata_;
    int rows_ = 0;
    bool animated_ = false;
    int frame_count_ = 1;
    int repetition_ = 0;
    std::vector<FrameMeta> frames_;
    // Compositing state for animation decode.
    std::vector<uint8_t> canvas_;      // RGBA canvas, row = width*4
    std::vector<uint8_t> saved_canvas_; // for kRestorePrevious
    size_t canvas_stride_ = 0;
public:
    WebpDecoder(const uint8_t* data, size_t size) : bytes_(data, data + size) {}
    Status initialize() {
        WebPData data{bytes_.data(), bytes_.size()};
        WebPDemuxState state;
        demux_.reset(WebPDemuxPartial(&data, &state));
        if (state == WEBP_DEMUX_PARSE_ERROR) return Status::InvalidInput;
        if (state == WEBP_DEMUX_PARSING_HEADER) return Status::IncompleteInput;
        if (!demux_) return Status::OutOfMemory;
        const auto flags = WebPDemuxGetI(demux_.get(), WEBP_FF_FORMAT_FLAGS);
        animated_ = (flags & ANIMATION_FLAG) != 0;
        const auto w = WebPDemuxGetI(demux_.get(), WEBP_FF_CANVAS_WIDTH);
        const auto h = WebPDemuxGetI(demux_.get(), WEBP_FF_CANVAS_HEIGHT);
        if (!w || !h || uint64_t(w) * h > INT_MAX / 4) return Status::InvalidInput;
        frame_count_ = animated_ ? WebPDemuxGetI(demux_.get(), WEBP_FF_FRAME_COUNT) : 1;
        if (frame_count_ < 1) return Status::InvalidInput;
        if (animated_) {
            // NETSCAPE loop count via chunk "ANIM"/loop: WebPDemux exposes loop count.
            repetition_ = WebPDemuxGetI(demux_.get(), WEBP_FF_LOOP_COUNT);
            if (repetition_ == 0) repetition_ = -1; // 0 = infinite on the Skia side (kRepetitionCountInfinite)
            else repetition_ -= 1;
        }
        Frame frame;
        if (!WebPDemuxGetFrame(demux_.get(), 1, &frame.value)) return Status::IncompleteInput;
        WebPBitstreamFeatures features{};
        const auto s = WebPGetFeatures(frame.value.fragment.bytes, frame.value.fragment.size, &features);
        if (s == VP8_STATUS_SUSPENDED || s == VP8_STATUS_NOT_ENOUGH_DATA) return Status::IncompleteInput;
        if (s != VP8_STATUS_OK || features.format < 0 || features.format > 2) return Status::InvalidInput;
        metadata_ = {static_cast<int>(w), static_cast<int>(h), 2, 1,
                     !frame.value.has_alpha || (animated_ && frameHasAlpha()), 0, {}};
        Chunk icc;
        if (WebPDemuxGetChunk(demux_.get(), "ICCP", 1, &icc.value) && icc.value.chunk.size) {
            const auto& c = icc.value.chunk;
            metadata_.icc.assign(c.bytes, c.bytes + c.size);
            metadata_.color_kind = 2;
        }
        Chunk exif;
        if (WebPDemuxGetChunk(demux_.get(), "EXIF", 1, &exif.value))
            metadata_.origin = origin(exif.value.chunk.bytes, exif.value.chunk.size);
        if (animated_) {
            // Parse the frame metas (rect, duration, blend, disposal, requiredFrame).
            int prevRequired = -1;
            for (int i = 1; i <= frame_count_; ++i) {
                Frame f;
                if (!WebPDemuxGetFrame(demux_.get(), i, &f.value)) break;
                FrameMeta fm{};
                fm.x = f.value.x_offset; fm.y = f.value.y_offset;
                fm.w = f.value.width; fm.h = f.value.height;
                fm.duration_ms = f.value.duration;
                fm.fully_received = true;
                // blend: 0 = srcOver (BLEND), 1 = src (NO_BLEND)
                fm.blend = f.value.blend_method == WEBP_MUX_BLEND ? 0 : 1;
                // disposal: 0 = keep, 1 = bg, 2 = prev (WebPDispose)
                switch (f.value.dispose_method) {
                    case WEBP_MUX_DISPOSE_BACKGROUND: fm.disposal = 2; break;
                    case WEBP_MUX_DISPOSE_NONE: fm.disposal = 1; break;
                    default: fm.disposal = 1; break;
                }
                // requiredFrame: an independent frame covers the whole canvas with no alpha
                // or blend=SRC; otherwise the previous frame (except restore-previous).
                const bool coversAll = fm.x == 0 && fm.y == 0 && fm.w == w && fm.h == h;
                const bool reportsAlpha = frameHasAlpha();
                if (i == 1 || ((!reportsAlpha || fm.blend == 1) && coversAll)) {
                    fm.required_frame = -1;
                } else {
                    fm.required_frame = prevRequired < 0 ? i - 2 : prevRequired;
                }
                frames_.push_back(fm);
                prevRequired = fm.required_frame;
            }
            if ((int)frames_.size() != frame_count_) frame_count_ = (int)frames_.size();
        }
        return Status::Success;
    }
    bool frameHasAlpha() {
        // conservative: alpha if any frame has has_alpha
        for (int i = 1; i <= frame_count_; ++i) {
            Frame f;
            if (WebPDemuxGetFrame(demux_.get(), i, &f.value) && f.value.has_alpha) return true;
        }
        return false;
    }
    const Metadata& metadata() const override { return metadata_; }
    int decoded_rows() const override { return rows_; }
    int frame_count() const override { return frame_count_; }
    int repetition_count() const override { return repetition_; }
    bool frame_info(int index, FrameMeta* out) const override {
        if (!animated_ || index < 0 || index >= (int)frames_.size() || !out) return false;
        *out = frames_[index];
        return true;
    }
    Status decode_frame_rgba(uint8_t* dst, size_t size, size_t stride, int index) override {
        if (!animated_) return index == 0 ? decode_rgba(dst, size, stride) : Status::InvalidParameters;
        if (index < 0 || index >= frame_count_) return Status::InvalidParameters;
        const auto& m = metadata_;
        const size_t row = static_cast<size_t>(m.width) * 4;
        if (!dst || stride < row || stride > INT_MAX ||
            size < static_cast<size_t>(m.height - 1) * stride + row) return Status::InvalidParameters;
        if (stride % 4) return Status::InvalidInput;
        // Temporary canvas with tight stride
        canvas_stride_ = row;
        canvas_.assign(row * m.height, 0);
        saved_canvas_.clear();
        for (int i = 0; i <= index; ++i) {
            const FrameMeta& fm = frames_[i];
            if (fm.disposal == 3 && i > 0) saved_canvas_ = canvas_; // restore previous
            // decode frame i into a temporary buffer
            std::vector<uint8_t> fbuf(static_cast<size_t>(fm.w) * fm.h * 4, 0);
            Frame f;
            if (!WebPDemuxGetFrame(demux_.get(), i + 1, &f.value)) return Status::InvalidInput;
            WebPDecoderConfig config{};
            if (!WebPInitDecoderConfig(&config)) return Status::InternalError;
            struct BufferOwner { WebPDecBuffer* b; ~BufferOwner() { WebPFreeDecBuffer(b); } } buffer{&config.output};
            config.output.colorspace = MODE_RGBA;
            config.output.is_external_memory = 1;
            config.output.u.RGBA = {fbuf.data(), fm.w * 4, fbuf.size()};
            std::unique_ptr<WebPIDecoder, decltype(&WebPIDelete)> decoder(
                WebPIDecode(nullptr, 0, &config), WebPIDelete);
            if (!decoder) return Status::OutOfMemory;
            const auto s = WebPIUpdate(decoder.get(), f.value.fragment.bytes, f.value.fragment.size);
            if (s != VP8_STATUS_OK) return Status::InvalidInput;
            // composite onto the canvas
            for (int yy = 0; yy < fm.h; ++yy) {
                const int cy = fm.y + yy;
                if (cy >= m.height) break;
                for (int xx = 0; xx < fm.w; ++xx) {
                    const int cx = fm.x + xx;
                    if (cx >= m.width) break;
                    const size_t src = (static_cast<size_t>(yy) * fm.w + xx) * 4;
                    const size_t d = static_cast<size_t>(cy) * row + static_cast<size_t>(cx) * 4;
                    const uint8_t sa = fbuf[src + 3];
                    if (fm.blend == 1 || sa == 255) {
                        canvas_[d] = fbuf[src]; canvas_[d+1] = fbuf[src+1];
                        canvas_[d+2] = fbuf[src+2]; canvas_[d+3] = sa;
                    } else if (sa > 0) {
                        // src-over
                        const uint32_t da = canvas_[d+3];
                        const uint32_t outa = sa + (da * (255 - sa) + 127) / 255;
                        if (outa == 0) { canvas_[d]=canvas_[d+1]=canvas_[d+2]=canvas_[d+3]=0; }
                        else {
                            for (int c = 0; c < 3; ++c) {
                                const uint32_t sc = fbuf[src+c], dc = canvas_[d+c];
                                canvas_[d+c] = static_cast<uint8_t>((sc * sa + dc * da * (255 - sa) / 255 + outa/2) / outa);
                            }
                            canvas_[d+3] = static_cast<uint8_t>(outa);
                        }
                    }
                }
            }
            // disposal after the frame (except the last requested one)
            if (i < index) {
                if (fm.disposal == 2) {
                    // restore background: clear rect
                    for (int yy = 0; yy < fm.h; ++yy) {
                        const int cy = fm.y + yy; if (cy >= m.height) break;
                        for (int xx = 0; xx < fm.w; ++xx) {
                            const int cx = fm.x + xx; if (cx >= m.width) break;
                            const size_t d = static_cast<size_t>(cy) * row + static_cast<size_t>(cx) * 4;
                            canvas_[d]=canvas_[d+1]=canvas_[d+2]=canvas_[d+3]=0;
                        }
                    }
                } else if (fm.disposal == 3 && !saved_canvas_.empty()) {
                    canvas_ = saved_canvas_;
                }
            }
        }
        // copy the canvas into dst with the requested stride
        for (int y = 0; y < m.height; ++y)
            std::memcpy(dst + static_cast<size_t>(y) * stride, canvas_.data() + static_cast<size_t>(y) * row, row);
        return Status::Success;
    }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override {
        if (animated_) return decode_frame_rgba(dst, size, stride, 0);
        return decode(dst, size, stride, MODE_RGBA);
    }
    Status decode_premul(uint8_t* dst, size_t size, size_t stride) override {
        if (animated_) return Status::Unimplemented;
        return decode(dst, size, stride, metadata_.opaque ? MODE_RGBA : MODE_rgbA);
    }
private:
    Status decode(uint8_t* dst, size_t size, size_t stride, WEBP_CSP_MODE mode) {
        rows_ = 0;
        const size_t row = static_cast<size_t>(metadata_.width) * 4;
        if (!dst || stride < row || stride > INT_MAX ||
            static_cast<size_t>(metadata_.height - 1) > (SIZE_MAX - row) / stride ||
            size < static_cast<size_t>(metadata_.height - 1) * stride + row) return Status::InvalidParameters;
        // Original installs a SkBitmap before libwebp; it refuses unaligned
        // 8888 rowBytes, leaving the output untouched (not a truncated decode).
        if (stride % 4) return Status::InvalidInput;
        Frame frame;
        if (!WebPDemuxGetFrame(demux_.get(), 1, &frame.value)) return Status::InvalidInput;
        // Lossless libwebp can export complete rows then fail before updating
        // last_y. Retain a bounded snapshot so those writes are not discarded
        // by the facade error path. Padding never participates in detection.
        std::vector<uint8_t> before(row * static_cast<size_t>(metadata_.height));
        for (int y = 0; y < metadata_.height; ++y)
            std::memcpy(before.data() + static_cast<size_t>(y) * row, dst + static_cast<size_t>(y) * stride, row);
        WebPDecoderConfig config{};
        if (!WebPInitDecoderConfig(&config)) return Status::InternalError;
        struct BufferOwner { WebPDecBuffer* b; ~BufferOwner() { WebPFreeDecBuffer(b); } } buffer{&config.output};
        config.output.colorspace = mode;
        config.output.is_external_memory = 1;
        config.output.u.RGBA = {dst, static_cast<int>(stride), size};
        std::unique_ptr<WebPIDecoder, decltype(&WebPIDelete)> decoder(WebPIDecode(nullptr, 0, &config), WebPIDelete);
        if (!decoder) return Status::OutOfMemory;
        const auto s = WebPIUpdate(decoder.get(), frame.value.fragment.bytes, frame.value.fragment.size);
        WebPIDecGetRGB(decoder.get(), &rows_, nullptr, nullptr, nullptr);
        if (rows_ < 0 || rows_ > metadata_.height) rows_ = 0;
        if (s == VP8_STATUS_OK) return Status::Success;
        if (s == VP8_STATUS_OUT_OF_MEMORY) return Status::OutOfMemory;
        if (s != VP8_STATUS_SUSPENDED) {
            for (int y = 0; y < metadata_.height; ++y)
                if (std::memcmp(before.data() + static_cast<size_t>(y) * row, dst + static_cast<size_t>(y) * stride, row)) rows_ = y + 1;
            return Status::InvalidInput;
        }
        int rows = 0;
        if (!WebPIDecGetRGB(decoder.get(), &rows, nullptr, nullptr, nullptr) || rows <= 0) return Status::InvalidInput;
        for (int y = rows; y < metadata_.height; ++y) std::memset(dst + static_cast<size_t>(y) * stride, 0, row);
        return Status::IncompleteInput;
    }
};
struct Picture {
    WebPPicture value{};
    ~Picture() { WebPPictureFree(&value); }
};
struct Writer {
    std::vector<uint8_t> bytes;
    bool oom = false;
};
int write(const uint8_t* data, size_t size, const WebPPicture* picture) {
    auto* w = static_cast<Writer*>(picture->custom_ptr);
    // Exceptions cannot cross libwebp callback frames.
    try { w->bytes.insert(w->bytes.end(), data, data + size); return 1; }
    catch (...) { w->oom = true; return 0; }
}
} // namespace
OpenResult open_webp(const uint8_t* data, size_t size) {
    auto decoder = std::make_unique<WebpDecoder>(data, size);
    const auto s = decoder->initialize();
    if (s != Status::Success) return {s, nullptr};
    return {s, std::move(decoder)};
}
EncodeResult encode_webp(const Metadata& m, const uint8_t* rgba, size_t stride, const EncodeOptions& o) {
    if (!std::isfinite(o.webp_quality) || o.webp_quality < 0 || o.webp_quality > 100 ||
        (o.lossless != 0 && o.lossless != 1) || stride > INT_MAX ||
        m.width > WEBP_MAX_DIMENSION || m.height > WEBP_MAX_DIMENSION ||
        m.color_kind < 0 || m.color_kind > 2 || (m.color_kind == 2 && m.icc.empty()))
        return {Status::InvalidParameters, {}};
    WebPConfig config{};
    if (!WebPConfigPreset(&config, WEBP_PRESET_DEFAULT, o.webp_quality)) return {Status::InvalidParameters, {}};
    config.lossless = o.lossless;
    config.method = o.lossless ? 0 : 3; // Verified original build has no default-method override.
    Picture picture;
    if (!WebPPictureInit(&picture.value)) return {Status::InternalError, {}};
    auto* p = &picture.value;
    p->width = m.width; p->height = m.height; p->use_argb = o.lossless;
    if (!WebPPictureImportRGBA(p, rgba, static_cast<int>(stride))) return {Status::OutOfMemory, {}};
    Writer writer;
    p->writer = write; p->custom_ptr = &writer;
    if (!WebPEncode(&config, p)) return {writer.oom || p->error_code == VP8_ENC_ERROR_OUT_OF_MEMORY ||
        p->error_code == VP8_ENC_ERROR_BITSTREAM_OUT_OF_MEMORY ? Status::OutOfMemory : Status::InvalidInput, {}};
    if (m.icc.empty() && m.color_kind == 0) return {Status::Success, std::move(writer.bytes)};
    const auto profile = m.color_kind == 1 ? serialized_srgb() : m.icc;
    std::unique_ptr<WebPMux, decltype(&WebPMuxDelete)> mux(WebPMuxNew(), WebPMuxDelete);
    if (!mux) return {Status::OutOfMemory, {}};
    WebPData encoded{writer.bytes.data(), writer.bytes.size()}, icc{profile.data(), profile.size()};
    auto s = WebPMuxSetImage(mux.get(), &encoded, 0);
    if (s == WEBP_MUX_OK) s = WebPMuxSetChunk(mux.get(), "ICCP", &icc, 0);
    WebPData assembled{};
    struct DataOwner { WebPData* d; ~DataOwner() { WebPDataClear(d); } } owner{&assembled};
    if (s == WEBP_MUX_OK) s = WebPMuxAssemble(mux.get(), &assembled);
    if (s != WEBP_MUX_OK) return {s == WEBP_MUX_MEMORY_ERROR ? Status::OutOfMemory : Status::InvalidInput, {}};
    return {Status::Success, std::vector<uint8_t>(assembled.bytes, assembled.bytes + assembled.size)};
}
} // namespace kodec
