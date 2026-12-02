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

package com.mindphunk.cascade.gradle

import java.io.File

public data class DagNodeModel(
    public val id: String,
    public val name: String,
    public val fqName: String,
    public val kind: String,
    public val filePath: String,
    public val line: Int,
    public val column: Int,
    public val location: String,
)

public data class DagEdgeModel(
    public val from: String,
    public val to: String,
    public val callFilePath: String,
    public val callLine: Int,
    public val conditional: Boolean,
    public val fanOut: Boolean,
)

public data class DagGraphModel(
    public val projectName: String,
    public val nodes: List<DagNodeModel>,
    public val edges: List<DagEdgeModel>,
)

/**
 * Parses compiler-emitted `*.cascade-dag.json` files, deduplicates nodes and edges across
 * multiplatform compilations, and renders:
 * - `cascade-dag.html`: self-contained offline interactive SVG DAG with clickable source links
 *   (`file://`, IntelliJ `idea://`, VS Code `vscode://`, or custom `sourceLinkTemplate`).
 * - `cascade-dag.mmd`: Mermaid `flowchart TD` diagram with `click` source links for every node.
 * - `cascade-dag.json`: merged graph metadata JSON.
 */
public object CascadeDagDiagramGenerator {

    public fun loadAndMerge(
        projectName: String,
        metadataFiles: List<File>,
    ): DagGraphModel {
        val nodesById = linkedMapOf<String, DagNodeModel>()
        val edgeSet = linkedSetOf<DagEdgeModel>()

        for (file in metadataFiles.sortedBy { it.absolutePath }) {
            if (!file.isFile) continue
            val text = file.readText()
            for (node in parseNodes(text)) {
                val existing = nodesById[node.id]
                // Prefer in-module declaration over EXTERNAL stub when both exist.
                if (existing == null || (existing.kind == "EXTERNAL" && node.kind != "EXTERNAL")) {
                    nodesById[node.id] = node
                }
            }
            for (edge in parseEdges(text)) {
                edgeSet.add(edge)
            }
        }

        return DagGraphModel(
            projectName = projectName,
            nodes = nodesById.values.toList(),
            edges = edgeSet.toList(),
        )
    }

    public fun generateAll(
        graph: DagGraphModel,
        projectDir: File,
        outputDir: File,
        sourceLinkTemplate: String? = null,
    ) {
        outputDir.mkdirs()
        File(outputDir, "cascade-dag.html").writeText(
            renderHtml(graph, projectDir, sourceLinkTemplate),
        )
        File(outputDir, "cascade-dag.mmd").writeText(
            renderMermaid(graph, projectDir, sourceLinkTemplate),
        )
        File(outputDir, "cascade-dag.json").writeText(
            renderMergedJson(graph),
        )
    }

    public fun buildSourceUrl(
        filePath: String,
        line: Int,
        column: Int,
        projectDir: File,
        sourceLinkTemplate: String?,
    ): String {
        if (filePath.isBlank()) return "#"
        val absPath = File(filePath).absolutePath.replace('\\', '/')
        val relPath = runCatching {
            File(filePath).relativeTo(projectDir).path.replace('\\', '/')
        }.getOrDefault(absPath)

        if (!sourceLinkTemplate.isNullOrBlank()) {
            return sourceLinkTemplate
                .replace("{path}", relPath)
                .replace("{absPath}", absPath)
                .replace("{line}", line.toString())
                .replace("{column}", column.toString())
        }
        val normalized = if (absPath.startsWith("/")) absPath else "/$absPath"
        return "file://$normalized#L$line"
    }

    public fun renderMermaid(
        graph: DagGraphModel,
        projectDir: File,
        sourceLinkTemplate: String? = null,
    ): String = buildString {
        appendLine("flowchart TD")
        appendLine("    %% Cascade DAG for ${graph.projectName}")
        appendLine("    classDef root fill:#1e293b,stroke:#38bdf8,stroke-width:2px,color:#f8fafc")
        appendLine("    classDef node fill:#0f172a,stroke:#818cf8,stroke-width:2px,color:#e2e8f0")
        appendLine("    classDef memo fill:#3b0764,stroke:#c084fc,stroke-width:2px,color:#f3e8ff")
        appendLine("    classDef leaf fill:#064e3b,stroke:#34d399,stroke-width:2px,color:#ecfdf5")
        appendLine("    classDef memoLeaf fill:#134e4a,stroke:#2dd4bf,stroke-width:2px,color:#f0fdfa")
        appendLine("    classDef external fill:#334155,stroke:#94a3b8,stroke-dasharray:4 4,color:#e2e8f0")
        appendLine()

        val mermaidIdByNodeId = linkedMapOf<String, String>()
        graph.nodes.forEachIndexed { idx, node ->
            val mId = "N$idx"
            mermaidIdByNodeId[node.id] = mId
            val badge = kindBadge(node.kind)
            val shortFile = shortFileName(node.filePath, projectDir)
            val locSuffix = if (shortFile.isNotEmpty()) "<br/><small>$shortFile:${node.line}</small>" else ""
            val label = "${escapeMermaid(node.name)}<br/><small>$badge</small>$locSuffix"
            val shape = when (node.kind) {
                "ROOT" -> "([\"$label\"])"
                "LEAF", "MEMOIZED_LEAF" -> "[\"$label\"]"
                else -> "(\"$label\")"
            }
            val cls = when (node.kind) {
                "ROOT" -> "root"
                "MEMOIZED_NODE" -> "memo"
                "LEAF" -> "leaf"
                "MEMOIZED_LEAF" -> "memoLeaf"
                "EXTERNAL" -> "external"
                else -> "node"
            }
            appendLine("    $mId$shape:::$cls")
        }

        if (graph.edges.isNotEmpty()) {
            appendLine()
            for (edge in graph.edges) {
                val fromId = mermaidIdByNodeId[edge.from] ?: continue
                val toId = mermaidIdByNodeId[edge.to] ?: continue
                val label = when {
                    edge.conditional && edge.fanOut -> "if + fan-out"
                    edge.conditional -> "if/when"
                    edge.fanOut -> "fan-out"
                    else -> ""
                }
                val arrow = if (edge.conditional) {
                    if (label.isNotEmpty()) "-. $label .->" else "-.->"
                } else {
                    if (label.isNotEmpty()) "-- $label -->" else "-->"
                }
                appendLine("    $fromId $arrow $toId")
            }
        }

        appendLine()
        for (node in graph.nodes) {
            val mId = mermaidIdByNodeId[node.id] ?: continue
            if (node.filePath.isBlank()) continue
            val url = buildSourceUrl(node.filePath, node.line, node.column, projectDir, sourceLinkTemplate)
            val tooltip = "${shortFileName(node.filePath, projectDir)}:${node.line}"
            appendLine("    click $mId \"${escapeMermaid(url)}\" \"${escapeMermaid(tooltip)}\" _blank")
        }
    }

    public fun renderHtml(
        graph: DagGraphModel,
        projectDir: File,
        sourceLinkTemplate: String? = null,
    ): String {
        val layout = computeLayeredLayout(graph)
        val svgWidth = layout.width.coerceAtLeast(640)
        val svgHeight = layout.height.coerceAtLeast(240)
        val customTemplateJs = if (sourceLinkTemplate != null) {
            "\"${escapeJsStringInScript(sourceLinkTemplate)}\""
        } else {
            "null"
        }

        val svgNodes = buildString {
            for (edge in graph.edges) {
                val fromPos = layout.positions[edge.from] ?: continue
                val toPos = layout.positions[edge.to] ?: continue
                val x1 = fromPos.x + fromPos.w / 2.0
                val y1 = fromPos.y + fromPos.h
                val x2 = toPos.x + toPos.w / 2.0
                val y2 = toPos.y
                val midY = (y1 + y2) / 2.0
                val stroke = if (edge.conditional) {
                    "#f59e0b"
                } else if (edge.fanOut) {
                    "#38bdf8"
                } else {
                    "#64748b"
                }
                val dash = if (edge.conditional) " stroke-dasharray=\"6,4\"" else ""
                appendLine(
                    "      <path class=\"dag-edge\" d=\"M $x1 $y1 C $x1 $midY, $x2 $midY, $x2 $y2\" " +
                        "fill=\"none\" stroke=\"$stroke\" stroke-width=\"2\"$dash marker-end=\"url(#arrow)\" />",
                )
                val edgeTag = when {
                    edge.conditional && edge.fanOut -> "if + fan-out"
                    edge.conditional -> "if/when"
                    edge.fanOut -> "fan-out"
                    else -> null
                }
                if (edgeTag != null) {
                    val lx = (x1 + x2) / 2.0
                    val ly = midY - 4.0
                    appendLine(
                        "      <text x=\"$lx\" y=\"$ly\" text-anchor=\"middle\" class=\"edge-label\">${escapeHtml(edgeTag)}</text>",
                    )
                }
            }

            for (node in graph.nodes) {
                val pos = layout.positions[node.id] ?: continue
                val url = buildSourceUrl(node.filePath, node.line, node.column, projectDir, sourceLinkTemplate)
                val absPath = if (node.filePath.isNotBlank()) File(node.filePath).absolutePath.replace('\\', '/') else ""
                val relPath = shortFileName(node.filePath, projectDir)
                val (fill, stroke, badgeBg) = kindColors(node.kind)
                val rx = if (node.kind == "ROOT") 22 else 10
                val displayLabel = truncate(node.name, 30)
                val sourceHint = if (relPath.isNotEmpty()) truncate("$relPath:${node.line}", 34) else "external"

                appendLine(
                    "      <a class=\"node-link\" href=\"${escapeHtml(url)}\" " +
                        "data-abs-path=\"${escapeHtml(absPath)}\" " +
                        "data-rel-path=\"${escapeHtml(relPath)}\" " +
                        "data-line=\"${node.line}\" " +
                        "data-col=\"${node.column}\" " +
                        "target=\"_blank\" rel=\"noopener\">",
                )
                appendLine("        <g class=\"dag-node\" transform=\"translate(${pos.x}, ${pos.y})\">")
                appendLine("          <title>${escapeHtml("${node.fqName} (${kindBadge(node.kind)})\n$relPath:${node.line}")}</title>")
                appendLine("          <rect width=\"${pos.w}\" height=\"${pos.h}\" rx=\"$rx\" fill=\"$fill\" stroke=\"$stroke\" stroke-width=\"2\" />")
                appendLine("          <rect x=\"10\" y=\"8\" width=\"96\" height=\"16\" rx=\"4\" fill=\"$badgeBg\" />")
                appendLine("          <text x=\"58\" y=\"19\" text-anchor=\"middle\" class=\"node-badge\">${escapeHtml(kindBadge(node.kind))}</text>")
                appendLine("          <text x=\"12\" y=\"42\" class=\"node-title\">${escapeHtml(displayLabel)}</text>")
                appendLine("          <text x=\"12\" y=\"59\" class=\"node-file\">${escapeHtml(sourceHint)}</text>")
                appendLine("        </g>")
                appendLine("      </a>")
            }
        }

        val tableRows = buildString {
            for (node in graph.nodes) {
                val url = buildSourceUrl(node.filePath, node.line, node.column, projectDir, sourceLinkTemplate)
                val absPath = if (node.filePath.isNotBlank()) File(node.filePath).absolutePath.replace('\\', '/') else ""
                val relPath = shortFileName(node.filePath, projectDir)
                val sourceCell = if (relPath.isNotEmpty()) {
                    "<a class=\"source-link\" href=\"${escapeHtml(url)}\" " +
                        "data-abs-path=\"${escapeHtml(absPath)}\" " +
                        "data-rel-path=\"${escapeHtml(relPath)}\" " +
                        "data-line=\"${node.line}\" data-col=\"${node.column}\" target=\"_blank\">" +
                        "${escapeHtml("$relPath:${node.line}")}</a>"
                } else {
                    "<span class=\"muted\">external</span>"
                }
                appendLine(
                    "          <tr>" +
                        "<td><code>${escapeHtml(node.name)}</code></td>" +
                        "<td><span class=\"pill pill-${node.kind.lowercase()}\">${escapeHtml(kindBadge(node.kind))}</span></td>" +
                        "<td>$sourceCell</td>" +
                        "<td><code>${escapeHtml(node.fqName)}</code></td>" +
                        "</tr>",
                )
            }
        }

        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>Cascade DAG — ${escapeHtml(graph.projectName)}</title>
              <style>
                :root { color-scheme: dark; }
                body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background: #0b1120; color: #e2e8f0; }
                header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; padding: 16px 24px; background: #111827; border-bottom: 1px solid #1f2937; }
                h1 { margin: 0; font-size: 18px; font-weight: 600; }
                .subtitle { font-size: 13px; color: #94a3b8; margin-top: 2px; }
                .controls { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
                .controls label { font-size: 13px; color: #cbd5e1; }
                select, input[type="search"] { background: #1e293b; color: #f8fafc; border: 1px solid #334155; border-radius: 6px; padding: 6px 10px; font-size: 13px; }
                .legend { display: flex; gap: 10px; flex-wrap: wrap; padding: 10px 24px; background: #0f172a; border-bottom: 1px solid #1e293b; font-size: 12px; }
                .legend-item { display: inline-flex; align-items: center; gap: 6px; }
                .swatch { width: 12px; height: 12px; border-radius: 3px; display: inline-block; }
                .canvas-wrap { overflow: auto; padding: 24px; background: radial-gradient(circle at 1px 1px, #1e293b 1px, transparent 0) 0 0 / 24px 24px; border-bottom: 1px solid #1e293b; }
                svg { display: block; margin: 0 auto; }
                .dag-node { cursor: pointer; transition: filter 0.15s ease; }
                .dag-node:hover { filter: brightness(1.18); }
                .node-badge { font-size: 9px; font-weight: 700; fill: #f8fafc; letter-spacing: 0.04em; }
                .node-title { font-size: 13px; font-weight: 600; fill: #f8fafc; }
                .node-file { font-size: 10.5px; fill: #94a3b8; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
                .edge-label { font-size: 10px; fill: #cbd5e1; font-weight: 600; }
                .table-section { padding: 20px 24px 40px; max-width: 1280px; margin: 0 auto; }
                .table-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
                table { width: 100%; border-collapse: collapse; font-size: 13px; }
                th, td { text-align: left; padding: 10px 12px; border-bottom: 1px solid #1e293b; }
                th { color: #94a3b8; font-weight: 600; font-size: 12px; text-transform: uppercase; letter-spacing: 0.04em; }
                a.source-link { color: #38bdf8; text-decoration: none; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
                a.source-link:hover { text-decoration: underline; }
                .muted { color: #64748b; }
                .pill { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 600; }
                .pill-root { background: #0369a1; color: #e0f2fe; }
                .pill-node { background: #3730a3; color: #e0e7ff; }
                .pill-memoized_node { background: #6b21a8; color: #f3e8ff; }
                .pill-leaf { background: #047857; color: #d1fae5; }
                .pill-memoized_leaf { background: #0f766e; color: #ccfbf1; }
                .pill-external { background: #334155; color: #cbd5e1; }
                .empty { padding: 48px; text-align: center; color: #94a3b8; }
              </style>
            </head>
            <body>
              <header>
                <div>
                  <h1>Cascade DAG — ${escapeHtml(graph.projectName)}</h1>
                  <div class="subtitle">${graph.nodes.size} nodes · ${graph.edges.size} edges · Click any node to open its source location</div>
                </div>
                <div class="controls">
                  <label for="linkScheme">Open source links in:</label>
                  <select id="linkScheme">
                    <option value="default">${if (sourceLinkTemplate != null) "Configured template" else "Local file://"}</option>
                    <option value="idea">IntelliJ IDEA (idea://)</option>
                    <option value="vscode">VS Code (vscode://)</option>
                    <option value="file">Local file://</option>
                  </select>
                </div>
              </header>
              <div class="legend">
                <span class="legend-item"><span class="swatch" style="background:#38bdf8"></span>Root (cascade / cascadeProfiled)</span>
                <span class="legend-item"><span class="swatch" style="background:#818cf8"></span>@Cascade Node</span>
                <span class="legend-item"><span class="swatch" style="background:#c084fc"></span>@Memoize Node</span>
                <span class="legend-item"><span class="swatch" style="background:#34d399"></span>cascadeLeaf</span>
                <span class="legend-item"><span class="swatch" style="background:#2dd4bf"></span>@Memoize Leaf</span>
                <span class="legend-item"><span class="swatch" style="background:#f59e0b"></span>Dashed edge: conditional (if/when)</span>
              </div>
              <div class="canvas-wrap">
                ${if (graph.nodes.isEmpty()) {
            "<div class=\"empty\">No @Cascade functions found in compiled sources.</div>"
        } else {
            """
                <svg width="$svgWidth" height="$svgHeight" viewBox="0 0 $svgWidth $svgHeight" xmlns="http://www.w3.org/2000/svg">
                  <defs>
                    <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                      <path d="M 0 1 L 10 5 L 0 9 z" fill="#94a3b8" />
                    </marker>
                  </defs>
            $svgNodes
                </svg>
            """.trimIndent()
        }}
              </div>
              <section class="table-section">
                <div class="table-header">
                  <h2>Nodes (${graph.nodes.size})</h2>
                  <input id="filterInput" type="search" placeholder="Filter nodes or files..." />
                </div>
                <table>
                  <thead>
                    <tr><th>Node</th><th>Kind</th><th>Source</th><th>Fully Qualified Name</th></tr>
                  </thead>
                  <tbody id="nodeTableBody">
            $tableRows
                  </tbody>
                </table>
              </section>
              <script>
                (function() {
                  const customTemplate = $customTemplateJs;
                  const schemeSelect = document.getElementById('linkScheme');
                  function computeHref(el, scheme) {
                    const absPath = el.getAttribute('data-abs-path') || '';
                    const relPath = el.getAttribute('data-rel-path') || '';
                    const line = el.getAttribute('data-line') || '1';
                    const col = el.getAttribute('data-col') || '1';
                    if (!absPath) return '#';
                    if (scheme === 'idea') {
                      return 'idea://open?file=' + encodeURIComponent(absPath) + '&line=' + line;
                    }
                    if (scheme === 'vscode') {
                      return 'vscode://file/' + absPath.replace(/^\/+/, '') + ':' + line + ':' + col;
                    }
                    if (scheme === 'default' && customTemplate) {
                      return customTemplate
                        .replace(/\{path\}/g, relPath)
                        .replace(/\{absPath\}/g, absPath)
                        .replace(/\{line\}/g, line)
                        .replace(/\{column\}/g, col);
                    }
                    const norm = absPath.startsWith('/') ? absPath : '/' + absPath;
                    return 'file://' + norm + '#L' + line;
                  }
                  function updateLinks() {
                    const scheme = schemeSelect.value;
                    document.querySelectorAll('a.node-link, a.source-link').forEach(el => {
                      el.setAttribute('href', computeHref(el, scheme));
                    });
                  }
                  schemeSelect.addEventListener('change', updateLinks);
                  const filterInput = document.getElementById('filterInput');
                  const tbody = document.getElementById('nodeTableBody');
                  filterInput.addEventListener('input', () => {
                    const q = filterInput.value.toLowerCase();
                    Array.from(tbody.rows).forEach(row => {
                      row.style.display = row.textContent.toLowerCase().includes(q) ? '' : 'none';
                    });
                  });
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    public fun renderMergedJson(graph: DagGraphModel): String = buildString {
        appendLine("{")
        appendLine("  \"project\": \"${escapeJson(graph.projectName)}\",")
        appendLine("  \"nodes\": [")
        graph.nodes.forEachIndexed { idx, n ->
            val comma = if (idx < graph.nodes.lastIndex) "," else ""
            appendLine(
                "    {\"id\": \"${escapeJson(n.id)}\", " +
                    "\"name\": \"${escapeJson(n.name)}\", " +
                    "\"fqName\": \"${escapeJson(n.fqName)}\", " +
                    "\"kind\": \"${escapeJson(n.kind)}\", " +
                    "\"filePath\": \"${escapeJson(n.filePath)}\", " +
                    "\"line\": ${n.line}, " +
                    "\"column\": ${n.column}, " +
                    "\"location\": \"${escapeJson(n.location)}\"}$comma",
            )
        }
        appendLine("  ],")
        appendLine("  \"edges\": [")
        graph.edges.forEachIndexed { idx, e ->
            val comma = if (idx < graph.edges.lastIndex) "," else ""
            appendLine(
                "    {\"from\": \"${escapeJson(e.from)}\", " +
                    "\"to\": \"${escapeJson(e.to)}\", " +
                    "\"callFilePath\": \"${escapeJson(e.callFilePath)}\", " +
                    "\"callLine\": ${e.callLine}, " +
                    "\"conditional\": ${e.conditional}, " +
                    "\"fanOut\": ${e.fanOut}}$comma",
            )
        }
        appendLine("  ]")
        appendLine("}")
    }

    private data class NodeBox(val x: Int, val y: Int, val w: Int, val h: Int)
    private data class LayoutResult(val positions: Map<String, NodeBox>, val width: Int, val height: Int)

    private fun computeLayeredLayout(graph: DagGraphModel): LayoutResult {
        if (graph.nodes.isEmpty()) return LayoutResult(emptyMap(), 640, 240)
        val nodeIds = graph.nodes.map { it.id }
        val inDegree = nodeIds.associateWith { 0 }.toMutableMap()
        val outgoing = nodeIds.associateWith { mutableListOf<String>() }
        for (e in graph.edges) {
            if (e.from in outgoing && e.to in inDegree) {
                outgoing.getValue(e.from).add(e.to)
                inDegree[e.to] = inDegree.getValue(e.to) + 1
            }
        }

        // Longest-path topological layering so roots sit at layer 0 and leaves sit at the bottom.
        val layer = nodeIds.associateWith { 0 }.toMutableMap()
        val queue = ArrayDeque(nodeIds.filter { inDegree.getValue(it) == 0 })
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            val nextLayer = layer.getValue(u) + 1
            for (v in outgoing.getValue(u)) {
                if (nextLayer > layer.getValue(v)) {
                    layer[v] = nextLayer
                }
                val rem = inDegree.getValue(v) - 1
                inDegree[v] = rem
                if (rem == 0) queue.addLast(v)
            }
        }

        val byLayer = graph.nodes.groupBy { layer.getValue(it.id) }.toSortedMap()
        val boxW = 240
        val boxH = 72
        val gapX = 40
        val gapY = 64
        val pad = 32

        val maxCols = byLayer.values.maxOfOrNull { it.size } ?: 1
        val totalW = pad * 2 + maxCols * boxW + (maxCols - 1).coerceAtLeast(0) * gapX
        val totalH = pad * 2 + byLayer.size * boxH + (byLayer.size - 1).coerceAtLeast(0) * gapY

        val positions = linkedMapOf<String, NodeBox>()
        var rowIndex = 0
        for ((_, rowNodes) in byLayer) {
            val rowW = rowNodes.size * boxW + (rowNodes.size - 1).coerceAtLeast(0) * gapX
            val startX = (totalW - rowW) / 2
            val y = pad + rowIndex * (boxH + gapY)
            rowNodes.forEachIndexed { colIdx, node ->
                positions[node.id] = NodeBox(
                    x = startX + colIdx * (boxW + gapX),
                    y = y,
                    w = boxW,
                    h = boxH,
                )
            }
            rowIndex++
        }
        return LayoutResult(positions, totalW, totalH)
    }

    private fun kindBadge(kind: String): String = when (kind) {
        "ROOT" -> "ROOT"
        "MEMOIZED_NODE" -> "@MEMOIZE"
        "LEAF" -> "LEAF"
        "MEMOIZED_LEAF" -> "@MEMOIZE LEAF"
        "EXTERNAL" -> "EXTERNAL"
        else -> "@CASCADE"
    }

    private fun kindColors(kind: String): Triple<String, String, String> = when (kind) {
        "ROOT" -> Triple("#1e293b", "#38bdf8", "#0369a1")
        "MEMOIZED_NODE" -> Triple("#2e1065", "#c084fc", "#6b21a8")
        "LEAF" -> Triple("#064e3b", "#34d399", "#047857")
        "MEMOIZED_LEAF" -> Triple("#134e4a", "#2dd4bf", "#0f766e")
        "EXTERNAL" -> Triple("#1e293b", "#94a3b8", "#334155")
        else -> Triple("#1e1b4b", "#818cf8", "#3730a3")
    }

    private fun shortFileName(filePath: String, projectDir: File): String {
        if (filePath.isBlank()) return ""
        return runCatching {
            File(filePath).relativeTo(projectDir).path.replace('\\', '/')
        }.getOrElse { File(filePath).name }
    }

    private fun truncate(text: String, maxLen: Int): String = if (text.length <= maxLen) text else text.take(maxLen - 1) + "…"

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun escapeMermaid(value: String): String = value
        .replace("\"", "'")
        .replace("\n", " ")

    private fun escapeJsStringInScript(value: String): String = escapeJson(value)
        .replace("</", "<\\/")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")

    private fun escapeJson(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")

                '"' -> append("\\\"")

                '\b' -> append("\\b")

                '\u000C' -> append("\\f")

                '\n' -> append("\\n")

                '\r' -> append("\\r")

                '\t' -> append("\\t")

                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
    }

    private fun parseNodes(json: String): List<DagNodeModel> {
        val root = MiniJsonParser(json).parseObjectOrNull() ?: return emptyList()
        val rawNodes = root["nodes"] as? List<*> ?: return emptyList()
        return rawNodes.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return@mapNotNull null
            val id = obj["id"] as? String ?: return@mapNotNull null
            val name = obj["name"] as? String ?: id
            DagNodeModel(
                id = id,
                name = name,
                fqName = obj["fqName"] as? String ?: id,
                kind = obj["kind"] as? String ?: "NODE",
                filePath = obj["filePath"] as? String ?: "",
                line = (obj["line"] as? Number)?.toInt() ?: 1,
                column = (obj["column"] as? Number)?.toInt() ?: 1,
                location = obj["location"] as? String ?: name,
            )
        }
    }

    private fun parseEdges(json: String): List<DagEdgeModel> {
        val root = MiniJsonParser(json).parseObjectOrNull() ?: return emptyList()
        val rawEdges = root["edges"] as? List<*> ?: return emptyList()
        return rawEdges.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return@mapNotNull null
            val from = obj["from"] as? String ?: return@mapNotNull null
            val to = obj["to"] as? String ?: return@mapNotNull null
            DagEdgeModel(
                from = from,
                to = to,
                callFilePath = obj["callFilePath"] as? String ?: "",
                callLine = (obj["callLine"] as? Number)?.toInt() ?: 1,
                conditional = obj["conditional"] as? Boolean ?: false,
                fanOut = obj["fanOut"] as? Boolean ?: false,
            )
        }
    }

    /**
     * Zero-dependency RFC 8259 recursive-descent JSON parser for compiler-emitted DAG metadata.
     */
    private class MiniJsonParser(private val input: String) {
        private var pos = 0

        fun parseObjectOrNull(): Map<String, Any?>? = runCatching {
            skipWhitespace()
            if (pos >= input.length || input[pos] != '{') return null
            parseObject()
        }.getOrNull()

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) error("Unexpected EOF at $pos")
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                    continue
                }
                expect('}')
                return map
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                    continue
                }
                expect(']')
                return list
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()

                    '\\' -> {
                        if (pos >= input.length) error("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')

                            '\\' -> sb.append('\\')

                            '/' -> sb.append('/')

                            'b' -> sb.append('\b')

                            'f' -> sb.append('\u000C')

                            'n' -> sb.append('\n')

                            'r' -> sb.append('\r')

                            't' -> sb.append('\t')

                            'u' -> {
                                if (pos + 4 > input.length) error("Invalid unicode escape")
                                val code = input.substring(pos, pos + 4).toInt(16)
                                pos += 4
                                sb.append(code.toChar())
                            }

                            else -> sb.append(esc)
                        }
                    }

                    else -> sb.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseLiteral(literal: String, value: Any?): Any? {
            if (!input.startsWith(literal, pos)) error("Expected $literal at $pos")
            pos += literal.length
            return value
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < input.length && input[pos] == '-') pos++
            while (pos < input.length && input[pos].isDigit()) pos++
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos].isDigit()) pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos].isDigit()) pos++
            }
            val raw = input.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun expect(ch: Char) {
            if (pos >= input.length || input[pos] != ch) {
                error("Expected '$ch' at $pos")
            }
            pos++
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }
    }
}
