package org.graphiks.kodec

/** What happens to the canvas region a frame occupied once the frame is replaced. */
public enum class Disposal {
    /** The region is left as it is; the next frame draws over it. */
    NONE,

    /** The region is cleared (made fully transparent). */
    TO_BACKGROUND,

    /** The region is restored to what the canvas showed before the frame. */
    RESTORE_PREVIOUS,
}

/** How a frame's pixels combine with the canvas it draws on. */
public enum class Blend {
    /** The frame's pixels replace the canvas pixels. */
    SOURCE,

    /** The frame's pixels alpha-composite over the canvas pixels. */
    OVER,
}

/**
 * How many ADDITIONAL times an animation repeats after its first play-through;
 * `-1` repeats forever.
 */
public const val REPEAT_FOREVER: Int = -1

/** The description of one frame of an (animated) image, read from the headers. */
public class FrameInfo internal constructor(
    /** The position of the frame in the animation, starting at 0. */
    public val index: Int,

    /**
     * How long the frame is displayed, in [kotlin.time.Duration] units.
     *
     * GIF carries the file's real GCE delay here (engine → SPI → public);
     * the other engine-routed formats (BMP/ICO/WBMP) and the native-routed
     * ones report `0` — no per-frame timing on those paths. The remaining
     * per-frame metadata (disposal/blend) is a small SPI addition queued
     * after this plan (the README carries the same note).
     */
    public val duration: kotlin.time.Duration,

    /** The frame's rectangle on the animation canvas, in encoded coordinates. */
    public val bounds: IntRect,

    /** What happens to the frame's canvas region when the frame is replaced. */
    public val disposal: Disposal,

    /** How the frame's pixels combine with the canvas. */
    public val blend: Blend,

    /** The frame this one must be composited onto; `null` when independent. */
    public val requiredFrame: Int?,
)
