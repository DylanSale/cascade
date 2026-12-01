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

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

class CascadeRuntimeReviewFixesTest {

    @Test
    fun `A1 - CascadeTraceElement survives coroutine thread switches across dispatchers`() = runBlocking(Dispatchers.Default) {
        val caught = runCatching {
            cascadeWithContext { ctx ->
                ctx.withTraceFrame("outer") {
                    withContext(Dispatchers.IO) {
                        delay(10)
                        ctx.withTraceFrame("middle") {
                            withContext(Dispatchers.Default) {
                                delay(10)
                                ctx.withTraceFrame("inner") {
                                    throw IllegalArgumentException("switched-thread-boom")
                                }
                            }
                        }
                    }
                }
            }
        }.exceptionOrNull()

        assertTrue(caught is CascadeExecutionException, "Expected CascadeExecutionException, got: $caught")
        val formatted = (caught as CascadeExecutionException).cascadeTrace.format()
        assertTrue(formatted.contains("outer"), "Trace lost 'outer' across thread switch: $formatted")
        assertTrue(formatted.contains("middle"), "Trace lost 'middle' across thread switch: $formatted")
        assertTrue(formatted.contains("inner"), "Trace lost 'inner' across thread switch: $formatted")
    }

    @Test
    fun `A3 - WarmStream collect fallback reuses active CascadeContextElement`() = runBlocking {
        val pricingCalls = AtomicInteger(0)
        val metrics = mutableListOf<Double>()

        val items = cascadeWithContext { ctx ->
            val pricing = ctx.lazyValue(key = 1, location = "price") {
                pricingCalls.incrementAndGet()
                2.5
            }
            val raw = warmStream { emit ->
                emit(10)
                emit(20)
            }
            val (resultStream, tapStream) = raw.tapWith(pricing) { v, _, _, rate -> v * rate }
            coroutineScope {
                val tapJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    tapStream.collect { metrics.add(it) }
                }
                val collected = mutableListOf<Int>()
                resultStream.collect { collected.add(it) }
                tapJob.join()
                collected
            }
        }

        assertEquals(listOf(10, 20), items)
        assertEquals(listOf(25.0, 50.0), metrics)
        assertEquals(1, pricingCalls.get(), "tapWith must share the active GraphContext's LazyValue")
    }

    @Test
    fun `A4 - distinct lazyValue keys do not collide`() = runBlocking {
        val callCount = AtomicInteger(0)
        val result = cascadeWithContext { ctx ->
            val a = ctx.lazyValue(key = 1, location = "a") { 10 }
            val b = ctx.lazyValue(key = 2, location = "b") { 20 }

            fun makeCounter(id: Int): LazyValue<Int> = ctx.lazyValue(key = 10 + id, location = "counter-$id") { callCount.incrementAndGet() }
            val c1 = makeCounter(1)
            val c2 = makeCounter(2)
            a.await() + b.await() + c1.await() + c2.await()
        }
        assertEquals(33, result) // 10 + 20 + 1 + 2
        assertEquals(2, callCount.get(), "Distinct lazyValue keys must not silently collide")
    }

    @Test
    fun `Dynamic fan-out Collection LazyValue awaitAll runs in parallel and preserves order`() = runBlocking(Dispatchers.Default) {
        lateinit var values: List<Int>
        val elapsedMs = measureTimeMillis {
            values = cascadeWithContext { ctx ->
                val nodes = (1..6).map { i ->
                    ctx.lazyValue(key = i, location = "dyn-$i") {
                        delay(40)
                        i * 10
                    }
                }
                nodes.awaitAll()
            }
        }
        assertEquals(listOf(10, 20, 30, 40, 50, 60), values)
        assertTrue(elapsedMs < 130, "6x 40ms nodes should overlap via awaitAll(), took ${elapsedMs}ms")
    }

    @Test
    fun `withTimeoutOrNull around slow LazyValue recovers cleanly without cancelling sibling`() = runBlocking(Dispatchers.Default) {
        val result = cascadeWithContext { ctx ->
            val slow = ctx.lazyValue(key = 1, location = "slow") {
                delay(500)
                "too-slow"
            }
            val fast = ctx.lazyValue(key = 2, location = "fast") {
                delay(10)
                "fast-ok"
            }
            val timedOut = withTimeoutOrNull(30) { slow.await() }
            assertNull(timedOut)
            fast.await()
        }
        assertEquals("fast-ok", result)
    }

    @Test
    fun `E5 - tapWith failure in tapStream does not crash primary resultStream`() = runBlocking(Dispatchers.Default) {
        var tapError: Throwable? = null
        val primaryItems = cascadeWithContext { ctx ->
            val failingDep = ctx.lazyValue<Double>(key = 1, location = "bad-dep") {
                throw IllegalStateException("telemetry-down")
            }
            val source = warmStream { emit ->
                emit("a")
                emit("b")
                emit("c")
            }
            val (resultStream, tapStream) = source.tapWith(failingDep) { item, _, _, rate ->
                "$item:$rate"
            }
            coroutineScope {
                val tapJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    tapError = runCatching {
                        tapStream.collect { /* sink */ }
                    }.exceptionOrNull()
                }
                val collected = mutableListOf<String>()
                resultStream.collect { collected.add(it) }
                tapJob.join()
                collected
            }
        }

        assertEquals(listOf("a", "b", "c"), primaryItems, "Primary resultStream must complete despite tap failure")
        val root = (tapError as? CascadeExecutionException)?.cause ?: tapError
        assertTrue(root is IllegalStateException && root.message == "telemetry-down")
    }

    @Test
    fun `BlueprintCursor close releases ticket so GatedEvictingLog evicts remaining items`() = runBlocking(Dispatchers.Default) {
        lateinit var blueprint: WarmStreamBlueprint<Int>
        val secondItems = cascadeWithContext { ctx ->
            blueprint = ctx.memoizeStream(key = 42, location = "bp-close-test") {
                warmStream { emit ->
                    for (i in 1..10) emit(i)
                }
            }
            val cursor1 = blueprint.openCursor(ctx)
            val cursor2 = blueprint.openCursor(ctx)
            ctx.sealBlueprints()

            // Cursor 1 reads 1 item then closes early (simulating take(1))
            assertEquals(1, cursor1.next().value)
            cursor1.close()

            // Cursor 2 drains all 10 items; log must evict everything once cursor 1's ticket is released
            val collected = mutableListOf<Int>()
            while (true) {
                val res = cursor2.next()
                if (res.isDone) break
                collected.add(res.value)
            }
            cursor2.close()
            collected
        }
        assertEquals((1..10).toList(), secondItems)
        assertEquals(0, blueprint.currentWindowSize, "Closed BlueprintCursor must release its ticket so GatedEvictingLog evicts to 0")
    }

    @Test
    fun `cascadeMapInternal prefetches all element subgraphs in parallel and preserves order`() = runBlocking(Dispatchers.Default) {
        lateinit var mapped: List<Int>
        val elapsedMs = measureTimeMillis {
            mapped = cascadeWithContext { ctx ->
                val node = cascadeMapInternal(
                    items = pureLazyValue(listOf(1, 2, 3, 4, 5)),
                    context = ctx,
                    key = 77,
                    location = "map-parallel-test",
                ) { itemLazy, innerCtx, itemKey ->
                    innerCtx.node(
                        key = itemKey,
                        location = "map-item",
                        prefetch = { listOf(itemLazy) },
                        compute = {
                            val v = itemLazy.await()
                            delay(50)
                            v * 10
                        },
                    )
                }
                node.await()
            }
        }
        assertEquals(listOf(10, 20, 30, 40, 50), mapped)
        assertTrue(elapsedMs < 150, "5x 50ms cascadeMapInternal items should prefetch in parallel, took ${elapsedMs}ms")
    }

    @Test
    fun `LazyValue prefetchWithTrace propagates parent location into child failure trace`() = runBlocking(Dispatchers.Default) {
        val caught = runCatching {
            cascadeWithContext { ctx ->
                val child = ctx.node<Int>(
                    key = 101,
                    location = "childLeaf",
                    prefetch = { emptyList() },
                    compute = { throw IllegalStateException("child-boom") },
                )
                val parent = ctx.node(
                    key = 102,
                    location = "parentNode",
                    prefetch = { listOf(child) },
                    compute = { child.await() + 1 },
                )
                parent.await()
            }
        }.exceptionOrNull()

        assertTrue(caught is CascadeExecutionException, "Expected CascadeExecutionException, got: $caught")
        val formatted = (caught as CascadeExecutionException).cascadeTrace.format()
        assertTrue(
            formatted.contains("parentNode -> childLeaf"),
            "Expected parent -> child trace propagation, got: $formatted",
        )
    }

    @Test
    fun `tapWith resultStream skip advances reported metric index`() = runBlocking(Dispatchers.Default) {
        val reportedIndices = mutableListOf<Int>()
        val items = cascadeWithContext { ctx ->
            val dep = ctx.lazyValue(key = 110, location = "dep") { "ok" }
            val source = warmStream { emit ->
                for (i in 0 until 6) emit("item-$i")
            }
            val (resultStream, tapStream) = source.tapWith(dep) { _, index, _, _ -> index }
            coroutineScope {
                val tapJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    tapStream.collect { reportedIndices.add(it) }
                }
                val collected = mutableListOf<String>()
                resultStream.skip(3).collect { collected.add(it) }
                tapJob.join()
                collected
            }
        }
        assertEquals(listOf("item-3", "item-4", "item-5"), items)
        assertEquals(listOf(3, 4, 5), reportedIndices, "resultStream.skip(3) must advance tapWith metric index to 3, 4, 5")
    }

    @Test
    fun `BatchGroupScheduler requestAll with empty keys returns emptyMap without invoking batchFn`() = runBlocking(Dispatchers.Default) {
        val batchCalls = AtomicInteger(0)
        val result = cascadeWithContext { ctx ->
            val queue = ctx.batchQueue<Int, String>(
                groupName = "empty-keys-batch",
                windowMs = 500L,
            ) { keys ->
                batchCalls.incrementAndGet()
                keys.associateWith { "v-$it" }
            }
            queue.requestAll(emptyList())
        }
        assertEquals(emptyMap<Int, String>(), result)
        assertEquals(0, batchCalls.get(), "requestAll(emptyList()) must not invoke batchFn")
    }

    @Test
    fun `cascadeGraphInternal seals memoized WarmStreamBlueprints so producer starts`() = runBlocking(Dispatchers.Default) {
        val items = cascadeGraphInternal { ctx ->
            val bp = ctx.memoizeStream(key = 120, location = "sealed-bp") {
                warmStream { emit ->
                    emit("a")
                    emit("b")
                }
            }
            val ticket = bp.registerConsumer()
            ctx.node(
                key = 121,
                location = "drain-bp",
                prefetch = { emptyList() },
                compute = {
                    val out = mutableListOf<String>()
                    val cursor = ticket.openCursor(ctx)
                    try {
                        while (true) {
                            val res = cursor.next()
                            if (res.isDone) break
                            out.add(res.value)
                        }
                    } finally {
                        cursor.close()
                    }
                    out
                },
            )
        }
        assertEquals(listOf("a", "b"), items)
    }

    @Test
    fun `WarmStream take(0) returns empty list without opening upstream blueprint`() = runBlocking(Dispatchers.Default) {
        val factoryCalls = AtomicInteger(0)
        val result = cascadeWithContext { ctx ->
            val bp = ctx.memoizeStream(key = 130, location = "take-zero-bp") {
                factoryCalls.incrementAndGet()
                warmStream { emit -> emit(1) }
            }
            val out = bp.take(0).collectToList()
            ctx.sealBlueprints()
            out
        }
        assertEquals(emptyList<Int>(), result)
        assertEquals(0, factoryCalls.get(), "take(0) must not open upstream blueprint or start producer")
    }

    @Test
    fun `MemoSlot caches non-cancellation exception so second caller does not re-execute`() = runBlocking(Dispatchers.Default) {
        val executions = AtomicInteger(0)
        cascadeWithContext { ctx ->
            val key = MemoizeKey("failFn", listOf(42))
            val firstErr = runCatching {
                val slot1 = ctx.acquireMemoSlot(key)
                assertTrue(slot1.isOwner)
                executions.incrementAndGet()
                val ex = IllegalStateException("permanent-boom")
                ctx.failMemoSlot(slot1, ex)
                throw ex
            }.exceptionOrNull()
            assertTrue(firstErr is IllegalStateException)

            val secondErr = runCatching {
                val slot2 = ctx.acquireMemoSlot(key)
                assertTrue(!slot2.isOwner, "Failed non-cancellation MemoSlot must stay cached")
                slot2.awaitValue()
            }.exceptionOrNull()
            assertTrue(secondErr is IllegalStateException)
        }
        assertEquals(1, executions.get(), "Non-cancellation failure must be cached within the request")
    }

    @Test
    fun `CascadeProfiler distinguishes totalMemoHits from totalMemoMisses`() = runBlocking(Dispatchers.Default) {
        val profiled = cascadeProfiledWithContext { ctx ->
            val key = MemoizeKey("fxRate", listOf("AUD"))
            val s1 = ctx.acquireMemoSlot(key)
            assertTrue(s1.isOwner)
            ctx.completeMemoSlot(s1, 1.55)
            // 2 cache hits after 1 miss
            val s2 = ctx.acquireMemoSlot(key)
            val s3 = ctx.acquireMemoSlot(key)
            assertEquals(1.55, s2.awaitValue())
            assertEquals(1.55, s3.awaitValue())
            1.55
        }
        assertEquals(1, profiled.profile.totalMemoMisses, "Expected exactly 1 memo miss")
        assertEquals(2, profiled.profile.totalMemoHits, "Expected exactly 2 memo hits")
    }

    @Test
    fun `randomAccessStream skip and take prefetches bounded window in parallel and coalesces into 1 quiescent batch`() = runBlocking(Dispatchers.Default) {
        val batchCalls = AtomicInteger(0)
        val fetchedIndices = mutableListOf<Int>()
        val loader = BatchLoader<Int, String>(groupName = "jvmCatalogBatch", windowMs = 60_000L) { indices ->
            batchCalls.incrementAndGet()
            synchronized(fetchedIndices) { fetchedIndices.addAll(indices) }
            delay(50)
            indices.associateWith { "item-$it" }
        }

        lateinit var page: List<String>
        val elapsedMs = measureTimeMillis {
            page = cascadeWithContext {
                randomAccessStream(size = 1_000) { idx ->
                    loader.load(idx)
                }.skip(200).take(6).collectToList()
            }
        }
        assertEquals((200 until 206).map { "item-$it" }, page)
        assertEquals(1, batchCalls.get(), "All 6 entries in bounded take(6) window must coalesce into 1 quiescent batch")
        assertEquals((200 until 206).toList(), fetchedIndices.sorted())
        assertTrue(elapsedMs < 200, "Quiescent batch should flush in ~50ms rather than 6x50ms or 60s window, took ${elapsedMs}ms")
    }

    @Test
    fun `randomAccessStream take beyond size and chained skip-take-skip handle boundaries cleanly`() = runBlocking(Dispatchers.Default) {
        val fetched = AtomicInteger(0)
        val page1 = cascadeWithContext {
            randomAccessStream(size = 10) { idx ->
                fetched.incrementAndGet()
                idx * 10
            }.skip(7).take(10).collectToList()
        }
        assertEquals(listOf(70, 80, 90), page1)
        assertEquals(3, fetched.get(), "take(10) past size=10 must only fetch remaining 3 items")

        fetched.set(0)
        val page2 = cascadeWithContext {
            randomAccessStream(size = 20) { idx ->
                fetched.incrementAndGet()
                idx
            }.skip(5).take(6).skip(2).take(2).collectToList()
        }
        assertEquals(listOf(7, 8), page2)
        assertEquals(2, fetched.get(), "Chained skip(5).take(6).skip(2).take(2) must fuse to exact range [7, 9)")
    }

    @Test
    fun `projectLazyField on PureLazyValue returns PureLazyValue directly without creating a profiler span`() = runBlocking(Dispatchers.Default) {
        val profiled = cascadeProfiledWithContext { ctx ->
            val purePair = pureLazyValue("hello" to 99)
            val projected = projectLazyField(
                source = purePair,
                fieldIndex = 1,
                context = ctx,
                key = 555,
                location = "pure-proj",
                fallbackExtract = { it.second },
            )
            assertTrue(projected is PureLazyValue<Int>, "Expected PureLazyValue fast-path, got ${projected::class.simpleName}")
            projected.await()
        }
        assertEquals(99, profiled.value)
        assertTrue(
            profiled.profile.nodes.none { it.location == "pure-proj" },
            "PureLazyValue projection must not allocate a GraphContext.node profiler span",
        )
    }

    @Test
    fun `CascadeProfiler CPM drag uses self-time so wrapper nodes do not inflate drag over leaf bottlenecks`() = runBlocking(Dispatchers.Default) {
        val profiled = cascadeProfiledWithContext { ctx ->
            val slowLeaf = ctx.lazyValue(key = 601, location = "slowLeaf") {
                delay(60)
                42
            }
            val thinWrapper = ctx.node(
                key = 602,
                location = "thinWrapper",
                prefetch = { listOf(slowLeaf) },
                compute = { slowLeaf.await() + 1 },
            )
            thinWrapper.await()
        }
        assertEquals(43, profiled.value)
        val leafSpan = profiled.profile.nodes.first { it.location == "slowLeaf" }
        val wrapperSpan = profiled.profile.nodes.first { it.location == "thinWrapper" }
        assertTrue(leafSpan.criticalPath, "slowLeaf should be on the critical path")
        assertTrue(leafSpan.dragNanos >= 40_000_000L, "slowLeaf should carry the ~60ms drag, got ${leafSpan.dragNanos / 1_000_000}ms")
        assertTrue(
            wrapperSpan.dragNanos < leafSpan.dragNanos / 2,
            "thinWrapper drag (${wrapperSpan.dragNanos / 1_000_000}ms) must reflect self-time, not slowLeaf's ${leafSpan.dragNanos / 1_000_000}ms",
        )
    }
}
