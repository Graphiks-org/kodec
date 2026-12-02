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
     * The bytes are copied on construction and [bytes] returns a copy: the
     * stored state never aliases the caller's array, so an [Icc] value is
     * immutable.
     */
    public class Icc(bytes: ByteArray) : ColorProfile {

        private val stored: ByteArray = bytes.copyOf()

        /** A copy of the embedded profile bytes. */
        public fun bytes(): ByteArray = stored.copyOf()
    }
}
