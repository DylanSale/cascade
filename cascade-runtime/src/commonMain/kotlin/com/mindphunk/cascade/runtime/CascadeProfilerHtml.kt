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

internal fun renderInteractiveDagHtml(
    report: CascadeProfileReport,
    title: String,
    includeInternalNodesByDefault: Boolean,
): String {
    val safeTitle = escapeHtmlText(title)
    val dataJson = buildProfileDataJson(report).replace("</", "<\\/")
    val defaultShowInternal = if (includeInternalNodesByDefault) "true" else "false"
    return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>$safeTitle</title>
<style>
  :root {
    --bg: #0f1117;
    --panel: #161a23;
    --panel-border: #262c3a;
    --text: #e6ebf5;
    --muted: #8b95a7;
    --accent: #60a5fa;
    --crit: #f97316;
    --crit-bg: #3b1f10;
    --batch: #38bdf8;
    --batch-bg: #102a3b;
    --leaf: #34d399;
    --leaf-bg: #0e2e24;
    --internal: #a78bfa;
    --internal-bg: #1e1933;
    --failed: #ef4444;
    --node-bg: #1d2330;
  }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;
    background: var(--bg);
    color: var(--text);
    height: 100vh;
    display: flex;
    flex-direction: column;
    overflow: hidden;
  }
  header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 12px;
    padding: 10px 16px;
    background: var(--panel);
    border-bottom: 1px solid var(--panel-border);
    z-index: 10;
  }
  header h1 {
    font-size: 15px;
    font-weight: 600;
    margin: 0;
    letter-spacing: -0.01em;
  }
  .kpis {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    margin-left: auto;
  }
  .kpi {
    background: #1d2330;
    border: 1px solid var(--panel-border);
    border-radius: 6px;
    padding: 4px 10px;
    font-size: 12px;
    color: var(--muted);
  }
  .kpi strong { color: var(--text); font-weight: 600; }
  .toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
    padding: 8px 16px;
    background: #131720;
    border-bottom: 1px solid var(--panel-border);
    font-size: 12px;
  }
  .toolbar label {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    cursor: pointer;
    color: var(--text);
    user-select: none;
  }
  .toolbar input[type="search"] {
    background: #1d2330;
    border: 1px solid var(--panel-border);
    color: var(--text);
    border-radius: 6px;
    padding: 4px 10px;
    font-size: 12px;
    width: 210px;
  }
  .btn {
    background: #1d2330;
    border: 1px solid var(--panel-border);
    color: var(--text);
    border-radius: 6px;
    padding: 4px 10px;
    font-size: 12px;
    cursor: pointer;
  }
  .btn:hover { border-color: var(--accent); color: #fff; }
  .legend {
    display: flex;
    gap: 12px;
    margin-left: auto;
    color: var(--muted);
    font-size: 11px;
  }
  .dot {
    display: inline-block;
    width: 9px;
    height: 9px;
    border-radius: 2px;
    margin-right: 4px;
    vertical-align: -1px;
  }
  main {
    flex: 1;
    display: flex;
    min-height: 0;
    position: relative;
  }
  #canvas-wrap {
    flex: 1;
    position: relative;
    overflow: hidden;
    cursor: grab;
    background-image: radial-gradient(#1f2533 1px, transparent 1px);
    background-size: 20px 20px;
  }
  #canvas-wrap.dragging { cursor: grabbing; }
  svg { width: 100%; height: 100%; display: block; }
  .node-card { cursor: pointer; transition: opacity 0.12s ease; }
  .node-card rect.box {
    rx: 8; ry: 8;
    stroke-width: 1.5;
    fill: var(--node-bg);
    stroke: #334155;
  }
  .node-card.leaf rect.box { fill: var(--leaf-bg); stroke: var(--leaf); }
  .node-card.batched rect.box { fill: var(--batch-bg); stroke: var(--batch); }
  .node-card.internal rect.box { fill: var(--internal-bg); stroke: var(--internal); stroke-dasharray: 4 3; }
  .node-card.critical rect.box { stroke: var(--crit); stroke-width: 2.4; }
  .node-card.failed rect.box { stroke: var(--failed); stroke-width: 2.4; }
  .node-card.selected rect.box { stroke: #ffffff; stroke-width: 2.8; }
  .node-card.dimmed { opacity: 0.2; }
  .edge { fill: none; stroke: #475569; stroke-width: 1.4; opacity: 0.72; transition: opacity 0.12s ease; }
  .edge.critical { stroke: var(--crit); stroke-width: 2.2; opacity: 0.95; }
  .edge.highlight { stroke: #93c5fd; stroke-width: 2.4; opacity: 1; }
  .edge.dimmed { opacity: 0.08; }
  aside {
    width: 340px;
    background: var(--panel);
    border-left: 1px solid var(--panel-border);
    display: flex;
    flex-direction: column;
    overflow: hidden;
  }
  .drawer-section {
    padding: 12px 14px;
    border-bottom: 1px solid var(--panel-border);
    overflow-y: auto;
  }
  .drawer-section h2 {
    font-size: 12px;
    text-transform: uppercase;
    letter-spacing: 0.05em;
    color: var(--muted);
    margin: 0 0 8px 0;
  }
  .kv-grid {
    display: grid;
    grid-template-columns: 100px 1fr;
    gap: 4px 8px;
    font-size: 12px;
  }
  .kv-grid .k { color: var(--muted); }
  .kv-grid .v { color: var(--text); word-break: break-word; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11px; }
  .pill {
    display: inline-block;
    padding: 2px 6px;
    border-radius: 4px;
    font-size: 10px;
    font-weight: 600;
    margin-right: 4px;
  }
  .pill.crit { background: var(--crit-bg); color: var(--crit); border: 1px solid var(--crit); }
  .pill.batch { background: var(--batch-bg); color: var(--batch); border: 1px solid var(--batch); }
  .pill.ok { background: var(--leaf-bg); color: var(--leaf); border: 1px solid var(--leaf); }
  .pill.err { background: #3b1212; color: var(--failed); border: 1px solid var(--failed); }
  .link-list {
    list-style: none;
    padding: 0;
    margin: 6px 0 0 0;
    display: flex;
    flex-direction: column;
    gap: 4px;
    max-height: 150px;
    overflow-y: auto;
  }
  .link-list li button {
    width: 100%;
    text-align: left;
    background: #1d2330;
    border: 1px solid var(--panel-border);
    color: var(--text);
    border-radius: 5px;
    padding: 4px 8px;
    font-size: 11px;
    cursor: pointer;
    display: flex;
    justify-content: space-between;
    gap: 8px;
  }
  .link-list li button:hover { border-color: var(--accent); }
  .batch-item {
    background: #1d2330;
    border: 1px solid var(--panel-border);
    border-radius: 6px;
    padding: 6px 8px;
    margin-bottom: 6px;
    font-size: 11px;
    cursor: pointer;
  }
  .batch-item:hover, .batch-item.active { border-color: var(--batch); background: var(--batch-bg); }
  .muted { color: var(--muted); font-size: 12px; }
</style>
</head>
<body>
<header>
  <h1>$safeTitle</h1>
  <div class="kpis" id="kpis"></div>
</header>
<div class="toolbar">
  <label><input type="checkbox" id="toggle-internal"> Show compiler internals</label>
  <label><input type="checkbox" id="toggle-critical" checked> Highlight critical path</label>
  <input type="search" id="search-box" placeholder="Filter nodes by name...">
  <button class="btn" id="btn-fit">Fit</button>
  <button class="btn" id="btn-zoom-in">+</button>
  <button class="btn" id="btn-zoom-out">-</button>
  <button class="btn" id="btn-clear">Clear selection</button>
  <div class="legend">
    <span><i class="dot" style="background:var(--crit)"></i>Critical path</span>
    <span><i class="dot" style="background:var(--batch)"></i>Batched I/O</span>
    <span><i class="dot" style="background:var(--leaf)"></i>Leaf I/O</span>
    <span><i class="dot" style="background:var(--internal)"></i>Compiler internal</span>
  </div>
</div>
<main>
  <div id="canvas-wrap">
    <svg id="dag-svg">
      <defs>
        <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="#475569"></path>
        </marker>
        <marker id="arrow-crit" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="#f97316"></path>
        </marker>
        <marker id="arrow-hi" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="#93c5fd"></path>
        </marker>
      </defs>
      <g id="viewport"></g>
    </svg>
  </div>
  <aside>
    <div class="drawer-section" style="flex: 1 1 auto;" id="inspector">
      <h2>Node Inspector</h2>
      <p class="muted">Click any node in the DAG to inspect timings, slack/drag, batch rounds, and upstream/downstream dependencies.</p>
    </div>
    <div class="drawer-section" style="max-height: 38%;" id="batches-panel">
      <h2>Batch Rounds</h2>
      <div id="batch-list"></div>
    </div>
  </aside>
</main>
<script>
const PROFILE = $dataJson;
const state = {
  showInternal: $defaultShowInternal,
  highlightCritical: true,
  search: "",
  selectedNodeId: null,
  selectedBatchId: null,
  tx: 32, ty: 32, scale: 1
};

const NODE_W = 210, NODE_H = 54, COL_GAP = 72, ROW_GAP = 16;
const fmtMs = us => (us / 1000).toFixed(2) + " ms";
const shortLabel = loc => {
  const cleaned = loc.replace(/^memo:/, "");
  const parts = cleaned.split(".");
  const tail = parts.length > 2 ? parts.slice(-2).join(".") : cleaned;
  return tail.length > 28 ? tail.slice(0, 27) + "…" : tail;
};

function computeVisibleGraph() {
  const allById = new Map(PROFILE.nodes.map(n => [n.spanId, n]));
  const visible = PROFILE.nodes.filter(n => state.showInternal || !n.internal);
  const visibleIds = new Set(visible.map(n => n.spanId));

  // Transitive edge contraction across hidden internal nodes
  const depsMap = new Map();
  const revMap = new Map();
  for (const n of visible) {
    depsMap.set(n.spanId, []);
    revMap.set(n.spanId, []);
  }
  const cache = new Map();
  function resolveDeps(id, visiting = new Set()) {
    if (cache.has(id)) return cache.get(id);
    if (visiting.has(id)) return [];
    visiting.add(id);
    const node = allById.get(id);
    if (!node) return [];
    const out = new Set();
    for (const d of node.dependencies) {
      if (visibleIds.has(d)) {
        out.add(d);
      } else {
        for (const td of resolveDeps(d, visiting)) out.add(td);
      }
    }
    const arr = Array.from(out);
    cache.set(id, arr);
    return arr;
  }
  for (const n of visible) {
    const resolved = resolveDeps(n.spanId).filter(d => d !== n.spanId);
    depsMap.set(n.spanId, resolved);
    for (const d of resolved) revMap.get(d).push(n.spanId);
  }

  // Assign topological layers (leaves at layer 0 -> root on the right)
  const layer = new Map();
  function getLayer(id, visiting = new Set()) {
    if (layer.has(id)) return layer.get(id);
    if (visiting.has(id)) return 0;
    visiting.add(id);
    const ds = depsMap.get(id) || [];
    const l = ds.length === 0 ? 0 : 1 + Math.max(...ds.map(d => getLayer(d, visiting)));
    layer.set(id, l);
    return l;
  }
  for (const n of visible) getLayer(n.spanId);

  const columns = new Map();
  for (const n of visible) {
    const l = layer.get(n.spanId) || 0;
    if (!columns.has(l)) columns.set(l, []);
    columns.get(l).push(n);
  }
  const sortedLayers = Array.from(columns.keys()).sort((a, b) => a - b);
  const pos = new Map();
  let maxW = 0, maxH = 0;
  for (let ci = 0; ci < sortedLayers.length; ci++) {
    const col = columns.get(sortedLayers[ci]).sort((a, b) => a.startUs - b.startUs || a.spanId - b.spanId);
    const x = ci * (NODE_W + COL_GAP);
    for (let ri = 0; ri < col.length; ri++) {
      const y = ri * (NODE_H + ROW_GAP);
      pos.set(col[ri].spanId, { x, y });
      maxW = Math.max(maxW, x + NODE_W);
      maxH = Math.max(maxH, y + NODE_H);
    }
  }
  return { visible, visibleIds, depsMap, revMap, pos, maxW, maxH, allById };
}

let currentGraph = null;

function renderKpis() {
  const el = document.getElementById("kpis");
  const visibleCount = currentGraph ? currentGraph.visible.length : PROFILE.nodes.length;
  el.innerHTML = [
    '<div class="kpi">Total <strong>' + fmtMs(PROFILE.totalDurationUs) + '</strong></div>',
    '<div class="kpi">Nodes <strong>' + visibleCount + '/' + PROFILE.nodes.length + '</strong></div>',
    '<div class="kpi">Batches <strong>' + PROFILE.batchRounds.length + '</strong></div>',
    '<div class="kpi">Memo <strong>' + PROFILE.totalMemoHits + ' hit / ' + PROFILE.totalMemoMisses + ' miss</strong></div>'
  ].join("");
}

function renderBatches() {
  const list = document.getElementById("batch-list");
  if (!PROFILE.batchRounds.length) {
    list.innerHTML = '<p class="muted">No batch rounds recorded.</p>';
    return;
  }
  list.innerHTML = PROFILE.batchRounds.map(b => {
    const active = state.selectedBatchId === b.roundId ? " active" : "";
    return '<div class="batch-item' + active + '" data-batch="' + b.roundId + '">' +
      '<div><strong>Batch[' + esc(b.groupName) + ']</strong> (' + b.keyCount + ' keys)</div>' +
      '<div class="muted">' + fmtMs(b.startUs) + ' → ' + fmtMs(b.endUs) + ' (' + fmtMs(b.durationUs) + ') · ' + b.flushReason + '</div>' +
      '</div>';
  }).join("");
  list.querySelectorAll(".batch-item").forEach(item => {
    item.addEventListener("click", () => {
      const id = Number(item.dataset.batch);
      state.selectedBatchId = state.selectedBatchId === id ? null : id;
      state.selectedNodeId = null;
      renderGraph();
      renderBatches();
      renderInspector();
    });
  });
}

function esc(s) {
  return String(s).replace(/[&<>"']/g, c => ({ "&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;" }[c]));
}

function collectCone(startId, adj) {
  const visited = new Set([startId]);
  const stack = [startId];
  while (stack.length) {
    const cur = stack.pop();
    for (const nxt of (adj.get(cur) || [])) {
      if (!visited.has(nxt)) {
        visited.add(nxt);
        stack.push(nxt);
      }
    }
  }
  return visited;
}

function renderGraph() {
  currentGraph = computeVisibleGraph();
  renderKpis();
  const vp = document.getElementById("viewport");
  const { visible, depsMap, revMap, pos } = currentGraph;

  let focusedIds = null;
  if (state.selectedNodeId != null && currentGraph.visibleIds.has(state.selectedNodeId)) {
    const up = collectCone(state.selectedNodeId, depsMap);
    const down = collectCone(state.selectedNodeId, revMap);
    focusedIds = new Set([...up, ...down]);
  } else if (state.selectedBatchId != null) {
    const batch = PROFILE.batchRounds.find(b => b.roundId === state.selectedBatchId);
    if (batch) focusedIds = new Set(batch.callerSpanIds.filter(id => currentGraph.visibleIds.has(id)));
  } else if (state.search.trim()) {
    const q = state.search.trim().toLowerCase();
    focusedIds = new Set(visible.filter(n => n.location.toLowerCase().includes(q)).map(n => n.spanId));
  }

  let edgesHtml = "";
  for (const consumer of visible) {
    const cp = pos.get(consumer.spanId);
    for (const depId of (depsMap.get(consumer.spanId) || [])) {
      const dp = pos.get(depId);
      if (!dp) continue;
      const x1 = dp.x + NODE_W, y1 = dp.y + NODE_H / 2;
      const x2 = cp.x, y2 = cp.y + NODE_H / 2;
      const mx = (x1 + x2) / 2;
      const depNode = currentGraph.allById.get(depId);
      const isCrit = state.highlightCritical && consumer.criticalPath && depNode && depNode.criticalPath;
      const isFocused = focusedIds && focusedIds.has(consumer.spanId) && focusedIds.has(depId);
      const dimmed = focusedIds && !isFocused;
      const cls = "edge" + (isFocused ? " highlight" : (isCrit ? " critical" : "")) + (dimmed ? " dimmed" : "");
      const marker = isFocused ? "url(#arrow-hi)" : (isCrit ? "url(#arrow-crit)" : "url(#arrow)");
      edgesHtml += '<path class="' + cls + '" d="M ' + x1 + ' ' + y1 + ' C ' + mx + ' ' + y1 + ', ' + mx + ' ' + y2 + ', ' + x2 + ' ' + y2 + '" marker-end="' + marker + '"/>';
    }
  }

  let nodesHtml = "";
  for (const n of visible) {
    const p = pos.get(n.spanId);
    const isLeaf = n.dependencies.length === 0;
    const classes = ["node-card"];
    if (n.internal) classes.push("internal");
    else if (n.batchRounds > 0) classes.push("batched");
    else if (isLeaf) classes.push("leaf");
    if (state.highlightCritical && n.criticalPath) classes.push("critical");
    if (n.status === "FAILED") classes.push("failed");
    if (state.selectedNodeId === n.spanId) classes.push("selected");
    if (focusedIds && !focusedIds.has(n.spanId)) classes.push("dimmed");

    const badge = n.criticalPath ? "CRIT" : (n.batchRounds > 0 ? "BATCH" : (isLeaf ? "LEAF" : ""));
    const badgeColor = n.criticalPath ? "#f97316" : (n.batchRounds > 0 ? "#38bdf8" : "#34d399");
    nodesHtml += '<g class="' + classes.join(" ") + '" data-id="' + n.spanId + '" transform="translate(' + p.x + ',' + p.y + ')">' +
      '<rect class="box" width="' + NODE_W + '" height="' + NODE_H + '"/>' +
      '<text x="10" y="21" fill="#e6ebf5" font-size="12" font-weight="600">' + esc(shortLabel(n.location)) + '</text>' +
      '<text x="10" y="40" fill="#94a3b8" font-size="11">' + fmtMs(n.durationUs) + ' · #' + n.spanId + '</text>' +
      (badge ? '<text x="' + (NODE_W - 10) + '" y="40" text-anchor="end" fill="' + badgeColor + '" font-size="10" font-weight="700">' + badge + '</text>' : '') +
      '</g>';
  }

  vp.innerHTML = edgesHtml + nodesHtml;
  applyTransform();

  vp.querySelectorAll(".node-card").forEach(g => {
    g.addEventListener("click", ev => {
      ev.stopPropagation();
      const id = Number(g.dataset.id);
      state.selectedNodeId = state.selectedNodeId === id ? null : id;
      state.selectedBatchId = null;
      renderGraph();
      renderBatches();
      renderInspector();
    });
  });
}

function renderInspector() {
  const el = document.getElementById("inspector");
  if (state.selectedNodeId == null) {
    el.innerHTML = '<h2>Node Inspector</h2><p class="muted">Click any node in the DAG to inspect timings, slack/drag, batch rounds, and upstream/downstream dependencies.</p>';
    return;
  }
  const n = currentGraph.allById.get(state.selectedNodeId);
  if (!n) return;
  const ups = (currentGraph.depsMap.get(n.spanId) || []).map(id => currentGraph.allById.get(id)).filter(Boolean);
  const downs = (currentGraph.revMap.get(n.spanId) || []).map(id => currentGraph.allById.get(id)).filter(Boolean);
  const relatedBatches = PROFILE.batchRounds.filter(b => b.callerSpanIds.includes(n.spanId));

  const pills = [
    '<span class="pill ' + (n.status === "OK" ? "ok" : "err") + '">' + n.status + '</span>',
    n.criticalPath ? '<span class="pill crit">CRITICAL PATH</span>' : "",
    n.batchRounds > 0 ? '<span class="pill batch">BATCHED ×' + n.batchRounds + '</span>' : ""
  ].join("");

  const renderLinks = (title, items) => {
    if (!items.length) return "";
    return '<div style="margin-top:10px;"><div class="k" style="font-size:11px;color:var(--muted);">' + title + ' (' + items.length + ')</div>' +
      '<ul class="link-list">' + items.map(x =>
        '<li><button data-jump="' + x.spanId + '"><span>' + esc(shortLabel(x.location)) + '</span><span class="muted">' + fmtMs(x.durationUs) + '</span></button></li>'
      ).join("") + '</ul></div>';
  };

  el.innerHTML = '<h2>Node #' + n.spanId + '</h2>' +
    '<div style="margin-bottom:8px;">' + pills + '</div>' +
    '<div class="kv-grid">' +
      '<div class="k">Location</div><div class="v">' + esc(n.location) + '</div>' +
      '<div class="k">Window</div><div class="v">' + fmtMs(n.startUs) + ' → ' + fmtMs(n.endUs) + '</div>' +
      '<div class="k">Duration</div><div class="v">' + fmtMs(n.durationUs) + '</div>' +
      '<div class="k">Slack</div><div class="v">' + fmtMs(n.slackUs) + '</div>' +
      '<div class="k">Drag</div><div class="v">' + fmtMs(n.dragUs) + '</div>' +
      (relatedBatches.length ? '<div class="k">Batches</div><div class="v">' + relatedBatches.map(b => esc(b.groupName) + ' (' + b.keyCount + ' keys, ' + fmtMs(b.durationUs) + ')').join(", ") + '</div>' : '') +
    '</div>' +
    renderLinks("Upstream dependencies", ups) +
    renderLinks("Downstream dependents", downs);

  el.querySelectorAll("[data-jump]").forEach(btn => {
    btn.addEventListener("click", () => {
      state.selectedNodeId = Number(btn.dataset.jump);
      renderGraph();
      renderInspector();
    });
  });
}

function applyTransform() {
  document.getElementById("viewport").setAttribute("transform", 'translate(' + state.tx + ',' + state.ty + ') scale(' + state.scale + ')');
}

function fitToScreen() {
  if (!currentGraph) return;
  const wrap = document.getElementById("canvas-wrap");
  const w = wrap.clientWidth || 900, h = wrap.clientHeight || 600;
  const gw = Math.max(1, currentGraph.maxW), gh = Math.max(1, currentGraph.maxH);
  const pad = 40;
  state.scale = Math.min(1.15, Math.max(0.18, Math.min((w - pad * 2) / gw, (h - pad * 2) / gh)));
  state.tx = Math.max(20, (w - gw * state.scale) / 2);
  state.ty = Math.max(20, (h - gh * state.scale) / 2);
  applyTransform();
}

// Pan & zoom
const wrap = document.getElementById("canvas-wrap");
let dragging = false, dragX = 0, dragY = 0;
wrap.addEventListener("mousedown", e => {
  dragging = true; dragX = e.clientX - state.tx; dragY = e.clientY - state.ty;
  wrap.classList.add("dragging");
});
window.addEventListener("mousemove", e => {
  if (!dragging) return;
  state.tx = e.clientX - dragX; state.ty = e.clientY - dragY;
  applyTransform();
});
window.addEventListener("mouseup", () => { dragging = false; wrap.classList.remove("dragging"); });
wrap.addEventListener("wheel", e => {
  e.preventDefault();
  const rect = wrap.getBoundingClientRect();
  const mx = e.clientX - rect.left, my = e.clientY - rect.top;
  const factor = e.deltaY < 0 ? 1.12 : 0.89;
  const next = Math.min(2.5, Math.max(0.12, state.scale * factor));
  state.tx = mx - (mx - state.tx) * (next / state.scale);
  state.ty = my - (my - state.ty) * (next / state.scale);
  state.scale = next;
  applyTransform();
}, { passive: false });

document.getElementById("toggle-internal").checked = state.showInternal;
document.getElementById("toggle-internal").addEventListener("change", e => {
  state.showInternal = e.target.checked;
  renderGraph();
  fitToScreen();
});
document.getElementById("toggle-critical").addEventListener("change", e => {
  state.highlightCritical = e.target.checked;
  renderGraph();
});
document.getElementById("search-box").addEventListener("input", e => {
  state.search = e.target.value;
  renderGraph();
});
document.getElementById("btn-fit").addEventListener("click", fitToScreen);
document.getElementById("btn-zoom-in").addEventListener("click", () => { state.scale = Math.min(2.5, state.scale * 1.2); applyTransform(); });
document.getElementById("btn-zoom-out").addEventListener("click", () => { state.scale = Math.max(0.12, state.scale / 1.2); applyTransform(); });
document.getElementById("btn-clear").addEventListener("click", () => {
  state.selectedNodeId = null; state.selectedBatchId = null; state.search = "";
  document.getElementById("search-box").value = "";
  renderGraph(); renderBatches(); renderInspector();
});

renderGraph();
renderBatches();
renderInspector();
fitToScreen();
</script>
</body>
</html>
"""
}

private fun buildProfileDataJson(report: CascadeProfileReport): String {
    val sb = StringBuilder(2048)
    sb.append('{')
    sb.append("\"totalDurationUs\":").append(report.totalDurationNanos / 1_000L)
    sb.append(",\"totalMemoHits\":").append(report.totalMemoHits)
    sb.append(",\"totalMemoMisses\":").append(report.totalMemoMisses)
    sb.append(",\"nodes\":[")
    report.nodes.forEachIndexed { idx, node ->
        if (idx > 0) sb.append(',')
        val startUs = node.startNanos / 1_000L
        val durUs = maxOf(1L, node.durationNanos / 1_000L)
        val endUs = startUs + durUs
        sb.append("{\"spanId\":").append(node.spanId)
        sb.append(",\"location\":\"").append(escapeJsonString(node.location)).append('"')
        sb.append(",\"startUs\":").append(startUs)
        sb.append(",\"endUs\":").append(endUs)
        sb.append(",\"durationUs\":").append(durUs)
        sb.append(",\"slackUs\":").append(node.slackNanos / 1_000L)
        sb.append(",\"dragUs\":").append(node.dragNanos / 1_000L)
        sb.append(",\"status\":\"").append(node.status.name).append('"')
        sb.append(",\"criticalPath\":").append(node.criticalPath)
        sb.append(",\"batchRounds\":").append(node.batchRounds)
        sb.append(",\"internal\":").append(isInternalCompilerNode(node.location))
        sb.append(",\"dependencies\":")
        sb.append(node.dependencySpanIds.joinToString(prefix = "[", postfix = "]"))
        sb.append('}')
    }
    sb.append("],\"batchRounds\":[")
    report.batchRounds.forEachIndexed { idx, round ->
        if (idx > 0) sb.append(',')
        val startUs = round.startNanos / 1_000L
        val durUs = maxOf(1L, round.durationNanos / 1_000L)
        sb.append("{\"roundId\":").append(round.roundId)
        sb.append(",\"groupName\":\"").append(escapeJsonString(round.groupName)).append('"')
        sb.append(",\"startUs\":").append(startUs)
        sb.append(",\"endUs\":").append(startUs + durUs)
        sb.append(",\"durationUs\":").append(durUs)
        sb.append(",\"keyCount\":").append(round.keyCount)
        sb.append(",\"flushReason\":\"").append(round.flushReason.name).append('"')
        sb.append(",\"status\":\"").append(round.status.name).append('"')
        sb.append(",\"callerSpanIds\":")
        sb.append(round.callerSpanIds.joinToString(prefix = "[", postfix = "]"))
        sb.append('}')
    }
    sb.append("]}")
    return sb.toString()
}

private fun escapeHtmlText(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}
