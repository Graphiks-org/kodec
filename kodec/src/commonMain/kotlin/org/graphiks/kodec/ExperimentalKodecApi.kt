package org.graphiks.kodec

/**
 * Marks the experimental surface of kodec: declarations carrying this
 * annotation are fully functional but their shape may still change across
 * releases without a migration path. Opt-in is required at compile time
 * (`@OptIn(ExperimentalKodecApi::class)` or the compiler flag).
 *
 * The annotation does NOT mark itself propagating — non-propagating **like**
 * `@ExperimentalStdlibApi` (which is also not self-marked): every declaration
 * opts in individually, so a non-experimental wrapper may re-export an
 * experimental declaration without spreading the requirement. That is the
 * chosen convention; revisit at the T7 documentation pass if propagation is
 * wanted.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.ANNOTATION_CLASS,
)
public annotation class ExperimentalKodecApi
