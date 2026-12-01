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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Red/Green TDD test suite covering all runtime audit findings:
 * 1. GatedEvictingLog does not leak memory when all consumers release early.
 * 2. TakeWarmStream.skip() respects the take limit (matching RandomAccessSource).
 * 3. ProducerWarmStream producer cancellation wakes parked consumer instead of hanging.
 * 4. LazyValueImpl on Dispatchers.Unconfined cancels resultDeferred if scope is already cancelled.
 * 5. InstrumentedStreamPairImpl (tapWith) propagates upstream errors and handles late tap open.
 * 6. BatchGroupScheduler / BatchLoader preserves legitimate null values for nullable V.
 */
class CascadeAuditFixesRuntimeTest {

    @Test
    fun `1 - GatedEvictingLog discards items instead of buffering when all tickets have been released`() = runBlocking(Dispatchers.Default) {
        val log = GatedEvictingLog<Int>()
        val tid = log.registerTicket(0)
        val producer = launch(Dispatchers.Default) {
            for (i in 0 until 500) {
                log.append(i)
            }
            log.markCompleted()
        }

        // Read just 2 items then release the only ticket early (simulating take(2))
        assertEquals(0, log.readAt(tid, 0).value)
        assertEquals(1, log.readAt(tid, 1).value)
        log.releaseTicket(tid)
        producer.join()

        assertTrue(
            log.maxWindowSizeObserved <= 1,
            "Expected maxWindowSizeObserved <= 1 after early release, got ${log.maxWindowSizeObserved}",
        )
        assertEquals(0, log.currentWindowSize, "Expected buffer to stay empty after all tickets released")
    }

    @Test
    fun `2 - TakeWarmStream skip respects the take limit identically to RandomAccessSource`() = runBlocking {
        val (fromWarm, fromRandom) = cascadeWithContext { ctx ->
            val w = warmStream { emit ->
                for (i in 0 until 10) emit(i)
            }
            val r = randomAccessStream(10) { it }
            val wRes = w.take(5).skip(2).awaitCollectToList(ctx)
            val rRes = r.take(5).skip(2).awaitCollectToList(ctx)
            wRes to rRes
        }

        assertEquals(listOf(2, 3, 4), fromRandom)
        assertEquals(listOf(2, 3, 4), fromWarm, "warmStream.take(5).skip(2) must yield [2, 3, 4], not 5 elements")
    }

    @Test
    fun `3 - ProducerWarmStream producer cancellation wakes parked reader instead of hanging`() = runBlocking(Dispatchers.Default) {
        val producerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ctx = DefaultGraphContext(producerScope)
            val stream = warmStream<Int> { _ ->
                delay(5_000)
            }
            val cursor = stream.openCursor(ctx)
            val reader = async(Dispatchers.Default) {
                runCatching { cursor.next() }.exceptionOrNull()
            }
            delay(30)
            producerScope.cancel("producer scope cancelled")

            val err = withTimeout(1_500) { reader.await() }
            cursor.close()
            assertTrue(
                err is CancellationException,
                "Expected CancellationException on parked ProducerWarmStream reader, got: $err",
            )
        } finally {
            producerScope.cancel()
        }
    }

    @Test
    fun `4 - LazyValueImpl cancels resultDeferred on pre-cancelled Unconfined scope instead of hanging`() = runBlocking(Dispatchers.Default) {
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        cancelledScope.cancel("already cancelled")
        val ctx = DefaultGraphContext(cancelledScope)
        val node = ctx.lazyValue(key = 1, location = "pre-cancelled") { 42 }

        val err = withTimeout(1_500) {
            runCatching { node.await() }.exceptionOrNull()
        }
        assertTrue(
            err is CancellationException && err !is kotlinx.coroutines.TimeoutCancellationException,
            "Expected direct CancellationException (not timeout) when awaiting LazyValue on pre-cancelled Unconfined scope, got: $err",
        )
    }

    @Test
    fun `5a - tapWith propagates upstream ResultStream failure to TapStream without hanging`() = runBlocking(Dispatchers.Default) {
        var tapError: Throwable? = null
        var primaryError: Throwable? = null
        cascadeWithContext { ctx ->
            val dep = ctx.lazyValue(key = 1, location = "dep") { "tag" }
            val failingSource = warmStream<Int> { emit ->
                emit(1)
                throw IllegalStateException("UPSTREAM_CRASH")
            }
            val (resultStream, tapStream) = failingSource.tapWith(dep) { item, _, _, tag -> "$tag:$item" }
            coroutineScope {
                val tapJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    tapError = runCatching {
                        withTimeout(1_500) { tapStream.collect { /* sink */ } }
                    }.exceptionOrNull()
                }
                primaryError = runCatching {
                    resultStream.collect { /* sink */ }
                }.exceptionOrNull()
                tapJob.join()
            }
        }

        val capturedPrimary = primaryError
        assertTrue(capturedPrimary is IllegalStateException && capturedPrimary.message == "UPSTREAM_CRASH")
        val capturedTapError = tapError
        assertTrue(
            capturedTapError is IllegalStateException && capturedTapError.message == "UPSTREAM_CRASH",
            "Expected upstream error to propagate to TapStream, got: $capturedTapError",
        )
    }

    @Test
    fun `5b - tapWith TapStream opened after ResultStream finishes terminates cleanly instead of hanging`() = runBlocking(Dispatchers.Default) {
        val tapItems = cascadeWithContext { ctx ->
            val dep = ctx.lazyValue(key = 2, location = "dep") { "tag" }
            val source = warmStream { emit ->
                emit(10)
                emit(20)
            }
            val (resultStream, tapStream) = source.tapWith(dep) { item, _, _, tag -> "$tag:$item" }
            val primary = resultStream.awaitCollectToList(ctx)
            assertEquals(listOf(10, 20), primary)
            withTimeout(1_500) {
                tapStream.awaitCollectToList(ctx)
            }
        }
        assertEquals(emptyList<String>(), tapItems)
    }

    @Test
    fun `6 - BatchLoader preserves explicit null values in batch result map while failing missing keys`() = runBlocking(Dispatchers.Default) {
        val loader = BatchLoader<String, String?>(groupName = "nullable-batch", windowMs = 60_000L) { keys ->
            buildMap {
                for (k in keys) {
                    when (k) {
                        "present" -> put(k, "value")
                        "nullVal" -> put(k, null)
                        // "missing" intentionally omitted
                    }
                }
            }
        }

        val (present, nullVal, missingErr) = cascadeWithContext { ctx ->
            val a = ctx.lazyValue(key = 1) { loader.load("present") }
            val b = ctx.lazyValue(key = 2) { loader.load("nullVal") }
            val c = ctx.lazyValue(key = 3) { runCatching { loader.load("missing") }.exceptionOrNull() }
            a.prefetch(ctx)
            b.prefetch(ctx)
            c.prefetch(ctx)
            Triple(a.await(), b.await(), c.await())
        }

        assertEquals("value", present)
        assertNull(nullVal, "Explicit null value in batch result map must return null, not throw NoSuchElementException")
        assertTrue(missingErr is NoSuchElementException, "Omitted key must still throw NoSuchElementException, got: $missingErr")
    }
}
