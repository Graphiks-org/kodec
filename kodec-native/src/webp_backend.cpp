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
    // Resumable incremental decode: libwebp's decoder is fed the fragment
    // through WebPIUpdate (which remaps, never copies, the input — the
    // pointer stays inside the stable bytes_) and writes its rows into
    // engine-owned staging. A mid-frame suspension retains the decoder,
    // the staging and (for an animation) the half-composited canvas: the
    // next call for the same target continues the same fragment; a frame
    // switch destroys the retained state and starts the new fragment
    // fresh. Staging is engine-owned so a resumed decoder can never point
    // into a caller buffer that a later call hands over again.
    std::vector<uint8_t> stage_;        // static target: width*4 x height
    std::vector<uint8_t> fbuf_;         // animation: the fragment being decoded
    WebPDecoderConfig stage_config_{};  // the DecBuffer owner while retained
    std::unique_ptr<WebPIDecoder, decltype(&WebPIDelete)> idec_{nullptr, WebPIDelete};
    size_t pushed_ = 0;                 // fragment size already handed to idec_
    VP8StatusCode last_status_ = VP8_STATUS_SUSPENDED; // retained decoder's status
    bool premul_stage_ = false;         // static: colorspace of the retained decoder
    int stage_den_ = 1;                 // static: native scale of the retained decoder
    int stage_out_w_ = 0, stage_out_h_ = 0; // static: its staging geometry (0: none)
    int frame_stage_ = -1;              // -1: static retained; >= 0: frame index mid-decode
    int anim_target_ = -1;              // animation: composition index served by the retained state
    int anim_next_ = 0;                 // animation: first frame index not yet composited
public:
    WebpDecoder(const uint8_t* data, size_t size) : bytes_(data, data + size) {}
    ~WebpDecoder() { drop_incremental(); }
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
        /* libwebp's own open-time dimension guard: beyond WEBP_MAX_DIMENSION
           the bitstream cannot be decoded (the per-frame features would fail
           the same way) — a limit, mapped to KDC_LIMIT, not a data error. */
        if (w > WEBP_MAX_DIMENSION || h > WEBP_MAX_DIMENSION) return Status::LimitExceeded;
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
    // Native scale: static images only (the facade refuses a scaled
    // configure on an animated canvas; both scaled entries below refuse too,
    // so a defensive engine call can never composite an animation's
    // FULL-SIZE canvas into a caller's scaled staging — that delegation was
    // a geometry mismatch waiting to overflow). Unimplemented maps to
    // KDC_UNSUPPORTED on both paths.
    bool supports_scale() const override { return !animated_; }
    Status decode_scaled_rgba(uint8_t* dst, size_t size, size_t stride,
                              int num, int den, int out_width, int out_height) override {
        if (animated_) return Status::Unimplemented;
        return decode(dst, size, stride, MODE_RGBA, den, out_width, out_height);
    }
    Status decode_scaled_premul(uint8_t* dst, size_t size, size_t stride,
                                int num, int den, int out_width, int out_height) override {
        if (animated_) return Status::Unimplemented;
        return decode(dst, size, stride, metadata_.opaque ? MODE_RGBA : MODE_rgbA,
                      den, out_width, out_height);
    }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override {
        if (animated_) return decode_frame_rgba(dst, size, stride, 0);
        return decode(dst, size, stride, MODE_RGBA, 1, metadata_.width, metadata_.height);
    }
    Status decode_premul(uint8_t* dst, size_t size, size_t stride) override {
        if (animated_) return Status::Unimplemented;
        return decode(dst, size, stride, metadata_.opaque ? MODE_RGBA : MODE_rgbA,
                      1, metadata_.width, metadata_.height);
    }
private:
    /* num is unused for WebP (no fraction exists); den 1 = no scaling, where
     * out_width/out_height are the encoded size — byte-for-byte the decode
     * this file shipped before scaling existed. Any other den (the facade's
     * exact-target marker) asks use_scaling for the exact resolved output. */
    Status decode(uint8_t* dst, size_t size, size_t stride, WEBP_CSP_MODE mode,
                  int den, int out_width, int out_height) {
        rows_ = 0;
        const size_t row = static_cast<size_t>(out_width) * 4;
        if (!dst || stride < row || stride > INT_MAX ||
            static_cast<size_t>(out_height - 1) > (SIZE_MAX - row) / stride ||
            size < static_cast<size_t>(out_height - 1) * stride + row) return Status::InvalidParameters;
        // Original installs a SkBitmap before libwebp; it refuses unaligned
        // 8888 rowBytes, leaving the output untouched (not a truncated decode).
        if (stride % 4) return Status::InvalidInput;
        Frame frame;
        if (!WebPDemuxGetFrame(demux_.get(), 1, &frame.value)) return Status::InvalidInput;
        const bool premul = mode != MODE_RGBA;
        // A geometry change (colorspace or scale) invalidates the retained
        // decoder: its staging is bound to one output size.
        if (frame_stage_ != -1 || premul != premul_stage_ || den != stage_den_ ||
            out_width != stage_out_w_ || out_height != stage_out_h_) drop_incremental();
        VP8StatusCode s;
        if (!idec_) {
            // Fresh decode. The zeroed staging buffer is the before-snapshot:
            // libwebp's writes stand out against it, whatever last_y ends
            // up reporting.
            stage_.assign(row * static_cast<size_t>(out_height), 0);
            const Status t = start_incremental(stage_.data(), static_cast<int>(row), stage_.size(), mode,
                                               den, out_width, out_height);
            if (t != Status::Success) return t;
            premul_stage_ = premul;
            stage_den_ = den;
            stage_out_w_ = out_width;
            stage_out_h_ = out_height;
            s = feed(frame.value.fragment, false);
        } else {
            // Resume: continue the SAME fragment where it suspended.
            s = feed(frame.value.fragment, true);
        }
        WebPIDecGetRGB(idec_.get(), &rows_, nullptr, nullptr, nullptr);
        if (rows_ < 0 || rows_ > out_height) rows_ = 0;
        if (s == VP8_STATUS_OK) {
            export_stage(dst, stride, out_height, row);
            drop_incremental();
            return Status::Success;
        }
        if (s == VP8_STATUS_OUT_OF_MEMORY) {
            export_stage(dst, stride, rows_, row);
            drop_incremental();
            return Status::OutOfMemory;
        }
        if (s != VP8_STATUS_SUSPENDED) {
            // Lossless libwebp can export complete rows then fail before
            // updating last_y. The staging buffer (zeroed at decode start)
            // retains those writes: rows differing from it count as
            // delivered. Padding never participates in detection.
            int written = 0;
            for (int y = 0; y < out_height; ++y)
                if (row_written(y, row)) written = y + 1;
            if (written) rows_ = written;
            export_stage(dst, stride, rows_, row);
            drop_incremental();
            return Status::InvalidInput;
        }
        int rows = 0;
        if (!WebPIDecGetRGB(idec_.get(), &rows, nullptr, nullptr, nullptr) || rows <= 0) {
            export_stage(dst, stride, rows_, row);
            drop_incremental();
            return Status::InvalidInput;
        }
        // Complete rows only: rows beyond stay at the caller's fill, which
        // the facade zero-initializes (the memset this replaces). The
        // decoder is retained — resumable mid-frame.
        export_stage(dst, stride, rows, row);
        return Status::IncompleteInput;
    }
    /* Frees the retained incremental decoder: WebPIDelete first, then the
     * DecBuffer — the destruction order of the scoped owners it replaces
     * (external memory is never freed by WebPFreeDecBuffer). */
    void drop_incremental() {
        idec_.reset();
        WebPFreeDecBuffer(&stage_config_.output);
        stage_config_ = WebPDecoderConfig{};
        pushed_ = 0;
        frame_stage_ = -1;
        premul_stage_ = false;
        stage_den_ = 1;
        stage_out_w_ = 0;
        stage_out_h_ = 0;
        anim_target_ = -1;
        anim_next_ = 0;
        // Swap-with-empty: the swap is what releases the staging — nothing
        // is held between reads. The DecBuffer reset above frees nothing
        // (the staging is external memory, never freed by WebPFreeDecBuffer).
        std::vector<uint8_t>().swap(stage_);
        std::vector<uint8_t>().swap(fbuf_);
    }
    /* Starts a decoder over engine-owned staging (external memory). den
     * other than 1 asks libwebp's native scale for the exact facade-resolved
     * output (use_scaling, scaled_width/height = out_width/out_height); the
     * staging is sized for that output. */
    Status start_incremental(uint8_t* memory, int stride, size_t size, WEBP_CSP_MODE mode,
                             int den, int out_width, int out_height) {
        stage_config_ = WebPDecoderConfig{};
        if (!WebPInitDecoderConfig(&stage_config_)) return Status::InternalError;
        stage_config_.output.colorspace = mode;
        stage_config_.output.is_external_memory = 1;
        stage_config_.output.u.RGBA = {memory, stride, size};
        if (den != 1) {
            stage_config_.options.use_scaling = 1;
            stage_config_.options.scaled_width = out_width;
            stage_config_.options.scaled_height = out_height;
        }
        idec_.reset(WebPIDecode(nullptr, 0, &stage_config_));
        if (!idec_) return Status::OutOfMemory;
        pushed_ = 0;
        last_status_ = VP8_STATUS_SUSPENDED;
        return Status::Success;
    }
    /* Feeds the fragment to the retained decoder. WebPIUpdate takes the
     * accumulated total; the fragment is complete at open, so an unchanged
     * size means no new bytes — the retained suspension stands without a
     * redundant parse pass (and without re-appending anything). */
    VP8StatusCode feed(const WebPData& fragment, bool resumed) {
        // bytes_/demux_/frames_ are built once in initialize() and are NOT
        // stream-ready: a pre-EOF push feeding a growing stream is future work.
        if (!resumed || fragment.size != pushed_) {
            const auto s = WebPIUpdate(idec_.get(), fragment.bytes, fragment.size);
            pushed_ = fragment.size;
            last_status_ = s;
            return s;
        }
        // Carried status: the decoder is retained if and only if its last
        // reported status was a suspension, and only WebPIUpdate can move
        // that status — so the shortcut reports the recorded status
        // instead of asserting one. (libwebp exposes no status query.)
        return last_status_;
    }
    /* Copies the staging rows into the caller's buffer. Only whole pixel
     * rows cross: the stride padding is never written. row is the staging
     * geometry's tight stride (scaled output when a scale is configured). */
    void export_stage(uint8_t* dst, size_t stride, int count, size_t row) const {
        for (int y = 0; y < count && y < stage_out_h_; ++y)
            std::memcpy(dst + static_cast<size_t>(y) * stride,
                        stage_.data() + static_cast<size_t>(y) * row, row);
    }
    /* Whether libwebp wrote the staging row: any non-zero byte. */
    bool row_written(int y, size_t row) const {
        const uint8_t* p = stage_.data() + static_cast<size_t>(y) * row;
        return std::any_of(p, p + row, [](uint8_t b) { return b != 0; });
    }
public:
    Status decode_frame_rgba(uint8_t* dst, size_t size, size_t stride, int index) override {
        if (!animated_) return index == 0 ? decode_rgba(dst, size, stride) : Status::InvalidParameters;
        if (index < 0 || index >= frame_count_) return Status::InvalidParameters;
        const auto& m = metadata_;
        const size_t row = static_cast<size_t>(m.width) * 4;
        if (!dst || stride < row || stride > INT_MAX ||
            size < static_cast<size_t>(m.height - 1) * stride + row) return Status::InvalidParameters;
        if (stride % 4) return Status::InvalidInput;
        // A frame switch (a configure to another index) destroys the
        // retained decoder and restarts that fragment fresh on a cleared
        // canvas; the same index resumes the mid-frame suspension.
        const bool resumed = idec_ && frame_stage_ >= 0 && anim_target_ == index &&
                             anim_next_ == frame_stage_;
        if (!resumed) {
            drop_incremental();
            // Temporary canvas with tight stride
            canvas_stride_ = row;
            canvas_.assign(row * m.height, 0);
            saved_canvas_.clear();
            anim_target_ = index;
            anim_next_ = 0;
        }
        for (int i = anim_next_; i <= index; ++i) {
            const FrameMeta& fm = frames_[i];
            if (fm.disposal == 3 && i > 0) saved_canvas_ = canvas_; // restore previous
            // decode frame i into the staging fragment
            Frame f;
            if (!WebPDemuxGetFrame(demux_.get(), i + 1, &f.value)) return Status::InvalidInput;
            VP8StatusCode s;
            if (!idec_) {
                fbuf_.assign(static_cast<size_t>(fm.w) * fm.h * 4, 0);
                // Fragments decode at their encoded size: an animated image
                // never gets a native scale (the facade refuses the configure).
                const Status t = start_incremental(fbuf_.data(), fm.w * 4, fbuf_.size(), MODE_RGBA,
                                                   1, fm.w, fm.h);
                if (t != Status::Success) return t;
                frame_stage_ = i;
                s = feed(f.value.fragment, false);
            } else {
                s = feed(f.value.fragment, true);
            }
            if (s != VP8_STATUS_OK) {
                // Suspended: the decoder, its fragment staging, the canvas
                // and the disposal state stay retained — resumable mid-frame.
                // Any other failure is terminal for the fragment.
                if (s != VP8_STATUS_SUSPENDED) drop_incremental();
                return Status::InvalidInput;
            }
            // composite onto the canvas
            for (int yy = 0; yy < fm.h; ++yy) {
                const int cy = fm.y + yy;
                if (cy >= m.height) break;
                for (int xx = 0; xx < fm.w; ++xx) {
                    const int cx = fm.x + xx;
                    if (cx >= m.width) break;
                    const size_t src = (static_cast<size_t>(yy) * fm.w + xx) * 4;
                    const size_t d = static_cast<size_t>(cy) * row + static_cast<size_t>(cx) * 4;
                    const uint8_t sa = fbuf_[src + 3];
                    if (fm.blend == 1 || sa == 255) {
                        canvas_[d] = fbuf_[src]; canvas_[d+1] = fbuf_[src+1];
                        canvas_[d+2] = fbuf_[src+2]; canvas_[d+3] = sa;
                    } else if (sa > 0) {
                        // src-over
                        const uint32_t da = canvas_[d+3];
                        const uint32_t outa = sa + (da * (255 - sa) + 127) / 255;
                        if (outa == 0) { canvas_[d]=canvas_[d+1]=canvas_[d+2]=canvas_[d+3]=0; }
                        else {
                            for (int c = 0; c < 3; ++c) {
                                const uint32_t sc = fbuf_[src+c], dc = canvas_[d+c];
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
            // Pinned AFTER the drop: the drop zeroes anim_next_ — reordered, the next read recomposites from frame 0.
            drop_incremental();
            anim_next_ = i + 1;
        }
        // copy the canvas into dst with the requested stride
        for (int y = 0; y < m.height; ++y)
            std::memcpy(dst + static_cast<size_t>(y) * stride, canvas_.data() + static_cast<size_t>(y) * row, row);
        return Status::Success;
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
