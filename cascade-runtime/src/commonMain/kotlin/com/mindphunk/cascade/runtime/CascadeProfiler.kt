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

import kotlin.concurrent.Volatile

/**
 * Outcome status for a profiled Cascade node or batch round.
 */
public enum class ProfileSpanStatus {
    OK,
    FAILED,
    CANCELLED,
}

/**
 * Reason a [BatchGroupScheduler] round was flushed.
 */
public enum class BatchFlushReason {
    /** Flushed immediately when all active tracked graph tasks reached quiescence. */
    QUIESCENT,

    /** Flushed by the `windowMs` fallback timer while other branches were active. */
    TIMER_FALLBACK,
}

/**
 * Per-node profiling span with critical-path, slack, and drag attribution.
 */
public data class ProfileNodeSpan(
    public val spanId: Int,
    public val parentSpanId: Int?,
    public val location: String,
    public val startNanos: Long,
    public val endNanos: Long,
    public val durationNanos: Long,
    public val status: ProfileSpanStatus,
    public val dependencySpanIds: List<Int>,
    public val criticalPath: Boolean,
    public val slackNanos: Long,
    public val dragNanos: Long,
    public val batchRounds: Int,
)

/**
 * Profiled batch execution round recorded by [BatchGroupScheduler].
 */
public data class ProfileBatchRound(
    public val roundId: Int,
    public val groupName: String,
    public val startNanos: Long,
    public val endNanos: Long,
    public val durationNanos: Long,
    public val keyCount: Int,
    public val flushReason: BatchFlushReason,
    public val status: ProfileSpanStatus,
    public val callerSpanIds: List<Int>,
)

/**
 * Per-request `@Memoize` cache hit or miss event.
 */
public data class ProfileMemoEvent(
    public val functionId: String,
    public val hit: Boolean,
    public val timestampNanos: Long,
)

/**
 * Return wrapper for [cascadeProfiled] pairing the graph's result with its [CascadeProfileReport].
 */
public data class CascadeProfiledResult<out T>(
    public val value: T,
    public val profile: CascadeProfileReport,
)

/**
 * Structured execution profile for a single Cascade graph run, including per-node timings,
 * batch rounds, memoization hit/miss counts, critical-path slack/drag analysis, and
 * Chrome Trace Event / Perfetto JSON export (`ui.perfetto.dev`).
 */
public data class CascadeProfileReport(
    public val totalDurationNanos: Long,
    public val nodes: List<ProfileNodeSpan>,
    public val batchRounds: List<ProfileBatchRound>,
    public val memoEvents: List<ProfileMemoEvent>,
    public val criticalPathSpanIds: List<Int>,
    public val totalMemoHits: Int,
    public val totalMemoMisses: Int,
    public val totalBatchRounds: Int,
) {
    /**
     * Exports this profile as Chrome Trace Event JSON directly loadable in Perfetto (`ui.perfetto.dev`)
     * or `chrome://tracing`, including dedicated tracks for DAG nodes, the critical path, batch rounds,
     * memoization events, and clickable dependency flow arrows.
     */
    public fun toPerfettoJson(): String {
        val sb = StringBuilder(1024)
        sb.append("{\"displayTimeUnit\":\"ms\",\"traceEvents\":[")
        var first = true

        fun appendEvent(json: String) {
            if (!first) sb.append(',')
            first = false
            sb.append(json)
        }

        // Greedy microsecond-resolution lane packing ensures no two 'X' slices partially overlap
        // on the same tid track (preventing Perfetto's slice_spill_overlapping_complete_event warning).
        fun <E> assignLanes(
            items: List<E>,
            baseTid: Int,
            startUsOf: (E) -> Long,
            durUsOf: (E) -> Long,
        ): Pair<Map<E, Int>, Int> {
            val sorted = items.sortedWith(compareBy<E> { startUsOf(it) }.thenBy { durUsOf(it) })
            val laneEnds = ArrayList<Long>()
            val assigned = HashMap<E, Int>(items.size)
            for (item in sorted) {
                val ts = startUsOf(item)
                val end = ts + durUsOf(item)
                var chosen = -1
                for (i in laneEnds.indices) {
                    if (laneEnds[i] <= ts) {
                        chosen = i
                        laneEnds[i] = end
                        break
                    }
                }
                if (chosen < 0) {
                    chosen = laneEnds.size
                    laneEnds.add(end)
                }
                assigned[item] = baseTid + chosen
            }
            return assigned to maxOf(1, laneEnds.size)
        }

        val nodeTsUs = nodes.associate { it.spanId to (it.startNanos / 1_000L) }
        val nodeDurUs = nodes.associate { it.spanId to maxOf(1L, it.durationNanos / 1_000L) }
        val (nodeLaneByNode, nodeLaneCount) = assignLanes(
            items = nodes,
            baseTid = 1000,
            startUsOf = { nodeTsUs.getValue(it.spanId) },
            durUsOf = { nodeDurUs.getValue(it.spanId) },
        )
        val nodeTidById = nodeLaneByNode.entries.associate { it.key.spanId to it.value }

        val criticalNodes = nodes.filter { it.criticalPath }
        val (critLaneByNode, critLaneCount) = assignLanes(
            items = criticalNodes,
            baseTid = 2000,
            startUsOf = { nodeTsUs.getValue(it.spanId) },
            durUsOf = { nodeDurUs.getValue(it.spanId) },
        )

        val (batchLaneByRound, batchLaneCount) = assignLanes(
            items = batchRounds,
            baseTid = 3000,
            startUsOf = { it.startNanos / 1_000L },
            durUsOf = { maxOf(1L, it.durationNanos / 1_000L) },
        )

        // Process & thread metadata
        appendEvent("""{"name":"process_name","ph":"M","pid":1,"tid":0,"args":{"name":"Cascade Graph"}}""")
        for (i in 0 until nodeLaneCount) {
            val tid = 1000 + i
            val label = if (i == 0) "Cascade DAG Nodes" else "Cascade DAG Nodes #${i + 1}"
            appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":$tid,"args":{"name":"$label"}}""")
            appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":$tid,"args":{"sort_index":$tid}}""")
        }
        for (i in 0 until critLaneCount) {
            val tid = 2000 + i
            val label = if (i == 0) "Critical Path" else "Critical Path #${i + 1}"
            appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":$tid,"args":{"name":"$label"}}""")
            appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":$tid,"args":{"sort_index":$tid}}""")
        }
        for (i in 0 until batchLaneCount) {
            val tid = 3000 + i
            val label = if (i == 0) "Batch Rounds" else "Batch Rounds #${i + 1}"
            appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":$tid,"args":{"name":"$label"}}""")
            appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":$tid,"args":{"sort_index":$tid}}""")
        }
        appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":4000,"args":{"name":"Memoize Cache"}}""")
        appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":4000,"args":{"sort_index":4000}}""")

        val nodeById = nodes.associateBy { it.spanId }

        // DAG nodes packed onto non-overlapping lanes (+ Critical Path mirror lanes)
        for (node in nodes) {
            val tsUs = nodeTsUs.getValue(node.spanId)
            val durUs = nodeDurUs.getValue(node.spanId)
            val tid = nodeTidById.getValue(node.spanId)
            val depsJson = node.dependencySpanIds.joinToString(prefix = "[", postfix = "]")
            val argsJson = buildString {
                append("{")
                append("\"spanId\":").append(node.spanId)
                append(",\"status\":\"").append(node.status.name).append('"')
                append(",\"criticalPath\":").append(node.criticalPath)
                append(",\"slackUs\":").append(node.slackNanos / 1_000L)
                append(",\"dragUs\":").append(node.dragNanos / 1_000L)
                append(",\"batchRounds\":").append(node.batchRounds)
                append(",\"dependencies\":").append(depsJson)
                append("}")
            }
            val escapedName = escapeJson(node.location)
            appendEvent(
                """{"name":"$escapedName","cat":"cascade.node","ph":"X","pid":1,"tid":$tid,"ts":$tsUs,"dur":$durUs,"args":$argsJson}""",
            )
            if (node.criticalPath) {
                val critTid = critLaneByNode.getValue(node)
                appendEvent(
                    """{"name":"$escapedName","cat":"cascade.critical","ph":"X","pid":1,"tid":$critTid,"ts":$tsUs,"dur":$durUs,"args":$argsJson}""",
                )
            }
        }

        // Flow arrows connecting dependency -> consumer across their assigned lanes
        var flowId = 1
        for (consumer in nodes) {
            val consumerTid = nodeTidById.getValue(consumer.spanId)
            val consumerStartUs = nodeTsUs.getValue(consumer.spanId)
            val consumerEndUs = consumerStartUs + nodeDurUs.getValue(consumer.spanId)
            for (depId in consumer.dependencySpanIds) {
                val dep = nodeById[depId] ?: continue
                val depTid = nodeTidById[depId] ?: continue
                val depEndUs = nodeTsUs.getValue(depId) + nodeDurUs.getValue(depId)
                val endUs = maxOf(consumerStartUs, minOf(depEndUs, consumerEndUs))
                val edgeName = escapeJson("${dep.location} -> ${consumer.location}")
                appendEvent(
                    """{"name":"$edgeName","cat":"cascade.dep","ph":"s","id":$flowId,"pid":1,"tid":$depTid,"ts":$depEndUs}""",
                )
                appendEvent(
                    """{"name":"$edgeName","cat":"cascade.dep","ph":"f","bp":"e","id":$flowId,"pid":1,"tid":$consumerTid,"ts":$endUs}""",
                )
                flowId++
            }
        }

        // Batch rounds packed onto non-overlapping lanes
        for (round in batchRounds) {
            val tsUs = round.startNanos / 1_000L
            val durUs = maxOf(1L, round.durationNanos / 1_000L)
            val tid = batchLaneByRound.getValue(round)
            val callersJson = round.callerSpanIds.joinToString(prefix = "[", postfix = "]")
            val name = escapeJson("Batch[${round.groupName}] (${round.keyCount} keys)")
            val groupEsc = escapeJson(round.groupName)
            appendEvent(
                """{"name":"$name","cat":"cascade.batch","ph":"X","pid":1,"tid":$tid,"ts":$tsUs,"dur":$durUs,"args":{"roundId":${round.roundId},"groupName":"$groupEsc","keyCount":${round.keyCount},"flushReason":"${round.flushReason.name}","status":"${round.status.name}","callerSpanIds":$callersJson}}""",
            )
        }

        // Memoize cache events
        for (memo in memoEvents) {
            val tsUs = memo.timestampNanos / 1_000L
            val label = if (memo.hit) "HIT" else "MISS"
            val name = escapeJson("Memo $label: ${memo.functionId}")
            val fnEsc = escapeJson(memo.functionId)
            appendEvent(
                """{"name":"$name","cat":"cascade.memo","ph":"i","s":"t","pid":1,"tid":4000,"ts":$tsUs,"args":{"functionId":"$fnEsc","hit":${memo.hit}}}""",
            )
        }

        sb.append("]}")
        return sb.toString()
    }

    /**
     * Formats a concise human-readable critical-path and per-node summary table.
     */
    public fun formatSummary(): String = buildString {
        appendLine(
            "Cascade Profile: total=${totalDurationNanos / 1_000_000.0}ms | " +
                "nodes=${nodes.size} | batches=$totalBatchRounds | " +
                "memoHits=$totalMemoHits | memoMisses=$totalMemoMisses",
        )
        for (node in nodes) {
            val cpFlag = if (node.criticalPath) "*" else " "
            appendLine(
                " [$cpFlag] #${node.spanId} ${node.location}: " +
                    "dur=${node.durationNanos / 1_000L}us, " +
                    "slack=${node.slackNanos / 1_000L}us, " +
                    "drag=${node.dragNanos / 1_000L}us, " +
                    "status=${node.status}",
            )
        }
    }
}

private fun escapeJson(value: String): String {
    val sb = StringBuilder(value.length)
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")

            '\\' -> sb.append("\\\\")

            '\b' -> sb.append("\\b")

            '\u000C' -> sb.append("\\f")

            '\n' -> sb.append("\\n")

            '\r' -> sb.append("\\r")

            '\t' -> sb.append("\\t")

            else -> if (ch.code < 0x20) {
                sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            } else {
                sb.append(ch)
            }
        }
    }
    return sb.toString()
}

/**
 * Thread-safe per-request collector attached to [DefaultGraphContext] only when profiling is enabled.
 */
internal class CascadeProfileCollector {
    private val originNanos: Long = monotonicTimeNanos()
    private val spanSeq = CascadeAtomicInt(0)
    private val batchSeq = CascadeAtomicInt(0)

    private class MutableNodeRecord(
        val spanId: Int,
        val parentSpanId: Int?,
        val location: String,
        val startNanos: Long,
    ) {
        @Volatile
        var endNanos: Long = startNanos

        @Volatile
        var status: ProfileSpanStatus = ProfileSpanStatus.OK

        val dependencies = CascadeConcurrentSet<Int>()
        val batchRounds = CascadeAtomicInt(0)
    }

    private val nodeRecords = CascadeConcurrentMap<Int, MutableNodeRecord>()
    private val batchRecords = CascadeCopyOnWriteList<ProfileBatchRound>()
    private val memoRecords = CascadeCopyOnWriteList<ProfileMemoEvent>()

    private fun relativeNanos(): Long = maxOf(0L, monotonicTimeNanos() - originNanos)

    fun startNodeSpan(location: String, parentSpanId: Int?): Int {
        val id = spanSeq.getAndIncrement()
        val now = relativeNanos()
        nodeRecords[id] = MutableNodeRecord(
            spanId = id,
            parentSpanId = parentSpanId,
            location = location,
            startNanos = now,
        )
        return id
    }

    fun finishNodeSpan(spanId: Int, status: ProfileSpanStatus) {
        val rec = nodeRecords[spanId] ?: return
        rec.endNanos = maxOf(rec.startNanos, relativeNanos())
        rec.status = status
    }

    fun recordDependency(consumerSpanId: Int, dependencySpanId: Int) {
        if (consumerSpanId == dependencySpanId) return
        nodeRecords[consumerSpanId]?.dependencies?.add(dependencySpanId)
    }

    fun recordMemoEvent(functionId: String, hit: Boolean) {
        memoRecords.add(
            ProfileMemoEvent(
                functionId = functionId,
                hit = hit,
                timestampNanos = relativeNanos(),
            ),
        )
    }

    fun startBatchTimestamp(): Long = relativeNanos()

    fun finishBatchRound(
        groupName: String,
        startNanos: Long,
        keyCount: Int,
        flushReason: BatchFlushReason,
        status: ProfileSpanStatus,
        callerSpanIds: List<Int>,
    ) {
        val endNanos = maxOf(startNanos, relativeNanos())
        val uniqueCallers = callerSpanIds.distinct().sorted()
        for (callerId in uniqueCallers) {
            nodeRecords[callerId]?.batchRounds?.incrementAndGet()
        }
        batchRecords.add(
            ProfileBatchRound(
                roundId = batchSeq.incrementAndGet(),
                groupName = groupName,
                startNanos = startNanos,
                endNanos = endNanos,
                durationNanos = endNanos - startNanos,
                keyCount = keyCount,
                flushReason = flushReason,
                status = status,
                callerSpanIds = uniqueCallers,
            ),
        )
    }

    /**
     * Builds the final [CascadeProfileReport] with exact DAG critical-path, slack, and drag metrics.
     */
    fun buildReport(): CascadeProfileReport {
        val totalDuration = relativeNanos()
        val records = nodeRecords.valuesSnapshot().sortedBy { it.spanId }

        // Build adjacency lists for work nodes (excluding root span 0 from CPM makespan so parallel
        // children compete directly against each other rather than being masked by root's container duration).
        val workNodes = records.filter { it.spanId != 0 }
        val workIds = workNodes.map { it.spanId }.toSet()
        val durationById = HashMap<Int, Long>(workNodes.size)
        val depsById = HashMap<Int, List<Int>>(workNodes.size)
        val dependentsById = HashMap<Int, MutableList<Int>>(workNodes.size)

        val recordById = workNodes.associateBy { it.spanId }
        for (rec in workNodes) {
            val validDeps = rec.dependencies.snapshot().filter { it in workIds }.sorted()
            depsById[rec.spanId] = validDeps
            dependentsById.getOrPut(rec.spanId) { mutableListOf() }
            durationById[rec.spanId] = computeSelfDurationNanos(rec, validDeps, recordById)
        }
        for ((consumerId, deps) in depsById) {
            for (depId in deps) {
                dependentsById.getOrPut(depId) { mutableListOf() }.add(consumerId)
            }
        }

        val topoOrder = topologicalSort(workNodes.map { it.spanId }, depsById, dependentsById)

        // Forward pass: earliest start (ES) & earliest finish (EF)
        val es = HashMap<Int, Long>(topoOrder.size)
        val ef = HashMap<Int, Long>(topoOrder.size)
        var dagMakespan = 0L
        for (id in topoOrder) {
            val deps = depsById[id].orEmpty()
            val earliestStart = deps.maxOfOrNull { ef[it] ?: 0L } ?: 0L
            val earliestFinish = earliestStart + (durationById[id] ?: 0L)
            es[id] = earliestStart
            ef[id] = earliestFinish
            if (earliestFinish > dagMakespan) {
                dagMakespan = earliestFinish
            }
        }

        // Backward pass: latest finish (LF), latest start (LS), and slack (LS - ES)
        val lf = HashMap<Int, Long>(topoOrder.size)
        val ls = HashMap<Int, Long>(topoOrder.size)
        val slackById = HashMap<Int, Long>(topoOrder.size)
        for (id in topoOrder.asReversed()) {
            val dependents = dependentsById[id].orEmpty()
            val latestFinish = if (dependents.isEmpty()) {
                dagMakespan
            } else {
                dependents.minOf { ls[it] ?: dagMakespan }
            }
            val latestStart = latestFinish - (durationById[id] ?: 0L)
            lf[id] = latestFinish
            ls[id] = latestStart
            slackById[id] = maxOf(0L, latestStart - (es[id] ?: 0L))
        }

        // Critical nodes have slack == 0 (when makespan > 0)
        val criticalSet = HashSet<Int>()
        val dragById = HashMap<Int, Long>(topoOrder.size)
        for (id in topoOrder) {
            val slack = slackById[id] ?: 0L
            val isCritical = dagMakespan > 0L && slack == 0L
            if (isCritical) {
                criticalSet.add(id)
                // Exact CPM drag: makespan(full) - makespan(with duration[id] = 0)
                val reducedMakespan = computeMakespanWithZeroedNode(topoOrder, depsById, durationById, zeroedId = id)
                dragById[id] = maxOf(0L, dagMakespan - reducedMakespan)
            } else {
                dragById[id] = 0L
            }
        }

        val finalNodes = records.map { rec ->
            val isRoot = rec.spanId == 0
            val dur = maxOf(0L, rec.endNanos - rec.startNanos)
            val isCritical = if (isRoot) workNodes.isEmpty() else rec.spanId in criticalSet
            val slack = if (isRoot) 0L else (slackById[rec.spanId] ?: 0L)
            val drag = if (isRoot) {
                if (workNodes.isEmpty()) dur else 0L
            } else {
                dragById[rec.spanId] ?: 0L
            }
            ProfileNodeSpan(
                spanId = rec.spanId,
                parentSpanId = rec.parentSpanId,
                location = rec.location,
                startNanos = rec.startNanos,
                endNanos = rec.endNanos,
                durationNanos = dur,
                status = rec.status,
                dependencySpanIds = rec.dependencies.snapshot().sorted(),
                criticalPath = isCritical,
                slackNanos = slack,
                dragNanos = drag,
                batchRounds = rec.batchRounds.get(),
            )
        }

        val criticalPathIds = topoOrder.filter { it in criticalSet }
        val memos = memoRecords.toList()
        val batches = batchRecords.toList()
        return CascadeProfileReport(
            totalDurationNanos = maxOf(totalDuration, finalNodes.maxOfOrNull { it.endNanos } ?: 0L),
            nodes = finalNodes,
            batchRounds = batches,
            memoEvents = memos,
            criticalPathSpanIds = criticalPathIds,
            totalMemoHits = memos.count { it.hit },
            totalMemoMisses = memos.count { !it.hit },
            totalBatchRounds = batches.size,
        )
    }

    private fun topologicalSort(
        nodeIds: List<Int>,
        depsById: Map<Int, List<Int>>,
        dependentsById: Map<Int, List<Int>>,
    ): List<Int> {
        val inDegree = HashMap<Int, Int>(nodeIds.size)
        val queue = ArrayDeque<Int>()
        for (id in nodeIds) {
            val deg = depsById[id]?.size ?: 0
            inDegree[id] = deg
            if (deg == 0) {
                queue.addLast(id)
            }
        }
        val order = ArrayList<Int>(nodeIds.size)
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            order.add(u)
            for (v in dependentsById[u].orEmpty()) {
                val nextDeg = (inDegree[v] ?: 0) - 1
                inDegree[v] = nextDeg
                if (nextDeg == 0) {
                    queue.addLast(v)
                }
            }
        }
        // Fallback for any unexpected cycle (defensive; Cascade enforces DAGs statically)
        if (order.size < nodeIds.size) {
            for (id in nodeIds) {
                if (id !in order) order.add(id)
            }
        }
        return order
    }

    private fun computeSelfDurationNanos(
        rec: MutableNodeRecord,
        deps: List<Int>,
        recordById: Map<Int, MutableNodeRecord>,
    ): Long {
        val inclusive = maxOf(0L, rec.endNanos - rec.startNanos)
        if (inclusive == 0L || deps.isEmpty()) return inclusive
        val clipped = ArrayList<Pair<Long, Long>>(deps.size)
        for (depId in deps) {
            val dep = recordById[depId] ?: continue
            val s = maxOf(rec.startNanos, dep.startNanos)
            val e = minOf(rec.endNanos, dep.endNanos)
            if (e > s) {
                clipped.add(s to e)
            }
        }
        if (clipped.isEmpty()) return inclusive
        clipped.sortBy { it.first }
        var waitedNanos = 0L
        var curStart = clipped[0].first
        var curEnd = clipped[0].second
        for (i in 1 until clipped.size) {
            val (s, e) = clipped[i]
            if (s <= curEnd) {
                if (e > curEnd) curEnd = e
            } else {
                waitedNanos += curEnd - curStart
                curStart = s
                curEnd = e
            }
        }
        waitedNanos += curEnd - curStart
        return maxOf(0L, inclusive - waitedNanos)
    }

    private fun computeMakespanWithZeroedNode(
        topoOrder: List<Int>,
        depsById: Map<Int, List<Int>>,
        durationById: Map<Int, Long>,
        zeroedId: Int,
    ): Long {
        val ef = HashMap<Int, Long>(topoOrder.size)
        var maxFinish = 0L
        for (id in topoOrder) {
            val start = depsById[id].orEmpty().maxOfOrNull { ef[it] ?: 0L } ?: 0L
            val dur = if (id == zeroedId) 0L else (durationById[id] ?: 0L)
            val finish = start + dur
            ef[id] = finish
            if (finish > maxFinish) {
                maxFinish = finish
            }
        }
        return maxFinish
    }
}
