package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static dsmon.tools.Util.*;

/**
 * Automated fault-injection experiments E1-E5 with timing and screenshot evidence. For every run:
 * <ol>
 * <li>wait for a steady state (all services UP, all nodes UP, no active incident for 10 s)</li>
 * <li>T_inject: inject the fault ({@link Chaos})</li>
 * <li>poll the collector every 0.25 s: T_detect = opened_ts of the expected incident (T_onset = first_seen)</li>
 * <li>hold the fault, take dashboard screenshots (first repetition)</li>
 * <li>T_recover: remove the fault, then T_resolved = resolved_ts of that incident</li>
 * <li>classify every incident opened in [T_inject-30 s, end]: expected / symptom / unexpected (false positive) /
 *     before (quiet-period false positive) / aftershock (after recovery)</li>
 * </ol>
 * All timestamps are on the collector clock (offset measured per run). Output: results/experiments/&lt;E&gt;_&lt;n&gt;.json
 */
public final class Experiments {
    private Experiments() {}

    public static Path OUT = ROOT.resolve("results").resolve("experiments");

    record Expect(String type, String entity, List<String> rules) {}

    record Ex(String title, Supplier<String> inject, Runnable recover, List<Expect> expect, int hold,
              int detectTimeout, int resolveTimeout) {}

    static final Map<String, Ex> EX = new LinkedHashMap<>();

    static {
        EX.put("E1_cpu", new Ex("CPU overload on catalogue (2 busy-loop workers in its cgroup, limit 1 core)",
                () -> Chaos.cpu("catalogue", "75", "2"), Chaos::cpuStop,
                List.of(new Expect("svc", "catalogue", List.of("cpu_saturation"))), 40, 60, 150));
        EX.put("E2a_stop", new Ex("payment container stopped (docker stop)",
                () -> Chaos.stop("payment"), () -> Chaos.start("payment"),
                List.of(new Expect("svc", "payment", List.of("container_state", "availability"))), 30, 60, 150));
        EX.put("E2b_hang", new Ex("payment process frozen with SIGSTOP (port open, no reply; runtime still 'running')",
                () -> Chaos.hang("payment"), () -> Chaos.resume("payment"),
                List.of(new Expect("svc", "payment", List.of("availability"))), 30, 60, 150));
        EX.put("E3_delay", new Ex("tc netem delay 300 ms on catalogue egress",
                () -> Chaos.delay("catalogue", "300", "0"), () -> Chaos.undelay("catalogue"),
                List.of(new Expect("svc", "catalogue", List.of("latency"))), 40, 60, 150));
        EX.put("E4_block", new Ex("iptables DROP orders -> shipping (inside shipping netns)",
                () -> Chaos.block("orders", "shipping"), () -> Chaos.unblock("orders", "shipping"),
                List.of(new Expect("edge", "orders->shipping", List.of("edge_failure"))), 45, 90, 150));
        EX.put("E5c_agent_stop", new Ex("only the node-3 agent stops (workload healthy) - must NOT be reported as service outage",
                () -> Chaos.agentStop("node-3"), () -> Chaos.agentStart("node-3"),
                List.of(new Expect("node", "node-3", List.of("heartbeat_lost"))), 30, 60, 150));
    }

    // ------------------------------------------------------------------ shared helpers (also used by Bench / MultiVm)
    public static double clockOffset() {
        double best = Double.MAX_VALUE, off = 0;
        for (int i = 0; i < 5; i++) {
            double t0 = now();
            double n = api("/api/v1/overview").path("now").asDouble();
            double t1 = now();
            if (t1 - t0 < best) { best = t1 - t0; off = n - (t0 + t1) / 2; }
        }
        return off;
    }

    public static boolean waitSteady(int timeout, int quiet) {
        double end = now() + timeout;
        Double okSince = null;
        while (now() < end) {
            try {
                JsonNode o = api("/api/v1/overview");
                JsonNode c = o.path("counts");
                boolean ok = c.path("healthy").asInt() == c.path("services").asInt()
                        && c.path("nodes_up").asInt() == c.path("nodes").asInt() && o.path("active_incidents").isEmpty();
                if (ok) {
                    if (okSince == null) okSince = now();
                    if (now() - okSince >= quiet) return true;
                } else okSince = null;
            } catch (Exception ignored) {}
            sleep(1);
        }
        return false;
    }

    /** effective open time: a flap re-open counts as a new detection */
    public static double eff(JsonNode inc) {
        JsonNode r = inc.get("reopened_ts");
        return r != null && !r.isNull() && r.asDouble() > 0 ? r.asDouble() : inc.path("opened_ts").asDouble();
    }

    static boolean matches(JsonNode inc, List<Expect> expect) {
        for (Expect e : expect)
            if (inc.path("entity_type").asText().equals(e.type) && inc.path("entity").asText().equals(e.entity)
                    && e.rules.contains(inc.path("rule").asText())) return true;
        return false;
    }

    public static boolean isNodeHb(JsonNode inc, String node) {
        return inc.path("entity_type").asText().equals("node") && inc.path("entity").asText().equals(node)
                && inc.path("rule").asText().equals("heartbeat_lost");
    }

    public static JsonNode hist(String table, String key, double since, double until, String metric) {
        String p = "/api/v1/history?table=" + table + "&since=" + since + "&until=" + until;
        if (key != null) p += "&key=" + q(key);
        if (metric != null) p += "&metric=" + metric;
        return api(p).path("rows");
    }

    /** classify incidents of [tInject-30, tDone] like every experiment does */
    public static ObjectNode classify(ObjectNode res, double tInject, double tRecover, double tDone,
                                      java.util.function.Predicate<JsonNode> expected) {
        ArrayNode exp = res.putArray("expected"), sym = res.putArray("symptoms"), unexp = res.putArray("unexpected"),
                before = res.putArray("before_inject"), after = res.putArray("aftershock");
        for (JsonNode r : api("/api/v1/incidents?limit=300").path("incidents")) {
            double t = eff(r);
            if (t < tInject - 30 || t > tDone) continue;
            if (t < tInject) before.add(r);                                    // false positive in the quiet period
            else if (expected.test(r)) exp.add(r);
            else if (r.hasNonNull("caused_by") && !r.path("caused_by").asText().isEmpty()) sym.add(r); // attributed effect
            else if (t > tRecover) after.add(r);                               // transient after recovery
            else unexp.add(r);                                                 // independent root during the fault
        }
        return res;
    }

    static ArrayNode titles(JsonNode arr) {
        ArrayNode a = arr();
        arr.forEach(x -> a.add(x.path("title").asText()));
        return a;
    }

    public static void summaryLine(Path dir, ObjectNode res, String... extra) {
        ObjectNode s = obj();
        for (String k : List.of("experiment", "rep", "detected", "detect_delay_s", "onset_delay_s", "recovery_delay_s"))
            s.set(k, res.get(k));
        for (String k : extra) s.set(k, res.get(k));
        s.put("n_symptoms", res.path("symptoms").size());
        s.put("n_unexpected", res.path("unexpected").size());
        s.set("unexpected", titles(res.path("unexpected")));
        s.put("n_before", res.path("before_inject").size());
        s.put("n_aftershock", res.path("aftershock").size());
        s.set("aftershock", titles(res.path("aftershock")));
        s.set("remediation", res.path("remediation").isMissingNode() ? arr() : res.path("remediation"));
        append(dir.resolve("summary.jsonl"), s.toString());
    }

    // ------------------------------------------------------------------ one run
    public static ObjectNode run(String name, String rep, Shooter shooter, boolean takeShots) {
        Ex ex = EX.get(name);
        if (ex == null) throw new IllegalArgumentException("unknown experiment " + name + " (known: " + EX.keySet() + ")");
        System.out.printf("%n=== %s #%s: %s%n", name, rep, ex.title);
        if (!waitSteady(300, 10)) System.out.println("  ! system not steady, running anyway");
        double off = clockOffset();
        double tInject = now() + off;
        String out = ex.inject.get();
        System.out.println("  injected (" + (out == null ? "" : out.substring(0, Math.min(60, out.length()))) + ")");
        JsonNode matched = null;
        ObjectNode shots = obj();
        while (now() + off - tInject < ex.detectTimeout) {
            for (JsonNode i : api("/api/v1/incidents?active=1").path("incidents"))
                if (matches(i, ex.expect) && eff(i) >= tInject - 1) { matched = i; break; }
            if (matched != null) break;
            sleep(0.25);
        }
        if (matched != null) System.out.printf("  detected after %.2fs: %s%n", eff(matched) - tInject, matched.path("title").asText());
        else System.out.println("  ! NOT detected within timeout (miss)");
        if (takeShots && shooter != null) {
            sleep(4);
            shots.put("overview_fault", shooter.shot(name + "_fault_overview", "overview", null));
            String search = Map.of("E4_block", "shipping", "E3_delay", "catalogue", "E2b_hang", "payment",
                    "E2a_stop", "payment").getOrDefault(name, "");
            shots.put("map_fault", shooter.shot(name + "_fault_map", "map", search));
        }
        sleep(Math.max(0, ex.hold - (now() + off - tInject)));
        double tRecover = now() + off;
        ex.recover.run();
        System.out.println("  fault removed");
        JsonNode resolved = null;
        double tEnd = now() + ex.resolveTimeout;
        while (matched != null && now() < tEnd) {
            for (JsonNode r : api("/api/v1/incidents?limit=80").path("incidents"))
                if (r.path("id").asText().equals(matched.path("id").asText()) && r.path("status").asText().equals("resolved")
                        && r.path("resolved_ts").asDouble() >= tRecover) { resolved = r; break; }
            if (resolved != null) break;
            sleep(0.5);
        }
        if (resolved != null) System.out.printf("  recovery detected %.2fs after fault removal%n", resolved.path("resolved_ts").asDouble() - tRecover);
        // let the symptoms settle; if the application does not heal itself, act like an operator and record it
        ArrayNode remediation = arr();
        if (!waitSteady(150, 5)) {
            List<String> restart = new ArrayList<>();
            for (JsonNode i : api("/api/v1/incidents?active=1").path("incidents"))
                if (i.path("entity_type").asText().equals("svc") && i.path("caused_by").asText("").isEmpty()
                        && !restart.contains(i.path("entity").asText())) restart.add(i.path("entity").asText());
            System.out.println("  ! not self-healed after 150 s; operator restart of " + restart);
            for (String s : restart) { remediation.add(s); try { sh("docker", "restart", "-t", "2", Chaos.cid(s)); } catch (Exception ignored) {} }
            waitSteady(300, 5);
        }
        double tDone = now() + off;
        if (takeShots && shooter != null) shots.put("overview_recovered", shooter.shot(name + "_recovered_overview", "overview", null));

        ObjectNode res = obj();
        res.put("experiment", name);
        res.put("rep", rep);
        res.put("title", ex.title);
        res.put("clock_offset_s", off);
        res.put("t_inject", tInject);
        res.put("t_recover", tRecover);
        res.put("t_done", tDone);
        res.put("detected", matched != null);
        res.set("t_onset", matched != null ? matched.get("first_seen") : null);
        if (matched != null) res.put("t_detect", eff(matched)); else res.putNull("t_detect");
        res.set("t_resolved", resolved != null ? resolved.get("resolved_ts") : null);
        if (matched != null) {
            res.put("detect_delay_s", r3(eff(matched) - tInject));
            res.put("onset_delay_s", r3(matched.path("first_seen").asDouble() - tInject));
        } else { res.putNull("detect_delay_s"); res.putNull("onset_delay_s"); }
        if (resolved != null) res.put("recovery_delay_s", r3(resolved.path("resolved_ts").asDouble() - tRecover));
        else res.putNull("recovery_delay_s");
        res.set("matched", matched);
        res.set("resolved", resolved);
        classify(res, tInject, tRecover, tDone, i -> matches(i, ex.expect));
        res.set("remediation", remediation);
        res.set("screenshots", shots);
        res.set("series", collectSeries(name, tInject - 60, tDone + 5));
        Path fn = OUT.resolve(name + "_" + rep + ".json");
        save(fn, res);
        summaryLine(OUT, res);
        System.out.printf("  symptoms=%d unexpected=%d aftershock=%d -> %s%n", res.path("symptoms").size(),
                res.path("unexpected").size(), res.path("aftershock").size(), fn);
        return res;
    }

    public static ObjectNode collectSeries(String name, double lo, double hi) {
        ObjectNode s = obj();
        if (name.equals("E1_cpu")) {
            s.set("cpu_pct", hist("metric", "svc:catalogue", lo, hi, "cpu_pct"));
            s.set("throttled", hist("metric", "svc:catalogue", lo, hi, "cpu_throttled_pct"));
            s.set("p95", hist("metric", "svc:catalogue", lo, hi, "p95_ms"));
        } else if (name.startsWith("E2")) {
            s.set("probe", hist("probe", "payment", lo, hi, null));
            s.set("err_rate", hist("metric", "svc:payment", lo, hi, "err_rate"));
        } else if (name.equals("E3_delay")) {
            s.set("p95", hist("metric", "svc:catalogue", lo, hi, "p95_ms"));
            s.set("probe_l7", hist("metric", "svc:catalogue", lo, hi, "probe_l7_ms"));
            s.set("fe_p95", hist("metric", "svc:front-end", lo, hi, "p95_ms"));
        } else if (name.equals("E4_block")) {
            ArrayNode hw = arr();
            for (JsonNode r : hist("http_win", "shipping", lo, hi, null)) if (r.path("src").asText().equals("orders")) hw.add(r);
            s.set("http_win", hw);
            // blocked connections never reach HTTP: keep the raw TCP handshake outcomes (hot tier)
            s.set("tcp", api("/api/v1/raw?kind=tcp&src=orders&dst=shipping&since=" + lo).path("rows"));
            s.set("http_raw", api("/api/v1/raw?kind=http&src=orders&dst=shipping&since=" + lo).path("rows"));
            s.set("orders_err", hist("metric", "svc:orders", lo, hi, "err_rate"));
            s.set("probe", hist("probe", "shipping", lo, hi, null));
        } else if (name.startsWith("E5")) {
            s.set("heartbeat", hist("heartbeat", "agent-3", lo, hi, null));
            s.set("probe_payment", hist("probe", "payment", lo, hi, null));
            s.set("probe_shipping", hist("probe", "shipping", lo, hi, null));
        }
        s.set("events", hist("state_event", null, lo, hi, null));
        return s;
    }

    /** experiments E1_cpu:5 E2a_stop:4 ... (REP_START offsets the repetition numbers) */
    public static void main(String[] args) {
        List<String> plan = args.length > 0 ? List.of(args) : EX.keySet().stream().map(k -> k + ":1").toList();
        int start = Integer.parseInt(env("REP_START", "1"));
        boolean shots = !env("SHOTS", "1").equals("0");
        try (Shooter shooter = shots ? new Shooter(API) : null) {
            for (String item : plan) {
                String[] p = item.split(":");
                int n = p.length > 1 ? Integer.parseInt(p[1]) : 1;
                for (int rep = start; rep < start + n; rep++) {
                    try {
                        run(p[0], String.valueOf(rep), shooter, shots && rep == 1);
                    } catch (Exception e) {
                        e.printStackTrace(System.out);
                        System.out.println("  ! run failed: " + e);
                    }
                }
            }
        }
    }
}
