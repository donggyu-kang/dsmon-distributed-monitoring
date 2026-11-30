package dsmon.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Node Monitoring Agent.
 *
 * One agent runs per node. It only observes from the outside (container runtime API, cgroup v2, procfs,
 * network-namespace packet taps, active probes). Every REPORT_INTERVAL it pushes one normalized report to the
 * collector; a separate thread sends HEARTBEATs so that a slow collection cycle can never look like a dead node.
 * The report / heartbeat JSON (field names, types, structure) is the contract with the Collector.
 */
public final class Agent {
    static final String NODE = Util.env("NODE_NAME", "node-1");
    static final String AGENT_ID = Util.env("AGENT_ID", "agent-" + NODE);
    static final String COLLECTOR = Util.env("COLLECTOR_URL", "http://collector:8080");
    static final double REPORT_INTERVAL = Util.envD("REPORT_INTERVAL", 2);
    static final double HEARTBEAT_INTERVAL = Util.envD("HEARTBEAT_INTERVAL", 1);
    static final double PROBE_INTERVAL = Util.envD("PROBE_INTERVAL", 2);
    static final String NODE_LABEL = Util.env("NODE_LABEL", "sim.node");
    static final boolean ENABLE_SNIFFER = Util.env("ENABLE_SNIFFER", "1").equals("1");
    static final int EVENTS_MAX = 50000, PROBES_MAX = 5000;

    private static final ObjectMapper M = new ObjectMapper();
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Object LOG_LOCK = new Object();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3)).build();

    static void log(Object... a) {
        StringBuilder sb = new StringBuilder(LocalTime.now().format(HMS)).append(" [").append(AGENT_ID).append(']');
        for (Object o : a) sb.append(' ').append(o);
        synchronized (LOG_LOCK) {
            System.out.println(sb);
            System.out.flush();
        }
    }

    static JsonNode post(String path, Object payload, double timeoutS) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(COLLECTOR + path))
            .timeout(Duration.ofMillis((long) (timeoutS * 1000)))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(M.writeValueAsBytes(payload))).build();
        HttpResponse<byte[]> r = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() >= 400) throw new java.io.IOException("HTTP Error " + r.statusCode());
        return r.body().length == 0 ? M.createObjectNode() : M.readTree(r.body());
    }

    static JsonNode get(String path, double timeoutS) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(COLLECTOR + path))
            .timeout(Duration.ofMillis((long) (timeoutS * 1000))).GET().build();
        HttpResponse<byte[]> r = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() >= 400) throw new java.io.IOException("HTTP Error " + r.statusCode());
        return M.readTree(r.body());
    }

    /** bounded FIFO: append drops the oldest element when full. */
    static final class Ring<T> {
        private final ArrayDeque<T> q = new ArrayDeque<>();
        private final int max;

        Ring(int max) {
            this.max = max;
        }

        synchronized boolean isFull() {
            return q.size() >= max;
        }

        synchronized void append(T t) {
            if (q.size() >= max) q.pollFirst();
            q.addLast(t);
        }

        synchronized void appendLeft(T t) {
            if (q.size() >= max) q.pollLast();
            q.addFirst(t);
        }

        synchronized List<T> drain() {
            List<T> out = new ArrayList<>(q);
            q.clear();
            return out;
        }
    }

    private final DockerApi docker = new DockerApi();
    private final Resources.ContainerSampler csampler = new Resources.ContainerSampler();
    private final Resources.HostSampler hsampler = new Resources.HostSampler();
    private final Prober prober = new Prober();
    private final ExecutorService pool = Executors.newFixedThreadPool(24, r -> {
        Thread t = new Thread(r, "probe");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Map<String, Object>> containers = new LinkedHashMap<>(); // cid -> info (local node only)
    private final Map<String, Sniffer> sniffers = new LinkedHashMap<>();
    private final Ring<Map<String, Object>> events = new Ring<>(EVENTS_MAX);
    private final Ring<Map<String, Object>> probeResults = new Ring<>(PROBES_MAX);
    private volatile List<Object[]> targets = List.of(); // {service, ip, port}
    private volatile int nTargets = 0;
    private volatile Set<String> monitoredIps = Set.of();
    private long seq = 0, hbSeq = 0;
    private final double started = Util.now();
    private long reportsOk = 0, reportsFail = 0, droppedEvents = 0;
    private Double lastReportMs = null, lastCycleMs = null;

    // -------------------------------------------------------- discovery
    void discover() {
        JsonNode lst;
        try {
            lst = docker.listContainers(true);
        } catch (Exception e) {
            log("docker list failed:", e);
            return;
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode c : lst) {
            JsonNode labels = c.path("Labels");
            if (!NODE.equals(labels.path(NODE_LABEL).asText(null))) continue;
            String cid = c.path("Id").asText();
            seen.add(cid);
            JsonNode ins;
            try {
                ins = docker.inspect(cid);
            } catch (Exception e) {
                continue;
            }
            JsonNode st = ins.path("State");
            String ip = null;
            Iterator<JsonNode> nets = ins.path("NetworkSettings").path("Networks").elements();
            while (nets.hasNext()) {
                String a = nets.next().path("IPAddress").asText("");
                if (!a.isEmpty()) {
                    ip = a;
                    break;
                }
            }
            String name = ins.path("Name").asText();
            while (name.startsWith("/")) name = name.substring(1);
            List<Integer> exposed = new ArrayList<>();
            Iterator<String> ports = ins.path("Config").path("ExposedPorts").fieldNames();
            while (ports.hasNext()) {
                String p = ports.next();
                if (p.endsWith("/tcp")) exposed.add(Integer.parseInt(p.split("/")[0]));
            }
            exposed.sort(null);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("id", cid.substring(0, 12));
            info.put("full_id", cid);
            info.put("name", name);
            info.put("service", labels.path("com.docker.compose.service").asText(name));
            info.put("role", labels.path("sim.role").asText("app"));
            info.put("image", ins.path("Config").path("Image").asText());
            info.put("state", st.path("Paused").asBoolean(false) ? "paused" : st.path("Status").asText(null));
            info.put("pid", st.path("Pid").asLong(0));
            info.put("exit_code", st.has("ExitCode") ? (Object) st.path("ExitCode").asLong() : null);
            info.put("oom_killed", st.has("OOMKilled") ? (Object) st.path("OOMKilled").asBoolean() : null);
            info.put("restart_count", ins.path("RestartCount").asLong(0));
            info.put("started_at", st.path("StartedAt").asText(null));
            info.put("finished_at", st.path("FinishedAt").asText(null));
            info.put("ip", ip);
            info.put("exposed_ports", exposed);
            Map<String, Object> old = containers.get(cid);
            if (old != null) {
                info.put("listen_ports", old.getOrDefault("listen_ports", List.of()));
                info.put("primary_port", old.get("primary_port"));
            }
            containers.put(cid, info);
            ensureSniffer(cid, info);
        }
        for (String cid : new ArrayList<>(containers.keySet())) {
            if (!seen.contains(cid)) {
                containers.remove(cid);
                stopSniffer(cid);
            }
        }
        csampler.forget(seen);
    }

    private void ensureSniffer(String cid, Map<String, Object> info) {
        if (!ENABLE_SNIFFER || !"app".equals(info.get("role"))) return;
        Sniffer sn = sniffers.get(cid);
        String state = (String) info.get("state");
        long pid = (Long) info.get("pid");
        boolean running = ("running".equals(state) || "paused".equals(state)) && pid != 0 && info.get("ip") != null;
        if (sn != null && (!running || sn.pid != pid || !sn.isAlive())) {
            stopSniffer(cid);
            sn = null;
        }
        if (sn == null && running) {
            sn = new Sniffer(cid, (String) info.get("service"), pid, (String) info.get("ip"), this::onEvent);
            sn.start();
            sniffers.put(cid, sn);
            log("sniffer attached: " + info.get("service") + " pid=" + pid + " ip=" + info.get("ip"));
        }
    }

    private void stopSniffer(String cid) {
        Sniffer sn = sniffers.remove(cid);
        if (sn != null) sn.stop();
    }

    private void onEvent(Map<String, Object> rec) {
        // De-duplication across observers: an HTTP exchange between two monitored containers is seen twice
        // (client netns + server netns). Keep the client-side view (it includes network delay); keep the
        // server-side view only when the client is outside the monitored set (external users / load generator).
        if ("http".equals(rec.get("kind")) && "server".equals(rec.get("role")) && monitoredIps.contains(rec.get("src_ip"))) return;
        if (events.isFull()) droppedEvents++;
        events.append(rec);
    }

    // -------------------------------------------------------- tcp tables
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> scanTcp() {
        Map<List<Object>, Long> agg = new LinkedHashMap<>();
        for (Map<String, Object> info : containers.values()) {
            if (!"app".equals(info.get("role")) || !"running".equals(info.get("state")) || (Long) info.get("pid") == 0) continue;
            Sniffer.TcpTable t = Sniffer.readTcpTable((Long) info.get("pid"));
            info.put("listen_ports", Sniffer.sorted(t.listen()));
            Map<Integer, Integer> inbound = new LinkedHashMap<>();
            for (String[] e : t.established()) {
                int lport = Integer.parseInt(e[1]);
                if (t.listen().contains(lport)) inbound.merge(lport, 1, Integer::sum);
                else if (!e[2].startsWith("127.") && !e[0].startsWith("127.")) { // skip loopback / docker DNS
                    agg.merge(List.of((String) info.get("ip"), e[2], Integer.parseInt(e[3])), 1L, Long::sum);
                }
            }
            info.put("primary_port", pickPort(info, inbound));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<List<Object>, Long> e : agg.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("src_ip", e.getKey().get(0));
            m.put("dst_ip", e.getKey().get(1));
            m.put("dst_port", ((Number) e.getKey().get(2)).longValue());
            m.put("count", e.getValue());
            out.add(m);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Object pickPort(Map<String, Object> info, Map<Integer, Integer> inbound) {
        List<Integer> listen = (List<Integer>) info.getOrDefault("listen_ports", List.of());
        if (listen == null || listen.isEmpty()) return info.get("primary_port");
        if (!inbound.isEmpty()) { // Counter.most_common(1): first of the maximal counts
            Integer best = null;
            for (Map.Entry<Integer, Integer> e : inbound.entrySet()) {
                if (best == null || e.getValue() > inbound.get(best)) best = e.getKey();
            }
            return best;
        }
        List<Integer> exposedAll = (List<Integer>) info.getOrDefault("exposed_ports", List.of());
        Integer minExposed = null;
        for (Integer p : listen) if (exposedAll.contains(p) && (minExposed == null || p < minExposed)) minExposed = p;
        if (minExposed != null) return minExposed;
        Object prim = info.get("primary_port");
        if (prim != null && listen.contains(((Number) prim).intValue())) return prim;
        return listen.stream().min(Integer::compare).get();
    }

    // -------------------------------------------------------- probes
    void refreshTargets() {
        try {
            JsonNode inv = get("/api/v1/inventory", 3.0);
            List<Object[]> t = new ArrayList<>();
            for (JsonNode n : inv.path("probe_targets")) {
                t.add(new Object[] {n.path("service").asText(), n.path("ip").asText(), n.path("port").asInt()});
            }
            targets = t;
            nTargets = t.size();
            Set<String> ips = new HashSet<>();
            for (JsonNode n : inv.path("monitored_ips")) ips.add(n.asText());
            monitoredIps = ips;
        } catch (Exception e) {
            log("inventory fetch failed:", e);
        }
    }

    void probeLoop() {
        while (true) {
            long t0 = System.nanoTime();
            List<Future<Map<String, Object>>> futs = new ArrayList<>();
            for (Object[] t : targets) {
                futs.add(pool.submit(() -> prober.probe((String) t[0], (String) t[1], (Integer) t[2])));
            }
            for (Future<Map<String, Object>> f : futs) {
                try {
                    probeResults.append(f.get(5, TimeUnit.SECONDS));
                } catch (Exception ignored) {
                }
            }
            sleep(Math.max(0.05, PROBE_INTERVAL - (System.nanoTime() - t0) / 1e9));
        }
    }

    // -------------------------------------------------------- heartbeat
    void heartbeatLoop() {
        while (true) {
            hbSeq++;
            try {
                Map<String, Object> hb = new LinkedHashMap<>();
                hb.put("agent", AGENT_ID);
                hb.put("node", NODE);
                hb.put("seq", hbSeq);
                hb.put("ts", Util.now());
                hb.put("uptime_s", Util.round(Util.now() - started, 1));
                post("/api/v1/heartbeat", hb, 1.0);
            } catch (Exception ignored) {
            }
            sleep(HEARTBEAT_INTERVAL);
        }
    }

    // -------------------------------------------------------- main loop
    void reportOnce(List<Map<String, Object>> tcpConns) {
        double t0 = Util.now();
        List<Map<String, Object>> cont = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> ce : containers.entrySet()) {
            String cid = ce.getKey();
            Map<String, Object> info = ce.getValue();
            Map<String, Object> m = null;
            String state = (String) info.get("state");
            if ("running".equals(state) || "paused".equals(state)) m = csampler.sample(cid, (Long) info.get("pid"));
            Sniffer sn = sniffers.get(cid);
            Map<String, Object> c = new LinkedHashMap<>(info);
            c.remove("full_id");
            c.put("metrics", m != null ? m : new LinkedHashMap<>());
            if (sn != null) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("packets", sn.packets.get());
                s.put("bytes", sn.bytes.get());
                s.put("error", sn.error);
                c.put("sniffer", s);
            } else {
                c.put("sniffer", null);
            }
            cont.add(c);
        }
        List<Map<String, Object>> evs = events.drain();
        List<Map<String, Object>> probes = probeResults.drain();
        seq++;
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("reports_ok", reportsOk);
        stats.put("reports_fail", reportsFail);
        stats.put("last_report_ms", lastReportMs);
        stats.put("last_cycle_ms", lastCycleMs);
        stats.put("dropped_events", droppedEvents);
        stats.put("sniffers", (long) sniffers.size());
        stats.put("targets", (long) nTargets);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("agent", AGENT_ID);
        report.put("node", NODE);
        report.put("seq", seq);
        report.put("ts", Util.now());
        report.put("interval_s", REPORT_INTERVAL);
        report.put("host", hsampler.sample());
        report.put("containers", cont);
        report.put("probes", probes);
        report.put("events", evs);
        report.put("tcp_conns", tcpConns);
        report.put("agent_stats", stats);
        double cycleMs = (Util.now() - t0) * 1000;
        double t1 = Util.now();
        try {
            post("/api/v1/report", report, 5.0);
            reportsOk++;
        } catch (Exception e) {
            reportsFail++;
            // put the data back so that a short collector outage loses nothing
            List<Map<String, Object>> keep = evs.subList(Math.max(0, evs.size() - 20000), evs.size());
            for (int i = keep.size() - 1; i >= 0; i--) events.appendLeft(keep.get(i));
            log("report failed:", e);
        }
        lastReportMs = Util.round((Util.now() - t1) * 1000, 2);
        lastCycleMs = Util.round(cycleMs, 2);
    }

    static void sleep(double s) {
        try {
            Thread.sleep((long) (s * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void run() {
        log("starting on " + NODE + ", collector=" + COLLECTOR);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Sniffer s : new ArrayList<>(sniffers.values())) s.stop(); // never leave tcpdump processes behind
        }));
        Thread hb = new Thread(this::heartbeatLoop, "heartbeat");
        hb.setDaemon(true);
        hb.start();
        discover();
        refreshTargets();
        Thread pl = new Thread(this::probeLoop, "probe-loop");
        pl.setDaemon(true);
        pl.start();
        double lastInv = 0;
        long tick = 0;
        List<Map<String, Object>> tcpConns = new ArrayList<>();
        while (true) {
            double t0 = Util.now();
            discover();
            if (tick % 2 == 0) tcpConns = scanTcp();
            reportOnce(tcpConns);
            if (Util.now() - lastInv > 4) {
                refreshTargets();
                lastInv = Util.now();
            }
            tick++;
            sleep(Math.max(0.05, REPORT_INTERVAL - (Util.now() - t0)));
        }
    }

    public static void main(String[] args) {
        new Agent().run();
    }
}
