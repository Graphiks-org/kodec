package org.graphiks.kodec

/**
 * The per-format encoder options (design §6.5 « Encodage », nominal). Each
 * subclass carries the options of exactly one encoding format; the class
 * passed to [ImageEncoder.encode] must match the requested
 * [ImageFormat] — any other pairing is
 * [EncodeError.INVALID_OPTIONS].
 *
 * Defaults (§6.5): [Png] compressionLevel 6 with the ADAPTIVE filter, [Jpeg]
 * quality 90 with S420 chroma subsampling, baseline (progressive false) and
 * [JpegAlpha.COMPOSITE_ON_BLACK]; [Webp] lossy with quality 80.
 */
public sealed class EncodeOptions {

    /** The PNG encoder options. */
    public data class Png(
        /** The zlib compression level, 0 (store) .. 9 (maximum). Default 6. */
        public val compressionLevel: Int = 6,
        /** The per-row filter strategy. Default [PngFilter.ADAPTIVE]. */
        public val filter: PngFilter = PngFilter.ADAPTIVE,
    ) : EncodeOptions()

    /** The JPEG encoder options. */
    public data class Jpeg(
        /** The quality factor, 1..100 (libjpeg's scale; 0 is rejected by
         *  kodec — the public range mirrors the native session's ruled
         *  acceptance). Default 90. */
        public val quality: Int = 90,
        /** The chroma subsampling. Default S420. */
        public val chromaSubsampling: ChromaSubsampling = ChromaSubsampling.S420,
        /** Progressive scan (libjpeg's default progressive script). Default false. */
        public val progressive: Boolean = false,
        /** What happens to the pushed alpha channel. Default
         *  [JpegAlpha.COMPOSITE_ON_BLACK]. */
        public val alpha: JpegAlpha = JpegAlpha.COMPOSITE_ON_BLACK,
    ) : EncodeOptions()

    /** The WebP encoder options. */
    public data class Webp(
        /** Lossless mode: the pixels round-trip exactly (straight alpha kept).
         *  Default false. */
        public val lossless: Boolean = false,
        /** The quality factor, 0..100 (lossy: the quality scale; lossless:
         *  no effect on the pixels). Default 80. */
        public val quality: Int = 80,
    ) : EncodeOptions()
}

/** The PNG per-row filter strategy (design §6.5). */
public enum class PngFilter {
    /** The library's per-row adaptive selection (all filters tried). */
    ADAPTIVE,

    /** No filtering. */
    NONE,

    /** The SUB filter (the byte to the left). */
    SUB,

    /** The UP filter (the byte above). */
    UP,

    /** The AVERAGE filter. */
    AVERAGE,

    /** The PAETH predictor. */
    PAETH,
}

/** What a JPEG encode does with the pushed alpha channel (design §6.5). */
public enum class JpegAlpha {
    /** The RGB channels are flattened over black (each channel scaled by
     *  alpha/255 with the §6.6 #2 rounding) before the encode. */
    COMPOSITE_ON_BLACK,

    /** An alpha-bearing request refuses with
     *  [EncodeError.UNSUPPORTED_INPUT]; an opaque request encodes normally. */
    REFUSE,
}
