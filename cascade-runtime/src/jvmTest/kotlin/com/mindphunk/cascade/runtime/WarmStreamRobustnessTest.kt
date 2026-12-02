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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith

class WarmStreamRobustnessTest {

    @Test
    fun `GatedEvictingLog append exits cleanly instead of livelocking after markFailed wakes parked producer`() = runBlocking(Dispatchers.Default) {
        val log = GatedEvictingLog<Int>()
        val tid = log.registerTicket(0)
        // Fill single-consumer 1-item buffer so the next append parks in spaceWaiter
        log.append(1)

        val producerStartedSecond = CompletableDeferred<Unit>()
        val producerOutcome = async(Dispatchers.Default) {
            producerStartedSecond.complete(Unit)
            runCatching { log.append(2) }.exceptionOrNull()
        }
        producerStartedSecond.await()
        // Wait until append(2) has parked on the single-item buffer
        delay(25)

        log.markFailed(IllegalStateException("DOWNSTREAM_ABORTED"))

        val err = withTimeout(1_000L) { producerOutcome.await() }
        log.releaseTicket(tid)
        assertTrue(
            err is IllegalStateException && err.message == "DOWNSTREAM_ABORTED",
            "Parked producer must fail with DOWNSTREAM_ABORTED instead of spin-livelocking, got: $err",
        )
    }

    @Test
    fun `WarmStreamBlueprint late consumer opening after eviction starts safely at baseOffset without IndexOutOfBoundsException`() = runBlocking(Dispatchers.Default) {
        val lateItems = cascadeWithContext { ctx ->
            val bp = ctx.memoizeStream(key = 501, location = "late-consumer") {
                warmStream { emit ->
                    for (i in 0 until 6) {
                        emit(i)
                    }
                }
            }
            val c1 = bp.openCursor(ctx)
            ctx.sealBlueprints()
            try {
                // Consume first 3 items so baseOffset advances to 3 and items 0..2 are evicted
                assertEquals(0, c1.next().value)
                assertEquals(1, c1.next().value)
                assertEquals(2, c1.next().value)

                // Register a late consumer AFTER items 0..2 were evicted
                val c2 = bp.openCursor(ctx)
                try {
                    val c1Rest = c1.collectToList()
                    val c2Seen = c2.collectToList()
                    assertEquals(listOf(3, 4, 5), c1Rest)
                    c2Seen
                } finally {
                    c2.close()
                }
            } finally {
                c1.close()
            }
        }
        assertEquals(listOf(3, 4, 5), lateItems, "Late consumer must start at current baseOffset instead of crashing with IOOBE")
    }

    @Test
    fun `WarmStreamBlueprint cancels infinite upstream producer when last consumer closes early`() = runBlocking(Dispatchers.Default) {
        val producerCancelled = AtomicBoolean(false)
        val result = withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val bp = ctx.memoizeStream(key = 502, location = "infinite-bp") {
                    warmStream { emit ->
                        try {
                            var i = 0
                            while (true) {
                                emit(i++)
                                delay(1)
                            }
                        } catch (e: CancellationException) {
                            producerCancelled.set(true)
                            throw e
                        }
                    }
                }
                bp.take(3).awaitCollectToList(ctx)
            }
        }
        assertEquals(listOf(0, 1, 2), result)
        assertTrue(producerCancelled.get(), "Infinite blueprint producer must be cancelled when all consumers close")
    }

    @Test
    fun `RandomAccessSource bounded take cancels unconsumed background fetch jobs on cursor close`() = runBlocking(Dispatchers.Default) {
        val cancelledJobs = AtomicInteger(0)
        val startedSlow = CompletableDeferred<Unit>()
        withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val src = randomAccessStreamSuspend(size = 5) { idx ->
                    if (idx == 0) {
                        "item-0"
                    } else {
                        startedSlow.complete(Unit)
                        try {
                            delay(10_000L)
                            "item-$idx"
                        } catch (e: CancellationException) {
                            cancelledJobs.incrementAndGet()
                            throw e
                        }
                    }
                }
                val cursor = src.take(5).openCursor(ctx)
                try {
                    assertEquals("item-0", cursor.next().value)
                    startedSlow.await()
                } finally {
                    cursor.close()
                }
            }
        }
        assertTrue(cancelledJobs.get() > 0, "Closing bounded RandomAccessSource cursor must cancel background fetch jobs")
    }

    @Test
    fun `RandomAccessSource and SkippedWarmStream skip handle Int MAX_VALUE without integer overflow`() = runBlocking(Dispatchers.Default) {
        val (raRes, skipRes) = cascadeWithContext { ctx ->
            val ra = randomAccessStreamSuspend(size = 10) { it }
                .skip(5)
                .skip(Int.MAX_VALUE)
                .awaitCollectToList(ctx)

            val ws = warmStream { emit ->
                for (i in 0 until 5) emit(i)
            }
                .skip(2)
                .skip(Int.MAX_VALUE)
                .awaitCollectToList(ctx)
            ra to ws
        }
        assertEquals(emptyList<Int>(), raRes, "Overflowing skip on RandomAccessSource must clamp to empty")
        assertEquals(emptyList<Int>(), skipRes, "Overflowing skip on SkippedWarmStream must clamp to empty")
    }

    @Test
    fun `StreamCursor collectToList closes cursor on failure and ZipWarmStream closes leftCursor if right openCursor throws`() = runBlocking(Dispatchers.Default) {
        val closedOnError = AtomicBoolean(false)
        val failingCursor = object : StreamCursor<Int> {
            override suspend fun skip(count: Int) {}
            override suspend fun next(): CursorResult<Int> = throw IllegalStateException("cursor-boom")
            override fun close() {
                closedOnError.set(true)
            }
        }
        assertFailsWith<IllegalStateException> {
            failingCursor.collectToList()
        }
        assertTrue(closedOnError.get(), "StreamCursor.collectToList() must close cursor in finally")

        val leftCancelled = AtomicBoolean(false)
        val leftStream = warmStream<Int> { emit ->
            try {
                emit(1)
                delay(10_000L)
            } catch (e: CancellationException) {
                leftCancelled.set(true)
                throw e
            }
        }
        withTimeout(2_000L) {
            cascadeWithContext { ctx ->
                val rightBp = ctx.memoizeStream<Int>(key = 505, location = "right-boom") {
                    throw IllegalStateException("right-open-boom")
                }
                rightBp.seal()
                assertFailsWith<IllegalStateException> {
                    leftStream.zip(rightBp) { a, b -> a + b }.openCursor(ctx)
                }
            }
        }
        assertTrue(leftCancelled.get(), "ZipWarmStream.openCursor must close leftCursor when right.openCursor throws")
    }

    @Test
    fun `WarmStream collect outside cascade uses structured coroutineScope and cancels producer on collector failure`() = runBlocking(Dispatchers.Default) {
        val producerCancelled = AtomicBoolean(false)
        val stream = warmStream<Int> { emit ->
            try {
                var i = 0
                while (true) {
                    emit(i++)
                    delay(1)
                }
            } catch (e: CancellationException) {
                producerCancelled.set(true)
                throw e
            }
        }

        val err = withTimeout(2_000L) {
            runCatching {
                stream.collect { item ->
                    if (item >= 2) throw IllegalStateException("stop-collecting")
                }
            }.exceptionOrNull()
        }
        assertTrue(err is IllegalStateException && err.message == "stop-collecting")
        // Verify producer was cancelled before collect returned (no orphan job on outer scope)
        val jobStillRunning = AtomicBoolean(false)
        val check = launch {
            delay(20)
            if (!producerCancelled.get()) jobStillRunning.set(true)
        }
        check.join()
        assertFalse(jobStillRunning.get(), "Producer must be cancelled when WarmStream.collect fails")
    }
}
