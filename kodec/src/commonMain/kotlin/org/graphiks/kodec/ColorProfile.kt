package org.graphiks.kodec

/**
 * The colour space the image declares. kodec never transforms pixels between
 * colour spaces: the profile travels with the image and interpretation is the
 * renderer's job.
 */
public sealed interface ColorProfile {

    /** The image declares no colour space. */
    public data object Untagged : ColorProfile

    /** The image declares the standard (sRGB) colour space. */
    public data object Srgb : ColorProfile

    /**
     * The image embeds an ICC profile.
     *
     * The bytes are copied on construction and [bytes] returns a copy, so an
     * [Icc] value can never be mutated through the caller's array.
     */
    public class Icc(private val bytes: ByteArray) : ColorProfile {

        /** A copy of the embedded profile bytes. */
        public fun bytes(): ByteArray = bytes.copyOf()
    }
}
