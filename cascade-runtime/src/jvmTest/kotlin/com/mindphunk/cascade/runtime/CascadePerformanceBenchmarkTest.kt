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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime

/**
 * First-principles micro and macro performance & memory benchmarks for Cascade.
 * Each benchmark warms up the JIT, measures wall-clock latency/throughput and
 * heap/allocation footprint, prints telemetry, and enforces first-principles SLAs.
 */
class CascadePerformanceBenchmarkTest {

    private fun currentThreadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            bean.getCurrentThreadAllocatedBytes()
        } else {
            -1L
        }
    }

    private fun usedHeapBytesAfterGc(): Long {
        System.gc()
        Thread.sleep(30)
        System.gc()
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    // -------------------------------------------------------------------------
    // MICRO-BENCHMARK 1: LazyValue hot cache-hit latency & allocation
    // Goal: < 500 ns/op, < 128 B/op
    // -------------------------------------------------------------------------
    @Test
    fun `Micro 1 - LazyValue hot cache hit latency and allocation`() = runBlocking {
        cascadeWithContext { ctx ->
            val node = ctx.lazyValue(key = 1, location = "hot-hit") { 42 }
            assertEquals(42, node.await())

            // Warmup
            var sink = 0
            repeat(50_000) { sink += node.await() }

            val iters = 200_000
            val allocBefore = currentThreadAllocatedBytes()
            val elapsedNs = measureNanoTime {
                repeat(iters) { sink += node.await() }
            }
            val allocAfter = currentThreadAllocatedBytes()

            val nsPerOp = elapsedNs.toDouble() / iters
            val bytesPerOp = if (allocBefore >= 0) (allocAfter - allocBefore).toDouble() / iters else 0.0

            println(
                "[BENCH][Micro-1 LazyValue.await hot hit] %.1f ns/op | %.1f B/op | sink=%d"
                    .format(nsPerOp, bytesPerOp, sink),
            )
            assertTrue(nsPerOp < 500.0, "LazyValue hot hit exceeded 500 ns/op goal: $nsPerOp ns/op")
            if (allocBefore >= 0) {
                assertTrue(bytesPerOp < 128.0, "LazyValue hot hit exceeded 128 B/op goal: $bytesPerOp B/op")
            }
        }
    }

    // -------------------------------------------------------------------------
    // MICRO-BENCHMARK 2: MemoSlot hot cache-hit latency & allocation
    // Goal: < 1000 ns/op, < 160 B/op
    // -------------------------------------------------------------------------
    @Test
    fun `Micro 2 - MemoSlot hot cache hit latency and allocation`() = runBlocking {
        cascadeWithContext { ctx ->
            val key = MemoizeKey("bench.fn", listOf("alpha", 123))
            val ownerSlot = ctx.acquireMemoSlot(key)
            ctx.completeMemoSlot(ownerSlot, 99)

            var sink = 0
            repeat(50_000) {
                val s = ctx.acquireMemoSlot(key)
                sink += s.awaitValue() as Int
            }

            val iters = 200_000
            val allocBefore = currentThreadAllocatedBytes()
            val elapsedNs = measureNanoTime {
                repeat(iters) {
                    val s = ctx.acquireMemoSlot(key)
                    sink += s.awaitValue() as Int
                }
            }
            val allocAfter = currentThreadAllocatedBytes()

            val nsPerOp = elapsedNs.toDouble() / iters
            val bytesPerOp = if (allocBefore >= 0) (allocAfter - allocBefore).toDouble() / iters else 0.0

            println(
                "[BENCH][Micro-2 MemoSlot hot hit] %.1f ns/op | %.1f B/op | sink=%d"
                    .format(nsPerOp, bytesPerOp, sink),
            )
            assertTrue(nsPerOp < 1000.0, "MemoSlot hot hit exceeded 1000 ns/op goal: $nsPerOp ns/op")
            if (allocBefore >= 0) {
                assertTrue(bytesPerOp < 160.0, "MemoSlot hot hit exceeded 160 B/op goal: $bytesPerOp B/op")
            }
        }
    }

    // -------------------------------------------------------------------------
    // MICRO-BENCHMARK 3: WarmStream O(1) structural skip push-down
    // Goal: < 5 ms for skip(99_990).take(10), exactly 10 fetches, < 64 KB alloc
    // -------------------------------------------------------------------------
    @Test
    fun `Micro 3 - WarmStream O(1) structural skip over 100k items`() = runBlocking {
        // Warmup
        repeat(200) {
            cascadeWithContext { ctx ->
                val src = RandomAccessSource(100_000) { idx -> idx * 2 }
                src.skip(99_990).take(10).awaitCollectToList(ctx)
            }
        }

        val fetches = AtomicInteger(0)
        val allocBefore = currentThreadAllocatedBytes()
        lateinit var result: List<Int>
        val elapsedNs = measureNanoTime {
            result = cascadeWithContext { ctx ->
                val src = RandomAccessSource(100_000) { idx ->
                    fetches.incrementAndGet()
                    idx * 2
                }
                src.skip(99_990).take(10).awaitCollectToList(ctx)
            }
        }
        val allocAfter = currentThreadAllocatedBytes()
        val elapsedMs = elapsedNs / 1_000_000.0
        val allocKb = if (allocBefore >= 0) (allocAfter - allocBefore) / 1024.0 else 0.0

        println(
            "[BENCH][Micro-3 WarmStream skip(99_990).take(10)] %.3f ms | fetches=%d | %.1f KB alloc"
                .format(elapsedMs, fetches.get(), allocKb),
        )
        assertEquals((99_990 until 100_000).map { it * 2 }, result)
        assertEquals(10, fetches.get(), "O(1) skip must fetch only the 10 requested elements")
        assertTrue(elapsedMs < 5.0, "O(1) skip exceeded 5 ms goal: $elapsedMs ms")
        if (allocBefore >= 0) {
            assertTrue(allocKb < 64.0, "O(1) skip exceeded 64 KB allocation goal: $allocKb KB")
        }
    }

    // -------------------------------------------------------------------------
    // MICRO-BENCHMARK 4: GatedEvictingLog O(1) memory streaming throughput
    // Goal: maxWindowSizeObserved <= 1, > 50k items/sec, retained heap < 8 MB
    // -------------------------------------------------------------------------
    @Test
    fun `Micro 4 - GatedEvictingLog 50k items O(1) memory and throughput`() = runBlocking(Dispatchers.Default) {
        val itemCount = 50_000
        val heapBefore = usedHeapBytesAfterGc()
        val log = GatedEvictingLog<Int>()
        val tid = log.registerTicket(0)

        var sum = 0L
        val elapsedNs = measureNanoTime {
            val producer = launch(Dispatchers.Default) {
                for (i in 0 until itemCount) {
                    log.append(i)
                }
                log.markCompleted()
            }
            var idx = 0
            try {
                while (true) {
                    val res = log.readAt(tid, idx)
                    if (res.isDone) break
                    sum += res.value
                    idx++
                    log.advanceTicket(tid, idx)
                }
            } finally {
                log.releaseTicket(tid)
            }
            producer.join()
        }

        val heapAfter = usedHeapBytesAfterGc()
        val elapsedSec = elapsedNs / 1_000_000_000.0
        val itemsPerSec = itemCount / elapsedSec
        val retainedMb = maxOf(0L, heapAfter - heapBefore) / (1024.0 * 1024.0)

        println(
            "[BENCH][Micro-4 GatedEvictingLog 50k items] %.1f ms | %.0f items/sec | maxWin=%d | retained=%.2f MB"
                .format(elapsedSec * 1000.0, itemsPerSec, log.maxWindowSizeObserved, retainedMb),
        )
        assertEquals(itemCount.toLong() * (itemCount - 1) / 2, sum)
        assertTrue(log.maxWindowSizeObserved <= 1, "Single-consumer window must be <= 1, got ${log.maxWindowSizeObserved}")
        assertEquals(0, log.currentWindowSize)
        assertTrue(itemsPerSec > 50_000.0, "Throughput below 50k items/sec goal: $itemsPerSec")
        assertTrue(retainedMb < 8.0, "Retained heap exceeded 8 MB goal: $retainedMb MB")
    }

    // -------------------------------------------------------------------------
    // MACRO-BENCHMARK 1: 8-Node Parallel Fan-Out DAG vs Sequential Baseline
    // Goal: >= 3.0x wall-clock speedup (< 60 ms vs >= 150 ms sequential)
    // -------------------------------------------------------------------------
    @Test
    fun `Macro 1 - 8-node fan-out DAG achieves at least 3x speedup over sequential baseline`() = runBlocking(Dispatchers.Default) {
        val rpcLatencyMs = 20L
        val fanOut = 8

        // Sequential baseline
        val seqNs = measureNanoTime {
            var sum = 0
            repeat(fanOut) { i ->
                delay(rpcLatencyMs)
                sum += i
            }
            assertEquals(28, sum)
        }

        // Cascade hoisted Phase-1 prefetch + Phase-2 await
        val cascadeNs = measureNanoTime {
            val total = cascadeWithContext { ctx ->
                val nodes = List(fanOut) { i ->
                    ctx.lazyValue(key = i, location = "rpc-$i") {
                        delay(rpcLatencyMs)
                        i
                    }
                }
                // Phase-1 hoisted prefetch
                nodes.forEach { it.prefetch(ctx) }
                ctx.sealBlueprints()
                // Phase-2 sequential await
                nodes.sumOf { it.await() }
            }
            assertEquals(28, total)
        }

        val seqMs = seqNs / 1_000_000.0
        val cascadeMs = cascadeNs / 1_000_000.0
        val speedup = seqMs / cascadeMs

        println(
            "[BENCH][Macro-1 8-node DAG fan-out] seq=%.1f ms | cascade=%.1f ms | speedup=%.2fx"
                .format(seqMs, cascadeMs, speedup),
        )
        assertTrue(seqMs >= 150.0, "Sequential baseline unexpectedly fast: $seqMs ms")
        assertTrue(cascadeMs < 65.0, "Cascade fan-out exceeded 65 ms goal: $cascadeMs ms")
        assertTrue(speedup >= 3.0, "Cascade speedup below 3.0x goal: ${speedup}x")
    }

    // -------------------------------------------------------------------------
    // MACRO-BENCHMARK 2: 500 Concurrent Requests End-to-End Pipeline
    // (GraphContext + 4 LazyValue nodes + MemoSlot + WarmStream zip)
    // Goal: < 1500 ms (> 300 req/sec), retained heap after GC < 16 MB
    // -------------------------------------------------------------------------
    @Test
    fun `Macro 2 - 500 concurrent end-to-end Cascade request graphs meet throughput and zero-leak memory goals`() = runBlocking(Dispatchers.Default) {
        // Warmup
        repeat(20) { r ->
            cascadeWithContext { ctx ->
                val a = ctx.lazyValue(1, "a") { r + 1 }
                val b = ctx.lazyValue(2, "b") { r + 2 }
                a.prefetch(ctx)
                b.prefetch(ctx)
                ctx.sealBlueprints()
                a.await() + b.await()
            }
        }

        val heapBefore = usedHeapBytesAfterGc()
        val requestCount = 500
        val elapsedNs = measureNanoTime {
            val results = coroutineScope {
                List(requestCount) { reqId ->
                    async(Dispatchers.Default) {
                        cascadeWithContext { ctx ->
                            val n1 = ctx.lazyValue(1, "n1") { reqId + 1 }
                            val n2 = ctx.lazyValue(2, "n2") { reqId * 2 }
                            val n3 = ctx.lazyValue(3, "n3") { reqId + 3 }
                            val n4 = ctx.lazyValue(4, "n4") { reqId + 4 }
                            n1.prefetch(ctx)
                            n2.prefetch(ctx)
                            n3.prefetch(ctx)
                            n4.prefetch(ctx)
                            ctx.sealBlueprints()

                            // MemoSlot shared across two calls in same request
                            val key = MemoizeKey("macro.memo", listOf(reqId % 10))
                            val s1 = ctx.acquireMemoSlot(key)
                            val memoVal = if (s1.isOwner) ctx.completeMemoSlot(s1, reqId % 10) else s1.awaitValue() as Int

                            // WarmStream zip + take
                            val sA = RandomAccessSource(20) { it }
                            val sB = RandomAccessSource(20) { it * 2 }
                            val streamSum = sA.zip(sB) { x, y -> x + y }.take(5).awaitCollectToList(ctx).sum()

                            n1.await() + n2.await() + n3.await() + n4.await() + memoVal + streamSum
                        }
                    }
                }.awaitAll()
            }
            assertEquals(requestCount, results.size)
        }

        val heapAfter = usedHeapBytesAfterGc()
        val elapsedMs = elapsedNs / 1_000_000.0
        val reqPerSec = requestCount / (elapsedMs / 1000.0)
        val retainedMb = maxOf(0L, heapAfter - heapBefore) / (1024.0 * 1024.0)

        println(
            "[BENCH][Macro-2 500 concurrent requests] %.1f ms | %.0f req/sec | retained=%.2f MB"
                .format(elapsedMs, reqPerSec, retainedMb),
        )
        assertTrue(elapsedMs < 1500.0, "500 concurrent requests exceeded 1500 ms goal: $elapsedMs ms")
        assertTrue(reqPerSec > 300.0, "Throughput below 300 req/sec goal: $reqPerSec req/sec")
        assertTrue(retainedMb < 16.0, "Retained heap after GC exceeded 16 MB goal: $retainedMb MB")
    }
}
