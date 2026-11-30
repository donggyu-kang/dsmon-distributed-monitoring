package dsmon.collector.api;

import static dsmon.collector.model.Lang.kv;
import static dsmon.collector.model.Lang.round;

import dsmon.collector.detect.Detector;
import dsmon.collector.model.Conn;
import dsmon.collector.model.HttpRec;
import dsmon.collector.model.Pair;
import dsmon.collector.model.Lang;
import dsmon.collector.model.TcpRec;
import dsmon.collector.model.Triple;
import dsmon.collector.store.Store;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

/** Read side of the API: overview, series, topology, stats, history. */
@Service
public class QueryService {
    static final String CLUSTER = Lang.env("CLUSTER_NAME", "sockshop-sim");
    static final Map<String, String> HISTORY_TABLES = Map.of("probe", "service", "http_win", "dst", "metric", "entity",
        "heartbeat", "agent", "state_event", "entity", "incident", "entity", "discovery", "name");

    private final Store store;
    private final Detector det;
    private final double started = Lang.now();

    public QueryService(Store store, Detector det) {
        this.store = store;
        this.det = det;
    }

    private static Double lastValue(List<double[]> pts) {
        return pts.isEmpty() ? null : pts.get(pts.size() - 1)[1];
    }

    public Map<String, Object> overview() {
        double now = Lang.now();
        List<Map<String, Object>> svcs = new ArrayList<>(det.svcView.values());
        svcs.sort(Comparator.comparing(v -> (String) v.get("service")));
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> v : svcs) counts.merge(v.get("state") == null ? "UNKNOWN" : (String) v.get("state"), 1, Integer::sum);
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Map<String, Object> nv : det.nodeView.values()) nodes.add(new LinkedHashMap<>(nv));
        nodes.sort(Comparator.comparing(v -> (String) v.get("node")));
        int nodesUp = 0;
        for (Map<String, Object> n : nodes) {
            String node = (String) n.get("node");
            List<String> names = new ArrayList<>();
            for (Map<String, Object> v : svcs) if (node.equals(v.get("node"))) names.add((String) v.get("service"));
            n.put("services", names);
            n.put("cpu_cores", lastValue(store.seriesWindow("node:" + node, "cpu_cores", now - 5)));
            n.put("mem_bytes", lastValue(store.seriesWindow("node:" + node, "mem_bytes", now - 5)));
            if ("UP".equals(n.get("state"))) nodesUp++;
        }
        double lastReport = store.lastReportRecv();
        Map<String, Object> cnt = kv("nodes", nodes.size(), "nodes_up", nodesUp, "services", svcs.size(),
            "healthy", counts.getOrDefault("UP", 0), "warning", counts.getOrDefault("WARN", 0),
            "suspected", counts.getOrDefault("SUSPECTED", 0) + counts.getOrDefault("UNREACHABLE", 0),
            "down", counts.getOrDefault("DOWN", 0), "unknown", counts.getOrDefault("UNKNOWN", 0));
        return kv("cluster", CLUSTER, "now", now, "updated_ago_s", lastReport != 0 ? round(now - lastReport, 1) : null,
            "nodes", nodes, "services", svcs, "counts", cnt,
            "active_incidents", det.incidents(true, 50), "recent_incidents", det.incidents(false, 25),
            "thresholds", kv("lat_warn_ms", Lang.envD("LAT_WARN_MS", 250), "cpu_warn_pct", Lang.envD("CPU_WARN", 85)),
            "engine", kv("eval_ms", det.lastEvalMs));
    }

    public Map<String, Object> series(Map<String, String> q) {
        String metric = q.getOrDefault("metric", "cpu_pct");
        String scope = q.getOrDefault("scope", "svc");
        double minutes = Double.parseDouble(q.getOrDefault("minutes", "15"));
        double step = Double.parseDouble(q.getOrDefault("step", "0"));
        if (step == 0) step = Math.max(2.0, minutes * 60 / 180);
        double since = Lang.now() - minutes * 60;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<double[]>> e : store.seriesMatching(metric, scope, since).entrySet()) {
            TreeMap<Long, Double> buckets = new TreeMap<>();
            for (double[] p : e.getValue()) buckets.put((long) Math.floor(p[0] / step), p[1]); // last value per bucket
            List<List<Object>> pts = new ArrayList<>();
            for (Map.Entry<Long, Double> b : buckets.entrySet()) pts.add(List.of(b.getKey() * step, b.getValue()));
            out.put(e.getKey(), pts);
        }
        return kv("metric", metric, "step", step, "series", out);
    }

    static class HttpAgg {
        int n, err, timeouts;
        double last;
        List<Double> lat = new ArrayList<>();
        Map<String, Integer> eps = new LinkedHashMap<>();
    }

    static class TcpAgg {
        int ok, fail;
        double last;
        List<Double> rtt = new ArrayList<>();
        Set<Integer> ports = new TreeSet<>();
    }

    public Map<String, Object> topology(Map<String, String> q) {
        double minutes = Double.parseDouble(q.getOrDefault("minutes", "5"));
        double now = Lang.now();
        double since = now - minutes * 60;
        Map<Pair, HttpAgg> agg = new LinkedHashMap<>();
        for (HttpRec r : store.httpWindow(since, null)) {
            if (r.src().equals(r.dst())) continue;
            HttpAgg a = agg.computeIfAbsent(new Pair(r.src(), r.dst()), k -> new HttpAgg());
            a.n++;
            a.last = Math.max(a.last, r.ts());
            Lang.inc(a.eps, r.ep());
            if (r.err() != null) {
                a.err++;
                if (r.err().equals("timeout")) a.timeouts++;
            } else {
                a.lat.add(r.lat());
            }
        }
        Map<Pair, TcpAgg> tcpagg = new LinkedHashMap<>();
        for (TcpRec r : store.tcpWindow(since)) {
            TcpAgg t = tcpagg.computeIfAbsent(new Pair(r.src(), r.dst()), k -> new TcpAgg());
            t.ports.add(r.port());
            t.last = Math.max(t.last, r.ts());
            if ("ok".equals(r.result())) {
                t.ok++;
                t.rtt.add(r.rtt());
            } else {
                t.fail++;
            }
        }
        Map<Triple, Conn> conns = store.connsSince(since);
        Map<Pair, Double> firstSeen = store.edgesSeenCopy();
        Set<Pair> pairs = new LinkedHashSet<>(agg.keySet());
        pairs.addAll(tcpagg.keySet());
        for (Triple t : conns.keySet()) pairs.add(new Pair(t.src(), t.dst()));
        Map<Pair, Map<String, Object>> edgeView = det.edgeView;
        List<Map<String, Object>> edges = new ArrayList<>();
        for (Pair pair : pairs) {
            String src = pair.a(), dst = pair.b();
            if (src.equals(dst)) continue;
            HttpAgg a = agg.get(pair);
            TcpAgg t = tcpagg.get(pair);
            Set<Integer> ports = new TreeSet<>(t != null ? t.ports : Set.of());
            long pooledConns = 0;
            double lastSeen = Math.max(a != null ? a.last : 0, t != null ? t.last : 0);
            for (Map.Entry<Triple, Conn> ce : conns.entrySet()) {
                Triple k = ce.getKey();
                if (k.src().equals(src) && k.dst().equals(dst)) {
                    ports.add(k.port());
                    pooledConns += ce.getValue().count;
                    lastSeen = Math.max(lastSeen, ce.getValue().lastSeen);
                }
            }
            Map<String, Object> live = edgeView.getOrDefault(pair, Map.of());
            List<Double> lat = a != null ? a.lat : List.of();
            Map<String, Object> e = kv("src", src, "dst", dst, "protocol", a != null ? "http" : "tcp",
                "requests", a != null ? a.n : 0,
                "rps", a != null ? round(a.n / (minutes * 60), 3) : 0,
                "p50_ms", !lat.isEmpty() ? round(Lang.pct(lat, .5), 2) : null,
                "p95_ms", !lat.isEmpty() ? round(Lang.pct(lat, .95), 2) : null,
                "err_rate", a != null && a.n > 0 ? round((double) a.err / a.n, 3) : 0,
                "timeouts", a != null ? a.timeouts : 0,
                "endpoints", a != null ? Lang.mostCommon(a.eps, 4) : List.of(),
                "syn_ok", t != null ? t.ok : 0, "syn_fail", t != null ? t.fail : 0,
                "syn_rtt_ms", t != null && !t.rtt.isEmpty() ? round(Lang.pct(t.rtt, .5), 3) : null,
                "ports", new ArrayList<>(ports), "pooled_conns", pooledConns,
                "first_seen", firstSeen.get(pair), "last_seen", lastSeen, "live", live);
            if (!live.isEmpty()) e.put("status", live.get("status"));
            else if (now - lastSeen > 30) e.put("status", "idle");
            else e.put("status", "ok");
            // the map shows the CONFIRMED state: an open edge incident wins over the instantaneous
            // window (a sparse edge that fails once every 10 s would otherwise flicker green/red)
            String key = "edge:" + src + "->" + dst;
            String failedTitle = det.openTitle(key + "|edge_failure");
            String slowTitle = det.openTitle(key + "|edge_latency");
            if (failedTitle != null) {
                e.put("status", "failed");
                e.put("incident", failedTitle);
            } else if (slowTitle != null && !"failed".equals(e.get("status"))) {
                e.put("status", "slow");
                e.put("incident", slowTitle);
            }
            edges.add(e);
        }
        Set<String> names = new TreeSet<>();
        for (Map<String, Object> e : edges) {
            names.add((String) e.get("src"));
            names.add((String) e.get("dst"));
        }
        names.addAll(det.svcView.keySet());
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (String n : names) {
            Map<String, Object> v = det.svcView.get(n);
            nodes.add(kv("id", n, "kind", v != null ? "service" : "external",
                "state", v != null ? v.get("state") : "EXTERNAL", "node", v != null ? v.get("node") : null,
                "p95_ms", v != null ? v.get("p95_ms") : null, "rps", v != null ? v.get("rps") : null,
                "probe_l7_ms", v != null ? v.get("probe_l7_ms") : null,
                "probe_fails", v != null ? v.get("probe_fails") : null,
                "reasons", v != null ? v.get("reasons") : List.of()));
        }
        return kv("window_min", minutes, "nodes", nodes, "edges", edges, "now", now);
    }

    public Map<String, Object> stats() {
        double now = Lang.now();
        List<Store.IngestStat> xs = store.ingestStatsSince(now - 60);
        List<Double> ms = new ArrayList<>();
        int events = 0;
        for (Store.IngestStat x : xs) {
            ms.add(x.ms());
            events += x.events();
        }
        long dbSize = store.dbBytes();
        Map<String, Object> agents = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : store.agentsCopy().entrySet()) {
            Map<String, Object> v = e.getValue();
            agents.put(e.getKey(), kv("node", v.get("node"), "hb_age_s", round(now - Lang.numOr(v.get("last_hb_recv"), 0), 2),
                "stats", v.get("stats")));
        }
        return kv("uptime_s", round(now - started, 1), "reports_last_60s", xs.size(), "events_last_60s", events,
            "ingest_ms_p50", Lang.pct(ms, .5), "ingest_ms_p99", Lang.pct(ms, .99),
            "ingest_ms_max", ms.isEmpty() ? null : ms.stream().max(Double::compare).get(),
            "eval_ms", det.lastEvalMs, "http_hot", store.httpSize(), "tcp_hot", store.tcpSize(),
            "series", store.seriesCount(), "db_bytes", dbSize < 0 ? null : dbSize,
            "clock_skew_s", store.clockSkewCopy(), "agents", agents);
    }

    public Map<String, Object> history(Map<String, String> q) {
        String table = q.getOrDefault("table", "probe");
        if (!HISTORY_TABLES.containsKey(table)) return kv("error", "unknown table");
        double since = q.containsKey("since") ? Double.parseDouble(q.get("since")) : Lang.now() - 600;
        double until = q.containsKey("until") ? Double.parseDouble(q.get("until")) : Lang.now() + 1;
        String col = table.equals("incident") ? "opened_ts" : "ts";
        StringBuilder sql = new StringBuilder("SELECT * FROM " + table + " WHERE " + col + " >= ? AND " + col + " < ?");
        List<Object> args = new ArrayList<>(List.of(since, until));
        if (Lang.truthy(q.get("key"))) {
            sql.append(" AND ").append(HISTORY_TABLES.get(table)).append(" = ?");
            args.add(q.get("key"));
        }
        if (table.equals("metric") && Lang.truthy(q.get("metric"))) {
            sql.append(" AND metric = ?");
            args.add(q.get("metric"));
        }
        sql.append(" ORDER BY ").append(col).append(" LIMIT ?");
        args.add(Integer.parseInt(q.getOrDefault("limit", "50000")));
        return kv("rows", store.query(sql.toString(), args.toArray()));
    }

    public Map<String, Object> raw(Map<String, String> q) {
        double since = q.containsKey("since") ? Double.parseDouble(q.get("since")) : Lang.now() - 60;
        List<List<Object>> rows = new ArrayList<>();
        if (q.getOrDefault("kind", "http").equals("http")) {
            for (HttpRec r : store.httpWindow(since, null)) rows.add(r.toList());
        } else {
            for (TcpRec r : store.tcpWindow(since)) rows.add(r.toList());
        }
        List<List<Object>> filtered = new ArrayList<>();
        for (List<Object> r : rows) {
            if ((!Lang.truthy(q.get("src")) || r.get(1).equals(q.get("src"))) && (!Lang.truthy(q.get("dst")) || r.get(2).equals(q.get("dst")))) {
                filtered.add(r);
            }
        }
        int limit = Integer.parseInt(q.getOrDefault("limit", "20000"));
        return kv("rows", filtered.subList(0, Math.min(limit, filtered.size())));
    }
}
