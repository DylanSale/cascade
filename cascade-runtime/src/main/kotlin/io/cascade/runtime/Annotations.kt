package io.cascade.runtime

/**
 * Marks a function for Cascade K2 FIR validation and IR DAG-node transformation.
 */
@Target(
    AnnotationTarget.FUNCTION,
    AnnotationTarget.TYPE,
    AnnotationTarget.TYPE_PARAMETER,
    AnnotationTarget.PROPERTY_GETTER
)
@Retention(AnnotationRetention.BINARY)
annotation class Cascade

/**
 * Caches output per unique input argument permutation within a [GraphContext].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
annotation class Memoize

/**
 * Coalesces concurrent calls across parallel DAG branches into a single batch.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
annotation class BatchGroup(
    val groupName: String,
    val windowMs: Long = 2L
)
