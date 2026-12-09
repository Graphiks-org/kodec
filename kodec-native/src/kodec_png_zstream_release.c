/* The encoder's deflate-stream release hooks, compiled into the codec_png
 * target (the vendored libpng build): png_struct's zstream, its mem_ptr and
 * the PNG_FLAG_ZSTREAM_INITIALIZED flag are readable only where pngpriv.h is
 * includable, and pngpriv.h refuses application translation units outright
 * ("must not be included by applications"). A kodec-owned file inside the
 * libpng target is the one honest place for the access.
 *
 * Why this exists: a png_error unwinding from INSIDE deflateInit2_ (the
 * armed-leaf allocator answers an allocation denial with png_error, never
 * NULL — the vendored zlib zmemzeros window/prev without a NULL check) leaves
 * the half-built deflate_state reachable from png_ptr->zstream while
 * PNG_FLAG_ZSTREAM_INITIALIZED is still unset, so png_write_destroy's own
 * deflateEnd is skipped and the state would leak through the destroy.
 *
 * deflateEnd alone is NOT a safe release here: the vendored zlib assigns each
 * buffer pointer immediately after allocating it and never clears the ones a
 * mid-init abort has not reached yet, so deflateEnd's TRY_FREE would free
 * GARBAGE (measured: SEGV inside ASan's shadow bookkeeping on the fill
 * pattern). The release is therefore exact by construction:
 *
 *  - kodec_png_zstream_harden (called at create, before any claim) installs
 *    the encoder-provided wrapper zalloc/zfree on the zstream; every block
 *    the init sequence receives is recorded session-side (the wrappers are
 *    encoder code — they keep the site-denial semantics identical).
 *  - kodec_png_zstream_release (called at every free_encoder_libs, before
 *    png_destroy_write_struct) dispatches: no state — nothing to free; a
 *    fully initialized stream (flag set) — deflateEnd, exact and idempotent
 *    (its frees unrecord through the wrapper); a MID-INIT state — the
 *    encoder-side kodec_png_wrap_release frees exactly the recorded blocks
 *    and NULLs the state, so png_write_destroy's gated deflateEnd then
 *    refuses the NULL state and frees nothing twice. */
#include "pngpriv.h"

extern void* kodec_png_wrap_alloc(voidpf opaque, uInt items, uInt size);
extern void kodec_png_wrap_free(voidpf opaque, voidpf block);
extern void kodec_png_wrap_release(void* session, z_streamp zstream);

void kodec_png_zstream_harden(png_structp png_ptr) {
   if (png_ptr != NULL) {
      png_ptr->zstream.zalloc = kodec_png_wrap_alloc;
      png_ptr->zstream.zfree = kodec_png_wrap_free;
   }
}

void kodec_png_zstream_release(png_structp png_ptr) {
   if (png_ptr == NULL || png_ptr->zstream.state == NULL)
      return; /* never initialized: nothing to release */
   if ((png_ptr->flags & PNG_FLAG_ZSTREAM_INITIALIZED) != 0)
      deflateEnd(&png_ptr->zstream); /* exact; idempotent afterwards */
   else
      kodec_png_wrap_release(png_ptr->mem_ptr, &png_ptr->zstream);
}
