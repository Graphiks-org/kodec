#ifndef KODEC_H
#define KODEC_H

/* Public C ABI of libkodec — the native core of kodec.
 *
 * Session model: push the whole bitstream with kdc_decoder_push, then call
 * kdc_decoder_eof. Every function that needs the headers performs the open
 * lazily at first call. A FAILED open is sticky: kdc_decoder_info, profile,
 * frame, planes, configure, output_size, read and read_planes return that
 * same mapped
 * status on every call until the decoder is freed; nothing can recover a
 * session whose open failed.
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
    KDC_ROWS = 2,            /* at least one row was written by the last read */
    KDC_FRAME_DONE = 3,      /* the codec declared the configured frame complete */
    KDC_TRUNCATED = 4,       /* stream ended before the codec declared the frame complete */
    KDC_CORRUPT = 5,         /* malformed data */
    KDC_UNSUPPORTED = 6,     /* valid container, unmanaged feature (spec §6.5: e.g. CMYK JPEG) */
    KDC_INVALID_ARGUMENT = 7,
    KDC_LIMIT = 8,           /* the image exceeds the configured limits (reserved: the
                                limits come from the Kotlin layer as decode options —
                                no C surface sets them yet, so nothing raises this
                                status; the engines keep their open-time guards) */
    KDC_OUT_OF_MEMORY = 9,
    KDC_INTERNAL = 10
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
                               exists); WebP — any target via use_scaling (exact
                               proportional fit); PNG — no engine scale
                               (KDC_UNSUPPORTED). When even the finest native scale
                               (JPEG 1/8) exceeds the request, that finest scale is
                               still DELIVERED — never refused with
                               KDC_INVALID_ARGUMENT: the caller downsamples further. */
    int32_t max_height;     /* 0: unconstrained on the height */
    int32_t premultiplied;  /* 1: natively premultiplied alpha when the codec provides it */
    /* Region of interest in ENCODED coordinates, before any scaling: the
     * read delivers exactly the region rows a whole-image read would
     * deliver (the engine's rows first, the delivery's zero fill beyond),
     * and *rows counts region rows — the engine's decoded progress mapped
     * onto the region. All four fields 0: the whole image. Otherwise
     * crop_width/crop_height must be positive and the rect must lie within
     * the encoded image (KDC_INVALID_ARGUMENT at configure); a configured
     * region maps proportionally onto a scaled output. The pixels equal an
     * engine-applied crop (spec §6.2). */
    int32_t crop_x;
    int32_t crop_y;
    int32_t crop_width;
    int32_t crop_height;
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
 * KDC_INFO_READY with *written = 0. */
KODEC_API kdc_status kdc_decoder_profile(const kdc_decoder* decoder, uint8_t* dst, size_t capacity, size_t* written);
KODEC_API kdc_status kdc_decoder_frame(const kdc_decoder* decoder, int32_t index, kdc_frame* out);
KODEC_API kdc_status kdc_decoder_planes(const kdc_decoder* decoder, kdc_planes* out);

KODEC_API kdc_status kdc_decoder_configure(kdc_decoder* decoder, const kdc_output* output);
/* Size a successful read delivers: the configured geometry (native scale,
 * then region), or the encoded size before any configure. */
KODEC_API kdc_status kdc_decoder_output_size(const kdc_decoder* decoder, int32_t* width, int32_t* height);

/* Read the configured frame into dst as RGBA, in ONE pass.
 *
 * Arguments: width/height are the geometry kdc_decoder_output_size reports —
 * the configured region when one is configured, the whole (possibly natively
 * scaled) engine output otherwise. dst holds height rows of stride bytes;
 * the final row only needs width*4 bytes, so size must be at least
 * (height-1)*stride + width*4. max_rows must cover ALL remaining delivered
 * rows (max_rows >= height): a smaller value is rejected with
 * KDC_INVALID_ARGUMENT and nothing is written — there is no continuation.
 * WebP only: stride must be a multiple of 4 (KDC_INVALID_ARGUMENT, nothing
 * written).
 *
 * On success: KDC_FRAME_DONE, *rows = height, the whole buffer is written.
 *
 * On failure: the status reports the problem, and delivery follows it.
 * KDC_UNSUPPORTED (unsupported conversion or capability) and the engine
 * failures InvalidParameters/InternalError write NOTHING: *rows = 0 and
 * the caller's buffer is untouched. OutOfMemory delivery is
 * engine-dependent, like the other partial statuses: PNG/JPEG write
 * nothing (*rows = 0), WebP may deliver its completed engine rows — the
 * caller checks *rows. Whole-buffer delivery
 * (all height rows written: partial rows and, for PNG, Adam7 pixels
 * included, the remainder zero-filled) covers Success and IncompleteInput,
 * plus the PNG/JPEG ErrorInInput/InvalidInput partial-decode semantics
 * pinned by the reference corpus. WebP ErrorInInput/InvalidInput and
 * OutOfMemory keep the engine-specific behavior: decoded rows are
 * delivered (*rows reports the engine count), undecoded rows zero-filled
 * or left untouched per the pinned engine paths.
 *
 * A read after a completed one is not a continuation: it repeats the
 * terminal status of the last read with *rows = 0, until the next
 * successful kdc_decoder_configure re-arms decoding. */
KODEC_API kdc_status kdc_decoder_read(kdc_decoder* decoder, uint8_t* dst, size_t size, size_t stride,
                                      int32_t max_rows, int32_t* rows);
/* Raw YUV planes of a JPEG, instead of RGBA rows. Sizes: those of kdc_planes. */
KODEC_API kdc_status kdc_decoder_read_planes(kdc_decoder* decoder, uint8_t* y, size_t size_y,
                                             uint8_t* u, size_t size_u, uint8_t* v, size_t size_v);

#ifdef __cplusplus
}
#endif

#endif /* KODEC_H */
