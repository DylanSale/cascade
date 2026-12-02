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
 * accessible for compiler-generated code but are not part of the stable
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
 * Marks a non-suspending function or lambda type as a pure Cascade DAG constructor.
 * The Cascade K2 compiler plugin automatically transforms `@Cascade` functions to:
 * - Lift parameters and return types into implicit [LazyValue]s.
 * - Thread hidden `$context: GraphContext` and `$key: Int` parameters.
 * - Keep `Pair`, `Triple`, and `data class` fields lazy per-field via [LazyProduct].
 * - Enforce an acyclic call graph and non-suspending DAG construction in FIR/IR.
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE)
@Retention(AnnotationRetention.BINARY)
public annotation class Cascade

/**
 * Marks a composite (non-leaf) `@Cascade` function to be memoized per unique resolved input
 * argument tuple within the current request-scoped [GraphContext].
 *
 * - Functions defined with `= cascadeLeaf { ... }` are **automatically memoized** per request
 *   and do not need `@Memoize`.
 * - Because the cache key is built from all resolved arguments, **every parameter of a `@Memoize`
 *   (or `cascadeLeaf`) function is pulled (prefetched in parallel and awaited) whenever its
 *   returned value is demanded**, even if a parameter is unused or only conditionally read inside
 *   the function body. If the returned value itself is never demanded (pruned), none of its
 *   parameters are evaluated.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Memoize
