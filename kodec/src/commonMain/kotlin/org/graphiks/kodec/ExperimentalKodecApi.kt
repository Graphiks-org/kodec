package org.graphiks.kodec

/**
 * Marks the experimental surface of kodec: declarations carrying this
 * annotation are fully functional but their shape may still change across
 * releases without a migration path. Opt-in is required at compile time
 * (`@OptIn(ExperimentalKodecApi::class)` or the compiler flag).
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
