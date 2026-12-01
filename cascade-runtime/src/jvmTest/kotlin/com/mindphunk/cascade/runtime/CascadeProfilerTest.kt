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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CascadeProfilerTest {

    @Test
    fun `parallel branches identify critical path, positive drag on bottleneck, and positive slack on faster sibling`() = runBlocking(Dispatchers.Default) {
        val result = cascadeProfiledWithContext { ctx ->
            val slow = ctx.lazyValue(key = 116, location = "slowRpc") {
                delay(100L)
                "slow"
            }
            val fast = ctx.lazyValue(key = 117, location = "fastRpc") {
                delay(15L)
                "fast"
            }
            listOf(slow, fast).awaitAll()
        }

        assertEquals(listOf("slow", "fast"), result.value)
        val profile = result.profile
        val slowSpan = profile.nodes.first { it.location == "slowRpc" }
        val fastSpan = profile.nodes.first { it.location == "fastRpc" }

        assertTrue(slowSpan.criticalPath, "slowRpc must be on the critical path")
        assertEquals(0L, slowSpan.slackNanos, "Critical-path node must have 0 slack")
        assertTrue(
            slowSpan.dragNanos >= 40_000_000L,
            "slowRpc drag should reflect gap over fastRpc (~85ms), got ${slowSpan.dragNanos}ns",
        )

        assertFalse(fastSpan.criticalPath, "fastRpc must NOT be on the critical path")
        assertTrue(
            fastSpan.slackNanos >= 40_000_000L,
            "fastRpc must have positive slack (~85ms), got ${fastSpan.slackNanos}ns",
        )
        assertEquals(0L, fastSpan.dragNanos, "Non-critical node must have 0 drag")
        assertTrue(slowSpan.spanId in profile.criticalPathSpanIds)
        assertFalse(fastSpan.spanId in profile.criticalPathSpanIds)
    }

    @Test
    fun `diamond DAG records await dependencies and computes critical path across start, slow, and join`() = runBlocking(Dispatchers.Default) {
        val result = cascadeProfiledWithContext { ctx ->
            val start = ctx.lazyValue(key = 118, location = "start") {
                delay(20L)
                10
            }
            val slow = ctx.lazyValue(key = 119, location = "slowBranch") {
                val base = start.await()
                delay(90L)
                base + 1
            }
            val fast = ctx.lazyValue(key = 120, location = "fastBranch") {
                val base = start.await()
                delay(15L)
                base + 2
            }
            val join = ctx.lazyValue(key = 121, location = "join") {
                val (s, f) = listOf(slow, fast).awaitAll()
                delay(20L)
                s + f
            }
            join.await()
        }

        assertEquals(23, result.value)
        val nodesByName = result.profile.nodes.associateBy { it.location }
        val startSpan = nodesByName.getValue("start")
        val slowSpan = nodesByName.getValue("slowBranch")
        val fastSpan = nodesByName.getValue("fastBranch")
        val joinSpan = nodesByName.getValue("join")

        assertTrue(startSpan.spanId in slowSpan.dependencySpanIds, "slowBranch must depend on start")
        assertTrue(startSpan.spanId in fastSpan.dependencySpanIds, "fastBranch must depend on start")
        assertTrue(slowSpan.spanId in joinSpan.dependencySpanIds, "join must depend on slowBranch")
        assertTrue(fastSpan.spanId in joinSpan.dependencySpanIds, "join must depend on fastBranch")

        assertTrue(startSpan.criticalPath, "start must be on critical path")
        assertTrue(slowSpan.criticalPath, "slowBranch must be on critical path")
        assertTrue(joinSpan.criticalPath, "join must be on critical path")
        assertFalse(fastSpan.criticalPath, "fastBranch must be off critical path")
        assertTrue(fastSpan.slackNanos > 0L, "fastBranch must have positive slack")
        assertTrue(startSpan.dragNanos > 0L, "start must have positive drag")
        assertTrue(joinSpan.dragNanos > 0L, "join must have positive drag")
    }

    @Test
    fun `profiler records quiescent batch rounds and exports valid Perfetto JSON with flow arrows and escaping`() = runBlocking(Dispatchers.Default) {
        val loader = BatchLoader<String, String>(groupName = "users\"batch", windowMs = 60_000L) { ids ->
            delay(15L)
            ids.associateWith { "U-$it" }
        }

        val result = cascadeProfiledWithContext { ctx ->
            val u1 = ctx.lazyValue(key = 122, location = "load\"u1\"") { loader.load("u1") }
            val u2 = ctx.lazyValue(key = 123, location = "load\\u2") { loader.load("u2") }
            val u3 = ctx.lazyValue(key = 124, location = "load_u3") { loader.load("u3") }
            listOf(u1, u2, u3).awaitAll()
        }

        assertEquals(listOf("U-u1", "U-u2", "U-u3"), result.value)
        val profile = result.profile
        assertEquals(1, profile.totalBatchRounds)
        val round = profile.batchRounds.single()
        assertEquals("users\"batch", round.groupName)
        assertEquals(3, round.keyCount)
        assertEquals(BatchFlushReason.QUIESCENT, round.flushReason)
        assertEquals(ProfileSpanStatus.OK, round.status)
        assertEquals(3, round.callerSpanIds.size)

        val json = profile.toPerfettoJson()
        assertTrue(json.startsWith("{\"displayTimeUnit\":\"ms\",\"traceEvents\":["))
        assertTrue(json.endsWith("]}"))
        assertTrue(json.contains("\"Cascade DAG Nodes\""))
        assertTrue(json.contains("\"Critical Path\""))
        assertTrue(json.contains("\"Batch Rounds\""))
        assertTrue(json.contains("\"Memoize Cache\""))
        assertTrue(json.contains("\"flushReason\":\"QUIESCENT\""))
        assertFalse(json.contains("\"ph\":\"s\""), "Async track export must not emit unbound ph='s' flow events")
        assertFalse(json.contains("\"ph\":\"f\""), "Async track export must not emit unbound ph='f' flow events")

        val flowJson = profile.toPerfettoFlowJson()
        assertTrue(flowJson.contains("\"ph\":\"X\""))
        assertTrue(flowJson.contains("\"ph\":\"s\""))
        assertTrue(flowJson.contains("\"ph\":\"f\""))
        // Escaped quotes and backslashes must not break JSON
        assertTrue(json.contains("load\\\"u1\\\""))
        assertTrue(json.contains("load\\\\u2"))

        val summary = profile.formatSummary()
        assertTrue(summary.contains("Cascade Profile:"))
        assertTrue(summary.contains("[*]"))
    }

    @Test
    fun `onProfile callback still delivers report with FAILED status when a node throws`() = runBlocking(Dispatchers.Default) {
        var captured: CascadeProfileReport? = null
        assertFailsWith<CascadeExecutionException> {
            cascadeWithContext(onProfile = { captured = it }) { ctx ->
                val failing = ctx.lazyValue(key = 125, location = "boomNode") {
                    error("simulated failure")
                }
                failing.await()
            }
        }

        val report = assertNotNull(captured, "onProfile must still be invoked when graph fails")
        val boom = report.nodes.first { it.location == "boomNode" }
        assertEquals(ProfileSpanStatus.FAILED, boom.status)
        val root = report.nodes.first { it.spanId == 0 }
        assertEquals(ProfileSpanStatus.FAILED, root.status)
    }

    @Test
    fun `toPerfettoJson emits balanced async b-e events with zero overlapping complete X events`() = runBlocking(Dispatchers.Default) {
        val profiled = cascadeProfiledWithContext { ctx ->
            val nodes = (1..6).map { i ->
                ctx.lazyValue(key = i, location = "parallel-$i") {
                    delay(20L + (i % 3) * 15L)
                    i
                }
            }
            nodes.awaitAll().sum()
        }
        assertEquals(21, profiled.value)
        val json = profiled.profile.toPerfettoJson()
        assertTrue(!json.contains("\"ph\":\"X\""), "Async b/e tracks should not emit overlapping ph='X' complete events")

        val bRegex = Regex("""\{"name":"[^"]*","cat":"[^"]*","ph":"b","id":"([^"]+)","pid":1,"ts":(\d+)""")
        val eRegex = Regex("""\{"name":"[^"]*","cat":"[^"]*","ph":"e","id":"([^"]+)","pid":1,"ts":(\d+)""")
        val begins = bRegex.findAll(json).associate { it.groupValues[1] to it.groupValues[2].toLong() }
        val ends = eRegex.findAll(json).associate { it.groupValues[1] to it.groupValues[2].toLong() }
        assertTrue(begins.isNotEmpty(), "Expected async 'b' events in Perfetto JSON")
        assertEquals(begins.keys, ends.keys, "Every async 'b' event must have a matching 'e' event")
        for ((id, startUs) in begins) {
            val endUs = ends.getValue(id)
            assertTrue(endUs > startUs, "Expected endUs ($endUs) > startUs ($startUs) for async span $id")
        }
    }

    @Test
    fun `toPerfettoFlowJson packs non-overlapping lanes and encloses every flow event strictly inside its slice`() = runBlocking(Dispatchers.Default) {
        val loader = BatchLoader<String, String>(groupName = "flow-batch", windowMs = 60_000L) { ids ->
            delay(15L)
            ids.associateWith { "V-$it" }
        }
        val profiled = cascadeProfiledWithContext { ctx ->
            val items = (1..5).map { i ->
                ctx.lazyValue(key = i, location = "fetchItem$i") {
                    loader.load("k$i")
                }
            }
            val joined = ctx.lazyValue(key = 100, location = "combineItems") {
                items.awaitAll().joinToString(",")
            }
            joined.await()
        }

        val flowJson = profiled.profile.toPerfettoFlowJson()
        val xRegex = Regex("""\{"name":"[^"]*","cat":"[^"]*","ph":"X","pid":1,"tid":(\d+),"ts":(\d+),"dur":(\d+)""")
        val slicesByTid = HashMap<Int, MutableList<Pair<Long, Long>>>()
        for (m in xRegex.findAll(flowJson)) {
            val tid = m.groupValues[1].toInt()
            val ts = m.groupValues[2].toLong()
            val dur = m.groupValues[3].toLong()
            assertTrue(dur >= 1L)
            slicesByTid.getOrPut(tid) { mutableListOf() }.add(ts to (ts + dur))
        }
        assertTrue(slicesByTid.isNotEmpty(), "Expected ph='X' slices in flow JSON")

        // Verify zero overlapping slices on every virtual thread lane (zero slice_spill_overlapping_complete_event)
        for ((tid, intervals) in slicesByTid) {
            val sorted = intervals.sortedBy { it.first }
            for (i in 1 until sorted.size) {
                assertTrue(
                    sorted[i - 1].second <= sorted[i].first,
                    "Overlapping slices on tid=$tid: ${sorted[i - 1]} vs ${sorted[i]}",
                )
            }
        }

        // Verify EVERY flow event ('s' and 'f') is enclosed by an X slice on its exact tid (zero flow_no_enclosing_slice)
        val flowRegex = Regex("""\{"name":"[^"]*","cat":"[^"]*","ph":"([sf])"(?:,"bp":"e")?,"id":(\d+),"pid":1,"tid":(\d+),"ts":(\d+)\}""")
        val startsById = HashMap<Int, Long>()
        var flowCount = 0
        for (m in flowRegex.findAll(flowJson)) {
            flowCount++
            val ph = m.groupValues[1]
            val id = m.groupValues[2].toInt()
            val tid = m.groupValues[3].toInt()
            val ts = m.groupValues[4].toLong()
            val intervals = slicesByTid[tid]
            assertNotNull(intervals, "Flow $ph id=$id references tid=$tid with no X slices")
            val enclosed = intervals.any { (start, end) -> ts in start..end }
            assertTrue(enclosed, "Flow $ph id=$id at ts=$ts on tid=$tid has no enclosing slice in $intervals")
            if (ph == "s") {
                startsById[id] = ts
            } else {
                val startTs = startsById[id]
                assertNotNull(startTs, "Flow finish id=$id missing start")
                assertTrue(ts >= startTs, "Flow finish ts=$ts < start ts=$startTs for id=$id")
            }
        }
        assertTrue(flowCount >= 10, "Expected dependency and batch flow events, got $flowCount")
    }

    @Test
    fun `toInteractiveHtml embeds profile data and interactive DAG controls`() = runBlocking(Dispatchers.Default) {
        val profiled = cascadeProfiledWithContext { ctx ->
            val a = ctx.lazyValue(key = 1, location = "loadUser") { "u1" }
            val b = ctx.lazyValue(key = 2, location = "buildCard") { a.await() + "-card" }
            b.await()
        }
        val html = profiled.profile.toInteractiveHtml(title = "Test DAG")
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<title>Test DAG</title>"))
        assertTrue(html.contains("loadUser"))
        assertTrue(html.contains("buildCard"))
        assertTrue(html.contains("id=\"dag-svg\""))
        assertTrue(html.contains("toggle-internal"))
    }
}
