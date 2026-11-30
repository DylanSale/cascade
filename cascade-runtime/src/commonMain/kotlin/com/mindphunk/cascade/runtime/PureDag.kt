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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Constant, already-completed [LazyValue] used by the Cascade K2 compiler plugin to lift
 * eager arguments and literals into implicit [LazyValue] parameters with zero coroutine overhead.
 */
@InternalCascadeApi
public class PureLazyValue<out T>(
    private val value: T,
) : LazyValue<T> {
    @InternalCascadeApi
    override fun prefetch(context: GraphContext): Deferred<T> = CompletableDeferred(value)

    @InternalCascadeApi
    override fun reserveGate(context: GraphContext): ValueGate<T> = object : ValueGate<T> {
        override fun triggerEarlyPrefetch() {}

        override suspend fun openAndAwait(): T = value

        override suspend fun releaseUnused() {}
    }

    override suspend fun await(): T = value
}

/**
 * Wraps an already-computed value in a zero-overhead [LazyValue].
 * Primarily emitted by the Cascade K2 compiler plugin for non-suspending `@Cascade` functions.
 */
@InternalCascadeApi
public fun <T> pureLazyValue(value: T): LazyValue<T> = PureLazyValue(value)

/**
 * Leaf I/O bridge inside a non-suspending `@Cascade` function.
 *
 * The Cascade K2 compiler plugin lowers `cascadeLeaf(location) { suspendBody }` into a lazy
 * `GraphContext.node(...)` that only executes [block] when pulled from [cascadeGraph], while
 * automatically prefetching any upstream `@Cascade` values captured inside [block].
 */
@Cascade
public fun <T> cascadeLeaf(
    @Suppress("UNUSED_PARAMETER") location: String = "cascadeLeaf",
    @Suppress("UNUSED_PARAMETER") block: suspend () -> T,
): T = error(
    "cascadeLeaf() must be compiled with the Cascade K2 compiler plugin inside a @Cascade function or cascadeGraph { ... } block.",
)

/**
 * Root suspending entry point for executing a pure, non-suspending `@Cascade` DAG.
 *
 * The Cascade K2 compiler plugin lowers [block] into a synchronous `(GraphContext) -> LazyValue<T>`
 * graph builder (calling [cascadeGraphInternal]) and pulls the resulting root [LazyValue].
 */
public suspend fun <T> cascadeGraph(
    @Suppress("UNUSED_PARAMETER") stallThresholdMs: Long? = null,
    @Suppress("UNUSED_PARAMETER") onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") onProfile: ((CascadeProfileReport) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") block: @Cascade () -> T,
): T = error(
    "cascadeGraph() must be compiled with the Cascade K2 compiler plugin.",
)

/**
 * Profiling variant of [cascadeGraph] returning both the computed result and its
 * [CascadeProfileReport] (with critical-path slack/drag and Perfetto JSON export).
 */
public suspend fun <T> cascadeGraphProfiled(
    @Suppress("UNUSED_PARAMETER") stallThresholdMs: Long? = null,
    @Suppress("UNUSED_PARAMETER") onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") block: @Cascade () -> T,
): CascadeProfiledResult<T> = error(
    "cascadeGraphProfiled() must be compiled with the Cascade K2 compiler plugin.",
)

/**
 * Compiler-lowered runtime implementation of [cascadeGraph]: builds the DAG synchronously via
 * [build], seals stream blueprints, and lazily pulls the root [LazyValue] inside a tracked
 * [GraphContext].
 */
@InternalCascadeApi
public suspend fun <T> cascadeGraphInternal(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    onProfile: ((CascadeProfileReport) -> Unit)? = null,
    build: (GraphContext) -> LazyValue<T>,
): T = coroutineScope {
    val profiler = if (onProfile != null) CascadeProfileCollector() else null
    val context = DefaultGraphContext(
        coroutineScope = this,
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
        profiler = profiler,
    )
    val rootSpanId = profiler?.startNodeSpan("cascade.root", parentSpanId = null)
    val taskElement = CascadeTrackedTaskElement()
    val traceElement: CoroutineContext = if (rootSpanId != null) {
        CascadeTraceElement(CascadeStackTrace(listOf("cascade.root")), currentSpanId = rootSpanId)
    } else {
        EmptyCoroutineContext
    }
    var status = ProfileSpanStatus.OK
    context.roundCoordinator.onTaskStarted()
    try {
        withContext(CascadeContextElement(context) + taskElement + traceElement) {
            taskElement.trackedJob = coroutineContext[Job]
            val rootNode = build(context)
            context.sealBlueprints()
            rootNode.await()
        }
    } catch (e: CancellationException) {
        status = ProfileSpanStatus.CANCELLED
        throw e
    } catch (t: Throwable) {
        status = ProfileSpanStatus.FAILED
        throw t
    } finally {
        context.roundCoordinator.onTaskFinished()
        if (profiler != null && rootSpanId != null) {
            profiler.finishNodeSpan(rootSpanId, status)
            onProfile?.invoke(profiler.buildReport())
        }
    }
}

/**
 * Compiler-lowered runtime implementation of [cascadeGraphProfiled].
 */
@InternalCascadeApi
public suspend fun <T> cascadeGraphProfiledInternal(
    stallThresholdMs: Long? = null,
    onStall: ((CascadeStackTrace, Long) -> Unit)? = null,
    build: (GraphContext) -> LazyValue<T>,
): CascadeProfiledResult<T> {
    var captured: CascadeProfileReport? = null
    val value = cascadeGraphInternal(
        stallThresholdMs = stallThresholdMs,
        onStall = onStall,
        onProfile = { captured = it },
        build = build,
    )
    return CascadeProfiledResult(
        value = value,
        profile = requireNotNull(captured) { "CascadeProfileReport was not captured" },
    )
}
