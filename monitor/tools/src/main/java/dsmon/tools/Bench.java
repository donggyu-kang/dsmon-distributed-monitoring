package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static dsmon.tools.Util.*;

/**
 * Performance benchmarks of the monitoring framework. Results: results/bench/&lt;name&gt;.json
 * <pre>
 *   accuracy   B1  injected netem delay vs measured latency (probe L7, passive HTTP, TCP SYN RTT)
 *   overhead   B2  agent CPU / memory / cycle time vs number of monitored containers on a node
 *   ingest     B3  collector ingest throughput and latency (isolated collector, 1 CPU)
 *   interval   B4  detection delay of a hung service vs probe interval (1 / 2 / 4 s)
 *   soak       B5  long steady run with load bursts -> false-positive count
 * </pre>
 */
public final class Bench {
    private Bench() {}

    static final Path OUT = ROOT.resolve("results").resolve("bench");
    static final String COMPOSE = ROOT.resolve("monitor-java").resolve("docker-compose.yml").toString();

    static void save(String name, Object o) {
        Util.save(OUT.resolve(name + ".json"), o);
        System.out.println("saved " + name);
    }

    static List<Double> nums(JsonNode rows, java.util.function.Predicate<JsonNode> keep, java.util.function.Function<JsonNode, JsonNode> f) {
        List<Double> out = new ArrayList<>();
        for (JsonNode r : rows) if (keep.test(r)) { JsonNode v = f.apply(r); if (v != null && v.isNumber()) out.add(v.asDouble()); }
        return out;
    }

    static ArrayNode list(List<Double> xs, int max) {
        ArrayNode a = arr();
        xs.stream().limit(max).forEach(a::add);
        return a;
    }

    // ------------------------------------------------------------------ B1
    static void accuracy() {
        int[] delays = {0, 25, 50, 100, 200, 400, 800};
        int settle = 20, measure = 30;
        ArrayNode rows = arr();
        try {
            for (int d : delays) {
                if (d > 0) Chaos.delay("catalogue", String.valueOf(d), "0"); else Chaos.undelay("catalogue");
                sleep(settle);
                double t = api("/api/v1/overview").path("now").asDouble();
                sleep(measure);
                double end = t + measure;
                JsonNode probes = api("/api/v1/history?table=probe&key=catalogue&since=" + t + "&until=" + end).path("rows");
                // probes from the other nodes only (node-1 hosts catalogue)
                List<Double> l7 = nums(probes, p -> p.path("ok").asBoolean() && !p.path("src_node").asText().equals("node-1"), p -> p.get("l7_ms"));
                List<Double> tcpc = nums(probes, p -> p.path("ok").asBoolean() && !p.path("src_node").asText().equals("node-1"), p -> p.get("tcp_ms"));
                JsonNode http = api("/api/v1/raw?kind=http&src=front-end&dst=catalogue&since=" + t).path("rows");
                List<Double> lat = nums(http, r -> r.path(6).isNull() && r.path(0).asDouble() < end, r -> r.get(5));
                JsonNode tcp = api("/api/v1/raw?kind=tcp&src=front-end&dst=catalogue&since=" + t).path("rows");
                List<Double> syn = nums(tcp, r -> r.path(4).asText().equals("ok") && r.path(0).asDouble() < end, r -> r.get(5));
                ObjectNode row = obj();
                row.put("injected_ms", d);
                row.put("probe_l7_med", median(l7));
                row.put("probe_tcp_med", median(tcpc));
                row.put("n_probe", l7.size());
                row.put("passive_p50", median(lat));
                row.put("passive_p95", pctl(lat, .95));
                row.put("n_passive", lat.size());
                row.put("syn_rtt_med", median(syn));
                row.put("n_syn", syn.size());
                System.out.println(row);
                row.set("probe_l7_all", list(l7, 2000));
                row.set("passive_all", list(lat, 2000));
                row.set("syn_all", list(syn, 2000));
                rows.add(row);
            }
        } finally {
            Chaos.undelay("catalogue");
        }
        save("B1_accuracy", rows);
    }

    // ------------------------------------------------------------------ B2
    static void overhead() {
        int[] counts = {0, 10, 20, 40};
        int measure = 60;
        ArrayNode rows = arr();
        try {
            for (int n : counts) {
                removeScale();
                for (int i = 0; i < n; i++)
                    shq("docker", "run", "-d", "--name", "scale-" + i, "--network", "sockshop", "--label", "sim.node=node-1",
                            "--label", "sim.app=scale", "--label", "com.docker.compose.service=scale-" + i, "--memory", "16m",
                            "busybox:1.36", "httpd", "-f", "-p", "80");
                sleep(25);
                double t0 = api("/api/v1/overview").path("now").asDouble();
                List<Double> cycle = new ArrayList<>(), report = new ArrayList<>();
                JsonNode lastStats = null;
                for (int k = 0; k < measure / 2; k++) {
                    lastStats = api("/api/v1/stats");
                    JsonNode a = lastStats.path("agents").path("agent-1").path("stats");
                    if (a.path("last_cycle_ms").isNumber()) cycle.add(a.path("last_cycle_ms").asDouble());
                    if (a.path("last_report_ms").isNumber()) report.add(a.path("last_report_ms").asDouble());
                    sleep(2);
                }
                List<Double> cpu = nums(hist("ctr:agent-1", "cpu_cores", t0), r -> true, r -> r.get("value"));
                List<Double> mem = nums(hist("ctr:agent-1", "mem_bytes", t0), r -> true, r -> r.get("value"));
                ObjectNode row = obj();
                row.put("containers_on_node", 6 + n + 1);
                row.put("extra", n);
                row.put("agent_cpu_cores_mean", mean(cpu));
                row.put("agent_cpu_p95", pctl(cpu, .95));
                row.put("agent_mem_mb", mem.isEmpty() ? null : mean(mem) / (1 << 20));
                row.put("cycle_ms_med", median(cycle));
                row.put("report_ms_med", median(report));
                JsonNode a = lastStats == null ? null : lastStats.path("agents").path("agent-1").path("stats");
                row.set("sniffers", a == null ? null : a.get("sniffers"));
                row.set("probe_targets", a == null ? null : a.get("targets"));
                System.out.println(row);
                row.set("stats", lastStats);
                rows.add(row);
            }
        } finally {
            removeScale();
        }
        save("B2_overhead", rows);
    }

    static JsonNode hist(String key, String metric, double since) {
        return api("/api/v1/history?table=metric&key=" + q(key) + "&metric=" + metric + "&since=" + since).path("rows");
    }

    static void removeScale() {
        String ids = shq("docker", "ps", "-aq", "--filter", "label=sim.app=scale");
        if (!ids.isBlank()) {
            List<String> a = new ArrayList<>(List.of("docker", "rm", "-f"));
            a.addAll(List.of(ids.split("\\s+")));
            Util.run(a);
        }
    }

    // ------------------------------------------------------------------ B3
    static ObjectNode syntheticReport(String agent, int nContainers, int nEvents) {
        double t = now();
        ObjectNode r = obj();
        r.put("agent", agent);
        r.put("node", agent);
        r.put("seq", 1);
        r.put("ts", t);
        r.putObject("host").put("host_cpu_pct", 10.0);
        ArrayNode cont = r.putArray("containers"), probes = r.putArray("probes"), ev = r.putArray("events");
        int h = Math.abs(agent.hashCode()) % 200;
        for (int i = 0; i < nContainers; i++) {
            ObjectNode c = cont.addObject();
            c.put("id", agent + "-c" + i).put("name", "svc" + i).put("service", agent + "-svc" + i).put("role", "app")
                    .put("state", "running").put("ip", "10." + h + "." + (i / 250) + "." + (i % 250 + 1))
                    .put("node", agent).put("image", "bench");
            c.putObject("metrics").put("cpu_pct", 12.5).put("cpu_cores", .125).put("mem_pct", 40.0)
                    .put("mem_bytes", 1L << 27).put("net_rx_bps", 1000.0).put("net_tx_bps", 900.0);
            ObjectNode p = probes.addObject();
            p.put("ts", t).put("service", c.path("service").asText()).put("ip", c.path("ip").asText()).put("port", 80)
                    .put("tcp_ok", true).put("tcp_ms", .3).put("l7_ok", true).put("l7_ms", 1.2).put("status", 200)
                    .putNull("error").put("proto", "http");
        }
        for (int i = 0; i < nEvents; i++) {
            ObjectNode e = ev.addObject();
            e.put("kind", "http").put("ts", t).put("role", "client")
                    .put("src_ip", cont.get(i % nContainers).path("ip").asText())
                    .put("dst_ip", cont.get((i + 1) % nContainers).path("ip").asText()).put("dst_port", 80)
                    .put("method", "GET").put("path", "/x").put("status", 200).put("latency_ms", 3.2).putNull("error")
                    .put("observer", "x");
        }
        r.putArray("tcp_conns");
        r.putObject("agent_stats");
        return r;
    }

    static void ingest() {
        int duration = Integer.parseInt(env("INGEST_S", "20"));
        String name = "dsmon-bench-collector", ipAddr = "172.30.0.210";
        shq("docker", "rm", "-f", name);
        sh("docker", "run", "-d", "--name", name, "--network", "sockshop", "--ip", ipAddr, "--cpus", "1",
                "-e", "DB_PATH=/tmp/bench.db", "-e", "CLUSTER_NAME=bench", env("COLLECTOR_IMAGE", "dsmon/collector:latest"));
        String base = "http://" + ipAddr + ":8080";
        for (int i = 0; i < 60; i++) { try { api(base, "/healthz", 2, 1); break; } catch (Exception e) { sleep(0.5); } }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ArrayNode rows = arr();
        try {
            // JIT warm-up so that the first configuration is not measured on a cold JVM
            byte[] warm = syntheticReport("warm", 15, 100).toString().getBytes();
            double wEnd = now() + 15;
            while (now() < wEnd) post(http, base, warm);
            for (int nEvents : new int[]{0, 100, 500, 2000}) {
                for (int threads : new int[]{1, 4, 16}) {
                    List<byte[]> payloads = new ArrayList<>();
                    for (int t = 0; t < threads; t++) payloads.add(syntheticReport("bench" + t, 15, nEvents).toString().getBytes());
                    List<Double> lat = Collections.synchronizedList(new ArrayList<>());
                    AtomicInteger errs = new AtomicInteger();
                    double stop = now() + duration;
                    List<Thread> ths = new ArrayList<>();
                    for (int t = 0; t < threads; t++) {
                        byte[] body = payloads.get(t);
                        ths.add(Thread.ofPlatform().start(() -> {
                            while (now() < stop) {
                                long t0 = System.nanoTime();
                                if (post(http, base, body)) lat.add((System.nanoTime() - t0) / 1e6); else errs.incrementAndGet();
                            }
                        }));
                    }
                    for (Thread th : ths) { try { th.join(); } catch (InterruptedException ignored) {} }
                    JsonNode st = api(base, "/api/v1/stats", 10, 3);
                    ObjectNode row = obj();
                    row.put("events_per_report", nEvents);
                    row.put("threads", threads);
                    row.put("reports", lat.size());
                    row.put("reports_per_s", lat.size() / (double) duration);
                    row.put("events_per_s", lat.size() * (double) nEvents / duration);
                    row.put("lat_p50_ms", pctl(lat, .5));
                    row.put("lat_p99_ms", pctl(lat, .99));
                    row.put("errors", errs.get());
                    row.set("server_ingest_ms_p50", st.get("ingest_ms_p50"));
                    row.set("server_ingest_ms_p99", st.get("ingest_ms_p99"));
                    row.put("payload_kb", payloads.get(0).length / 1024.0);
                    System.out.println(row);
                    rows.add(row);
                    sleep(3);
                }
            }
        } finally {
            shq("docker", "rm", "-f", name);
        }
        save("B3_ingest", rows);
    }

    static boolean post(HttpClient http, String base, byte[] body) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/v1/report")).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() < 400;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ B4
    static void restartAgents(int interval) {
        Util.Result r = Util.run(List.of("sh", "-c", "PROBE_INTERVAL=" + interval + " docker compose -f " + COMPOSE
                + " up -d --no-deps agent-1 agent-2 agent-3"));
        System.out.println("  agents restarted with PROBE_INTERVAL=" + interval + " (exit " + r.code() + ") " + r.err().lines().reduce((a, b) -> b).orElse(""));
    }

    static void interval() {
        int[] intervals = {1, 2, 4};
        int reps = 3;
        ArrayNode rows = arr();
        Path saved = Experiments.OUT;
        Experiments.OUT = OUT.resolve("B4_runs");
        try {
            for (int iv : intervals) {
                restartAgents(iv);
                sleep(30);
                for (int r = 1; r <= reps; r++) {
                    ObjectNode res = Experiments.run("E2b_hang", "iv" + iv + "_" + r, null, false);
                    ObjectNode row = obj();
                    row.put("probe_interval_s", iv);
                    row.put("rep", r);
                    row.set("detect_delay_s", res.get("detect_delay_s"));
                    row.set("onset_delay_s", res.get("onset_delay_s"));
                    row.set("recovery_delay_s", res.get("recovery_delay_s"));
                    row.put("unexpected", res.path("unexpected").size());
                    System.out.println(row);
                    rows.add(row);
                }
            }
        } finally {
            Experiments.OUT = saved;
            restartAgents(2);
        }
        save("B4_interval", rows);
    }

    // ------------------------------------------------------------------ B5
    static void soak() {
        int minutes = Integer.parseInt(env("SOAK_MIN", "20")), burstEvery = 5, burstLen = 90;
        double t0 = api("/api/v1/overview").path("now").asDouble();
        ArrayNode bursts = arr();
        double end = now() + minutes * 60, next = now() + 60;
        while (now() < end) {
            if (now() >= next) {
                double b0 = api("/api/v1/overview").path("now").asDouble();
                shq("docker", "run", "-d", "--rm", "--name", "dsmon-burst", "--network", "sockshop", "--ip", "172.30.0.221",
                        "-e", "USERS=18", "-e", "THINK_S=0.1", "-e", "OUT=/tmp/x.csv", env("LOADGEN_IMAGE", "dsmon/loadgen:latest"));
                sleep(burstLen);
                shq("docker", "rm", "-f", "dsmon-burst");
                ArrayNode b = bursts.addArray();
                b.add(b0).add(api("/api/v1/overview").path("now").asDouble());
                next = now() + burstEvery * 60;
            }
            sleep(5);
        }
        double t1 = api("/api/v1/overview").path("now").asDouble();
        ArrayNode incs = arr();
        for (JsonNode i : api("/api/v1/incidents?limit=500").path("incidents")) {
            double o = i.path("opened_ts").asDouble();
            if (o >= t0 && o <= t1) incs.add(i);
        }
        JsonNode probes = api("/api/v1/history?table=probe&since=" + t0 + "&until=" + t1 + "&limit=200000").path("rows");
        int failed = 0;
        for (JsonNode p : probes) if (!p.path("ok").asBoolean()) failed++;
        ObjectNode res = obj();
        res.put("t0", t0).put("t1", t1).put("minutes", minutes);
        res.set("bursts", bursts);
        res.set("incidents", incs);
        res.put("probe_total", probes.size()).put("probe_failed", failed);
        ObjectNode series = res.putObject("series");
        for (String m : List.of("cpu_pct", "p95_ms", "rps"))
            series.set(m, api("/api/v1/series?metric=" + m + "&scope=svc&minutes=" + (minutes + 1) + "&step=5").path("series"));
        System.out.printf("soak: %d incidents, probes %d/%d failed%n", incs.size(), failed, probes.size());
        for (JsonNode i : incs) System.out.println("   " + i.path("severity").asText() + " " + i.path("title").asText() + " | cause " + i.path("caused_by").asText(""));
        save("B5_soak", res);
    }

    public static void main(String[] args) {
        List<String> names = args.length > 0 ? List.of(args) : List.of("accuracy", "overhead", "ingest", "interval", "soak");
        for (String n : names) {
            System.out.println("===== " + n);
            switch (n) {
                case "accuracy" -> accuracy();
                case "overhead" -> overhead();
                case "ingest" -> ingest();
                case "interval" -> interval();
                case "soak" -> soak();
                default -> System.out.println("unknown benchmark " + n);
            }
        }
    }
}
