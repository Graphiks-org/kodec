#ifndef KODEC_H
#define KODEC_H

/* Public C ABI of libkodec — the native core of kodec.
 *
 * Session model: push bitstream bytes with kdc_decoder_push (any
 * chunking, one byte or the whole file), then call kdc_decoder_eof once.
 * The headers open lazily, and per format (decision D6): JPEG reports
 * kdc_info once the headers through SOS are parsed and PNG at the first
 * IDAT header — both BEFORE end of stream, where kdc_decoder_info,
 * kdc_decoder_profile, kdc_decoder_configure, kdc_decoder_output_size
 * and kdc_decoder_read are served from the stream as it stands (rows
 * delivered as the streaming decode produces them). WebP (and GIF, a
 * later plan's format) keep the whole-input path and serve only at end
 * of stream. A definitive pre-EOF verdict (a corrupt header, an APNG
 * scan, an out-of-envelope or over-limit dimension) is sticky: every
 * function returns that same mapped status until the decoder is freed,
 * and it equals the end-of-stream verdict of the same bytes (a truncated
 * header, by contrast, is a suspension, not a verdict: the session keeps
 * asking for input). A transient allocation failure is not sticky: the
 * streaming adapters restart and the call may be retried
 * (KDC_OUT_OF_MEMORY); nothing can recover a session whose open FAILED
 * definitively.
 */

#include <stddef.h>
#include <stdint.h>

#ifdef _WIN32
#  define KODEC_API __declspec(dllexport)
#else
#  define KODEC_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct kdc_decoder kdc_decoder;

typedef enum kdc_status {
    KDC_NEED_INPUT = 0,      /* everything pushed so far was consumed: push more, or signal EOF */
    KDC_INFO_READY = 1,      /* headers parsed: kdc_info is available */
    KDC_ROWS = 2,            /* PRODUCED by the streaming read: at least one row was
                                written by the last read (more may follow on the
                                next read) — see kdc_decoder_read */
    KDC_FRAME_DONE = 3,      /* the codec declared the configured frame complete */
    KDC_TRUNCATED = 4,       /* stream ended before the codec declared the frame complete */
    KDC_CORRUPT = 5,         /* malformed data */
    KDC_UNSUPPORTED = 6,     /* valid container, unmanaged feature (spec §6.5: e.g. lossless-JPEG
                                scaling; animated-WebP scaling; the animated-WebP
                                premultiplied conversion) */
    KDC_INVALID_ARGUMENT = 7,
    KDC_LIMIT = 8,           /* the image exceeds an engine's open-time dimension guard
                                (libjpeg's JPEG_MAX_DIMENSION, WebP's WEBP_MAX_DIMENSION
                                canvas, the PNG w×4×h envelope). Still no C surface SETS
                                limits: the Kotlin layer (a later plan) sends them as
                                decode options; today only the engines' own guards
                                raise this status. */
    KDC_OUT_OF_MEMORY = 9,
    KDC_INTERNAL = 10,
    /* The encoder's per-format options vector is malformed for the format:
     * the count does not match the format's documented layout, or a value is
     * outside the documented range (kodec.h, the kdc_encoder_new comment). */
    KDC_INVALID_OPTIONS = 11
} kdc_status;

typedef enum kdc_format { KDC_FORMAT_NONE = 0, KDC_FORMAT_PNG = 1, KDC_FORMAT_JPEG = 2, KDC_FORMAT_WEBP = 3 } kdc_format;
typedef enum kdc_profile_kind { KDC_PROFILE_NONE = 0, KDC_PROFILE_SRGB = 1, KDC_PROFILE_ICC = 2 } kdc_profile_kind;
typedef enum kdc_disposal { KDC_DISPOSE_NONE = 0, KDC_DISPOSE_BACKGROUND = 1, KDC_DISPOSE_PREVIOUS = 2 } kdc_disposal;
typedef enum kdc_blend { KDC_BLEND_SOURCE = 0, KDC_BLEND_OVER = 1 } kdc_blend;
typedef enum kdc_chroma { KDC_CHROMA_444 = 0, KDC_CHROMA_422 = 1, KDC_CHROMA_420 = 2, KDC_CHROMA_440 = 3, KDC_CHROMA_411 = 4, KDC_CHROMA_410 = 5 } kdc_chroma;

typedef struct kdc_info {
    int32_t format;         /* kdc_format */
    int32_t width;          /* encoded size, before any scaling */
    int32_t height;
    int32_t has_alpha;
    int32_t orientation;    /* EXIF 1..8, 0 if absent */
    int32_t profile_kind;   /* kdc_profile_kind */
    int32_t profile_size;   /* bytes of the ICC profile, 0 if none */
    int32_t frame_count;    /* 1 if not animated */
    int32_t repetition;     /* extra loop iterations, -1 for infinite */
} kdc_info;

typedef struct kdc_frame {
    int32_t x, y;           /* frame rect on the canvas, encoded coordinates */
    int32_t width, height;
    int32_t duration_ms;
    int32_t disposal;       /* kdc_disposal */
    int32_t blend;          /* kdc_blend */
    int32_t required_frame; /* -1 if independent */
} kdc_frame;

typedef struct kdc_output {
    int32_t frame;
    int32_t max_width;      /* 0: no scaling; non-zero: downscale so the output fits —
                               native per engine, NEVER an upscale. Scale granularity:
                               JPEG — the fractions n/8 of libjpeg-turbo (scale_num
                               n 1..8, scale_denom 8; the largest fraction whose
                               output ceil(dim*n/8) fits wins; libjpeg-turbo clamps
                               every request below 1/8 up to 1/8, so nothing finer
                               exists; LOSSLESS JPEG (SOF3/SOF11) has no scale at
                               all and is refused with KDC_UNSUPPORTED — the caller
                               downsamples further); WebP — any target via
                               use_scaling (exact proportional fit, static images
                               only); PNG — no engine scale (KDC_UNSUPPORTED). When
                               even the finest native scale (JPEG 1/8) exceeds the
                               request, that finest scale is still DELIVERED —
                               never refused with KDC_INVALID_ARGUMENT. */
    int32_t max_height;     /* 0: unconstrained on the height */
    int32_t premultiplied;  /* 1: natively premultiplied alpha when the codec provides it */
    /* Region of interest in OUTPUT coordinates: the geometry
     * kdc_decoder_output_size reports after this configure (the native
     * scale applied first, then the rect cut out of the scaled output —
     * the result equals an engine crop, spec §6.2; without scaling the
     * output space is the encoded image). The read delivers exactly the
     * region rows a whole-image read would deliver (the engine's rows
     * first, the delivery's zero fill beyond), and *rows counts region
     * rows. All four fields 0: the whole output. Otherwise
     * crop_width/crop_height must be positive and the rect must lie within
     * the scaled output (KDC_INVALID_ARGUMENT at configure). */
    int32_t crop_x;
    int32_t crop_y;
    int32_t crop_width;
    int32_t crop_height;
    int32_t sample_size;    /* 0 or 1: no sampling (the exact current behavior);
                             * n >= 2: the sampled row-skip decode — the output
                             * is the phase grid phaseCoord(i, n, dim) over the
                             * rounded size round(dim/n) (the shared integer
                             * walk of DecodeOptions.targetSize: no scaling to
                             * the exact target, no float). output_size reports
                             * the rounded size — for an animated PNG the
                             * SAMPLED CANVAS for every frame (outputSize(frame)
                             * keeps its contract; the factor always derives
                             * from the canvas IHDR, never from a frame rect).
                             * Support: PNG — static images (non-interlaced
                             * and Adam7 interlaced alike; the interlaced
                             * decode stages outH full-width kept rows, the
                             * partial passes combine into them and the kept
                             * columns extract at the delivery) and animated
                             * PNG (the fdAT frames' rects map onto the
                             * canvas's global grid, the kept pixels landing
                             * at (dx, dy); the inter-frame composition stays
                             * the consumer's — the frames' rects in
                             * kdc_frame stay canvas coordinates). The
                             * sampled ANIMATION is the fcTL-before-IDAT
                             * layout (the default image is frame 0): the
                             * factor is transmitted at configure, which the
                             * session serves once the headers are READY —
                             * before end of stream. The fdAT-only layout
                             * (the default image belongs to no frame) cannot
                             * transmit: the frame-0 identity stays
                             * undetermined while the streaming session waits
                             * (the info and the configure hold
                             * KDC_NEED_INPUT), the identity open at end of
                             * stream arms with no factor, and the sampled
                             * intent then refuses with
                             * KDC_INVALID_ARGUMENT (a changed factor at end
                             * of stream cannot re-decode) — the truthful
                             * contract; serving that layout sampled is the
                             * kodec carried ticket. Refused
                             * KDC_UNSUPPORTED: JPEG (the native scale is the
                             * max_width/max_height N/8 route) and WebP (the
                             * format never samples, animated mux included);
                             * an animation over an interlaced base is
                             * outside the managed decode scope before any
                             * of this (its own sticky KDC_UNSUPPORTED).
                             * Mutually exclusive with
                             * max_width/max_height and with crop_*: any of
                             * them non-zero alongside n >= 2 is
                             * KDC_INVALID_ARGUMENT (a negative value too).
                             * Transmission happens at configure, BEFORE the
                             * deferred staging canvas arms (the first pre-EOF
                             * read or the end-of-stream open) — a sampled
                             * session never materializes the full w×4×h
                             * staging. A configure that CHANGES the factor
                             * after the decode armed restarts the decode over
                             * the retained input (PngStream::restart, the
                             * jpeg->decode_reset mirror) before end of stream;
                             * at end of stream the streaming regime's retained
                             * input is released (the open), so a changed
                             * factor cannot re-decode and is refused with
                             * KDC_INVALID_ARGUMENT (the same factor
                             * re-configures freely). The settle truth stays
                             * the SOURCE rows: the rows past the last kept
                             * one are skipped-but-verified — the decoder
                             * still inflates every source row and a stream
                             * truncated in that tail settles
                             * KDC_TRUNCATED, never a false completion. *rows
                             * counts DELIVERY rows (the kept rows whose
                             * source row the decoder completed), never the
                             * skipped source rows. */
} kdc_output;

typedef struct kdc_planes { /* 8-bit Y, U, V planes of a JPEG */
    int32_t chroma;         /* kdc_chroma */
    int32_t chroma_width;
    int32_t chroma_height;
    int32_t stride_y;
    int32_t stride_u;
    int32_t stride_v;
} kdc_planes;

KODEC_API kdc_decoder* kdc_decoder_new(void);
KODEC_API void kdc_decoder_free(kdc_decoder* decoder);

KODEC_API kdc_status kdc_decoder_push(kdc_decoder* decoder, const uint8_t* data, size_t size);
KODEC_API void kdc_decoder_eof(kdc_decoder* decoder);

KODEC_API kdc_status kdc_decoder_info(const kdc_decoder* decoder, kdc_info* out);
/* Copy the ICC profile (at most capacity bytes) into dst; *written receives
 * the full profile size. Query the size via kdc_info.profile_size — dst must
 * not be NULL, there is no size-query mode through this call. A capacity
 * smaller than the profile returns KDC_INVALID_ARGUMENT with *written still
 * set to the required size and nothing copied; without a profile it returns
 * KDC_INFO_READY with *written = 0. The profile is stream metadata: served
 * before end of stream once its bytes are complete in the stream (the JPEG
 * APP2 set at SOS, the PNG iCCP before the first IDAT [D6]); KDC_NEED_INPUT
 * before that. frame and planes stay end-of-stream-gated (frame layout and
 * JPEG raw planes need the full stream) — the one exception: an animated
 * PNG's frame 0 when the default image declares it (an fcTL before IDAT
 * [D6]) answers once the headers settle READY — the exception never
 * outruns the info verdict, and a definitive refusal sticks through the
 * frame read exactly as kodec.h pins it. */
KODEC_API kdc_status kdc_decoder_profile(const kdc_decoder* decoder, uint8_t* dst, size_t capacity, size_t* written);
KODEC_API kdc_status kdc_decoder_frame(const kdc_decoder* decoder, int32_t index, kdc_frame* out);
KODEC_API kdc_status kdc_decoder_planes(const kdc_decoder* decoder, kdc_planes* out);

KODEC_API kdc_status kdc_decoder_configure(kdc_decoder* decoder, const kdc_output* output);
/* Callable once the info is READY — before end of stream for the
 * streaming formats (JPEG/PNG), at end of stream for WebP. Served from
 * the stream's metadata there; a definitive header verdict is sticky. */
KODEC_API kdc_status kdc_decoder_output_size(const kdc_decoder* decoder, int32_t* width, int32_t* height);
/* Size a successful read delivers: the configured geometry (native scale,
 * then region), or the encoded size before any configure. Same readiness
 * as configure. */

/* Read the configured frame into dst as RGBA — a STREAMING read.
 *
 * Continuation: every call delivers AT MOST max_rows rows, resuming
 * where the previous call stopped (row 0 after a configure). dst holds
 * max_rows rows of stride bytes — only the rows written by THIS call are
 * touched, and *rows counts them (region rows when a region is
 * configured). The final delivered row only needs width*4 bytes, so size
 * must be at least (max_rows-1)*stride + width*4. WebP only: stride must
 * be a multiple of 4 (KDC_INVALID_ARGUMENT, nothing written).
 *
 * Before end of stream (JPEG/PNG once the info is READY and a configure
 * succeeded): the rows are served from the live streaming decode —
 * baseline JPEG scanlines and PNG canvas rows as they are produced,
 * progressive JPEG through buffered-image mode (rows of the last complete
 * scan when the input completes; a truncated progressive stream renders
 * its last complete scan at EOF, exactly the whole-frame read's
 * behavior). Statuses: KDC_ROWS when at least one row was written (more
 * may follow on the next read); KDC_NEED_INPUT when the input is exhausted
 * and the decode is suspended; KDC_FRAME_DONE once the frame is complete
 * and fully delivered — a frame may complete before end of stream (the
 * pixels decide, not the container). WebP keeps the whole-input path
 * (decision D6): KDC_NEED_INPUT before EOF.
 *
 * At end of stream the read drives the decode to its settled verdict:
 * the remaining rows drain under it, and the verdict latches once every
 * row is delivered — KDC_FRAME_DONE / KDC_TRUNCATED / KDC_CORRUPT /
 * KDC_UNSUPPORTED / KDC_INVALID_ARGUMENT / KDC_OUT_OF_MEMORY / KDC_LIMIT
 * (the engines' mapped failures; a read of a session whose open failed
 * returns that same sticky status). Terminal statuses are terminal PER
 * FRAME: they repeat with *rows = 0 on every later read, until the next
 * successful configure re-arms (KDC_FRAME_DONE included — it is not a
 * sticky failure, just the completed frame repeating).
 *
 * Delivery rules per status (the undelivered rows of the caller's buffer
 * are untouched unless stated): Success and IncompleteInput deliver the
 * whole frame (PNG partial rows and Adam7 pixels included, zeros beyond —
 * pinned by the reference corpus; WebP delivers its completed engine rows
 * and zero-fills the rest); PNG/JPEG ErrorInInput/InvalidInput deliver
 * the same whole frame; WebP bitstream errors deliver only their
 * completed rows. Conversion refusals (KDC_UNSUPPORTED — the unmanaged
 * JPEG colour spaces, animated WebP premultiplied, lossless-JPEG
 * scaling: spec §6.5) and argument rejections write NOTHING: *rows = 0
 * (forced on refusals; the argument rejections leave *rows untouched).
 * OutOfMemory delivery is engine-dependent — PNG/JPEG write nothing
 * (*rows = 0), WebP may deliver its completed engine rows: the caller
 * checks *rows.
 *
 * A read of a session whose info is not yet READY returns
 * KDC_NEED_INPUT; before a successful configure, KDC_INVALID_ARGUMENT. */
KODEC_API kdc_status kdc_decoder_read(kdc_decoder* decoder, uint8_t* dst, size_t size, size_t stride,
                                      int32_t max_rows, int32_t* rows);
/* Raw YUV planes of a JPEG, instead of RGBA rows. Sizes: those of
 * kdc_planes. The minimum per plane is rows × stride — libjpeg IDCTs the
 * whole 8-wide block of width_in_blocks on every produced row, the last
 * valid row included, so the block padding right of the last line lives
 * inside the stride; a smaller size is refused with KDC_INVALID_ARGUMENT
 * (nothing written). Full-frame: the configured scale and region do NOT
 * apply (the planes always cover the whole encoded image). Served at end
 * of stream (JPEG raw planes need the full entropy data). */
KODEC_API kdc_status kdc_decoder_read_planes(kdc_decoder* decoder, uint8_t* y, size_t size_y,
                                             uint8_t* u, size_t size_u, uint8_t* v, size_t size_v);

/* Encoder session
 *
 * The encoder mirrors the decoder session: the caller PUSHES whole RGBA rows
 * (kdc_encoder_write) and PULLS the encoded bytes as the codec produces them
 * (kdc_encoder_read); kdc_encoder_finish completes the stream. Bytes pulled
 * in successive reads concatenate, in order, to the exact encoded stream.
 *
 * The new status KDC_INVALID_OPTIONS (11) belongs to this section: it is the
 * only rejection specific to the per-format options vector.
 *
 * kdc_encoder_new(format, width, height, has_alpha, profile, profile_size,
 *                 options, option_count)
 * - format: a kdc_format value. PNG, JPEG and WebP are implemented; any other
 *   value is KDC_INVALID_ARGUMENT.
 * - width/height: positive pixel dimensions; non-positive is
 *   KDC_INVALID_ARGUMENT, dimensions (or their RGBA staging) beyond the
 *   session's guards are KDC_LIMIT.
 * - has_alpha: 1 encodes RGBA columns from the pushed rows, 0 encodes RGB and
 *   ignores the pushed rows' fourth byte; anything else is
 *   KDC_INVALID_ARGUMENT.
 * - profile/profile_size: the colour-profile intent (spec §6.6 #12).
 *     NULL profile with profile_size 0        -> untagged: no profile chunk.
 *     non-NULL profile with profile_size 0    -> sRGB: the format's native
 *                                                signalling (PNG: an sRGB
 *                                                chunk); no bytes are read.
 *     non-NULL profile, profile_size > 0      -> the ICC profile bytes, written
 *                                                as-is into a PNG iCCP chunk
 *                                                under kodec's own profile
 *                                                name (never a third-party
 *                                                name), compressed per the
 *                                                iCCP spec.
 *   A NULL profile with a positive size is KDC_INVALID_ARGUMENT.
 * - options/option_count: the per-format options vector, int32 entries. The
 *   layout is per format and the count must match it exactly; a wrong count
 *   or an out-of-range value is KDC_INVALID_OPTIONS (a NULL vector with a
 *   zero count is still KDC_INVALID_OPTIONS: the count must match).
 *     PNG (option_count == 2): [compression_level, filter]
 *       compression_level: 0..9, the zlib compression level (6 is the
 *                          library default).
 *       filter:            0 none, 1 sub, 2 up, 3 avg, 4 paeth, 5 all
 *                          (adaptive per-row selection), 6 the library's
 *                          default heuristic (byte-identical to 5 for 8-bit
 *                          RGB/A today — kept for wire stability).
 *     The JPEG and WebP layouts:
 *     JPEG (option_count == 4): [quality, chroma_subsampling, progressive,
 *                                 alpha_policy]
 *       quality:            0..100 (libjpeg's scale; 0 is the scale's floor —
 *                           libjpeg clamps it to its own worst-quality rung
 *                           internally).
 *       chroma_subsampling: a kdc_chroma value (0 444, 1 422, 2 420, 3 440,
 *                           4 411, 5 410) — the luma h/v sampling factors are
 *                           1x1/2x1/2x2/1x2/4x1/4x2 respectively, chroma 1x1.
 *       progressive:        0 baseline, 1 progressive (libjpeg's default
 *                           progressive scan script).
 *       alpha_policy:       0 composite the pushed rows' alpha over black
 *                           (each channel is scaled by alpha/255 with the
 *                           §6.6 #2 rounding (c*a+127)/255 before the encode),
 *                           1 refuse an alpha-bearing request (the session
 *                           latches KDC_UNSUPPORTED; a has_alpha = 0 request
 *                           encodes normally). The PUBLIC layer validates the
 *                           option against its own enum; the engine flattens
 *                           or refuses per this value.
 *     WebP (option_count == 2): [lossless, quality]
 *       lossless:           0 lossy, 1 lossless (exact pixels, alpha kept).
 *       quality:            0..100 (the WebP quality factor; in lossless mode
 *                           it has no effect on the pixels — libwebp keeps it
 *                           as an effort knob — and is retained for the
 *                           lossy path). The encode method is kodec's: 3 for
 *                           lossy, 0 for lossless.
 *     JPEG and WebP profiles: JPEG embeds an ICC profile as APP2 markers
 *     ("ICC_PROFILE\0" chunking, kodec writes the bytes as-is); an sRGB
 *     intent is the plain JFIF stream (no profile blob). WebP embeds an ICC
 *     profile as the container's ICCP chunk (bytes as-is); WebP has no sRGB
 *     chunk, so an sRGB intent encodes like untagged. Untagged writes no
 *     profile for either format. WebP keeps the pushed alpha as-is (straight
 *     alpha — no premultiplication) when has_alpha is 1; with has_alpha 0 the
 *     pushed rows' fourth byte is ignored and no alpha plane is encoded.
 *     Pull timing per format: PNG and WebP bytes are pullable per the
 *     paragraphs above — PNG streams as rows are pushed, WebP's whole-frame
 *     encode completes at finish (nothing is pullable before it). JPEG's
 *     compressed bytes are also committed at finish (the destination flush);
 *     reads before finish answer KDC_NEED_INPUT. JPEG dimensions are bounded
 *     by libjpeg's 65500 guard (KDC_LIMIT), WebP's by WEBP_MAX_DIMENSION.
 *
 * kdc_encoder_write(encoder, rgba, size, stride, rows): pushes [rows] whole
 * rows of RGBA pixels. Row r starts at rgba + r*stride and needs width*4
 * bytes; size must be at least (rows-1)*stride + width*4 and stride at least
 * width*4 — anything less is KDC_INVALID_ARGUMENT, nothing is read. The rows
 * must stay within the declared height: a write reaching past height is
 * KDC_INVALID_ARGUMENT (nothing is read), and rows after finish is
 * KDC_INVALID_ARGUMENT. Returns KDC_INFO_READY when the rows are accepted
 * (the encoded bytes they produced are pullable through kdc_encoder_read).
 *
 * kdc_encoder_read(encoder, dst, capacity, written): pulls at most [capacity]
 * encoded bytes into [dst]; *written receives their number. A zero capacity,
 * a NULL dst or a NULL written is KDC_INVALID_ARGUMENT. KDC_INFO_READY when
 * at least one byte was pulled (more may follow); KDC_NEED_INPUT when nothing
 * is buffered and the stream is not finished (push more rows); KDC_FRAME_DONE
 * once the stream is finished and fully drained — that status repeats on
 * later reads. Successive pulls concatenate to the exact encoded stream. The
 * pull buffer holds the whole stream until the session dies (append-only; it
 * is not compacted by reads).
 *
 * kdc_encoder_finish(encoder): completes the stream (the PNG IEND and the
 * final IDAT flush). The stream is complete only at the declared height: a
 * finish short of height is KDC_INVALID_ARGUMENT (nothing is written). A
 * finished session answers KDC_FRAME_DONE (the remaining buffered bytes stay
 * pullable through kdc_encoder_read); writing rows of a finished session is
 * KDC_INVALID_ARGUMENT. Finishing a session that never received rows is
 * KDC_INVALID_ARGUMENT. The sRGB intent, when requested, is perceptual.
 *
 * kdc_encoder_free(encoder): releases everything; NULL is allowed and
 * ignored; every session must be freed exactly once.
 *
 * kdc_encoder_new returns NULL only when the session itself could not be
 * built (an allocation failure) — never for a contract refusal: a rejected
 * request produces a session whose first write/finish answers the mapped
 * status (and repeats). */
typedef struct kdc_encoder kdc_encoder;

KODEC_API kdc_encoder* kdc_encoder_new(int32_t format, int32_t width, int32_t height, int32_t has_alpha,
                                       const uint8_t* profile, size_t profile_size,
                                       const int32_t* options, int32_t option_count);
KODEC_API kdc_status   kdc_encoder_write(kdc_encoder*, const uint8_t* rgba, size_t size, size_t stride, int32_t rows);
KODEC_API kdc_status   kdc_encoder_read(kdc_encoder*, uint8_t* dst, size_t capacity, size_t* written);
KODEC_API kdc_status   kdc_encoder_finish(kdc_encoder*);
KODEC_API void         kdc_encoder_free(kdc_encoder*);

#ifdef __cplusplus
}
#endif

#endif /* KODEC_H */
