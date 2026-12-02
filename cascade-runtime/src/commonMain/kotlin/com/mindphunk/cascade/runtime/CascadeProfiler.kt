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
     * Exports this profile as Chrome Trace Event JSON using nestable async tracks (`ph: "b"` / `"e"`)
     * directly loadable in Perfetto (`ui.perfetto.dev`) with zero overlapping-slice warnings and zero
     * unbound flow errors.
     *
     * By default ([includeInternalNodes] = `false`), synthetic compiler wrappers (`memo:*`, `#fieldN`,
     * `<get-*>`, `<destruct>`, `#branch`, `<anonymous>#return`) are omitted and their edges are
     * transitively contracted so the trace focuses on real functions, leaves, and batch rounds.
     * Pass `includeInternalNodes = true` to include every low-level DAG node.
     */
    public fun toPerfettoJson(includeInternalNodes: Boolean = false): String {
        val sb = StringBuilder(1024)
        sb.append("{\"displayTimeUnit\":\"ms\",\"traceEvents\":[")
        var first = true

        fun appendEvent(json: String) {
            if (!first) sb.append(',')
            first = false
            sb.append(json)
        }

        appendEvent("""{"name":"process_name","ph":"M","pid":1,"tid":0,"args":{"name":"Cascade Graph"}}""")
        appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":4,"args":{"name":"Memoize Cache"}}""")

        val (selectedNodes, depsById) = selectNodesAndContractEdges(includeInternalNodes)

        // Batch rounds first so the real I/O waterfall is immediately visible at the top
        for (round in batchRounds) {
            val startUs = round.startNanos / 1_000L
            val endUs = startUs + maxOf(1L, round.durationNanos / 1_000L)
            val callersJson = round.callerSpanIds.joinToString(prefix = "[", postfix = "]")
            val name = escapeJsonString("Batch[${round.groupName}] (${round.keyCount} keys)")
            val groupEsc = escapeJsonString(round.groupName)
            val batchId = "batch-${round.roundId}"
            appendEvent(
                """{"name":"$name","cat":"Batch Rounds","ph":"b","id":"$batchId","pid":1,"ts":$startUs,"args":{"roundId":${round.roundId},"groupName":"$groupEsc","keyCount":${round.keyCount},"flushReason":"${round.flushReason.name}","status":"${round.status.name}","callerSpanIds":$callersJson}}""",
            )
            appendEvent(
                """{"name":"$name","cat":"Batch Rounds","ph":"e","id":"$batchId","pid":1,"ts":$endUs}""",
            )
        }

        // DAG nodes as nestable async events (ph="b"/"e") under collapsible tracks.
        // Flow events (ph="s"/"f") are intentionally omitted in async mode because Chrome Trace Event
        // flow events only bind to synchronous thread-track slices; use toPerfettoFlowJson() for
        // clickable dependency flow arrows.
        for (node in selectedNodes) {
            val startUs = node.startNanos / 1_000L
            val endUs = startUs + maxOf(1L, node.durationNanos / 1_000L)
            val depsJson = depsById[node.spanId].orEmpty().joinToString(prefix = "[", postfix = "]")
            val argsJson = buildNodeArgsJson(node, depsJson)
            val escapedName = escapeJsonString(node.location)
            val asyncId = "node-${node.spanId}"
            appendEvent(
                """{"name":"$escapedName","cat":"Cascade DAG Nodes","ph":"b","id":"$asyncId","pid":1,"ts":$startUs,"args":$argsJson}""",
            )
            appendEvent(
                """{"name":"$escapedName","cat":"Cascade DAG Nodes","ph":"e","id":"$asyncId","pid":1,"ts":$endUs}""",
            )
            if (node.criticalPath) {
                val critId = "crit-${node.spanId}"
                appendEvent(
                    """{"name":"$escapedName","cat":"Critical Path","ph":"b","id":"$critId","pid":1,"ts":$startUs,"args":$argsJson}""",
                )
                appendEvent(
                    """{"name":"$escapedName","cat":"Critical Path","ph":"e","id":"$critId","pid":1,"ts":$endUs}""",
                )
            }
        }

        appendMemoInstantEvents(::appendEvent)

        sb.append("]}")
        return sb.toString()
    }

    /**
     * Exports this profile as Chrome Trace Event JSON using non-overlapping virtual thread lanes
     * (`ph: "X"`) so Perfetto renders real clickable dependency flow arrows (`ph: "s"` / `"f"`)
     * between DAG nodes and batch rounds with zero `slice_spill_overlapping_complete_event` warnings
     * and zero `flow_no_enclosing_slice` errors.
     */
    public fun toPerfettoFlowJson(includeInternalNodes: Boolean = false): String {
        val sb = StringBuilder(2048)
        sb.append("{\"displayTimeUnit\":\"ms\",\"traceEvents\":[")
        var first = true

        fun appendEvent(json: String) {
            if (!first) sb.append(',')
            first = false
            sb.append(json)
        }

        appendEvent("""{"name":"process_name","ph":"M","pid":1,"tid":0,"args":{"name":"Cascade Graph (Flow Lanes)"}}""")

        val (selectedNodes, depsById) = selectNodesAndContractEdges(includeInternalNodes)

        // 1. Pack Batch Rounds into non-overlapping lanes (tid = 10 + lane)
        val batchLaneEnds = ArrayList<Long>()
        val batchPlacement = HashMap<Int, Triple<Int, Long, Long>>(batchRounds.size)
        val sortedBatches = batchRounds.sortedWith(compareBy<ProfileBatchRound> { it.startNanos }.thenBy { it.roundId })
        for (round in sortedBatches) {
            val startUs = round.startNanos / 1_000L
            val durUs = maxOf(1L, round.durationNanos / 1_000L)
            val endUs = startUs + durUs
            val lane = assignNonOverlappingLane(batchLaneEnds, startUs, endUs)
            batchPlacement[round.roundId] = Triple(10 + lane, startUs, endUs)
        }
        for (lane in batchLaneEnds.indices) {
            val tid = 10 + lane
            appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":$tid,"args":{"name":"Batch Lane ${lane + 1}"}}""")
            appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":$tid,"args":{"sort_index":${10 + lane}}}""")
        }

        // 2. Pack selected DAG nodes into non-overlapping lanes (tid = 100 + lane)
        val nodeLaneEnds = ArrayList<Long>()
        val nodePlacement = HashMap<Int, Triple<Int, Long, Long>>(selectedNodes.size)
        val sortedNodes = selectedNodes.sortedWith(compareBy<ProfileNodeSpan> { it.startNanos }.thenBy { it.endNanos }.thenBy { it.spanId })
        for (node in sortedNodes) {
            val startUs = node.startNanos / 1_000L
            val durUs = maxOf(1L, node.durationNanos / 1_000L)
            val endUs = startUs + durUs
            val lane = assignNonOverlappingLane(nodeLaneEnds, startUs, endUs)
            nodePlacement[node.spanId] = Triple(100 + lane, startUs, endUs)
        }
        for (lane in nodeLaneEnds.indices) {
            val tid = 100 + lane
            appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":$tid,"args":{"name":"DAG Lane ${lane + 1}"}}""")
            appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":$tid,"args":{"sort_index":${100 + lane}}}""")
        }

        appendEvent("""{"name":"thread_name","ph":"M","pid":1,"tid":4,"args":{"name":"Memoize Cache"}}""")
        appendEvent("""{"name":"thread_sort_index","ph":"M","pid":1,"tid":4,"args":{"sort_index":10000}}""")

        // Emit Batch Round complete slices
        for (round in sortedBatches) {
            val (tid, startUs, endUs) = batchPlacement.getValue(round.roundId)
            val durUs = endUs - startUs
            val callersJson = round.callerSpanIds.joinToString(prefix = "[", postfix = "]")
            val name = escapeJsonString("Batch[${round.groupName}] (${round.keyCount} keys)")
            val groupEsc = escapeJsonString(round.groupName)
            appendEvent(
                """{"name":"$name","cat":"Batch Rounds","ph":"X","pid":1,"tid":$tid,"ts":$startUs,"dur":$durUs,"args":{"roundId":${round.roundId},"groupName":"$groupEsc","keyCount":${round.keyCount},"flushReason":"${round.flushReason.name}","status":"${round.status.name}","callerSpanIds":$callersJson}}""",
            )
        }

        // Emit DAG node complete slices
        val selectedById = selectedNodes.associateBy { it.spanId }
        for (node in sortedNodes) {
            val (tid, startUs, endUs) = nodePlacement.getValue(node.spanId)
            val durUs = endUs - startUs
            val depsJson = depsById[node.spanId].orEmpty().joinToString(prefix = "[", postfix = "]")
            val argsJson = buildNodeArgsJson(node, depsJson)
            val escapedName = escapeJsonString(node.location)
            val cat = if (node.criticalPath) "Critical Path" else "Cascade DAG Nodes"
            appendEvent(
                """{"name":"$escapedName","cat":"$cat","ph":"X","pid":1,"tid":$tid,"ts":$startUs,"dur":$durUs,"args":$argsJson}""",
            )
        }

        // Emit interior-bound dependency flow arrows (dep -> consumer)
        var flowId = 1
        for (consumer in sortedNodes) {
            val (consumerTid, consumerStartUs, consumerEndUs) = nodePlacement[consumer.spanId] ?: continue
            val consumerMaxInterior = maxOf(consumerStartUs, consumerEndUs - 1L)
            for (depId in depsById[consumer.spanId].orEmpty()) {
                val dep = selectedById[depId] ?: continue
                val (depTid, depStartUs, depEndUs) = nodePlacement[depId] ?: continue
                val startTs = maxOf(depStartUs, depEndUs - 1L)
                if (startTs > consumerEndUs) continue
                val endTs = minOf(maxOf(startTs, consumerStartUs), consumerMaxInterior)
                if (endTs < startTs) continue
                val edgeName = escapeJsonString("${dep.location} -> ${consumer.location}")
                appendEvent(
                    """{"name":"$edgeName","cat":"cascade.dep","ph":"s","id":$flowId,"pid":1,"tid":$depTid,"ts":$startTs}""",
                )
                appendEvent(
                    """{"name":"$edgeName","cat":"cascade.dep","ph":"f","bp":"e","id":$flowId,"pid":1,"tid":$consumerTid,"ts":$endTs}""",
                )
                flowId++
            }
        }

        // Emit interior-bound batch -> caller flow arrows
        for (round in sortedBatches) {
            val (batchTid, batchStartUs, batchEndUs) = batchPlacement[round.roundId] ?: continue
            val startTs = maxOf(batchStartUs, batchEndUs - 1L)
            for (callerId in round.callerSpanIds) {
                val caller = selectedById[callerId] ?: continue
                val (callerTid, callerStartUs, callerEndUs) = nodePlacement[callerId] ?: continue
                val callerMaxInterior = maxOf(callerStartUs, callerEndUs - 1L)
                if (startTs > callerEndUs) continue
                val endTs = minOf(maxOf(startTs, callerStartUs), callerMaxInterior)
                if (endTs < startTs) continue
                val edgeName = escapeJsonString("Batch[${round.groupName}] -> ${caller.location}")
                appendEvent(
                    """{"name":"$edgeName","cat":"cascade.batch","ph":"s","id":$flowId,"pid":1,"tid":$batchTid,"ts":$startTs}""",
                )
                appendEvent(
                    """{"name":"$edgeName","cat":"cascade.batch","ph":"f","bp":"e","id":$flowId,"pid":1,"tid":$callerTid,"ts":$endTs}""",
                )
                flowId++
            }
        }

        appendMemoInstantEvents(::appendEvent)

        sb.append("]}")
        return sb.toString()
    }

    /**
     * Renders a self-contained, offline interactive HTML/SVG DAG viewer for this profile run,
     * supporting pan/zoom, critical-path & batch-round highlighting, click-to-inspect node details,
     * and toggling compiler-internal nodes with live transitive edge contraction.
     */
    public fun toInteractiveHtml(
        title: String = "Cascade DAG Profile",
        includeInternalNodesByDefault: Boolean = false,
    ): String = renderInteractiveDagHtml(
        report = this,
        title = title,
        includeInternalNodesByDefault = includeInternalNodesByDefault,
    )

    private fun selectNodesAndContractEdges(
        includeInternalNodes: Boolean,
    ): Pair<List<ProfileNodeSpan>, Map<Int, List<Int>>> {
        if (includeInternalNodes) {
            return nodes to nodes.associate { it.spanId to it.dependencySpanIds }
        }
        val allById = nodes.associateBy { it.spanId }
        val visible = nodes.filter { !isInternalCompilerNode(it.location) }
        val visibleIds = visible.map { it.spanId }.toSet()
        val memo = HashMap<Int, List<Int>>(nodes.size)

        fun resolve(id: Int, visiting: MutableSet<Int>): List<Int> {
            memo[id]?.let { return it }
            if (!visiting.add(id)) return emptyList()
            val node = allById[id] ?: return emptyList()
            val out = LinkedHashSet<Int>()
            for (depId in node.dependencySpanIds) {
                if (depId in visibleIds) {
                    out.add(depId)
                } else {
                    out.addAll(resolve(depId, visiting))
                }
            }
            visiting.remove(id)
            return out.toList().also { memo[id] = it }
        }

        val contracted = HashMap<Int, List<Int>>(visible.size)
        for (node in visible) {
            contracted[node.spanId] = resolve(node.spanId, HashSet()).filter { it != node.spanId }
        }
        return visible to contracted
    }

    private fun assignNonOverlappingLane(laneEnds: MutableList<Long>, startUs: Long, endUs: Long): Int {
        for (i in laneEnds.indices) {
            if (laneEnds[i] <= startUs) {
                laneEnds[i] = endUs
                return i
            }
        }
        laneEnds.add(endUs)
        return laneEnds.lastIndex
    }

    private fun buildNodeArgsJson(node: ProfileNodeSpan, depsJson: String): String = buildString {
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

    private fun appendMemoInstantEvents(appendEvent: (String) -> Unit) {
        for (memo in memoEvents) {
            val tsUs = memo.timestampNanos / 1_000L
            val label = if (memo.hit) "HIT" else "MISS"
            val name = escapeJsonString("Memo $label: ${memo.functionId}")
            val fnEsc = escapeJsonString(memo.functionId)
            appendEvent(
                """{"name":"$name","cat":"cascade.memo","ph":"i","s":"t","pid":1,"tid":4,"ts":$tsUs,"args":{"functionId":"$fnEsc","hit":${memo.hit}}}""",
            )
        }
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

private val COMPONENT_ACCESSOR_REGEX = Regex("\\.component\\d+$")

internal fun isInternalCompilerNode(location: String): Boolean = location.startsWith("memo:") ||
    location.contains("#field") ||
    location.contains("#branch") ||
    location.contains(".<get-") ||
    location.startsWith("<get-") ||
    location.contains(".<destruct>") ||
    COMPONENT_ACCESSOR_REGEX.containsMatchIn(location) ||
    location.startsWith("<anonymous>#return")

internal fun escapeJsonString(value: String): String {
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
        private val awaitLock = CascadeLock()
        private val awaitIntervals = ArrayList<Pair<Long, Long>>()

        fun addAwaitInterval(startNanos: Long, endNanos: Long) {
            if (endNanos <= startNanos) return
            withLock(awaitLock) {
                awaitIntervals.add(startNanos to endNanos)
            }
        }

        fun awaitIntervalsSnapshot(): List<Pair<Long, Long>> = withLock(awaitLock) {
            awaitIntervals.toList()
        }
    }

    private val nodeRecords = CascadeConcurrentMap<Int, MutableNodeRecord>()
    private val recordsLock = CascadeLock()
    private val batchRecords = ArrayList<ProfileBatchRound>()
    private val memoRecords = ArrayList<ProfileMemoEvent>()

    private fun relativeNanos(): Long = maxOf(0L, monotonicTimeNanos() - originNanos)

    fun currentTimestampNanos(): Long = relativeNanos()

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

    fun recordAwaitInterval(consumerSpanId: Int, startNanos: Long, endNanos: Long) {
        nodeRecords[consumerSpanId]?.addAwaitInterval(startNanos, endNanos)
    }

    fun recordMemoEvent(functionId: String, hit: Boolean) {
        val event = ProfileMemoEvent(
            functionId = functionId,
            hit = hit,
            timestampNanos = relativeNanos(),
        )
        withLock(recordsLock) {
            memoRecords.add(event)
        }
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
        val round = ProfileBatchRound(
            roundId = batchSeq.incrementAndGet(),
            groupName = groupName,
            startNanos = startNanos,
            endNanos = endNanos,
            durationNanos = endNanos - startNanos,
            keyCount = keyCount,
            flushReason = flushReason,
            status = status,
            callerSpanIds = uniqueCallers,
        )
        withLock(recordsLock) {
            batchRecords.add(round)
        }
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
        val (memos, batches) = withLock(recordsLock) {
            memoRecords.toList() to batchRecords.toList()
        }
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
        val explicitWaits = rec.awaitIntervalsSnapshot()
        val clipped = ArrayList<Pair<Long, Long>>(if (explicitWaits.isNotEmpty()) explicitWaits.size else deps.size)
        if (explicitWaits.isNotEmpty()) {
            for ((ws, we) in explicitWaits) {
                val s = maxOf(rec.startNanos, ws)
                val e = minOf(rec.endNanos, we)
                if (e > s) {
                    clipped.add(s to e)
                }
            }
        } else {
            for (depId in deps) {
                val dep = recordById[depId] ?: continue
                val s = maxOf(rec.startNanos, dep.startNanos)
                val e = minOf(rec.endNanos, dep.endNanos)
                if (e > s) {
                    clipped.add(s to e)
                }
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
