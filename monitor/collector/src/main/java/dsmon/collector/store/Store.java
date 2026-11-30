package dsmon.collector.store;

import dsmon.collector.model.Conn;
import dsmon.collector.model.HttpRec;
import dsmon.collector.model.Pair;
import dsmon.collector.model.Lang;
import dsmon.collector.model.TcpRec;
import dsmon.collector.model.Triple;
import jakarta.annotation.PostConstruct;
import java.io.File;
import java.sql.PreparedStatement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Metrics Collector store: receive -> normalize -> store -> query -> retention.
 *
 * Two tiers:
 *  - hot tier: in-memory ring buffers (last HOT_WINDOW seconds), guarded by {@link #lock}
 *  - warm tier: SQLite (WAL) for history queries, incidents and analysis; guarded by {@code dblock}
 * Lock order is always lock -> dblock, never the reverse.
 */
@Component
public class Store {
    private static final Logger log = LoggerFactory.getLogger(Store.class);

    public static final String DB_PATH = Lang.env("DB_PATH", "/data/monitor.db");
    public static final double RETENTION_S = Lang.envD("RETENTION_S", 6 * 3600);
    public static final double HOT_WINDOW = Lang.envD("HOT_WINDOW_S", 900);

    static final String[] SCHEMA = {
        "PRAGMA journal_mode=WAL",
        "PRAGMA synchronous=NORMAL",
        "CREATE TABLE IF NOT EXISTS metric (ts REAL, entity TEXT, metric TEXT, value REAL)",
        "CREATE INDEX IF NOT EXISTS ix_metric ON metric(entity, metric, ts)",
        "CREATE TABLE IF NOT EXISTS probe (ts REAL, src_node TEXT, service TEXT, ok INTEGER, tcp_ms REAL, "
            + "l7_ms REAL, error TEXT)",
        "CREATE INDEX IF NOT EXISTS ix_probe ON probe(service, ts)",
        "CREATE TABLE IF NOT EXISTS http_win (ts REAL, src TEXT, dst TEXT, endpoint TEXT, n INTEGER, errors INTEGER, "
            + "timeouts INTEGER, p50 REAL, p95 REAL, max REAL)",
        "CREATE INDEX IF NOT EXISTS ix_http ON http_win(dst, ts)",
        "CREATE TABLE IF NOT EXISTS heartbeat (ts REAL, recv_ts REAL, agent TEXT, node TEXT, seq INTEGER)",
        "CREATE TABLE IF NOT EXISTS incident (id INTEGER PRIMARY KEY, key TEXT, entity TEXT, entity_type TEXT, "
            + "rule TEXT, severity TEXT, status TEXT, title TEXT, first_seen REAL, opened_ts REAL, resolved_ts REAL, "
            + "last_ts REAL, occurrences INTEGER, flaps INTEGER, evidence TEXT, caused_by TEXT, reopened_ts REAL)",
        "CREATE TABLE IF NOT EXISTS state_event (ts REAL, entity TEXT, from_state TEXT, to_state TEXT, reason TEXT)",
        "CREATE TABLE IF NOT EXISTS discovery (ts REAL, kind TEXT, name TEXT, detail TEXT)",
    };

    public record SKey(String entity, String metric) {
    }

    public record IngestStat(double ts, String agent, double ms, int events) {
    }

    private final JdbcTemplate jdbc;
    private final Object dblock = new Object();
    /** hot-tier lock (reentrant) */
    public final Object lock = new Object();

    // ---- hot tier (all guarded by lock) ----
    private final Map<String, Map<String, Object>> agents = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> containers = new LinkedHashMap<>();
    private final Map<String, String> ip2svc = new HashMap<>();
    private final Map<String, String> ipRole = new HashMap<>();
    private final Map<String, Object> svcPort = new HashMap<>();
    private final Map<String, String> svcNode = new HashMap<>();
    private final Map<SKey, ArrayDeque<double[]>> series = new LinkedHashMap<>();
    private final Map<Pair, ArrayDeque<Map<String, Object>>> probes = new LinkedHashMap<>(); // (service, src_node)
    private final ArrayDeque<HttpRec> http = new ArrayDeque<>();
    private final ArrayDeque<TcpRec> tcp = new ArrayDeque<>();
    private final Map<Triple, Conn> conns = new LinkedHashMap<>();
    private final Map<Pair, Double> edgesSeen = new LinkedHashMap<>();
    private final Map<String, Double> servicesSeen = new HashMap<>();
    private final ArrayDeque<IngestStat> ingestStats = new ArrayDeque<>();
    private final Map<String, Double> clockSkew = new LinkedHashMap<>();
    private List<Object[]> pendingMetric = new ArrayList<>();
    private List<Object[]> pendingProbe = new ArrayList<>();
    private List<Object[]> pendingHeartbeat = new ArrayList<>();
    private double winStart = Lang.now();

    private static final int SERIES_MAX = 2000, PROBES_MAX = 30, HTTP_MAX = 400000, TCP_MAX = 200000, STATS_MAX = 5000;

    public Store(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        for (String ddl : SCHEMA) jdbc.execute(ddl);
        try { // migration for databases created before the flap re-open timestamp existed
            jdbc.execute("ALTER TABLE incident ADD COLUMN reopened_ts REAL");
        } catch (Exception ignored) {
        }
    }

    @PostConstruct
    public void start() {
        Thread t = new Thread(this::flusherLoop, "store-flusher");
        t.setDaemon(true);
        t.start();
    }

    // ================================================================ ingest
    @SuppressWarnings("unchecked")
    public void ingestHeartbeat(Map<String, Object> hb) {
        double now = Lang.now();
        String agent = (String) req(hb, "agent"), node = (String) req(hb, "node");
        synchronized (lock) {
            Map<String, Object> a = agents.computeIfAbsent(agent, k -> Lang.kv("node", node));
            a.put("node", node);
            a.put("last_hb_recv", now);
            a.put("last_hb_seq", hb.get("seq"));
            a.put("uptime_s", hb.get("uptime_s"));
            double ts = Lang.numOr(hb.get("ts"), now);
            clockSkew.put(agent, now - ts);
            pendingHeartbeat.add(new Object[] {ts, now, agent, node, hb.get("seq")});
        }
    }

    private static Object req(Map<String, Object> m, String k) {
        if (!m.containsKey(k)) throw new IllegalArgumentException("KeyError: " + k);
        return m.get(k);
    }

    @SuppressWarnings("unchecked")
    public double ingestReport(Map<String, Object> rep) {
        double tStart = Lang.now();
        double now = tStart;
        String agent = (String) req(rep, "agent"), node = (String) req(rep, "node");
        List<Map<String, Object>> events = listOf(rep.get("events"));
        int nEv = events.size();
        synchronized (lock) {
            Map<String, Object> a = agents.computeIfAbsent(agent, k -> Lang.kv("node", node));
            a.put("node", node);
            a.put("last_report_recv", now);
            a.put("last_report_seq", rep.get("seq"));
            a.put("stats", rep.get("agent_stats"));
            a.put("host", rep.get("host"));
            // ---- host / node level ----
            Object host = rep.get("host");
            if (host instanceof Map<?, ?> hm) {
                for (Map.Entry<?, ?> e : hm.entrySet()) {
                    if (e.getValue() instanceof Number n) metric(now, "host", (String) e.getKey(), n.doubleValue());
                }
            }
            double nodeCpu = 0.0, nodeMem = 0.0;
            Set<String> localIds = new LinkedHashSet<>();
            for (Map<String, Object> c : listOf(rep.get("containers"))) {
                String cid = (String) req(c, "id");
                localIds.add(cid);
                c.put("node", node);
                c.put("recv_ts", now);
                Map<String, Object> prev = containers.get(cid);
                String service = (String) req(c, "service");
                if (prev != null && !java.util.Objects.equals(prev.get("state"), c.get("state"))) {
                    discovery(now, "container_state", service, Lang.str(prev.get("state")) + " -> " + Lang.str(c.get("state")));
                }
                // a stopped container loses its IP; keep probing the last known address so the
                // black-box view (probes) can confirm the outage independently of the runtime view
                c.put("last_ip", Lang.truthy(c.get("ip")) ? c.get("ip") : (prev == null ? null : prev.get("last_ip")));
                containers.put(cid, c);
                String ip = Lang.truthy(c.get("ip")) ? (String) c.get("ip") : null;
                if (ip != null) {
                    if (!service.equals(ip2svc.get(ip))) {
                        discovery(now, "endpoint", service, "ip " + ip + " on " + node);
                    }
                    ip2svc.put(ip, service);
                    ipRole.put(ip, c.get("role") == null ? "app" : (String) c.get("role"));
                }
                if ("app".equals(c.get("role"))) {
                    if (!servicesSeen.containsKey(service)) {
                        servicesSeen.put(service, now);
                        discovery(now, "service", service, "discovered on " + node + " image=" + Lang.str(c.get("image")));
                    }
                    svcNode.put(service, node);
                }
                Map<String, Object> m = c.get("metrics") instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of();
                String ent = "app".equals(c.get("role")) ? "svc:" + service : "ctr:" + service;
                for (String k : new String[] {"cpu_pct", "cpu_cores", "mem_pct", "mem_bytes", "net_rx_bps", "net_tx_bps",
                    "cpu_throttled_pct", "disk_read_bps", "disk_write_bps", "pids"}) {
                    if (m.get(k) != null) metric(now, ent, k, Lang.numOr(m.get(k), 0));
                }
                nodeCpu += Lang.numOr(m.get("cpu_cores"), 0);
                nodeMem += Lang.numOr(m.get("mem_bytes"), 0);
            }
            // containers that disappeared from this agent's list (removed)
            for (Iterator<Map.Entry<String, Map<String, Object>>> it = containers.entrySet().iterator(); it.hasNext();) {
                Map.Entry<String, Map<String, Object>> e = it.next();
                if (node.equals(e.getValue().get("node")) && !localIds.contains(e.getKey())) it.remove();
            }
            metric(now, "node:" + node, "cpu_cores", Lang.round(nodeCpu, 4));
            metric(now, "node:" + node, "mem_bytes", nodeMem);
            // ---- active probes ----
            for (Map<String, Object> p : listOf(rep.get("probes"))) {
                boolean ok = Lang.truthy(p.get("tcp_ok")) && Lang.truthy(p.get("l7_ok"));
                Map<String, Object> rec = new LinkedHashMap<>(p);
                rec.put("ok", ok);
                rec.put("src_node", node);
                ArrayDeque<Map<String, Object>> dq = probes.computeIfAbsent(new Pair((String) p.get("service"), node), k -> new ArrayDeque<>());
                dq.addLast(rec);
                if (dq.size() > PROBES_MAX) dq.pollFirst();
                pendingProbe.add(new Object[] {p.get("ts"), node, p.get("service"), ok ? 1 : 0, p.get("tcp_ms"),
                    p.get("l7_ms"), p.get("error")});
            }
            // ---- passive traffic ----
            for (Map<String, Object> e : events) {
                String sip = (String) e.get("src_ip"), dip = (String) e.get("dst_ip");
                if ("monitor".equals(ipRole.get(sip)) || "monitor".equals(ipRole.get(dip))) {
                    continue; // observer effect: never count our own probes as application traffic
                }
                String src = resolve(sip), dst = resolve(dip);
                String kind = (String) e.get("kind");
                if ("http".equals(kind)) {
                    int status = (int) Lang.numOr(e.get("status"), 0);
                    String err = Lang.truthy(e.get("error")) ? (String) e.get("error") : (status >= 500 ? "http_5xx" : null);
                    http.addLast(new HttpRec(Lang.numOr(e.get("ts"), 0), src, dst, e.get("method") + " " + e.get("path"),
                        status, Lang.numOr(e.get("latency_ms"), 0), err));
                    if (http.size() > HTTP_MAX) http.pollFirst();
                } else {
                    tcp.addLast(new TcpRec(Lang.numOr(e.get("ts"), 0), src, dst, (int) Lang.numOr(e.get("dst_port"), 0),
                        (String) e.get("result"), Lang.num(e.get("rtt_ms"))));
                    if (tcp.size() > TCP_MAX) tcp.pollFirst();
                }
                if (!src.equals(dst)) edgeSeen(now, src, dst, kind);
            }
            for (Map<String, Object> c : listOf(rep.get("tcp_conns"))) {
                if ("monitor".equals(ipRole.get((String) c.get("dst_ip")))) continue;
                String src = resolve((String) c.get("src_ip")), dst = resolve((String) c.get("dst_ip"));
                Triple key = new Triple(src, dst, (int) Lang.numOr(c.get("dst_port"), 0));
                Conn ent = conns.computeIfAbsent(key, k -> new Conn(now));
                ent.count = (long) Lang.numOr(c.get("count"), 0);
                ent.lastSeen = now;
                edgeSeen(now, src, dst, "tcp-conn");
            }
            double ms = (Lang.now() - tStart) * 1000;
            ingestStats.addLast(new IngestStat(now, agent, ms, nEv));
            if (ingestStats.size() > STATS_MAX) ingestStats.pollFirst();
            clockSkew.put(agent, now - Lang.numOr(rep.get("ts"), now));
            return ms;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object o) {
        return o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    /** caller holds lock */
    public String resolve(String ip) {
        String s = ip2svc.get(ip);
        if (s != null) return s;
        if (ip != null && ip.endsWith(".1")) return "gateway(host)";
        return "external";
    }

    private void edgeSeen(double now, String src, String dst, String kind) {
        Pair p = new Pair(src, dst);
        if (!edgesSeen.containsKey(p)) {
            edgesSeen.put(p, now);
            discovery(now, "edge", src + "->" + dst, "first observed via " + kind);
        }
    }

    private void discovery(double ts, String kind, String name, String detail) {
        synchronized (dblock) {
            jdbc.update("INSERT INTO discovery VALUES (?,?,?,?)", ts, kind, name, detail);
        }
    }

    public void metric(double ts, String entity, String metric, double value) {
        synchronized (lock) {
            ArrayDeque<double[]> dq = series.computeIfAbsent(new SKey(entity, metric), k -> new ArrayDeque<>());
            dq.addLast(new double[] {ts, value});
            if (dq.size() > SERIES_MAX) dq.pollFirst();
            pendingMetric.add(new Object[] {ts, entity, metric, value});
        }
    }

    // ============================================================ persistence
    private void flusherLoop() {
        double lastPurge = Lang.now();
        while (true) {
            try {
                Thread.sleep(2000);
                flush();
                flushHttpWindows(10.0);
                if (Lang.now() - lastPurge > 60) {
                    purge();
                    lastPurge = Lang.now();
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Exception e) { // never kill the flusher
                log.warn("flusher error: {}", e.toString());
            }
        }
    }

    public void flush() {
        List<Object[]> m, p, h;
        synchronized (lock) {
            m = pendingMetric;
            p = pendingProbe;
            h = pendingHeartbeat;
            pendingMetric = new ArrayList<>();
            pendingProbe = new ArrayList<>();
            pendingHeartbeat = new ArrayList<>();
        }
        synchronized (dblock) {
            batch(List.of("INSERT INTO metric VALUES (?,?,?,?)", "INSERT INTO probe VALUES (?,?,?,?,?,?,?)",
                "INSERT INTO heartbeat VALUES (?,?,?,?,?)"), List.of(m, p, h));
        }
    }

    /** one transaction (BEGIN ... COMMIT) of batched inserts; caller holds dblock */
    private void batch(List<String> sqls, List<List<Object[]>> rowsets) {
        jdbc.execute((ConnectionCallback<Object>) con -> {
            boolean ac = con.getAutoCommit();
            con.setAutoCommit(false);
            try {
                for (int i = 0; i < sqls.size(); i++) {
                    List<Object[]> rows = rowsets.get(i);
                    if (rows.isEmpty()) continue;
                    try (PreparedStatement ps = con.prepareStatement(sqls.get(i))) {
                        for (Object[] r : rows) {
                            for (int j = 0; j < r.length; j++) ps.setObject(j + 1, r[j]);
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }
                con.commit();
            } catch (Exception e) {
                con.rollback();
                throw e;
            } finally {
                con.setAutoCommit(ac);
            }
            return null;
        });
    }

    /** Downsample raw exchanges into 10 s windows per (src, dst, endpoint). */
    public void flushHttpWindows(double width) {
        double end = Lang.now() - 6.0; // leave time for late events (timeouts are emitted 5 s later)
        if (end - winStart < width) return;
        double start = winStart;
        winStart = end;
        Map<String, List<HttpRec>> groups = new LinkedHashMap<>();
        synchronized (lock) {
            for (Iterator<HttpRec> it = http.descendingIterator(); it.hasNext();) {
                HttpRec r = it.next();
                if (r.ts() < start) break;
                if (r.ts() < end) groups.computeIfAbsent(r.src() + "\u0000" + r.dst() + "\u0000" + r.ep(), k -> new ArrayList<>()).add(r);
            }
        }
        List<Object[]> rows = new ArrayList<>();
        for (List<HttpRec> xs : groups.values()) {
            HttpRec f = xs.get(0);
            List<Double> lats = new ArrayList<>();
            int errors = 0, timeouts = 0;
            double max = Double.NEGATIVE_INFINITY;
            for (HttpRec x : xs) {
                lats.add(x.lat());
                if (x.err() != null) errors++;
                if ("timeout".equals(x.err())) timeouts++;
                max = Math.max(max, x.lat());
            }
            rows.add(new Object[] {end, f.src(), f.dst(), f.ep(), xs.size(), errors, timeouts, Lang.pct(lats, .5),
                Lang.pct(lats, .95), max});
        }
        synchronized (dblock) {
            batch(List.of("INSERT INTO http_win VALUES (?,?,?,?,?,?,?,?,?,?)"), List.of(rows));
        }
    }

    public void purge() {
        double cut = Lang.now() - RETENTION_S;
        synchronized (dblock) {
            for (String t : new String[] {"metric", "probe", "http_win", "heartbeat", "state_event"}) {
                jdbc.update("DELETE FROM " + t + " WHERE ts < ?", cut);
            }
        }
        synchronized (lock) {
            double hotCut = Lang.now() - HOT_WINDOW;
            while (!http.isEmpty() && http.peekFirst().ts() < hotCut) http.pollFirst();
            while (!tcp.isEmpty() && tcp.peekFirst().ts() < hotCut) tcp.pollFirst();
            conns.values().removeIf(v -> v.lastSeen < hotCut);
        }
    }

    // ================================================================= query
    public List<Map<String, Object>> query(String sql, Object... args) {
        synchronized (dblock) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : jdbc.queryForList(sql, args)) rows.add(new LinkedHashMap<>(r));
            return rows;
        }
    }

    /** executes an INSERT/UPDATE and returns the last inserted rowid */
    public long execute(String sql, Object... args) {
        synchronized (dblock) {
            jdbc.update(sql, args);
            Long id = jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);
            return id == null ? 0 : id;
        }
    }

    public long dbBytes() {
        File f = new File(DB_PATH);
        return f.isFile() ? f.length() : -1;
    }

    // ---- hot-tier snapshots (taken under lock) ----
    public Map<String, Map<String, Object>> agentsCopy() {
        synchronized (lock) {
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            agents.forEach((k, v) -> out.put(k, new LinkedHashMap<>(v)));
            return out;
        }
    }

    public List<Map<String, Object>> containersCopy() {
        synchronized (lock) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> c : containers.values()) out.add(new LinkedHashMap<>(c));
            return out;
        }
    }

    public Map<Pair, List<Map<String, Object>>> probesCopy() {
        synchronized (lock) {
            Map<Pair, List<Map<String, Object>>> out = new LinkedHashMap<>();
            probes.forEach((k, v) -> out.put(k, new ArrayList<>(v)));
            return out;
        }
    }

    public Map<Triple, Conn> connsSince(double since) {
        synchronized (lock) {
            Map<Triple, Conn> out = new LinkedHashMap<>();
            conns.forEach((k, v) -> {
                if (v.lastSeen >= since) out.put(k, v.copy());
            });
            return out;
        }
    }

    public Map<Triple, Conn> connsCopy() {
        return connsSince(Double.NEGATIVE_INFINITY);
    }

    public Map<Pair, Double> edgesSeenCopy() {
        synchronized (lock) {
            return new LinkedHashMap<>(edgesSeen);
        }
    }

    public List<double[]> seriesWindow(String entity, String metric, double since) {
        synchronized (lock) {
            ArrayDeque<double[]> dq = series.get(new SKey(entity, metric));
            List<double[]> out = new ArrayList<>();
            if (dq == null) return out;
            for (double[] p : dq) if (p[0] >= since) out.add(p);
            return out;
        }
    }

    /** all series of one metric whose entity starts with scope+":" (insertion order) */
    public Map<String, List<double[]>> seriesMatching(String metric, String scope, double since) {
        synchronized (lock) {
            Map<String, List<double[]>> out = new LinkedHashMap<>();
            for (Map.Entry<SKey, ArrayDeque<double[]>> e : series.entrySet()) {
                SKey k = e.getKey();
                if (!k.metric().equals(metric) || !k.entity().startsWith(scope + ":")) continue;
                List<double[]> pts = new ArrayList<>();
                for (double[] p : e.getValue()) if (p[0] >= since) pts.add(p);
                out.put(k.entity().substring(k.entity().indexOf(':') + 1), pts);
            }
            return out;
        }
    }

    /** newest first; stops at the first record older than since */
    public List<HttpRec> httpWindow(double since, Double until) {
        synchronized (lock) {
            List<HttpRec> out = new ArrayList<>();
            for (Iterator<HttpRec> it = http.descendingIterator(); it.hasNext();) {
                HttpRec r = it.next();
                if (r.ts() < since) break;
                if (until == null || r.ts() < until) out.add(r);
            }
            return out;
        }
    }

    public List<TcpRec> tcpWindow(double since) {
        synchronized (lock) {
            List<TcpRec> out = new ArrayList<>();
            for (Iterator<TcpRec> it = tcp.descendingIterator(); it.hasNext();) {
                TcpRec r = it.next();
                if (r.ts() < since) break;
                out.add(r);
            }
            return out;
        }
    }

    public Map<String, Object> inventory() {
        synchronized (lock) {
            List<Map<String, Object>> targets = new ArrayList<>();
            List<String> ips = new ArrayList<>();
            for (Map<String, Object> c : containers.values()) {
                if (Lang.truthy(c.get("ip"))) ips.add((String) c.get("ip"));
                Object ip = Lang.truthy(c.get("ip")) ? c.get("ip") : c.get("last_ip");
                if (!"app".equals(c.get("role")) || !Lang.truthy(ip)) continue;
                // sticky port: a restarted service that is not listening yet must still be probed
                // (-> "refused" = DOWN) instead of silently disappearing from the probe set (UNKNOWN)
                String svc = (String) c.get("service");
                Object port = c.get("primary_port");
                if (!Lang.truthy(port)) port = svcPort.get(svc);
                if (!Lang.truthy(port) && c.get("exposed_ports") instanceof List<?> l && !l.isEmpty()) port = l.get(0);
                if (Lang.truthy(c.get("primary_port"))) svcPort.put(svc, c.get("primary_port"));
                if (Lang.truthy(port)) {
                    targets.add(Lang.kv("service", svc, "ip", ip, "port", port, "node", c.get("node")));
                }
            }
            return Lang.kv("probe_targets", targets, "monitored_ips", ips);
        }
    }

    // ---- stats helpers ----
    public List<IngestStat> ingestStatsSince(double since) {
        synchronized (lock) {
            List<IngestStat> out = new ArrayList<>();
            for (IngestStat s : ingestStats) if (s.ts() > since) out.add(s);
            return out;
        }
    }

    public int httpSize() {
        synchronized (lock) {
            return http.size();
        }
    }

    public int tcpSize() {
        synchronized (lock) {
            return tcp.size();
        }
    }

    public int seriesCount() {
        synchronized (lock) {
            return series.size();
        }
    }

    public Map<String, Double> clockSkewCopy() {
        synchronized (lock) {
            return new LinkedHashMap<>(clockSkew);
        }
    }

    /** latest report time over all agents, 0 when none */
    public double lastReportRecv() {
        synchronized (lock) {
            double m = 0;
            for (Map<String, Object> a : agents.values()) m = Math.max(m, Lang.numOr(a.get("last_report_recv"), 0));
            return m;
        }
    }
}
