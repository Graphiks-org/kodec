package org.graphiks.kodec

/**
 * The chroma subsampling of a JPEG (design §6.5): the encode options carry it
 * nominally, and the experimental raw-plane surface ([YuvPlanes],
 * [ImageDecodeSession.readRawPlanes]) reports it. The names name the classic
 * H/V factors of the luma plane relative to chroma: [S444] has
 * full-resolution chroma, [S420] halves it on both axes, and so on. The
 * declaration order IS the native `kdc_chroma` wire order (S444=0, S422=1,
 * S420=2, S440=3, S411=4, S410=5).
 */
public enum class ChromaSubsampling {
    /** Both chroma planes at full resolution (h = 1, v = 1). */
    S444,

    /** Chroma halved horizontally (h = 2, v = 1). */
    S422,

    /** Chroma halved on both axes (h = 2, v = 2). */
    S420,

    /** Chroma halved vertically (h = 1, v = 2). */
    S440,

    /** Chroma quartered horizontally (h = 4, v = 1). */
    S411,

    /** Chroma quartered horizontally, halved vertically (h = 4, v = 2). */
    S410,
}

/**
 * The raw 8-bit Y/U/V planes of a JPEG, read INSTEAD of the RGBA rows of a
 * frame (design §6.2 «Plans bruts», experimental — opt-in with
 * [ExperimentalKodecApi]). Produced by [ImageDecodeSession.readRawPlanes].
 *
 * A plane is a byte array of `rows` lines of `stride` bytes each (the plane's
 * own pitch — [strideY], [strideU] or [strideV]); the
 * MEANINGFUL bytes of line `r` are `[r * stride, r * stride + lineBytes)` where
 * the line width is the plane's width (the encoded width for Y, the chroma
 * width — `(width + h−1) / h` per the subsampling — for U and V). The strides
 * are the codec's own row pitches (MCU-aligned: they may exceed the line
 * width), so always index through them. When the line width is **not** a
 * multiple of 8, the `stride − lineBytes` trailing bytes of EVERY row are the
 * codec's written block padding — deterministic but non-zero, varying by row
 * (the IDCT's block writes): never interpret them as pixel data.
 *
 * The planes cover the WHOLE ENCODED image: [DecodeOptions.outputSize],
 * [DecodeOptions.crop] and [DecodeOptions.pixelFormat] do NOT apply here
 * (the native planes are full-frame by contract — kodec.h `kdc_read_planes`).
 */
@ExperimentalKodecApi
public class YuvPlanes(
    /** The chroma subsampling the JPEG was encoded with. */
    public val subsampling: ChromaSubsampling,

    /** The luma plane: `height` lines of [strideY] bytes. */
    public val y: ByteArray,

    /** The row pitch of the luma plane, in bytes (≥ the encoded width). */
    public val strideY: Int,

    /** The blue chroma plane (Cb): `chromaHeight` lines of [strideU] bytes. */
    public val u: ByteArray,

    /** The row pitch of the U plane, in bytes. */
    public val strideU: Int,

    /** The red chroma plane (Cr): `chromaHeight` lines of [strideV] bytes. */
    public val v: ByteArray,

    /** The row pitch of the V plane, in bytes. */
    public val strideV: Int,
)
