// Dashboard controller: polls the collector API and renders the Overview and Service Map views.
// API used: /api/v1/overview, /api/v1/series, /api/v1/topology, /api/v1/discovery (unchanged).
const $ = id => document.getElementById(id);
let view = "overview", ov = null, fetchedAt = 0;
const SERIES = {};
const ui = { showHealthy: null, drawerSvc: null, chartSvc: "" };

document.querySelectorAll(".tab").forEach(b => b.onclick = () => {
  document.querySelectorAll(".tab").forEach(x => x.classList.toggle("active", x === b));
  view = b.dataset.view;
  document.querySelectorAll(".view").forEach(v => v.classList.toggle("active", v.id === view));
  if (view === "map") refreshMap(); else drawAll();
});
$("map-search").oninput = e => { topoState.search = e.target.value; if (topoState.data) renderTopology($("topo"), topoState.data); };
$("map-window").onchange = refreshMap;
$("map-idle").onchange = () => topoState.data && renderTopology($("topo"), topoState.data);
$("chart-svc").onchange = e => { ui.chartSvc = e.target.value; drawAll(); };
$("toggle-healthy").onclick = () => { ui.showHealthy = !healthyShown(); renderServices(); };
$("scrim").onclick = closeDrawer;
document.addEventListener("keydown", e => { if (e.key === "Escape") closeDrawer(); });

async function api(p) { const r = await fetch(p, { cache: "no-store" }); if (!r.ok) throw new Error(r.status); return r.json(); }
const dur = s => { s = Math.round(s); return s < 60 ? `${s} s` : s < 3600 ? `${Math.floor(s / 60)} min${s % 60 ? ` ${s % 60} s` : ""}` : `${(s / 3600).toFixed(1)} h`; };
const ago = ts => `${dur(Math.max(0, Date.now() / 1000 - ts))} ago`;
const hhmmss = ts => ts ? new Date(ts * 1000).toLocaleTimeString("en-GB", { hour12: false }) : "–";
const pctf = v => v == null ? "–" : `${v.toFixed(0)}%`;
const msf = v => v == null ? "–" : v >= 1000 ? `${(v / 1000).toFixed(1)} s` : `${v.toFixed(v < 10 ? 1 : 0)} ms`;
const esc = s => String(s ?? "").replace(/[&<>"]/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
const plural = (n, one, many) => `${n} ${n === 1 ? one : many}`;
const names = a => (a || []).join(", ");

// ---------- plain-English wording ----------
const SEV_ICON = {
  critical: `<svg class="ic" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="7.5" fill="${RED}"/><path d="M8 4.2v4.4M8 11v.6" stroke="#fff" stroke-width="1.8" stroke-linecap="round"/></svg>`,
  warning: iconHTML("WARN"), resolved: iconHTML("UP"),
};
const sevOf = i => i.status === "resolved" ? "resolved" : i.severity;
const SEV_LABEL = { critical: "Critical", warning: "Warning", resolved: "Recovered" };

function describe(i) {
  const ev = i.evidence || {}, e = i.entity, t = i.title || "";
  const [a, b] = String(e).split("->");
  const num = re => { const m = re.exec(t); return m ? m : null; };
  switch (i.rule) {
    case "latency":
      return { h: `${e} is responding slowly`,
               d: `The slowest 5% of requests take ${msf(ev.value_ms)}${ev.baseline_p95_ms ? ` (usually about ${msf(ev.baseline_p95_ms)})` : ""}.` };
    case "error_rate": {
      const m = num(/(\d+)% \((\d+)\/(\d+) requests\)/);
      return { h: `${e} is returning errors`, d: m ? `${m[1]}% of requests failed (${m[2]} of ${m[3]}).` : t };
    }
    case "cpu_saturation": {
      const m = num(/(\d+)%/);
      return { h: `${e} is running out of CPU`, d: m ? `It is using ${m[1]}% of its CPU limit.` : t };
    }
    case "memory_pressure": {
      const m = num(/(\d+)%/);
      return { h: `${e} is running low on memory`, d: m ? `It is using ${m[1]}% of its memory limit.` : t };
    }
    case "oom_kill":
      return { h: `${e} ran out of memory`, d: "The container was killed for exceeding its memory limit." };
    case "availability": {
      const f = ev.failing_vantages || [];
      const viaNode = String(i.caused_by || "").startsWith("node:");
      if (i.severity === "warning") return { h: `${e} may be unreachable from some nodes`,
        d: f.length ? `Failed to connect from ${names(f)}; other nodes can still reach it.` : t };
      return { h: `${e} is not responding`,
        d: viaNode ? `Its node (${i.caused_by.slice(5)}) is not responding.`
                   : f.length ? `Failed to connect from ${names(f)}${ev.votes ? ` (${f.length} of ${ev.votes} nodes)` : ""}.` : t };
    }
    case "container_state":
      return { h: `${e} has stopped`, d: `The container is not running${t.includes(":") ? ` (${t.split(":").slice(1).join(":").trim()})` : ""}.` };
    case "heartbeat_lost":
      return { h: `${e} stopped reporting`, d: `No heartbeat has arrived from this node's monitoring agent, so its services cannot be checked.` };
    case "edge_failure":
      return { h: `${a} cannot reliably call ${b}`, d: `Requests from ${a} to ${b} are failing or timing out.` };
    case "edge_latency":
      return { h: `Calls from ${a} to ${b} are slow`, d: `The slowest 5% take ${msf(ev.p95_ms)}.` };
    default: return { h: t, d: ev.text || "" };
  }
}
const rawTip = i => `${i.title}\nrule: ${i.rule} · seen ${i.occurrences}×${i.flaps ? ` · flapped ${i.flaps}×` : ""}${i.first_seen ? ` · detected ${(i.opened_ts - i.first_seen).toFixed(1)} s after onset` : ""}${(i.evidence || {}).text ? "\n" + i.evidence.text : ""}`;
const entityLink = i => i.entity_type === "svc" ? `<button class="entity" data-svc="${esc(i.entity)}">${esc(i.entity)}</button>` : esc(i.entity);

// ---------- overview ----------
async function refreshOverview() {
  try { ov = await api("/api/v1/overview"); fetchedAt = Date.now(); }
  catch (e) { $("sub").textContent = "Can't reach the collector"; $("sub").classList.add("stale"); return; }
  tickMeta();
  renderBanner(); renderIncidents(); renderNodes(); renderServices(); renderRecent(); renderChartSelect();
  if (ui.drawerSvc) renderDrawer();
}

function tickMeta() {
  if (!ov) return;
  const s = (ov.updated_ago_s ?? 0) + (Date.now() - fetchedAt) / 1000;
  $("sub").textContent = `${ov.cluster} · Updated ${s < 1.5 ? "just now" : `${Math.round(s)} s ago`}`;
  $("sub").classList.toggle("stale", s > 15);
}
setInterval(tickMeta, 1000);

const SEV_RANK = { DOWN: 0, UNREACHABLE: 1, SUSPECTED: 2, WARN: 3, UNKNOWN: 4, UP: 5 };
const problemSvcs = () => ov.services.filter(s => s.state && !["UP", "UNKNOWN"].includes(s.state));

function renderBanner() {
  const c = ov.counts, bad = problemSvcs(), nodesBad = ov.nodes.filter(n => n.state !== "UP");
  const hard = bad.some(s => ["DOWN", "UNREACHABLE"].includes(s.state)) || nodesBad.some(n => ["DOWN", "UNREACHABLE"].includes(n.state));
  const level = hard ? "bad" : (bad.length || nodesBad.length) ? "warn" : "ok";
  let head;
  if (bad.length) head = bad.length === 1 ? "1 service needs attention" : `${bad.length} services need attention`;
  else if (nodesBad.length) head = `${plural(nodesBad.length, "node is", "nodes are")} not responding`;
  else head = `All ${c.services} services are healthy`;
  const act = ov.active_incidents || [], roots = act.filter(i => !i.caused_by).length;
  const parts = [`${c.nodes_up} of ${c.nodes} nodes are up`,
    act.length ? `${plural(roots || act.length, "active issue", "active issues")}${act.length > (roots || act.length) ? ` (${plural(act.length - roots, "side effect", "side effects")})` : ""}` : "No active issues"];
  const unknown = ov.services.filter(s => s.state === "UNKNOWN").length;
  if (unknown) parts.push(`${plural(unknown, "service has", "services have")} no data yet`);
  $("banner").className = `banner ${level}`;
  $("banner").innerHTML = `${iconHTML(level === "ok" ? "UP" : level === "warn" ? "WARN" : "DOWN")}<div><h1>${head}</h1><p>${parts.join(" · ")}</p></div>`;
}

function renderIncidents() {
  const act = ov.active_incidents || [];
  const refOf = i => `${i.entity_type}:${i.entity}`;
  const sev = i => i.severity === "critical" ? 0 : 1;
  const roots = act.filter(i => !i.caused_by).sort((a, b) => sev(a) - sev(b) || b.opened_ts - a.opened_ts);
  const byRef = new Map(); roots.forEach(r => byRef.has(refOf(r)) || byRef.set(refOf(r), r));
  const kids = new Map();
  for (const i of act.filter(x => x.caused_by)) {
    const r = byRef.get(i.caused_by);
    if (r) (kids.get(r) || kids.set(r, []).get(r)).push(i); else roots.push(i);   // cause not active: show on its own
  }
  const nRoot = roots.length;
  $("active-n").textContent = nRoot ? `${nRoot} open` : "";
  if (!nRoot) { $("active").innerHTML = `<div class="panel empty">Nothing needs attention right now.</div>`; return; }
  $("active").innerHTML = roots.map(r => {
    const d = describe(r), ks = (kids.get(r) || []).sort((a, b) => sev(a) - sev(b));
    const orphan = r.caused_by ? ` · related to ${esc(String(r.caused_by).split(":").slice(1).join(":"))}` : "";
    const kidHTML = ks.length ? `<div class="kid-lbl">Side effects of this issue</div><div class="kids">${ks.slice(0, 6).map(k => {
      const kd = describe(k); return `<div class="kid" title="${esc(rawTip(k))}">${SEV_ICON[k.severity]}<div><b>${esc(kd.h)}</b> – ${esc(kd.d)}</div></div>`; }).join("")}
      ${ks.length > 6 ? `<div class="kid">…and ${ks.length - 6} more</div>` : ""}</div>` : "";
    return `<div class="panel inc" title="${esc(rawTip(r))}">
      <div class="inc-h">${SEV_ICON[r.severity]}<div class="inc-body">
        <div class="inc-t">${esc(d.h)}</div><div class="inc-d">${esc(d.d)}</div>
        <div class="inc-m">${r.entity_type === "svc" ? "Service " + entityLink(r) + " · " : ""}Started ${ago(r.opened_ts)} (${hhmmss(r.opened_ts)})${orphan}</div></div>
        <span class="sev ${r.severity}">${SEV_LABEL[r.severity]}</span></div>${kidHTML}</div>`;
  }).join("");
}

function renderNodes() {
  $("nodes").innerHTML = ov.nodes.map(n => {
    const h = n.host || {}, st = n.state || "UNKNOWN", up = st === "UP";
    const load = up ? `CPU ${pctf(h.host_cpu_pct)} · Memory ${pctf(h.host_mem_pct)}` : `Last heard from ${dur(n.hb_age_s)} ago`;
    return `<div class="panel node" title="${esc(`${n.agent} · state ${st} · heartbeat ${n.hb_age_s}s ago · load ${h.host_load1 ?? "–"} · ${h.host_ncpu ?? "–"} CPUs`)}">
      ${iconHTML(st)}<div><div class="nm">${esc(n.node)} <span class="st ${st}" style="margin-left:6px">${NODE_LABEL[st] || st}</span></div>
      <div class="sub">${plural(n.services.length, "service", "services")} · ${load}</div></div></div>`;
  }).join("");
}

function svcWhy(s) {
  if (s.state === "UP") return "";
  const own = (ov.active_incidents || []).filter(i => i.entity_type === "svc" && i.entity === s.service)
    .sort((a, b) => !!a.caused_by - !!b.caused_by);
  if (own.length) { const d = describe(own[0]); return d.d; }
  if ((s.probe_fails || []).length) return `Failed to connect from ${names(s.probe_fails)}.`;
  if (s.state === "DOWN") return `The container is ${s.runtime_state || "not running"}.`;
  return (s.reasons || [])[0] || stateMeta(s.state).desc;
}

// on a wide screen every service stays listed (one-screen overview); on narrow screens healthy rows fold away during an incident
const healthyShown = () => ui.showHealthy ?? (problemSvcs().length === 0 || matchMedia("(min-width: 1600px)").matches);

function renderServices() {
  const bad = problemSvcs(), all = ov.services.slice();
  all.sort((a, b) => (SEV_RANK[a.state] ?? 4) - (SEV_RANK[b.state] ?? 4) || a.service.localeCompare(b.service));
  const healthy = all.filter(s => s.state === "UP"), showH = healthyShown();
  $("svc-n").textContent = bad.length ? `${all.length} total · ${bad.length} need attention` : `${all.length} total`;
  $("toggle-healthy").hidden = !bad.length || !healthy.length;
  $("toggle-healthy").textContent = showH ? "Hide healthy services" : `Show ${healthy.length} healthy services`;
  const rows = (showH ? all : all.filter(s => s.state !== "UP")).map(s => {
    const st = s.state || "UNKNOWN", why = svcWhy(s), m = stateMeta(st);
    return `<tr tabindex="0" data-svc="${esc(s.service)}" title="Click for details">
      <td><div class="sn">${esc(s.service)}</div>${why ? `<div class="why">${esc(why)}</div>` : ""}</td>
      <td><span class="st ${st}" title="${esc(st + " – " + m.desc)}">${iconHTML(st)}${m.label}</span></td>
      <td>${esc(s.node)}</td><td class="num">${pctf(s.cpu_pct)}</td><td class="num">${pctf(s.mem_pct)}</td>
      <td class="num ${s.p95_ms == null ? "dim" : ""}" title="${s.p95_ms == null ? "No requests observed" : `95% of requests finish within this time (${s.p50_ms != null ? "median " + msf(s.p50_ms) : ""})`}">${msf(s.p95_ms)}</td>
      <td class="num ${s.rps ? "" : "dim"}">${s.rps != null ? s.rps : "–"}</td></tr>`;
  }).join("");
  $("services").innerHTML = rows || `<tr><td colspan="7" class="empty">No services reported yet.</td></tr>`;
}

$("services").addEventListener("click", e => { const r = e.target.closest("tr[data-svc]"); if (r) openDrawer(r.dataset.svc); });
$("services").addEventListener("keydown", e => { if (e.key === "Enter" || e.key === " ") { const r = e.target.closest("tr[data-svc]"); if (r) { e.preventDefault(); openDrawer(r.dataset.svc); } } });
document.addEventListener("click", e => { const b = e.target.closest("button.entity"); if (b) openDrawer(b.dataset.svc); });

function renderRecent() {
  const rec = (ov.recent_incidents || []).slice(0, 25);
  $("recent-n").textContent = rec.length ? `${rec.length} latest` : "";
  $("recent").innerHTML = rec.length ? rec.map(i => {
    const d = describe(i), s = sevOf(i);
    const when = i.status === "resolved" ? `${hhmmss(i.opened_ts)} → ${hhmmss(i.resolved_ts)}<br>lasted ${dur(i.resolved_ts - i.opened_ts)}`
                                          : `Since ${hhmmss(i.opened_ts)}<br>still open`;
    const side = i.caused_by ? ` · side effect of ${esc(String(i.caused_by).split(":").slice(1).join(":"))}` : "";
    return `<div class="rec" title="${esc(rawTip(i))}">${SEV_ICON[s]}<div><div class="what">${esc(d.h)}</div>
      <div class="why">${SEV_LABEL[s]}${side} · ${esc(d.d)}</div></div><div class="when">${when}</div></div>`;
  }).join("") : `<div class="empty">No incidents recorded yet.</div>`;
}

// ---------- details drawer ----------
function openDrawer(name) { ui.drawerSvc = name; renderDrawer(); $("drawer").classList.add("open"); $("drawer").setAttribute("aria-hidden", "false"); $("scrim").hidden = false; $("drawer").querySelector(".x")?.focus(); }
function closeDrawer() { ui.drawerSvc = null; $("drawer").classList.remove("open"); $("drawer").setAttribute("aria-hidden", "true"); $("scrim").hidden = true; }

function renderDrawer() {
  const s = ov?.services.find(x => x.service === ui.drawerSvc);
  if (!s) { $("drawer").innerHTML = `<div class="dr-h"><h2>${esc(ui.drawerSvc)}</h2><button class="x" aria-label="Close" onclick="closeDrawer()">×</button></div><p>No data for this service.</p>`; return; }
  const st = s.state || "UNKNOWN", m = stateMeta(st), why = svcWhy(s);
  const kv = (k, v, raw) => `<dt>${k}${raw ? `<span class="raw">${raw}</span>` : ""}</dt><dd>${v}</dd>`;
  const mib = b => b == null ? "–" : `${(b / 2 ** 20).toFixed(0)} MiB`;
  const rate = b => b == null ? "–" : b >= 1e6 ? `${(b / 1e6).toFixed(1)} MB/s` : `${(b / 1e3).toFixed(1)} kB/s`;
  const mine = (ov.active_incidents || []).filter(i => i.entity_type === "svc" && i.entity === s.service);
  $("drawer").innerHTML = `
    <div class="dr-h"><h2>${esc(s.service)}</h2><button class="x" aria-label="Close" onclick="closeDrawer()">×</button></div>
    <div class="dr-state st ${st}">${iconHTML(st, 22)}${m.label}</div>
    <div>${esc(why || m.desc)}</div>
    ${mine.length ? `<div class="dr-sec"><h3>Active issues</h3>${mine.map(i => { const d = describe(i); return `<div class="dr-inc" title="${esc(rawTip(i))}"><b>${esc(d.h)}</b><br><span style="color:var(--muted)">${esc(d.d)}</span></div>`; }).join("")}</div>` : ""}
    <div class="dr-sec"><h3>Where it runs</h3><dl class="kv">
      ${kv("Node", esc(s.node))}${kv("Container", esc(s.runtime_state), "runtime_state")}${kv("Restarts", s.restart_count ?? "–", "restart_count")}
      ${kv("Image", esc(s.image || "–"))}${kv("Container ID", esc((s.container || "").slice(0, 12) || "–"))}${kv("Port", s.port ?? "–")}</dl></div>
    <div class="dr-sec"><h3>Resources</h3><dl class="kv">
      ${kv("CPU", pctf(s.cpu_pct), "% of the container's limit · cpu_pct")}${kv("Memory", `${pctf(s.mem_pct)} · ${mib(s.mem_bytes)}`, "mem_pct, mem_bytes")}
      ${kv("Network in / out", `${rate(s.net_rx_bps)} / ${rate(s.net_tx_bps)}`, "net_rx_bps / net_tx_bps")}</dl></div>
    <div class="dr-sec"><h3>Traffic</h3><dl class="kv">
      ${kv("Requests per second", s.rps ?? "–", "rps")}${kv("Typical response (median)", msf(s.p50_ms), "p50_ms")}
      ${kv("Slowest 5% of requests", msf(s.p95_ms), "p95_ms")}${kv("Usual value for slowest 5%", msf(s.baseline_p95_ms), "baseline_p95_ms")}
      ${kv("Failed requests", s.err_rate != null ? `${(s.err_rate * 100).toFixed(1)}%` : "–", "err_rate")}</dl></div>
    <div class="dr-sec"><h3>Health checks</h3><dl class="kv">
      ${kv("Check time", msf(s.probe_l7_ms), "probe_l7_ms")}
      ${kv("Nodes that could not connect", (s.probe_fails || []).length ? `${esc(names(s.probe_fails))} (${s.probe_fails.length} of ${s.probe_votes ?? "?"})` : "None", "probe_fails")}
      ${kv("Availability verdict", esc(stateMeta(s.availability).label), s.availability)}</dl></div>
    <button class="btn" id="dr-trends" type="button">Show in trends</button>`;
  $("dr-trends").onclick = () => { ui.chartSvc = s.service; $("chart-svc").value = s.service; closeDrawer(); drawAll(); $("trends").scrollIntoView({ behavior: "smooth" }); };
}

// ---------- charts ----------
function renderChartSelect() {
  const sel = $("chart-svc"), list = ov.services.map(s => s.service).sort();
  if (sel.options.length - 1 !== list.length) {
    sel.innerHTML = `<option value="">All services</option>` + list.map(n => `<option value="${esc(n)}">${esc(n)}</option>`).join("");
    sel.value = ui.chartSvc;
  }
}

async function refreshSeries() {
  const qs = ["cpu_pct", "p95_ms", "probe_l7_ms", "mem_pct"];
  const res = await Promise.all(qs.map(m => api(`/api/v1/series?metric=${m}&scope=svc&minutes=15&step=5`).catch(() => null)));
  qs.forEach((m, i) => { if (res[i]) SERIES[m] = res[i].series; });
  drawAll();
}

function shades() {
  // shade only root-cause critical incidents; merge overlapping intervals
  const iv = (ov?.recent_incidents || []).filter(i => !i.caused_by && i.entity_type !== "edge" && i.severity === "critical")
    .map(i => [i.opened_ts, i.resolved_ts || Date.now() / 1000]).sort((a, b) => a[0] - b[0]);
  const out = [];
  for (const x of iv) { const l = out[out.length - 1]; if (l && x[0] <= l[1]) l[1] = Math.max(l[1], x[1]); else out.push([...x]); }
  return out;
}

function drawAll() {
  if (view !== "overview") return;
  const th = ov?.thresholds || {}, sh = shades(), one = ui.chartSvc;
  const pick = m => { const s = SERIES[m]; return !s ? s : one ? (s[one] ? { [one]: s[one] } : {}) : s; };
  drawChart($("chart-cpu"), { series: pick("cpu_pct"), unit: "%", threshold: th.cpu_warn_pct, yMax: 120, yMaxSoft: 50, shade: sh });
  drawChart($("chart-lat"), { series: pick("p95_ms"), unit: "ms", threshold: th.lat_warn_ms, yMax: 5000, shade: sh });
  drawChart($("chart-probe"), { series: pick("probe_l7_ms"), unit: "ms", yMax: 3000, yMaxSoft: 20, shade: sh });
  drawChart($("chart-mem"), { series: pick("mem_pct"), unit: "%", yMax: 100, yMaxSoft: 50, threshold: 90 });
}

// ---------- service map ----------
const DISCO_KIND = { edge: "Connection", endpoint: "Address", service: "Service", container_state: "Container" };
async function refreshMap() {
  if (view !== "map") return;
  let t, d;
  try { [t, d] = await Promise.all([api(`/api/v1/topology?minutes=${$("map-window").value}`), api("/api/v1/discovery?limit=120")]); } catch (e) { return; }
  renderTopology($("topo"), t);
  $("disco").innerHTML = d.log.map(x => `<div><span class="t">${hhmmss(x.ts)}</span><span class="k">${esc(DISCO_KIND[x.kind] || x.kind)}</span>${esc(x.name).replace("-&gt;", "→")} – ${esc(x.detail)}</div>`).join("") || `<div>Nothing discovered yet.</div>`;
}

window.addEventListener("resize", () => { drawAll(); if (view === "map" && topoState.data) renderTopology($("topo"), topoState.data); });
refreshOverview().then(refreshSeries);
setInterval(refreshOverview, 2000);
setInterval(refreshSeries, 5000);
setInterval(refreshMap, 3000);
