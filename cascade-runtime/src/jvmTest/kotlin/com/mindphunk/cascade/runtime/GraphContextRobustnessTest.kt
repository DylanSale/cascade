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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith

class GraphContextRobustnessTest {

    @Test
    fun `MemoSlot owner cancellation does not poison concurrent live waiter in memoizeLazyValue`() = runBlocking(Dispatchers.Default) {
        val executions = AtomicInteger(0)
        val ownerEntered = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()

        val result = withTimeout(3_000L) {
            cascadeWithContext { ctx ->
                fun callMemoized(key: Int, slowFirstAttempt: Boolean): LazyValue<String> {
                    val inner = ctx.node(key = key, location = "memoInner-$key") {
                        val attempt = executions.incrementAndGet()
                        if (attempt == 1 && slowFirstAttempt) {
                            ownerEntered.complete(Unit)
                            releaseOwner.await()
                        }
                        "ok-attempt-$attempt"
                    }
                    return memoizeLazyValue(
                        context = ctx,
                        key = key + 1000,
                        functionId = "sharedRpc",
                        argValues = arrayOf(pureLazyValue("same-arg")),
                        inner = inner,
                    )
                }

                // Caller 1 starts as owner and gets cancelled mid-flight while Caller 2 is waiting
                val ownerDeferred = callMemoized(key = 1, slowFirstAttempt = true).prefetch(ctx)
                ownerEntered.await()

                val liveWaiter = async(Dispatchers.Default) {
                    callMemoized(key = 2, slowFirstAttempt = false).await()
                }
                delay(20)
                ownerDeferred.cancel()

                val recovered = liveWaiter.await()
                // Live waiter recovered while attempt 1 was still suspended; unblock attempt 1 so coroutineScope exits.
                releaseOwner.complete(Unit)
                recovered
            }
        }

        assertEquals("ok-attempt-2", result, "Live concurrent waiter must retry and succeed after owner cancellation")
        assertEquals(2, executions.get())
    }

    @Test
    fun `withTraceFrameAndSpan does not wrap JVM Error into CascadeExecutionException`() = runBlocking(Dispatchers.Default) {
        val caught = runCatching {
            cascadeWithContext { ctx ->
                val bad = ctx.lazyValue(key = 1, location = "errorNode") {
                    throw AssertionError("fatal-assertion")
                }
                bad.await()
            }
        }.exceptionOrNull()

        assertTrue(
            caught is AssertionError && caught.message == "fatal-assertion",
            "JVM Error must propagate unwrapped, not wrapped in CascadeExecutionException, got: $caught",
        )
    }

    @Test
    fun `LazyValueImpl completes deferred exceptionally instead of hanging when child dependency prefetch throws`() = runBlocking(Dispatchers.Default) {
        val err = withTimeout(1_000L) {
            cascadeWithContext { ctx ->
                val badDep = object : LazyValue<Int> {
                    override fun prefetch(context: GraphContext): kotlinx.coroutines.Deferred<Int> = throw IllegalStateException("dep-prefetch-boom")
                    override fun reserveGate(context: GraphContext): ValueGate<Int> = error("unused")
                    override suspend fun await(): Int = error("unused")
                }
                val broken = LazyValueImpl<Int>(
                    context = ctx,
                    location = "badPrefetchDeps",
                    prefetchDeps = { listOf(badDep) },
                    compute = { 1 },
                )
                assertFailsWith<IllegalStateException> {
                    broken.prefetch(ctx)
                }
                // `deferred` was already published before recursing into `badDep.prefetch`;
                // a subsequent await() must observe the failure immediately, never hang!
                runCatching { broken.await() }.exceptionOrNull()
            }
        }
        assertTrue(
            err is IllegalStateException && err.message == "dep-prefetch-boom",
            "Subsequent await() must fail with dep-prefetch-boom instead of hanging, got: $err",
        )
    }

    @Test
    fun `BatchGroupScheduler batchFn retains active GraphContext for nested BatchLoader calls`() = runBlocking(Dispatchers.Default) {
        val innerLoader = BatchLoader<String, String>(groupName = "nested-inner", windowMs = 60_000L) { keys ->
            keys.associateWith { "inner-$it" }
        }
        val outerLoader = BatchLoader<String, String>(groupName = "nested-outer", windowMs = 60_000L) { keys ->
            val innerMap = innerLoader.loadAll(keys)
            keys.associateWith { k -> "outer(${innerMap.getValue(k)})" }
        }

        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val a = ctx.lazyValue(key = 1) { outerLoader.load("k1") }
                val b = ctx.lazyValue(key = 2) { outerLoader.load("k2") }
                listOf(a, b).awaitAll()
            }
        }
        assertEquals(listOf("outer(inner-k1)", "outer(inner-k2)"), result)
    }

    @Test
    fun `BatchLoader inside withContext(Dispatchers IO) flushes quiescently without waiting for 60s windowMs`() = runBlocking(Dispatchers.Default) {
        val batchCalls = AtomicInteger(0)
        val loader = BatchLoader<String, String>(groupName = "io-quiescent", windowMs = 60_000L) { keys ->
            batchCalls.incrementAndGet()
            keys.associateWith { "io-$it" }
        }

        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val a = ctx.lazyValue(key = 1) {
                    withContext(Dispatchers.IO) {
                        loader.load("a")
                    }
                }
                val b = ctx.lazyValue(key = 2) {
                    withContext(Dispatchers.IO) {
                        loader.load("b")
                    }
                }
                listOf(a, b).awaitAll()
            }
        }
        assertEquals(listOf("io-a", "io-b"), result)
        assertTrue(batchCalls.get() >= 1)
    }
}
