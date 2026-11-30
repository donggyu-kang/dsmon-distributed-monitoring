// Service dependency map (hand-written SVG layout). Nodes = services discovered at runtime,
// edges = caller->callee relations observed on the wire (no static service list).

// Shared status vocabulary: plain-English label, colour and icon (always icon + text, never colour alone).
const GREEN = "#1b7f3f", AMBER = "#a65f00", RED = "#c62828", GRAY = "#6b7280";
const STATE_META = {
  UP:          { label: "Healthy",        color: GREEN, rank: 5, desc: "Responding normally" },
  WARN:        { label: "Degraded",       color: AMBER, rank: 3, desc: "Slow, erroring or under heavy load" },
  SUSPECTED:   { label: "Checking",       color: AMBER, rank: 2, desc: "Some nodes cannot reach it; still verifying" },
  UNREACHABLE: { label: "Not responding", color: RED,   rank: 1, desc: "Not answering health checks" },
  DOWN:        { label: "Stopped",        color: RED,   rank: 0, desc: "The container is not running" },
  UNKNOWN:     { label: "No data",        color: GRAY,  rank: 4, desc: "No measurements received yet" },
  EXTERNAL:    { label: "Outside the cluster", color: GRAY, rank: 6, desc: "" },
};
const NODE_LABEL = { UP: "Up", SUSPECTED: "Checking", UNREACHABLE: "Not responding", DOWN: "Down", UNKNOWN: "No data" };
const stateMeta = s => STATE_META[s] || STATE_META.UNKNOWN;
// 16x16 icon glyphs, one distinct shape per state
const ICONS = {
  UP: `<circle cx="8" cy="8" r="7.5" fill="${GREEN}"/><path d="M4.6 8.3l2.3 2.3 4.5-5" fill="none" stroke="#fff" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>`,
  WARN: `<path d="M8 1.2L15.2 14H.8z" fill="${AMBER}" stroke="${AMBER}" stroke-width="1" stroke-linejoin="round"/><path d="M8 6v3.8M8 11.6v.6" stroke="#fff" stroke-width="1.7" stroke-linecap="round"/>`,
  SUSPECTED: `<circle cx="8" cy="8" r="6.8" fill="#fff" stroke="${AMBER}" stroke-width="1.6"/><path d="M6.1 6.3a1.9 1.9 0 1 1 2.8 1.7c-.7.4-.9.8-.9 1.4M8 11.5v.4" fill="none" stroke="${AMBER}" stroke-width="1.6" stroke-linecap="round"/>`,
  UNREACHABLE: `<circle cx="8" cy="8" r="6.8" fill="#fff" stroke="${RED}" stroke-width="1.6"/><path d="M3.8 12.2L12.2 3.8" stroke="${RED}" stroke-width="1.6" stroke-linecap="round"/>`,
  DOWN: `<circle cx="8" cy="8" r="7.5" fill="${RED}"/><path d="M5.4 5.4l5.2 5.2M10.6 5.4l-5.2 5.2" stroke="#fff" stroke-width="1.8" stroke-linecap="round"/>`,
  UNKNOWN: `<circle cx="8" cy="8" r="6.8" fill="#fff" stroke="${GRAY}" stroke-width="1.6"/><path d="M5.2 8h5.6" stroke="${GRAY}" stroke-width="1.6" stroke-linecap="round"/>`,
  EXTERNAL: `<circle cx="8" cy="8" r="6.8" fill="#fff" stroke="${GRAY}" stroke-width="1.6"/><path d="M4.5 8h6.5M8.5 5.2L11.3 8l-2.8 2.8" fill="none" stroke="${GRAY}" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/>`,
};
const iconHTML = (s, size) => `<svg class="ic" viewBox="0 0 16 16" ${size ? `width="${size}" height="${size}"` : ""} aria-hidden="true">${ICONS[s] || ICONS.UNKNOWN}</svg>`;
const EDGE_COLOR = { ok: "#7b8aa0", slow: "#c77700", failed: "#c62828", errors: "#d9480f", idle: "#cbd2db", tcp: "#94a3b8" };
const EDGE_NAME = { ok: "Normal", slow: "Slow", failed: "Failing or timing out", errors: "Returning server errors", idle: "No recent traffic", tcp: "Connection only" };
const SVGNS = "http://www.w3.org/2000/svg";
const topoState = { selected: null, search: "", data: null };
const escT = s => String(s ?? "").replace(/[&<>]/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;" }[c]));
const DETAIL_HINT = "Select a service or a connection to see its details. Selecting a service highlights everything it calls and everything that calls it.";

function el(tag, attrs, parent) {
  const e = document.createElementNS(SVGNS, tag);
  for (const k in attrs) e.setAttribute(k, attrs[k]);
  if (parent) parent.appendChild(e);
  return e;
}

function layout(nodes, edges) {
  const ids = nodes.map(n => n.id);
  const inc = {}, out = {};
  ids.forEach(i => { inc[i] = []; out[i] = []; });
  edges.forEach(e => { if (inc[e.dst] && out[e.src]) { out[e.src].push(e.dst); inc[e.dst].push(e.src); } });
  const depth = {};
  const kind = Object.fromEntries(nodes.map(n => [n.id, n.kind]));
  // entry points: traffic sources outside the cluster first, then services nobody calls
  const roots = ids.filter(i => kind[i] === "external" && out[i].length)
    .concat(ids.filter(i => kind[i] !== "external" && inc[i].length === 0 && out[i].length > 0));
  // DFS from the roots marks back-edges (cycles) so that layering works on a DAG
  const visited = new Set(), onStack = new Set(), back = new Set();
  const dfs = u => { visited.add(u); onStack.add(u);
    for (const v of out[u]) { if (onStack.has(v)) back.add(u + ">" + v); else if (!visited.has(v)) dfs(v); }
    onStack.delete(u); };
  roots.forEach(r => visited.has(r) || dfs(r));
  ids.forEach(i => visited.has(i) || !out[i].length || dfs(i));
  const dag = edges.filter(e => e.src !== e.dst && !back.has(e.src + ">" + e.dst) && inc[e.dst] && out[e.src]);
  dag.forEach(e => { if (!dag.some(x => x.dst === e.src)) depth[e.src] = 0; });
  // longest-path layering
  for (let iter = 0; iter < ids.length; iter++) {
    let changed = false;
    for (const e of dag) {
      if (depth[e.src] === undefined) continue;
      const d = depth[e.src] + 1;
      if (depth[e.dst] === undefined || depth[e.dst] < d) { depth[e.dst] = d; changed = true; }
    }
    if (!changed) break;
  }
  let maxD = Math.max(0, ...Object.values(depth));
  const isolated = ids.filter(i => depth[i] === undefined);
  isolated.forEach(i => depth[i] = maxD + 1);
  if (isolated.length) maxD += 1;
  const cols = {};
  ids.forEach(i => (cols[depth[i]] = cols[depth[i]] || []).push(i));
  const pos = {};
  for (let d = 0; d <= maxD; d++) {
    const col = cols[d] || [];
    // barycentre ordering against the previous column
    col.sort((a, b) => bary(a) - bary(b) || a.localeCompare(b));
    col.forEach((id, k) => pos[id] = { d, k, n: col.length });
  }
  function bary(id) {
    const ps = inc[id].filter(p => pos[p]);
    if (!ps.length) return 0;
    return ps.reduce((s, p) => s + pos[p].k / Math.max(1, pos[p].n), 0) / ps.length;
  }
  return { pos, maxD, isolated };
}

function edgeKind(e) { return ["failed", "slow", "idle", "errors"].includes(e.status) ? e.status : e.protocol === "tcp" ? "tcp" : "ok"; }

function renderTopology(svg, data) {
  topoState.data = data;
  const showIdle = document.getElementById("map-idle").checked;
  const edges = data.edges.filter(e => showIdle || e.status !== "idle");
  const nodes = data.nodes;
  const W = svg.clientWidth || 1200, H = svg.clientHeight || 700;
  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);
  svg.innerHTML = "";
  const defs = el("defs", {}, svg);
  for (const [k, c] of Object.entries(EDGE_COLOR)) {
    // fixed-size arrow heads (userSpaceOnUse): independent of the edge width
    const m = el("marker", { id: `arr-${k}`, viewBox: "0 0 10 10", refX: 9, refY: 5, markerWidth: 11, markerHeight: 11,
                             markerUnits: "userSpaceOnUse", orient: "auto-start-reverse" }, defs);
    el("path", { d: "M0,0 L10,5 L0,10 z", fill: c }, m);
  }
  const { pos, maxD } = layout(nodes, edges);
  const NW = 164, NH = 52;
  const colW = (W - NW - 40) / Math.max(1, maxD);
  const P = {};
  for (const n of nodes) {
    const p = pos[n.id];
    const x = 20 + p.d * colW;
    const gap = (H - 30) / p.n;
    const y = 15 + gap * p.k + gap / 2 - NH / 2;
    P[n.id] = { x, y, cx: x + NW / 2, cy: y + NH / 2 };
  }
  // highlight set
  const hl = highlightSet(nodes, edges);
  const gE = el("g", {}, svg), gL = el("g", {}, svg), gN = el("g", {}, svg);
  for (const e of edges) {
    const a = P[e.src], b = P[e.dst];
    if (!a || !b) continue;
    const kind = edgeKind(e);
    const x1 = a.x + NW, y1 = a.cy, x2 = b.x, y2 = b.cy;
    let d;
    if (x2 > x1) { const mx = (x1 + x2) / 2; d = `M${x1},${y1} C${mx},${y1} ${mx},${y2} ${x2 - 2},${y2}`; }
    else { d = `M${a.cx},${a.y + NH} C${a.cx},${a.y + NH + 60} ${b.cx},${b.y + NH + 60} ${b.cx},${b.y + NH + 2}`; }
    const width = e.protocol === "http" ? Math.min(6, 1.4 + Math.log2(1 + e.rps * 4) * 0.8) : 1.5;
    const dim = hl && !(hl.has(e.src) && hl.has(e.dst));
    const path = el("path", { d, fill: "none", stroke: EDGE_COLOR[kind], "stroke-width": width,
                              "stroke-dasharray": kind === "failed" ? "7 5" : kind === "tcp" ? "2 4" : "",
                              "marker-end": `url(#arr-${kind})`, opacity: dim ? 0.12 : (kind === "idle" ? 0.7 : 0.95),
                              class: "edge", style: "cursor:pointer" }, gE);
    path.addEventListener("mousemove", ev => showTip(ev, edgeTip(e)));
    path.addEventListener("mouseleave", hideTip);
    path.addEventListener("click", ev => { ev.stopPropagation(); showEdgeDetail(e); });
    // label
    const lx = (x1 + x2) / 2, ly = (y1 + y2) / 2 - 5;
    let label = "";
    if (kind === "failed") label = e.timeouts ? `Timing out ${(e.live.errors / Math.max(1, e.live.n) * 100 || e.err_rate * 100).toFixed(0)}%`
                                              : (e.live.syn_fail ? `Can't connect ×${e.live.syn_fail}` : "Failing");
    else if (kind === "errors") label = `Errors ${(e.live.errors / Math.max(1, e.live.n) * 100).toFixed(0)}% · ${e.rps.toFixed(1)}/s`;
    else if (e.protocol === "http") label = `${fmtMs(e.live.p95_ms ?? e.p95_ms)} · ${e.rps.toFixed(1)}/s`;
    else label = `port ${e.ports.join(",")} · ${e.pooled_conns || e.syn_ok} conn.`;
    if (x2 > x1 && !dim) {
      const t = el("text", { x: lx, y: ly, fill: kind === "failed" ? "#a31f1f" : kind === "errors" ? "#b23a0a" : kind === "slow" ? "#8f5300" : "#4b5565",
                              "font-size": 12, "text-anchor": "middle", "paint-order": "stroke", stroke: "#fff",
                              "stroke-width": 4, "pointer-events": "none" }, gL);
      t.textContent = label;
    }
  }
  for (const n of nodes) {
    const p = P[n.id];
    const meta = stateMeta(n.state);
    const bad = !["UP", "UNKNOWN", "EXTERNAL"].includes(n.state);
    const dim = hl && !hl.has(n.id);
    const sel = topoState.selected === n.id;
    const g = el("g", { transform: `translate(${p.x},${p.y})`, opacity: dim ? 0.25 : 1, style: "cursor:pointer" }, gN);
    el("rect", { width: NW, height: NH, rx: 8, fill: bad ? (meta.color === RED ? "#fdf3f2" : "#fff8ea") : "#fff",
                 stroke: sel ? "#1f5fd1" : bad ? meta.color : "#c3c9d4", "stroke-width": sel ? 2.5 : bad ? 1.8 : 1.2 }, g);
    const ic = el("g", { transform: "translate(10,8) scale(1.0)" }, g);
    ic.innerHTML = ICONS[n.state] || ICONS.UNKNOWN;
    const t1 = el("text", { x: 33, y: 21, fill: "#1c2230", "font-size": 14, "font-weight": 600 }, g);
    t1.textContent = n.id.length > 16 ? n.id.slice(0, 15) + "…" : n.id;
    const t2 = el("text", { x: 10, y: 41, fill: "#596273", "font-size": 12 }, g);
    t2.textContent = n.kind === "external" ? "Outside the cluster" : `${meta.label}${n.node ? " · " + n.node : ""}`;
    g.addEventListener("click", ev => { ev.stopPropagation(); topoState.selected = topoState.selected === n.id ? null : n.id;
                                        renderTopology(svg, topoState.data); showNodeDetail(n, data); });
    g.addEventListener("mousemove", ev => showTip(ev, `<b>${escT(n.id)}</b><br>${meta.label}${(n.reasons || []).length ? "<br>" + n.reasons.map(escT).join("<br>") : ""}`));
    g.addEventListener("mouseleave", hideTip);
  }
  svg.onclick = () => { topoState.selected = null; renderTopology(svg, topoState.data);
                        document.getElementById("detail").innerHTML = DETAIL_HINT; };
}

function highlightSet(nodes, edges) {
  const q = topoState.search.trim().toLowerCase();
  let seeds = [];
  if (topoState.selected) seeds = [topoState.selected];
  else if (q) seeds = nodes.filter(n => n.id.toLowerCase().includes(q)).map(n => n.id);
  if (!seeds.length) return q ? new Set() : null;
  const set = new Set(seeds);
  // downstream + upstream closure of the seeds (path highlight)
  for (const dir of ["down", "up"]) {
    const stack = [...seeds];
    while (stack.length) {
      const cur = stack.pop();
      for (const e of edges) {
        const nxt = dir === "down" ? (e.src === cur ? e.dst : null) : (e.dst === cur ? e.src : null);
        if (nxt && !set.has(nxt + dir)) { set.add(nxt); set.add(nxt + dir); stack.push(nxt); }
      }
    }
  }
  return set;
}

function edgeTip(e) {
  const l = e.live || {};
  const k = edgeKind(e);
  return `<b>${escT(e.src)} → ${escT(e.dst)}</b><br>${e.protocol === "http" ? "Web requests (HTTP)" : "Connections only (TCP)"}${e.ports.length ? ", port " + e.ports.join(", ") : ""}<br>` +
    `Condition: <b>${EDGE_NAME[k]}</b><br>` +
    (e.protocol === "http" ? `Requests: ${e.requests} total, ${e.rps.toFixed(2)} per second<br>Typical response: ${fmtMs(e.p50_ms)}<br>Slowest 5%: ${fmtMs(e.p95_ms)}<br>` +
      `Failed requests: ${(e.err_rate * 100).toFixed(1)}% · timeouts: ${e.timeouts}<br>` : "") +
    `Connection attempts: ${e.syn_ok} succeeded, ${e.syn_fail} failed${e.syn_rtt_ms != null ? ` (${e.syn_rtt_ms} ms to connect)` : ""}<br>` +
    `Kept-open connections: ${e.pooled_conns}<br>` +
    `Last 15 s: ${l.n ?? 0} requests, ${l.errors ?? 0} failed, slowest 5% ${fmtMs(l.p95_ms)}`;
}

function showEdgeDetail(e) {
  document.getElementById("detail").innerHTML = edgeTip(e) +
    (e.endpoints.length ? "<h4>Most requested</h4><table>" + e.endpoints.map(([ep, n]) => `<tr><td>${escT(ep)}</td><td>${n}</td></tr>`).join("") + "</table>" : "") +
    `<h4>First seen</h4>${e.first_seen ? new Date(e.first_seen * 1000).toLocaleTimeString("en-GB") : "–"}`;
}

function showNodeDetail(n, data) {
  const ins = data.edges.filter(e => e.dst === n.id), outs = data.edges.filter(e => e.src === n.id);
  const row = e => `<tr><td>${e.src === n.id ? "→ " + escT(e.dst) : "← " + escT(e.src)}</td><td>${e.protocol === "http" ? fmtMs(e.p95_ms) : "port " + e.ports.join(",")}</td><td>${EDGE_NAME[edgeKind(e)]}</td></tr>`;
  const meta = stateMeta(n.state);
  document.getElementById("detail").innerHTML =
    `<div class="big">${escT(n.id)}</div><div class="st ${n.state}">${iconHTML(n.state)} ${meta.label}</div>` +
    `${n.node ? "<div>Runs on " + escT(n.node) + "</div>" : ""}${(n.reasons || []).map(r => "<div>" + escT(r) + "</div>").join("")}` +
    (n.kind === "external" ? "" : `<div>Slowest 5% of requests: ${fmtMs(n.p95_ms)} · ${n.rps ?? 0} requests/s · health check ${fmtMs(n.probe_l7_ms)}</div>`) +
    `<h4>Called by (${ins.length})</h4><table>${ins.map(row).join("")}</table>` +
    `<h4>Calls (${outs.length})</h4><table>${outs.map(row).join("")}</table>`;
}

function fmtMs(v) { return v == null ? "–" : v >= 1000 ? (v / 1000).toFixed(2) + " s" : v >= 10 ? v.toFixed(0) + " ms" : v.toFixed(1) + " ms"; }

let tipEl;
function showTip(ev, html) {
  tipEl = tipEl || Object.assign(document.body.appendChild(document.createElement("div")), { className: "tooltip" });
  tipEl.innerHTML = html; tipEl.style.display = "block";
  tipEl.style.left = Math.min(ev.clientX + 14, innerWidth - tipEl.offsetWidth - 8) + "px";
  tipEl.style.top = Math.min(ev.clientY + 12, innerHeight - tipEl.offsetHeight - 8) + "px";
}
function hideTip() { if (tipEl) tipEl.style.display = "none"; }
