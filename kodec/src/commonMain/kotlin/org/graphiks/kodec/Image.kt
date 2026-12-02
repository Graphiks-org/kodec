package org.graphiks.kodec

/**
 * Immutable 8-bit pixels, safe to share across threads.
 *
 * The bytes are laid out row-major with no padding:
 * [rowStride] equals `size.width * pixelFormat.bytesPerPixel`, and
 * `pixels.size == rowStride * size.height`.
 *
 * **Aliasing**: [pixels] is the live backing array, not a copy. kodec never
 * mutates it after construction; callers must not modify it either.
 *
 * Transform rule: a transform NEVER mutates its input. When the requested
 * representation is already in effect, the transform returns `this`;
 * otherwise it returns a new [Image] whose storage is independent of the
 * source. [toBuffer] always copies.
 *
 * Constructed by the decode paths (the constructor is internal); convert an
 * [ImageBuffer] with [ImageBuffer.toImage].
 */
public class Image internal constructor(
    /** The pixel dimensions of the image. */
    public val size: ImageSize,

    /** The byte layout of one pixel. */
    public val pixelFormat: PixelFormat,

    /** How alpha is represented in the pixels. */
    public val alphaMode: AlphaMode,

    /** The colour space the image declares. */
    public val colorProfile: ColorProfile,

    /** The orientation already applied to (or still carried by) the pixels. */
    public val orientation: ExifOrientation,

    /**
     * `false` when the image comes from an accepted incomplete stream
     * (truncated, or corrupted after some pixels were delivered); `true`
     * otherwise.
     */
    public val isComplete: Boolean,

    private val backing: ByteArray,
) {
    init {
        val stride = size.width * pixelFormat.bytesPerPixel
        require(backing.size == stride * size.height) {
            "pixel buffer of ${backing.size} bytes does not match " +
                "${size.width}x${size.height} at ${pixelFormat.bytesPerPixel} bytes per pixel " +
                "(expected ${stride * size.height})"
        }
    }

    /**
     * Internal §6.5-shaped construction: allocates a zero-filled pixel array
     * of `size.width * size.height` pixels.
     */
    internal constructor(
        size: ImageSize,
        pixelFormat: PixelFormat,
        alphaMode: AlphaMode,
        colorProfile: ColorProfile,
        orientation: ExifOrientation,
        isComplete: Boolean,
    ) : this(size, pixelFormat, alphaMode, colorProfile, orientation, isComplete, ByteArray(size.width * pixelFormat.bytesPerPixel * size.height))

    /**
     * The pixel bytes, row-major, no padding. This is the live backing array:
     * kodec never mutates it after construction, and callers must not modify
     * it.
     */
    public val pixels: ByteArray
        get() = backing

    /**
     * The number of bytes one row occupies: `size.width *
     * pixelFormat.bytesPerPixel` — rows are not padded.
     */
    public val rowStride: Int
        get() = size.width * pixelFormat.bytesPerPixel

    /**
     * Returns the image in [format]. Bytes are channel-swapped
     * (R <-> B, alpha untouched) when the format differs; the alpha mode,
     * colour profile, orientation and completeness are preserved.
     *
     * When [format] is already the image's format, returns `this` unchanged.
     * Otherwise returns a new [Image]; the source is never mutated.
     */
    public fun toPixelFormat(format: PixelFormat): Image {
        if (format == pixelFormat) return this
        val bpp = pixelFormat.bytesPerPixel
        val out = ByteArray(backing.size)
        for (row in 0 until size.height) {
            val srcRow = row * rowStride
            val dstRow = row * size.width * format.bytesPerPixel
            for (col in 0 until size.width) {
                val s = srcRow + col * bpp
                val d = dstRow + col * format.bytesPerPixel
                out[d] = backing[s + 2]
                out[d + 1] = backing[s + 1]
                out[d + 2] = backing[s]
                out[d + 3] = backing[s + 3]
            }
        }
        return Image(size, format, alphaMode, colorProfile, orientation, isComplete, out)
    }

    /**
     * Returns the image with alpha represented as [mode].
     *
     * Integer rules (per pixel, `c` a colour channel, `a` the alpha byte):
     * - PREMULTIPLIED -> UNPREMULTIPLIED: `c = 0` when `a = 0`, otherwise
     *   `c = (c * 255 + a / 2) / a` (division rounded to nearest, halves up;
     *   the result is clamped to 255 against malformed input where `c > a`).
     * - UNPREMULTIPLIED -> PREMULTIPLIED: `c = (c * a + 127) / 255` (rounded
     *   to nearest, halves up); `a = 0` gives `c = 0`.
     * - Either direction involving [AlphaMode.OPAQUE]: alpha is treated as
     *   255 on both sides, so the colour channels pass through unchanged and
     *   the result stores 255 in every alpha byte.
     *
     * A premultiplied -> unpremultiplied -> premultiplied round trip is NOT
     * bit-lossless in 8 bits (the divide rounds); do not rely on it.
     *
     * When [mode] is already the image's alpha mode, returns `this`
     * unchanged. Otherwise returns a new [Image]; the source is never
     * mutated. Format, colour profile, orientation and completeness are
     * preserved.
     */
    public fun toAlphaMode(mode: AlphaMode): Image {
        if (mode == alphaMode) return this
        val out = backing.copyOf()
        if (mode == AlphaMode.OPAQUE || alphaMode == AlphaMode.OPAQUE) {
            // Alpha is 255 on both sides of this conversion: the channels are
            // already in the target representation, only the alpha byte is
            // normalized.
            for (i in 3 until out.size step 4) out[i] = 0xFF.toByte()
        } else if (mode == AlphaMode.UNPREMULTIPLIED) {
            // PREMULTIPLIED -> UNPREMULTIPLIED.
            for (i in 0 until out.size step 4) {
                val a = out[i + 3].toInt() and 0xFF
                if (a == 0) {
                    out[i] = 0
                    out[i + 1] = 0
                    out[i + 2] = 0
                } else {
                    for (ch in 0..2) {
                        val c = out[i + ch].toInt() and 0xFF
                        out[i + ch] = ((c * 255 + a / 2) / a).coerceAtMost(255).toByte()
                    }
                }
            }
        } else {
            // UNPREMULTIPLIED -> PREMULTIPLIED.
            for (i in 0 until out.size step 4) {
                val a = out[i + 3].toInt() and 0xFF
                for (ch in 0..2) {
                    val c = out[i + ch].toInt() and 0xFF
                    out[i + ch] = ((c * a + 127) / 255).toByte()
                }
            }
        }
        return Image(size, pixelFormat, mode, colorProfile, orientation, isComplete, out)
    }

    /**
     * Applies the [orientation] transform to the pixels and returns the
     * oriented image: the result's [orientation] is always
     * [ExifOrientation.NORMAL], and its dimensions swap for the transposing
     * orientations 5-8 ([ExifOrientation.swapsDimensions]).
     *
     * The transforms follow the EXIF standard's per-value semantics (where
     * the stored 0th row and 0th column land in the upright image), e.g.
     * ROTATE_90 maps `dest(r, c) = src(height - 1 - c, r)` and TRANSPOSE maps
     * `dest(r, c) = src(c, r)`.
     *
     * Always returns a new [Image]; the source is never mutated. Applying the
     * transform requested by an earlier [oriented] call composes correctly,
     * because each call transforms the current pixels — e.g. applying
     * [ExifOrientation.FLIP_HORIZONTAL] twice yields the original bytes, and
     * applying [ExifOrientation.ROTATE_90] twice equals a single
     * [ExifOrientation.ROTATE_180]. Calling with
     * [ExifOrientation.NORMAL] returns the same pixels with the orientation
     * stamped NORMAL. Everything else (format, alpha mode, colour profile,
     * completeness) is preserved.
     */
    public fun oriented(orientation: ExifOrientation = this.orientation): Image {
        if (orientation == ExifOrientation.NORMAL) {
            return Image(
                size, pixelFormat, alphaMode, colorProfile,
                ExifOrientation.NORMAL, isComplete, backing.copyOf(),
            )
        }
        val swap = orientation.swapsDimensions
        val outWidth = if (swap) size.height else size.width
        val outHeight = if (swap) size.width else size.height
        val bpp = pixelFormat.bytesPerPixel
        val out = ByteArray(outWidth * bpp * outHeight)
        val height = size.height
        val width = size.width
        for (r in 0 until outHeight) {
            val dstRow = r * outWidth * bpp
            for (c in 0 until outWidth) {
                val src: Int
                val sc: Int
                when (orientation) {
                    ExifOrientation.FLIP_HORIZONTAL -> {
                        src = r; sc = width - 1 - c
                    }
                    ExifOrientation.ROTATE_180 -> {
                        src = height - 1 - r; sc = width - 1 - c
                    }
                    ExifOrientation.FLIP_VERTICAL -> {
                        src = height - 1 - r; sc = c
                    }
                    ExifOrientation.TRANSPOSE -> {
                        src = c; sc = r
                    }
                    ExifOrientation.ROTATE_90 -> {
                        src = height - 1 - c; sc = r
                    }
                    ExifOrientation.TRANSVERSE -> {
                        src = height - 1 - c; sc = width - 1 - r
                    }
                    ExifOrientation.ROTATE_270 -> {
                        src = c; sc = width - 1 - r
                    }
                    ExifOrientation.NORMAL -> {
                        src = r; sc = c
                    }
                }
                val s = src * rowStride + sc * bpp
                val d = dstRow + c * bpp
                for (b in 0 until bpp) out[d + b] = backing[s + b]
            }
        }
        return Image(ImageSize(outWidth, outHeight), pixelFormat, alphaMode, colorProfile, ExifOrientation.NORMAL, isComplete, out)
    }

    /**
     * Copies the pixels into a new, mutable [ImageBuffer] with the same
     * format, alpha mode and colour profile. The buffer does NOT alias this
     * image: mutating (or closing) it never affects this [Image].
     */
    public fun toBuffer(): ImageBuffer {
        val buffer = ImageBuffer(size, pixelFormat, alphaMode, colorProfile)
        backing.copyInto(buffer.pixels)
        return buffer
    }
}

/**
 * Mutable 8-bit pixels a decoder writes into. Single-thread by contract; not
 * shareable.
 *
 * The bytes are laid out row-major with no padding, exactly like [Image]:
 * [rowStride] equals `size.width * pixelFormat.bytesPerPixel` and
 * `pixels.size == rowStride * size.height`. The constructor requires
 * positive dimensions.
 *
 * [close] marks the buffer consumed. It is idempotent, and [toImage] throws
 * [IllegalStateException] once the buffer is closed. In commonMain the
 * buffer owns only JVM memory — closing is a state marker (the array is
 * reclaimed by the garbage collector); the native staging buffers of the
 * decode layer have their own release path.
 */
public class ImageBuffer(
    /** The pixel dimensions of the buffer. Must be positive. */
    public val size: ImageSize,

    /** The byte layout of one pixel. Default: [PixelFormat.RGBA_8888]. */
    public val pixelFormat: PixelFormat = PixelFormat.RGBA_8888,

    /** How alpha is represented. Default: [AlphaMode.UNPREMULTIPLIED]. */
    public val alphaMode: AlphaMode = AlphaMode.UNPREMULTIPLIED,

    /** The colour space the pixels carry. Default: [ColorProfile.Untagged]. */
    public val colorProfile: ColorProfile = ColorProfile.Untagged,
) : AutoCloseable {
    init {
        require(size.width > 0 && size.height > 0) {
            "image buffer dimensions must be positive: ${size.width}x${size.height}"
        }
    }

    /**
     * The pixel bytes, row-major, no padding. This is the live backing array:
     * decoders write into it directly, callers read from it. It stays
     * readable after [close].
     */
    public val pixels: ByteArray

    /**
     * The number of bytes one row occupies: `size.width *
     * pixelFormat.bytesPerPixel` — rows are not padded.
     */
    public val rowStride: Int
        get() = size.width * pixelFormat.bytesPerPixel

    private var closed: Boolean = false

    init {
        pixels = ByteArray(rowStride * size.height)
    }

    /**
     * Returns a new immutable [Image] with a COPY of the buffer's bytes, as
     * [Image.isComplete] = `true` and [ExifOrientation.NORMAL]: the image
     * never aliases this buffer, so the buffer can be reused or closed right
     * after the call. Throws [IllegalStateException] once the buffer is
     * closed.
     */
    public fun toImage(): Image = toImage(isComplete = true, orientation = ExifOrientation.NORMAL)

    /** The conversion behind [toImage] with the decode path's metadata. */
    internal fun toImage(isComplete: Boolean, orientation: ExifOrientation): Image {
        check(!closed) { "the image buffer is closed" }
        return Image(size, pixelFormat, alphaMode, colorProfile, orientation, isComplete, pixels.copyOf())
    }

    /**
     * Marks the buffer consumed. Idempotent: closing twice is a no-op. After
     * close, [toImage] throws; [pixels] stays readable (the array is
     * reclaimed by the garbage collector).
     */
    override fun close() {
        closed = true
    }
}
