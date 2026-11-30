package dsmon.collector.detect;

import static dsmon.collector.model.Lang.fmt;
import static dsmon.collector.model.Lang.kv;
import static dsmon.collector.model.Lang.round;
import static dsmon.collector.model.Lang.truthy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dsmon.collector.model.Conn;
import dsmon.collector.model.HttpRec;
import dsmon.collector.model.Pair;
import dsmon.collector.model.Lang;
import dsmon.collector.model.TcpRec;
import dsmon.collector.model.Triple;
import dsmon.collector.store.Store;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Detection Engine.
 *
 * Every EVAL_INTERVAL the engine turns the hot-tier data into conditions (rule hits with evidence), runs every
 * condition through a hysteresis filter, and maintains incidents and entity states.
 *
 *   signal -> rule (threshold / quorum / baseline) -> condition{severity, evidence}
 *          -> hysteresis (enter after N consecutive hits, exit after M clean ticks)
 *          -> incident lifecycle  OPEN -> (escalate) -> RESOLVED   (+ flap re-open)
 *          -> entity state        UP / WARN / SUSPECTED / UNREACHABLE / DOWN
 */
@Component
public class Detector {
    private static final Logger log = LoggerFactory.getLogger(Detector.class);

    static final double EVAL_INTERVAL = Lang.envD("EVAL_INTERVAL", 1);
    static final double HB_SUSPECT_S = Lang.envD("HB_SUSPECT_S", 3.5);
    static final double HB_UNREACH_S = Lang.envD("HB_UNREACH_S", 8);
    static final int PROBE_K = Lang.envI("PROBE_K", 3);            // last K probes per vantage
    static final int PROBE_FAIL_M = Lang.envI("PROBE_FAIL_M", 2);  // ... of which >= M failed
    static final double LAT_WARN_MS = Lang.envD("LAT_WARN_MS", 250);
    static final double LAT_CRIT_MS = Lang.envD("LAT_CRIT_MS", 1000);
    static final double BASELINE_FACTOR = Lang.envD("BASELINE_FACTOR", 3);
    static final double BASELINE_ALPHA = Lang.envD("BASELINE_ALPHA", 0.01);
    static final double BASELINE_ALPHA_UP = Lang.envD("BASELINE_ALPHA_UP", 0.15);
    static final double BASELINE_WARMUP_S = Lang.envD("BASELINE_WARMUP_S", 45);
    static final double ERR_WARN = Lang.envD("ERR_WARN", 0.10);
    static final double ERR_CRIT = Lang.envD("ERR_CRIT", 0.50);
    static final double CPU_WARN = Lang.envD("CPU_WARN", 85);
    static final double MEM_WARN = Lang.envD("MEM_WARN", 90);
    static final double WINDOW_S = Lang.envD("WINDOW_S", 10);
    static final double LAT_WINDOW_S = Lang.envD("LAT_WINDOW_S", 20);
    static final int MIN_SAMPLES = Lang.envI("MIN_SAMPLES", 5);
    static final int LAT_MIN_SAMPLES = Lang.envI("LAT_MIN_SAMPLES", 10);
    static final int EXIT_TICKS = Lang.envI("EXIT_TICKS", 5);
    static final double FLAP_WINDOW_S = Lang.envD("FLAP_WINDOW_S", 60);
    static final double AFTERSHOCK_S = Lang.envD("AFTERSHOCK_S", 30);
    static final double DEP_MEMORY_S = Lang.envD("DEP_MEMORY_S", 600);

    /** consecutive evaluations a rule must hold before an incident is opened */
    static final Map<String, Integer> ENTER_TICKS = Map.of("heartbeat_lost", 1, "container_state", 1, "availability", 2,
        "latency", 4, "error_rate", 3, "cpu_saturation", 2, "memory_pressure", 3, "oom_kill", 1, "edge_failure", 2,
        "edge_latency", 4);
    static final Map<String, Integer> SEV_RANK = Map.of("info", 0, "warning", 1, "critical", 2);
    static final Map<String, Integer> STATE_RANK = Map.of("UNKNOWN", -1, "UP", 0, "WARN", 1, "SUSPECTED", 2,
        "UNREACHABLE", 3, "DOWN", 4);
    static final Map<String, String> ERROR_MEANING = Map.of(
        "refused", "port closed - process not listening",
        "connect_timeout", "no TCP answer - host/network unreachable",
        "unreachable", "no route to host",
        "l7_timeout", "TCP accepted but no application reply (hung / overloaded)",
        "closed", "connection closed without reply",
        "reset", "connection reset");

    private final Store s;
    private final ObjectMapper mapper;

    // detector-thread state
    private final Map<String, Integer> hits = new HashMap<>();     // key -> consecutive true ticks
    private final Map<String, Integer> misses = new HashMap<>();   // key -> consecutive false ticks (while open)
    private final Map<String, Double> firstHit = new HashMap<>();  // key -> ts of first true tick
    private final Map<String, Map<String, Object>> open = new LinkedHashMap<>();            // guarded by lock
    private final Map<String, Map<String, Object>> recentResolved = new LinkedHashMap<>();  // guarded by lock
    private final Map<String, String> states = new HashMap<>();
    private final Map<String, Double> baseline = new HashMap<>();    // svc / edge -> EWMA p95
    private final Map<Pair, Double> depLastSeen = new HashMap<>();   // (caller, callee) -> last observation
    private final double started = Lang.now();
    private final Object lock = new Object();

    // views published to the API (values are replaced, never structurally modified after publication)
    public final Map<String, Map<String, Object>> svcView = new ConcurrentHashMap<>();
    public final Map<String, Map<String, Object>> nodeView = new ConcurrentHashMap<>();
    public volatile Map<Pair, Map<String, Object>> edgeView = new HashMap<>();
    public volatile Double lastEvalMs = null;

    public Detector(Store store, ObjectMapper mapper) {
        this.s = store;
        this.mapper = mapper;
    }

    @PostConstruct
    public void start() {
        Thread t = new Thread(this::loop, "detector");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ loop
    private void loop() {
        while (true) {
            double t0 = Lang.now();
            try {
                evaluate(t0);
            } catch (Exception e) {
                log.error("evaluate failed", e);
            }
            lastEvalMs = round((Lang.now() - t0) * 1000, 2);
            try {
                Thread.sleep((long) (Math.max(0.05, EVAL_INTERVAL - (Lang.now() - t0)) * 1000));
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    record LE(double lat, String err) {
    }

    record EE(double lat, String err, String ep) {
    }

    static class TE {
        int ok, fail;
        List<Double> rtt = new ArrayList<>();
        Map<String, Integer> kinds = new LinkedHashMap<>();
    }

    private static <K, V> List<V> list(Map<K, List<V>> m, K k) {
        return m.computeIfAbsent(k, x -> new ArrayList<>());
    }

    private static <T> List<T> tail(List<T> l, int n) {
        return l.size() <= n ? l : l.subList(l.size() - n, l.size());
    }

    @SuppressWarnings("unchecked")
    public void evaluate(double now) {
        Map<String, Map<String, Object>> agents = s.agentsCopy();
        List<Map<String, Object>> containers = s.containersCopy();
        Map<Pair, List<Map<String, Object>>> probes = s.probesCopy();
        // exchanges are windowed by COMPLETION time (start + latency): a timeout that is reported
        // 5 s after its request started still lands in the current window, without extra slack
        List<HttpRec> httpLat = new ArrayList<>();
        for (HttpRec r : s.httpWindow(now - LAT_WINDOW_S - 12, now)) {
            if (r.ts() + r.lat() / 1000.0 >= now - LAT_WINDOW_S) httpLat.add(r);
        }
        List<HttpRec> http = new ArrayList<>();
        for (HttpRec r : httpLat) if (r.ts() + r.lat() / 1000.0 >= now - WINDOW_S) http.add(r);
        List<TcpRec> tcp = s.tcpWindow(now - WINDOW_S);
        List<Condition> conds = new ArrayList<>();

        // ============================== nodes ==============================
        Map<String, String> nodeState = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> ae : agents.entrySet()) {
            Map<String, Object> a = ae.getValue();
            String node = (String) a.get("node");
            double age = now - Lang.numOr(a.get("last_hb_recv"), 0);
            String st = "UP";
            if (age > HB_UNREACH_S) st = "UNREACHABLE";
            else if (age > HB_SUSPECT_S) st = "SUSPECTED";
            nodeState.put(node, st);
            nodeView.put(node, kv("node", node, "agent", ae.getKey(), "hb_age_s", round(age, 1), "state", st,
                "host", a.get("host"), "stats", a.get("stats"), "uptime_s", a.get("uptime_s")));
        }
        Set<String> aliveVantages = new HashSet<>();
        nodeState.forEach((n, st) -> {
            if (st.equals("UP")) aliveVantages.add(n);
        });

        // ============================ services =============================
        Map<String, List<Map<String, Object>>> bySvc = new LinkedHashMap<>();
        for (Map<String, Object> c : containers) {
            if ("app".equals(c.get("role"))) list(bySvc, (String) c.get("service")).add(c);
        }
        Map<String, List<LE>> inbound = new HashMap<>();
        Map<Pair, List<EE>> edges = new LinkedHashMap<>();
        for (HttpRec r : http) {
            list(inbound, r.dst()).add(new LE(r.lat(), r.err()));
            list(edges, new Pair(r.src(), r.dst())).add(new EE(r.lat(), r.err(), r.ep()));
        }
        // latency uses a longer window: low-rate services (1-2 req/s) have too few samples in
        // 10 s and their p95 degenerates into the max -> noisy. 20 s + >= LAT_MIN_SAMPLES.
        Map<String, List<Double>> inboundLat = new HashMap<>();
        Map<Pair, List<Double>> edgesLat = new HashMap<>();
        for (HttpRec r : httpLat) {
            if (r.err() == null) {
                list(inboundLat, r.dst()).add(r.lat());
                list(edgesLat, new Pair(r.src(), r.dst())).add(r.lat());
            }
        }
        Map<Pair, TE> tcpEdges = new LinkedHashMap<>();
        for (TcpRec r : tcp) {
            TE e = tcpEdges.computeIfAbsent(new Pair(r.src(), r.dst()), k -> new TE());
            if ("ok".equals(r.result())) {
                e.ok++;
                e.rtt.add(r.rtt());
            } else {
                e.fail++;
                Lang.inc(e.kinds, r.result());
            }
        }

        Map<String, String> svcAvail = new HashMap<>();
        for (String gone : new ArrayList<>(svcView.keySet())) {
            if (!bySvc.containsKey(gone)) svcView.remove(gone); // container removed from the cluster -> drop from views
        }
        for (String svc : new TreeSet<>(bySvc.keySet())) {
            Map<String, Object> c = bySvc.get(svc).get(0);
            String node = (String) c.get("node");
            Map<String, Object> m = c.get("metrics") instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of();
            String hostState = nodeState.getOrDefault(node, "UNKNOWN");
            Map<String, Object> view = kv("service", svc, "node", node, "container", c.get("id"), "image", c.get("image"),
                "runtime_state", c.get("state"), "restart_count", c.get("restart_count"),
                "cpu_pct", m.get("cpu_pct"), "mem_pct", m.get("mem_pct"), "mem_bytes", m.get("mem_bytes"),
                "net_rx_bps", m.get("net_rx_bps"), "net_tx_bps", m.get("net_tx_bps"),
                "port", c.get("primary_port"), "node_state", hostState);
            // ---------- runtime view (only trustworthy while the node agent is alive) ----------
            Object cstate = c.get("state");
            if (hostState.equals("UP") && cstate instanceof String cs
                && List.of("exited", "dead", "restarting", "paused", "created").contains(cs)) {
                String detail = switch (cs) {
                    case "exited" -> "container exited (code " + Lang.str(c.get("exit_code"))
                        + (truthy(c.get("oom_killed")) ? ", OOMKilled" : "") + ")";
                    case "paused" -> "container frozen (cgroup.freeze=1)";
                    case "restarting" -> "container restarting (restarts=" + Lang.str(c.get("restart_count")) + ")";
                    default -> "container state=" + cs;
                };
                conds.add(new Condition(svc, "svc", "container_state", "critical", "DOWN", svc + " is down: " + detail,
                    kv("source", "container runtime (agent on " + node + ")", "state", cs,
                        "exit_code", c.get("exit_code"), "finished_at", c.get("finished_at"), "text", detail)));
            }
            // ---------- black-box view: probe quorum across vantage nodes ----------
            int votes = 0;
            List<String> fails = new ArrayList<>();
            Map<String, Integer> kinds = new LinkedHashMap<>();
            List<Double> l7 = new ArrayList<>();
            for (Map.Entry<Pair, List<Map<String, Object>>> pe : probes.entrySet()) {
                String psvc = pe.getKey().a(), vnode = pe.getKey().b();
                if (!psvc.equals(svc) || !aliveVantages.contains(vnode)) continue;
                List<Map<String, Object>> fresh = new ArrayList<>();
                for (Map<String, Object> r : pe.getValue()) {
                    if (now - Lang.numOr(r.get("ts"), 0) < 4 * PROBE_K + 4) fresh.add(r);
                }
                List<Map<String, Object>> last = tail(fresh, PROBE_K);
                if (last.size() < Math.min(PROBE_K, 2)) continue;
                votes++;
                int nfail = 0;
                for (Map<String, Object> r : last) if (!Boolean.TRUE.equals(r.get("ok"))) nfail++;
                for (Map<String, Object> r : last) {
                    boolean ok = Boolean.TRUE.equals(r.get("ok"));
                    if (ok && r.get("l7_ms") != null) l7.add(Lang.numOr(r.get("l7_ms"), 0));
                    if (!ok) Lang.inc(kinds, truthy(r.get("error")) ? (String) r.get("error") : "fail");
                }
                if (nfail >= PROBE_FAIL_M) fails.add(vnode);
            }
            view.put("probe_votes", votes);
            view.put("probe_fails", fails);
            Double l7med = l7.isEmpty() ? null : round(Lang.pct(l7, .5), 2);
            view.put("probe_l7_ms", l7med);
            String avail = "UNKNOWN";
            if (votes > 0) {
                avail = "UP";
                StringBuilder kt = new StringBuilder();
                for (List<Object> kn : Lang.mostCommon(kinds, 3)) {
                    if (kt.length() > 0) kt.append(", ");
                    kt.append(kn.get(0)).append('x').append(kn.get(1)).append(" (")
                        .append(ERROR_MEANING.getOrDefault((String) kn.get(0), (String) kn.get(0))).append(')');
                }
                String kindTxt = kt.toString();
                if (fails.size() * 2 > votes) {
                    avail = "DOWN";
                    // If the node hosting the service is itself unreachable we cannot tell a
                    // crashed service from a partitioned node -> UNREACHABLE, attributed to the node
                    if (hostState.equals("UNREACHABLE") || hostState.equals("SUSPECTED")) avail = "UNREACHABLE";
                    conds.add(new Condition(svc, "svc", "availability", "critical", avail,
                        svc + " not responding to probes from " + fails.size() + "/" + votes + " nodes",
                        kv("source", "active probes (quorum)", "failing_vantages", fails, "votes", votes,
                            "errors", new LinkedHashMap<>(kinds), "text", kindTxt),
                        avail.equals("UNREACHABLE") ? "node:" + node : null));
                } else if (!fails.isEmpty()) {
                    avail = "SUSPECTED";
                    conds.add(new Condition(svc, "svc", "availability", "warning", "SUSPECTED",
                        svc + " unreachable only from " + String.join(", ", fails) + " (partial)",
                        kv("source", "active probes (quorum)", "failing_vantages", fails, "votes", votes,
                            "errors", new LinkedHashMap<>(kinds), "text",
                            "minority of vantages failing -> path problem suspected; " + kindTxt)));
                }
            } else if (!hostState.equals("UP")) {
                avail = "UNREACHABLE";
            }
            svcAvail.put(svc, avail);
            view.put("availability", avail);

            // ---------- communication quality (passive, inbound to this service) ----------
            List<LE> xs = inbound.getOrDefault(svc, List.of());
            int n = xs.size();
            List<Double> lats = inboundLat.getOrDefault(svc, List.of());
            int errs = 0;
            for (LE x : xs) if (x.err() != null) errs++;
            Double p95 = lats.isEmpty() ? null : Lang.pct(lats, .95);
            Double p50 = lats.isEmpty() ? null : Lang.pct(lats, .5);
            view.put("rps", round(n / WINDOW_S, 2));
            view.put("p50_ms", p50 != null && p50 != 0 ? round(p50, 2) : null);
            view.put("p95_ms", p95 != null && p95 != 0 ? round(p95, 2) : null);
            view.put("err_rate", n > 0 ? round((double) errs / n, 3) : null);
            Double base = baseline.get(svc);
            view.put("baseline_p95_ms", base != null && base != 0 ? round(base, 2) : null);
            Double latMetric;
            String latSrc;
            if (p95 != null && lats.size() >= LAT_MIN_SAMPLES) {
                latMetric = p95;
                latSrc = "passive p95 of inbound HTTP";
            } else {
                latMetric = (Double) view.get("probe_l7_ms");
                latSrc = "probe L7 latency (median)";
            }
            if (latMetric != null && avail.equals("UP")) {
                // static SLO threshold is the floor; a service that is *normally* slow (e.g. orders,
                // which fans out to 4 services) gets an adaptive threshold of BASELINE_FACTOR x baseline
                double thr = LAT_WARN_MS;
                boolean warmed = now - started > BASELINE_WARMUP_S;
                if (base != null && base != 0 && warmed) thr = Math.max(LAT_WARN_MS, BASELINE_FACTOR * base);
                if (latMetric > thr && warmed) {
                    String sev = latMetric > LAT_CRIT_MS ? "critical" : "warning";
                    boolean hasBase = base != null && base != 0;
                    conds.add(new Condition(svc, "svc", "latency", sev, "WARN",
                        svc + " latency " + fmt(latMetric, 0) + " ms (threshold " + fmt(thr, 0) + " ms)",
                        kv("source", latSrc, "value_ms", round(latMetric, 1), "threshold_ms", round(thr, 1),
                            "baseline_p95_ms", hasBase ? round(base, 1) : null,
                            "samples", lats.isEmpty() ? l7.size() : lats.size(),
                            "text", latSrc + " = " + fmt(latMetric, 0) + " ms > " + fmt(thr, 0) + " ms")));
                } else if (!isOpen("svc:" + svc + "|latency") && hits.getOrDefault("svc:" + svc + "|latency", 0) == 0) {
                    // update the baseline only in a healthy period (EWMA, ~50 s time constant)
                    baseline.put(svc, envelope(base, latMetric));
                }
            }
            if (n >= MIN_SAMPLES && (double) errs / n > ERR_WARN) {
                double rate = (double) errs / n;
                Map<String, Integer> ek = new LinkedHashMap<>();
                for (LE x : xs) if (x.err() != null) Lang.inc(ek, x.err());
                StringBuilder tx = new StringBuilder();
                for (List<Object> kn : Lang.mostCommon(ek, 3)) {
                    if (tx.length() > 0) tx.append(", ");
                    tx.append(kn.get(0)).append('x').append(kn.get(1));
                }
                conds.add(new Condition(svc, "svc", "error_rate", rate > ERR_CRIT ? "critical" : "warning", "WARN",
                    svc + " error rate " + fmt(rate * 100, 0) + "% (" + errs + "/" + n + " requests)",
                    kv("source", "passive HTTP observation", "errors", ek, "requests", n, "text", tx.toString())));
            }
            // ---------- resources ----------
            List<Double> cpuHist = new ArrayList<>();
            for (double[] p : tail(s.seriesWindow("svc:" + svc, "cpu_pct", now - 10), 4)) cpuHist.add(p[1]);
            if (cpuHist.size() >= 3 && cpuHist.stream().filter(v -> v >= CPU_WARN).count() >= 3) {
                List<double[]> thrHist = tail(s.seriesWindow("svc:" + svc, "cpu_throttled_pct", now - 10), 4);
                double mn = cpuHist.stream().min(Comparator.naturalOrder()).get();
                StringBuilder sm = new StringBuilder("[");
                for (int i = 0; i < cpuHist.size(); i++) {
                    if (i > 0) sm.append(", ");
                    sm.append('\'').append(fmt(cpuHist.get(i), 0)).append('\'');
                }
                sm.append(']');
                conds.add(new Condition(svc, "svc", "cpu_saturation", mn >= 98 ? "critical" : "warning", "WARN",
                    svc + " CPU " + fmt(cpuHist.get(cpuHist.size() - 1), 0) + "% of limit",
                    kv("source", "cgroup cpu.stat", "samples", new ArrayList<>(cpuHist), "threshold_pct", CPU_WARN,
                        "throttled_pct", thrHist.isEmpty() ? null : thrHist.get(thrHist.size() - 1)[1],
                        "text", "cpu% of limit last samples " + sm + " >= " + fmt(CPU_WARN, 0) + "%")));
            }
            Double memPct = Lang.num(m.get("mem_pct"));
            if (memPct != null && memPct != 0 && memPct >= MEM_WARN) {
                conds.add(new Condition(svc, "svc", "memory_pressure", "warning", "WARN",
                    svc + " memory " + fmt(memPct, 0) + "% of limit",
                    kv("source", "cgroup memory.current", "mem_pct", m.get("mem_pct"),
                        "text", "working set " + fmt(memPct, 0) + "% >= " + fmt(MEM_WARN, 0) + "%")));
            }
            svcView.put(svc, view);
            // derived series for the dashboard / analysis (rolling WINDOW_S statistics)
            synchronized (s.lock) {
                for (String k : new String[] {"p95_ms", "p50_ms", "rps", "err_rate", "probe_l7_ms"}) {
                    if (view.get(k) != null) s.metric(now, "svc:" + svc, k, ((Number) view.get(k)).doubleValue());
                }
            }
        }

        // ============================== edges ==============================
        Set<String> recentlyBroken = new HashSet<>();
        synchronized (lock) {
            List<Map<String, Object>> cand = new ArrayList<>(open.values());
            for (Map<String, Object> r : recentResolved.values()) {
                if (now - Lang.numOr(r.get("resolved_ts"), now) < AFTERSHOCK_S) cand.add(r);
            }
            for (Map<String, Object> i : cand) {
                if ("svc".equals(i.get("entity_type")) && List.of("availability", "container_state").contains(i.get("rule"))) {
                    recentlyBroken.add((String) i.get("entity"));
                }
            }
        }
        Map<String, String> overloaded = new HashMap<>();
        for (Condition c : conds) {
            if (c.etype.equals("svc") && (c.rule.equals("cpu_saturation") || c.rule.equals("latency"))) {
                overloaded.put(c.entity, c.title);
            }
        }
        Map<Pair, Map<String, Object>> newEdgeView = new HashMap<>();
        Set<Pair> allPairs = new LinkedHashSet<>(edges.keySet());
        allPairs.addAll(tcpEdges.keySet());
        for (Pair pair : allPairs) {
            if (!pair.a().equals(pair.b()) && !pair.a().equals("external") && !pair.a().equals("gateway(host)")) {
                depLastSeen.put(pair, now);
            }
        }
        for (Map.Entry<Triple, Conn> ce : s.connsCopy().entrySet()) {
            Pair p = new Pair(ce.getKey().src(), ce.getKey().dst());
            if (!p.a().equals(p.b())) {
                depLastSeen.put(p, Math.max(depLastSeen.getOrDefault(p, 0.0), ce.getValue().lastSeen));
            }
        }
        for (Pair pair : allPairs) {
            String src = pair.a(), dst = pair.b();
            if (src.equals(dst)) continue;
            List<EE> xs = edges.getOrDefault(pair, List.of());
            TE te = tcpEdges.get(pair);
            int n = xs.size();
            List<EE> errs = new ArrayList<>();
            for (EE x : xs) if (x.err() != null) errs.add(x);
            // transport errors (no answer at all) are communication faults; an HTTP 5xx is an
            // *answer* - it is accounted to the callee's error-rate rule instead
            List<EE> transport = new ArrayList<>();
            for (EE x : errs) if (List.of("timeout", "reset", "closed").contains(x.err())) transport.add(x);
            List<Double> lats = new ArrayList<>();
            for (EE x : xs) if (x.err() == null) lats.add(x.lat());
            Double p95 = lats.isEmpty() ? null : Lang.pct(lats, .95);
            int synFail = te != null ? te.fail : 0;
            int synOk = te != null ? te.ok : 0;
            Map<String, Integer> epc = new LinkedHashMap<>();
            for (EE x : xs) Lang.inc(epc, x.ep());
            int timeouts = 0;
            for (EE x : errs) if ("timeout".equals(x.err())) timeouts++;
            Map<String, Object> ev = kv("src", src, "dst", dst, "n", n, "errors", errs.size(),
                "transport_errors", transport.size(), "http_5xx", errs.size() - transport.size(),
                "p95_ms", p95 != null && p95 != 0 ? round(p95, 2) : null,
                "p50_ms", lats.isEmpty() ? null : round(Lang.pct(lats, .5), 2),
                "syn_ok", synOk, "syn_fail", synFail,
                "syn_rtt_ms", te != null && !te.rtt.isEmpty() ? round(Lang.pct(te.rtt, .5), 3) : null,
                "timeouts", timeouts, "endpoints", Lang.mostCommon(epc, 3));
            String status = "ok";
            boolean failed = (n >= 2 && (double) transport.size() / n >= ERR_CRIT) || (synFail >= 2 && synFail > synOk);
            if (!failed && n >= MIN_SAMPLES && (double) errs.size() / n >= ERR_WARN) status = "errors";
            List<Double> elat = edgesLat.get(pair);
            if (failed) {
                status = "failed";
                String dstAv = svcAvail.getOrDefault(dst, "UNKNOWN");
                String cause, text, sev;
                if (dstAv.equals("DOWN") || dstAv.equals("UNREACHABLE") || recentlyBroken.contains(dst)) {
                    cause = "svc:" + dst;
                    text = "callee " + dst + " is " + dstAv + " - caller impact only";
                    sev = "warning";
                } else if (overloaded.containsKey(dst)) {
                    cause = "svc:" + dst;
                    text = "callee " + dst + " answers probes but is overloaded (" + overloaded.get(dst)
                        + ") - requests time out in the callee";
                    sev = "warning";
                } else {
                    cause = null;
                    text = "callee " + dst + " answers probes (" + dstAv + ") but " + src + "->" + dst
                        + " traffic fails -> communication path / policy fault";
                    sev = "critical";
                }
                Map<String, Integer> kinds = new LinkedHashMap<>();
                for (EE x : transport) Lang.inc(kinds, x.err());
                if (te != null) te.kinds.forEach((k, v) -> kinds.merge("syn_" + k, v, Integer::sum));
                conds.add(new Condition(src + "->" + dst, "edge", "edge_failure", sev, "DOWN",
                    "communication failure " + src + " -> " + dst,
                    kv("source", "passive TCP/HTTP observation", "requests", n, "failed_requests", transport.size(),
                        "syn_fail", synFail, "syn_ok", synOk, "errors", kinds, "text", text), cause));
            } else if (elat != null && !elat.isEmpty() && elat.size() >= LAT_MIN_SAMPLES) {
                double ep95 = Lang.pct(elat, .95);
                String ekey = "edge:" + src + "->" + dst;
                Double base = baseline.get(ekey);
                boolean warmed = now - started > BASELINE_WARMUP_S;
                double thr = base != null && base != 0 && warmed ? Math.max(LAT_WARN_MS, BASELINE_FACTOR * base) : LAT_WARN_MS;
                ev.put("threshold_ms", round(thr, 1));
                if (ep95 > thr && warmed) {
                    status = "slow";
                    conds.add(new Condition(src + "->" + dst, "edge", "edge_latency",
                        ep95 > LAT_CRIT_MS ? "critical" : "warning", "WARN",
                        "slow calls " + src + " -> " + dst + ": p95 " + fmt(ep95, 0) + " ms",
                        kv("source", "passive HTTP observation", "p95_ms", round(ep95, 1),
                            "baseline_p95_ms", base != null && base != 0 ? round(base, 1) : null,
                            "samples", elat.size(), "text", "p95 " + fmt(ep95, 0) + " ms > " + fmt(thr, 0) + " ms"),
                        "svc:" + dst));
                } else if (hits.getOrDefault("edge:" + src + "->" + dst + "|edge_latency", 0) == 0) {
                    baseline.put(ekey, envelope(base, ep95));
                }
            }
            ev.put("status", status);
            newEdgeView.put(pair, ev);
        }
        this.edgeView = newEdgeView;

        // ============================ node impact ============================
        for (Map.Entry<String, String> ne : new ArrayList<>(nodeState.entrySet())) {
            String node = ne.getKey(), st = ne.getValue();
            if (st.equals("UP")) continue;
            double age = ((Number) nodeView.get(node).get("hb_age_s")).doubleValue();
            List<String> hosted = new ArrayList<>(), dead = new ArrayList<>(), alive = new ArrayList<>();
            for (Map.Entry<String, List<Map<String, Object>>> be : bySvc.entrySet()) {
                if (node.equals(be.getValue().get(0).get("node"))) hosted.add(be.getKey());
            }
            for (String svc : hosted) {
                String av = svcAvail.get(svc);
                if ("UNREACHABLE".equals(av) || "DOWN".equals(av)) dead.add(svc);
            }
            for (String svc : hosted) if ("UP".equals(svcAvail.get(svc))) alive.add(svc);
            String nst, sev, text;
            if (st.equals("UNREACHABLE") && !hosted.isEmpty() && dead.size() == hosted.size()) {
                nst = "DOWN";
                sev = "critical";
                text = "no heartbeat for " + fmt(age, 0) + "s and 0/" + hosted.size()
                    + " hosted services answer peer probes -> node failure suspected";
            } else if (st.equals("UNREACHABLE") && !alive.isEmpty()) {
                nst = "UNREACHABLE";
                sev = "warning";
                text = "no heartbeat for " + fmt(age, 0) + "s but " + alive.size() + "/" + hosted.size()
                    + " hosted services still answer peer probes -> monitoring path lost (agent crash or isolation), workload alive";
            } else {
                nst = st;
                sev = st.equals("SUSPECTED") ? "warning" : "critical";
                text = "no heartbeat for " + fmt(age, 1) + "s (suspect after " + Lang.str(HB_SUSPECT_S) + "s, unreachable after "
                    + Lang.str(HB_UNREACH_S) + "s)";
            }
            nodeView.get(node).put("state", nst);
            nodeState.put(node, nst);
            conds.add(new Condition(node, "node", "heartbeat_lost", sev, nst, node + " " + nst.toLowerCase() + ": heartbeat lost",
                kv("source", "heartbeat", "hb_age_s", age, "hosted_services", hosted, "unreachable_services", dead,
                    "alive_services", alive, "text", text)));
        }

        apply(now, conds, nodeState);
    }

    // ---------------------------------------------------- incident lifecycle
    private static Map<String, Object> withText(Map<String, Object> ev, String text) {
        Map<String, Object> m = new LinkedHashMap<>(ev);
        m.put("text", text);
        return m;
    }

    private static String textOf(Condition c) {
        Object t = c.evidence.get("text");
        return t == null ? "" : String.valueOf(t);
    }

    private static Set<String> rule(Map<String, Set<String>> byRule, String k) {
        return byRule.getOrDefault(k, Set.of());
    }

    private void apply(double now, List<Condition> conds, Map<String, String> nodeState) {
        Map<String, Condition> active = new LinkedHashMap<>();
        for (Condition c : conds) {
            // keep the most severe condition per key
            Condition prev = active.get(c.key);
            if (prev == null || SEV_RANK.get(c.severity) > SEV_RANK.get(prev.severity)) active.put(c.key, c);
        }
        // correlation: a service / edge failure on a node that is down is a symptom of the node
        Map<String, Set<String>> byRule = new HashMap<>();
        for (Condition c : active.values()) byRule.computeIfAbsent(c.etype + "/" + c.rule, k -> new LinkedHashSet<>()).add(c.entity);
        Set<String> slow = rule(byRule, "svc/latency");
        Set<String> broken = new HashSet<>(rule(byRule, "svc/availability"));
        broken.addAll(rule(byRule, "svc/container_state"));
        // services that were down/hung a moment ago: requests queued during the outage complete
        // late after recovery ("aftershock") - those latency/error signals belong to the same fault
        synchronized (lock) {
            for (Map<String, Object> inc : recentResolved.values()) {
                if ("svc".equals(inc.get("entity_type")) && List.of("availability", "container_state").contains(inc.get("rule"))
                    && now - Lang.numOr(inc.get("resolved_ts"), 0) < AFTERSHOCK_S) {
                    broken.add((String) inc.get("entity"));
                }
            }
            for (Map<String, Object> inc : open.values()) {
                if ("svc".equals(inc.get("entity_type")) && List.of("availability", "container_state").contains(inc.get("rule"))) {
                    broken.add((String) inc.get("entity"));
                }
            }
        }
        Set<String> erroring = rule(byRule, "svc/error_rate");
        // callees whose probes already fail (rule true but not yet confirmed by hysteresis)
        Set<String> downSuspects = new HashSet<>();
        for (Map<String, Object> v : svcView.values()) {
            if (truthy(v.get("probe_fails"))) downSuspects.add((String) v.get("service"));
        }
        Set<String> failedEdges = rule(byRule, "edge/edge_failure");
        for (Condition c : active.values()) {
            // a failing edge whose callee is itself stuck on another failing edge (orders waits on a
            // blocked orders->shipping call, so front-end->orders times out) -> chain to the deeper edge
            if (c.etype.equals("edge") && c.rule.equals("edge_failure") && c.causedBy == null) {
                String callee = c.entity.split("->", 2)[1];
                String deeper = null;
                for (String e : failedEdges) {
                    if (e.startsWith(callee + "->") && !e.equals(c.entity)) {
                        deeper = e;
                        break;
                    }
                }
                if (deeper != null) {
                    c.causedBy = "edge:" + deeper;
                    c.evidence = withText(c.evidence, "callee " + callee + " is waiting on failing call " + deeper);
                }
            }
            // the callee side of a failing edge: its inbound error rate is made of those very failures
            if (c.etype.equals("svc") && c.rule.equals("error_rate") && c.causedBy == null) {
                String inboundFailed = null;
                for (String e : failedEdges) {
                    if (e.endsWith("->" + c.entity)) {
                        inboundFailed = e;
                        break;
                    }
                }
                if (inboundFailed != null) {
                    c.causedBy = "edge:" + inboundFailed;
                    c.evidence = withText(c.evidence, textOf(c) + " | inbound failures belong to edge " + inboundFailed);
                    continue;
                }
            }
            if (c.etype.equals("svc") && c.rule.equals("availability") && c.causedBy == null) {
                Map<String, Object> sv = svcView.get(c.entity);
                String node = sv == null ? null : (String) sv.get("node");
                if (node != null && List.of("DOWN", "UNREACHABLE").contains(nodeState.get(node))) c.causedBy = "node:" + node;
            }
            if (!c.etype.equals("svc") || !(c.rule.equals("latency") || c.rule.equals("error_rate")) || c.causedBy != null) continue;
            // (1) the service itself is down/hung -> its error-rate / latency is a secondary signal
            if (broken.contains(c.entity)) {
                c.causedBy = "svc:" + c.entity;
                continue;
            }
            // (2) the service's outbound calls fail at transport level -> communication fault
            String outFailed = null;
            for (String e : failedEdges) {
                if (e.startsWith(c.entity + "->")) {
                    outFailed = e;
                    break;
                }
            }
            if (outFailed != null) {
                c.causedBy = "edge:" + outFailed;
                c.evidence = withText(c.evidence, textOf(c) + " | symptom: outbound calls " + outFailed + " fail");
                continue;
            }
            // (2b) a callee lives on a node that lost its heartbeat -> the caller's errors / latency
            //      are a symptom of that node (partition / crash), even before callee probes confirm it.
            //      Uses the LEARNED dependency graph (edges seen in the last DEP_MEMORY_S), because a
            //      partitioned callee is often not even resolvable by DNS -> the caller fails without
            //      sending a single packet to it, so the live edge is invisible.
            Set<String> badNodes = new HashSet<>();
            nodeState.forEach((n, st) -> {
                if (!st.equals("UP")) badNodes.add(n);
            });
            String hitNode = null;
            for (String dst : callees(c.entity, now)) {
                Map<String, Object> dv = svcView.get(dst);
                String dnode = dv == null ? null : (String) dv.get("node");
                if (dnode != null && badNodes.contains(dnode)) {
                    hitNode = dnode;
                    break;
                }
            }
            if (hitNode != null) {
                c.causedBy = "node:" + hitNode;
                c.evidence = withText(c.evidence, textOf(c) + " | symptom: calls into " + hitNode + " (heartbeat lost) fail");
                continue;
            }
            // (3) a caller that is slow / erroring only because a callee is slow / down / erroring
            // a hung/down callee makes its callers slow before the callee itself is confirmed DOWN
            Set<String> culprits = new HashSet<>();
            if (c.rule.equals("latency")) {
                culprits.addAll(slow);
                culprits.addAll(broken);
                culprits.addAll(downSuspects);
            } else {
                culprits.addAll(broken);
                culprits.addAll(slow);
                culprits.addAll(erroring);
                culprits.addAll(downSuspects);
            }
            boolean found = false;
            for (Map.Entry<Pair, Map<String, Object>> ee : edgeView.entrySet()) {
                String src = ee.getKey().a(), dst = ee.getKey().b();
                Map<String, Object> ev = ee.getValue();
                if (src.equals(c.entity) && culprits.contains(dst) && !dst.equals(c.entity)
                    && (List.of("slow", "failed", "errors").contains(ev.get("status")) || truthy(ev.get("errors")))) {
                    c.causedBy = "svc:" + dst;
                    c.evidence = withText(c.evidence, textOf(c) + " | symptom: downstream " + dst + " is degraded");
                    found = true;
                    break;
                }
            }
            if (!found) {
                // no live evidence on the wire: fall back to the learned dependency graph for
                // callees that are down/hung (their callers may fail before sending anything)
                for (String dst : callees(c.entity, now)) {
                    if ((broken.contains(dst) || downSuspects.contains(dst)) && !dst.equals(c.entity)) {
                        c.causedBy = "svc:" + dst;
                        c.evidence = withText(c.evidence, textOf(c) + " | symptom: depends on " + dst + " (learned topology), which is down");
                        break;
                    }
                }
            }
        }
        synchronized (lock) {
            for (Map.Entry<String, Condition> ae : active.entrySet()) {
                String key = ae.getKey();
                Condition c = ae.getValue();
                hits.merge(key, 1, Integer::sum);
                misses.put(key, 0);
                firstHit.putIfAbsent(key, now);
                Map<String, Object> inc = open.get(key);
                if (inc != null) {
                    inc.put("last_ts", now);
                    inc.put("occurrences", ((Number) inc.get("occurrences")).intValue() + 1);
                    inc.put("evidence", c.evidence);
                    inc.put("title", c.title);
                    // attribution is sticky: a symptom stays a symptom even after its root recovered
                    if (!truthy(inc.get("caused_by"))) inc.put("caused_by", c.causedBy);
                    if (SEV_RANK.get(c.severity) > SEV_RANK.get((String) inc.get("severity"))) {
                        event(now, c.entity, (String) inc.get("severity"), c.severity, "escalated: " + c.title);
                        inc.put("severity", c.severity);
                    }
                    inc.put("state", c.state);
                    persist(inc);
                } else if (hits.get(key) >= ENTER_TICKS.getOrDefault(c.rule, 2)) {
                    openIncident(now, c);
                }
            }
            for (String key : new ArrayList<>(open.keySet())) {
                if (active.containsKey(key)) continue;
                int mi = misses.merge(key, 1, Integer::sum);
                hits.put(key, 0);
                if (mi >= EXIT_TICKS) resolve(now, key);
            }
            for (String key : new ArrayList<>(hits.keySet())) {
                if (!active.containsKey(key) && !open.containsKey(key)) {
                    hits.remove(key);
                    firstHit.remove(key);
                }
            }
            updateStates(now, nodeState);
        }
    }

    private void openIncident(double now, Condition c) {
        Map<String, Object> prev = recentResolved.remove(c.key);
        Map<String, Object> inc;
        if (prev != null && now - Lang.numOr(prev.get("resolved_ts"), 0) < FLAP_WINDOW_S) {
            inc = prev;
            int flaps = ((Number) inc.get("flaps")).intValue() + 1;
            inc.put("status", "open");
            inc.put("resolved_ts", null);
            inc.put("flaps", flaps);
            inc.put("last_ts", now);
            inc.put("severity", c.severity);
            inc.put("evidence", c.evidence);
            inc.put("title", c.title);
            inc.put("state", c.state);
            inc.put("reopened_ts", now);
            inc.put("first_seen", firstHit.getOrDefault(c.key, now));
            event(now, c.entity, "RECOVERED", c.state, "re-opened (flap #" + flaps + "): " + c.title);
        } else {
            inc = kv("id", null, "key", c.key, "entity", c.entity, "entity_type", c.etype, "rule", c.rule,
                "severity", c.severity, "status", "open", "title", c.title,
                "first_seen", firstHit.getOrDefault(c.key, now), "opened_ts", now, "resolved_ts", null,
                "last_ts", now, "occurrences", 1, "flaps", 0, "evidence", c.evidence,
                "caused_by", c.causedBy, "state", c.state, "reopened_ts", null);
            event(now, c.etype + ":" + c.entity, "-", c.state, "incident opened: " + c.title);
        }
        open.put(c.key, inc);
        persist(inc);
    }

    private void resolve(double now, String key) {
        Map<String, Object> inc = open.remove(key);
        inc.put("status", "resolved");
        inc.put("resolved_ts", now);
        misses.remove(key);
        firstHit.remove(key);
        recentResolved.put(key, inc);
        event(now, inc.get("entity_type") + ":" + inc.get("entity"), inc.containsKey("state") ? Lang.str(inc.get("state")) : "?",
            "RECOVERED", "recovered after " + fmt(now - ((Number) inc.get("opened_ts")).doubleValue(), 1) + "s: " + inc.get("title"));
        persist(inc);
    }

    private void persist(Map<String, Object> inc) {
        String evidence;
        try {
            evidence = mapper.writeValueAsString(inc.get("evidence"));
        } catch (Exception e) {
            evidence = "{}";
        }
        Object[] args = {inc.get("key"), inc.get("entity"), inc.get("entity_type"), inc.get("rule"), inc.get("severity"),
            inc.get("status"), inc.get("title"), inc.get("first_seen"), inc.get("opened_ts"), inc.get("resolved_ts"),
            inc.get("last_ts"), inc.get("occurrences"), inc.get("flaps"), evidence, inc.get("caused_by"), inc.get("reopened_ts")};
        if (inc.get("id") == null) {
            inc.put("id", s.execute("INSERT INTO incident (key,entity,entity_type,rule,severity,status,title,first_seen,"
                + "opened_ts,resolved_ts,last_ts,occurrences,flaps,evidence,caused_by,reopened_ts) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", args));
        } else {
            Object[] a2 = java.util.Arrays.copyOf(args, args.length + 1);
            a2[args.length] = inc.get("id");
            s.execute("UPDATE incident SET key=?,entity=?,entity_type=?,rule=?,severity=?,status=?,title=?,first_seen=?,"
                + "opened_ts=?,resolved_ts=?,last_ts=?,occurrences=?,flaps=?,evidence=?,caused_by=?,reopened_ts=? "
                + "WHERE id=?", a2);
        }
    }

    /** services `svc` has been observed calling within the last DEP_MEMORY_S (learned topology) */
    private List<String> callees(String svc, double now) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<Pair, Double> e : depLastSeen.entrySet()) {
            if (e.getKey().a().equals(svc) && now - e.getValue() < DEP_MEMORY_S) out.add(e.getKey().b());
        }
        return out;
    }

    private void event(double now, String entity, String frm, String to, String reason) {
        s.execute("INSERT INTO state_event VALUES (?,?,?,?,?)", now, entity, frm, to, reason);
    }

    /** caller holds lock */
    private void updateStates(double now, Map<String, String> nodeState) {
        Map<String, String> neu = new LinkedHashMap<>();
        nodeState.forEach((node, st) -> neu.put("node:" + node, st));
        for (Map.Entry<String, Map<String, Object>> e : new ArrayList<>(svcView.entrySet())) {
            String svc = e.getKey();
            Map<String, Object> v = new LinkedHashMap<>(e.getValue()); // publish a fresh copy (see svcView)
            Object av = v.get("availability");
            String st = "UP".equals(av) ? "UP" : (av == null ? "UNKNOWN" : (String) av);
            List<String> reasons = new ArrayList<>();
            for (Map<String, Object> inc : open.values()) {
                if ("svc".equals(inc.get("entity_type")) && svc.equals(inc.get("entity"))) {
                    if (STATE_RANK.getOrDefault((String) inc.get("state"), 0) > STATE_RANK.getOrDefault(st, 0)) {
                        st = (String) inc.get("state");
                    }
                    reasons.add((String) inc.get("title"));
                }
            }
            v.put("state", st);
            v.put("reasons", reasons);
            svcView.put(svc, v);
            neu.put("svc:" + svc, st);
        }
        for (Map.Entry<String, String> e : neu.entrySet()) {
            String ent = e.getKey(), st = e.getValue();
            String old = states.get(ent);
            if (!st.equals(old)) {
                if (old != null) {
                    String reason = "";
                    if (ent.startsWith("svc:")) {
                        Map<String, Object> v = svcView.get(ent.substring(4));
                        Object rs = v == null ? null : v.get("reasons");
                        reason = rs instanceof Collection<?> c ? String.join("; ", c.stream().map(String::valueOf).toList()) : "";
                    }
                    event(now, ent, old, st, reason);
                }
                states.put(ent, st);
            }
        }
    }

    // --------------------------------------------------------------- views
    public List<Map<String, Object>> incidents(boolean activeOnly, int limit) {
        List<Map<String, Object>> opened = new ArrayList<>();
        synchronized (lock) {
            for (Map<String, Object> i : open.values()) opened.add(new LinkedHashMap<>(i));
        }
        if (activeOnly) {
            opened.sort(Comparator.comparingDouble((Map<String, Object> i) -> ((Number) i.get("opened_ts")).doubleValue()).reversed());
            return opened;
        }
        List<Map<String, Object>> rows = s.query("SELECT * FROM incident ORDER BY opened_ts DESC LIMIT ?", limit);
        for (Map<String, Object> r : rows) {
            Object ev = r.get("evidence");
            String js = ev == null || ev.toString().isEmpty() ? "{}" : ev.toString();
            try {
                r.put("evidence", mapper.readValue(js, Object.class));
            } catch (Exception e) {
                r.put("evidence", new LinkedHashMap<>());
            }
        }
        return rows;
    }

    public boolean isOpen(String key) {
        synchronized (lock) {
            return open.containsKey(key);
        }
    }

    /** title of an open incident by key, null when none */
    public String openTitle(String key) {
        synchronized (lock) {
            Map<String, Object> i = open.get(key);
            return i == null ? null : (String) i.get("title");
        }
    }

    /**
     * Asymmetric EWMA = upper envelope of *normal* latency. Rises fast (alpha_up) so that a service whose p95
     * normally oscillates between fast reads and slow writes learns its real normal range, decays slowly
     * (alpha_down). Only called while no latency condition is active, so a degradation that crosses the
     * threshold is never learned as normal.
     */
    public static double envelope(Double base, double value) {
        if (base == null) return value;
        double a = value > base ? BASELINE_ALPHA_UP : BASELINE_ALPHA;
        return (1 - a) * base + a * value;
    }
}
