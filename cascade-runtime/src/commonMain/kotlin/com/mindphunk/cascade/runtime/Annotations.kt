/*
 * Copyright 2026 Dylan Sale
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mindphunk.cascade.runtime

/**
 * Marks Cascade compiler-intrinsic and low-level runtime APIs that must remain
 * JVM-accessible for compiler-generated code but are not part of the stable
 * user-facing API surface and may change without notice between releases.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This is an internal Cascade compiler/runtime API and may change without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
)
public annotation class InternalCascadeApi

/**
 * Marks a suspend function or suspend lambda type as a Cascade DAG computation.
 * The Cascade K2 compiler plugin automatically transforms @Cascade functions to:
 * - Inject a hidden `$context: GraphContext` and `$key: Int` parameter.
 * - Hoist independent `.await()` / `.collect()` demands into a parallel Phase-1 Demand Header.
 * - Enforce structured concurrency safety rules and call-graph coloring.
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE)
@Retention(AnnotationRetention.BINARY)
public annotation class Cascade

/**
 * Marks a @Cascade function to be memoized per unique input argument permutation
 * within the current request-scoped [GraphContext].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Memoize

/**
 * Marks a @Cascade function whose calls should be coalesced into a single batched
 * execution window across concurrent invocations within the active [GraphContext].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class BatchGroup(
    public val groupName: String = "",
    public val windowMs: Long = 2L,
)
