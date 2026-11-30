// Minimal hand-written time-series line chart (canvas). No chart library.
const PALETTE = ["#2563eb", "#0f9d6b", "#d6336c", "#c77700", "#7c3aed", "#0891b2", "#dc2626", "#65a30d",
                 "#ea580c", "#475569", "#c026d3", "#0d9488", "#a16207", "#4f46e5"];
const colorOf = (() => { const m = {}; let i = 0; return n => m[n] || (m[n] = PALETTE[i++ % PALETTE.length]); })();

function drawChart(canvas, opts) {
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth, h = canvas.clientHeight;
  if (!w || !h) return;
  canvas.width = w * dpr; canvas.height = h * dpr;
  const g = canvas.getContext("2d");
  g.scale(dpr, dpr);
  g.clearRect(0, 0, w, h);
  const padL = 56, padR = opts.legend === false ? 14 : 150, padT = 8, padB = 24;
  const series = Object.entries(opts.series || {}).filter(([, pts]) => pts.length);
  const now = opts.now || Date.now() / 1000;
  const t0 = now - (opts.minutes || 15) * 60;
  let ymax = opts.yMin || 1;
  for (const [, pts] of series) for (const [, v] of pts) if (v > ymax) ymax = v;
  if (opts.threshold) ymax = Math.max(ymax, opts.threshold * 1.15);
  if (opts.yMax) ymax = Math.min(Math.max(ymax, opts.yMaxSoft || 0), opts.yMax);
  ymax = niceMax(ymax);
  if (opts.yMax) ymax = Math.min(ymax, opts.yMax);
  const X = t => padL + (t - t0) / (now - t0) * (w - padL - padR);
  const Y = v => padT + (1 - Math.min(v, ymax) / ymax) * (h - padT - padB);
  // grid
  g.strokeStyle = "#e6e9ef"; g.fillStyle = "#596273"; g.font = "12px system-ui, \"Segoe UI\", sans-serif"; g.lineWidth = 1;
  for (let i = 0; i <= 4; i++) {
    const v = ymax * i / 4, y = Y(v);
    g.beginPath(); g.moveTo(padL, y); g.lineTo(w - padR, y); g.stroke();
    g.textAlign = "right"; g.fillText(fmt(v) + (opts.unit ? " " + opts.unit : ""), padL - 6, y + 4); g.textAlign = "left";
  }
  for (let m = 0; m <= (opts.minutes || 15); m += 5) {
    const t = now - m * 60, x = X(t);
    g.textAlign = m === 0 ? "right" : "center"; g.fillText(m === 0 ? "now" : `${m} min ago`, x, h - 6); g.textAlign = "left";
  }
  // threshold
  if (opts.threshold) {
    const y = Y(opts.threshold);
    g.setLineDash([5, 4]); g.strokeStyle = "#c62828"; g.beginPath(); g.moveTo(padL, y); g.lineTo(w - padR, y); g.stroke();
    g.setLineDash([]); g.fillStyle = "#c62828"; g.fillText(`alert level ${opts.threshold}${opts.unit || ""}`, padL + 6, y - 5);
  }
  // incident shading
  for (const sh of (opts.shade || [])) {
    const x1 = X(Math.max(sh[0], t0)), x2 = X(sh[1] || now);
    g.fillStyle = "rgba(198,40,40,0.09)"; g.fillRect(x1, padT, Math.max(2, x2 - x1), h - padT - padB);
  }
  // lines (top N by last value)
  const ranked = series.map(([n, pts]) => [n, pts, pts[pts.length - 1][1]]).sort((a, b) => b[2] - a[2])
                       .slice(0, opts.top || 7);
  let ly = padT + 8;
  for (const [name, pts, last] of ranked) {
    const c = colorOf(name);
    g.strokeStyle = c; g.lineWidth = 2; g.lineJoin = "round"; g.beginPath();
    let first = true, prevT = null;
    for (const [t, v] of pts) {
      if (t < t0) continue;
      const x = X(t), y = Y(v);
      if (first || (prevT && t - prevT > (opts.gap || 30))) { g.moveTo(x, y); first = false; } else g.lineTo(x, y);
      prevT = t;
    }
    g.stroke();
    if (opts.legend !== false) {
      g.fillStyle = c; g.fillRect(w - padR + 12, ly - 8, 10, 10);
      g.fillStyle = "#1c2230"; g.fillText(`${name.slice(0, 13)} ${fmt(last)}${opts.unit || ""}`, w - padR + 28, ly + 1);
      ly += 18;
    }
  }
  if (!ranked.length) { g.fillStyle = "#596273"; g.textAlign = "center"; g.fillText("No data yet", (padL + w - padR) / 2, h / 2); g.textAlign = "left"; }
}

function niceMax(v) {
  if (v <= 0) return 1;
  const p = Math.pow(10, Math.floor(Math.log10(v)));
  for (const m of [1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10]) if (m * p >= v) return m * p;
  return 10 * p;
}
function fmt(v) {
  if (v == null) return "–";
  if (v >= 1000) return (v / 1000).toFixed(v >= 10000 ? 0 : 1) + "k";
  if (v >= 100) return v.toFixed(0);
  if (v >= 10) return v.toFixed(1).replace(/\.0$/, "");
  return v.toFixed(1).replace(/\.0$/, "");
}
