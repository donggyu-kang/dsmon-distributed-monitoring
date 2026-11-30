package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static dsmon.tools.Util.*;

/**
 * E5 node-failure experiments on REAL VMs (one VM per node). Same measurement and classification rules as
 * {@link Experiments}; only the injection differs: it runs on vm-3 over SSH (deploy/multi-vm/node-fault.sh).
 * <pre>
 *   E5a_node_crash  kernel reset of vm-3 (sysrq 'b'); t_recover = first moment vm-3 answers SSH again
 *   E5b_partition   vm-3 drops all traffic to/from vm-1 and vm-2 (SSH kept) for HOLD s, then heals itself;
 *                   t_recover = heal time written by vm-3 (converted to the collector clock)
 *   E5c_agent_stop  only the agent container of vm-3 stops; the workload keeps running
 * </pre>
 * env: NODE3_SSH (e.g. "ssh -i /ssh/id_ed25519 -o StrictHostKeyChecking=no user@10.0.0.13"), PEERS ("ip1 ip2"),
 * REP_START. Output: results/experiments_multivm/&lt;name&gt;_&lt;n&gt;.json (+ summary.jsonl)
 */
public final class MultiVm {
    private MultiVm() {}

    static final Path OUT = ROOT.resolve("results").resolve("experiments_multivm");
    static final List<String> SSH = List.of(env("NODE3_SSH", "ssh -o BatchMode=yes vm-3").split("\\s+"));
    static final String PEERS = env("PEERS", "");
    static final String FAULT = env("FAULT_SCRIPT", "/opt/dsmon/node-fault.sh");
    static final String NODE = "node-3";

    static String ssh(String cmd, boolean check) {
        List<String> a = new ArrayList<>(SSH);
        a.add(1, "-o");
        a.add(2, "ConnectTimeout=3");
        a.add(cmd);
        Util.Result r = Util.run(a);
        if (check && r.code() != 0) throw new IllegalStateException("ssh " + cmd + " -> " + r.code() + ": " + r.err());
        return r.out();
    }

    /** vm-3 wall clock minus local clock (best of 5 SSH round trips) */
    static double vm3Offset() {
        double best = Double.MAX_VALUE, off = 0;
        for (int i = 0; i < 5; i++) {
            double t0 = now();
            double v = Double.parseDouble(ssh("date +%s.%N", true).trim());
            double t1 = now();
            if (t1 - t0 < best) { best = t1 - t0; off = v - (t0 + t1) / 2; }
        }
        return off;
    }

    static Double lastEvent(String kind) {
        String log = ssh("sudo " + FAULT + " last 20", false);
        List<String> lines = new ArrayList<>(log.lines().toList());
        java.util.Collections.reverse(lines);
        for (String l : lines) {
            String[] p = l.trim().split(" ");
            if (p.length == 2 && p[0].equals(kind)) return Double.parseDouble(p[1]);
        }
        return null;
    }

    /** record node-3's state and the states of the services placed on node-3 (only changes) */
    static void snapshot(JsonNode o, double t, Map<String, ArrayNode> tl) {
        Map<String, String> states = new LinkedHashMap<>();
        for (JsonNode n : o.path("nodes")) if (n.path("node").asText().equals(NODE)) states.put("node:" + NODE, n.path("state").asText("?"));
        for (JsonNode s : o.path("services"))
            if (s.path("node").asText().equals(NODE)) states.put("svc:" + s.path("service").asText(), s.path("state").asText("?"));
        states.forEach((k, v) -> {
            ArrayNode a = tl.computeIfAbsent(k, x -> arr());
            if (a.isEmpty() || !a.get(a.size() - 1).get(1).asText().equals(v)) a.addArray().add(Math.round(t * 1000) / 1000.0).add(v);
        });
    }

    static String title(String name) {
        return switch (name) {
            case "E5a_node_crash" -> "vm-3 crash: kernel reset via sysrq 'b' (no shutdown, VM reboots by itself)";
            case "E5b_partition" -> "vm-3 network partition: iptables DROP to/from vm-1 and vm-2 (SSH kept)";
            case "E5c_agent_stop" -> "only the agent of vm-3 stops (workload healthy) - must NOT be reported as service outage";
            default -> throw new IllegalArgumentException("unknown experiment " + name);
        };
    }

    static ObjectNode run(String name, int rep) {
        int hold = name.equals("E5b_partition") ? 40 : 30;
        System.out.printf("%n=== %s #%d: %s%n", name, rep, title(name));
        if (!Experiments.waitSteady(600, 10)) System.out.println("  ! system not steady, running anyway");
        double off = Experiments.clockOffset();
        double v3off = vm3Offset();
        Map<String, ArrayNode> tl = new TreeMap<>();
        double tInject = now() + off;
        String out = switch (name) {
            case "E5a_node_crash" -> ssh("sudo " + FAULT + " crash", true);
            case "E5b_partition" -> ssh("sudo " + FAULT + " partition " + hold + " " + PEERS, true);
            default -> ssh("sudo " + FAULT + " agent-stop", true);
        };
        System.out.println("  injected (" + out + ")");
        JsonNode matched = null;
        while (now() + off - tInject < 60) {
            JsonNode o = api("/api/v1/overview");
            snapshot(o, now() + off - tInject, tl);
            for (JsonNode i : o.path("active_incidents"))
                if (Experiments.isNodeHb(i, NODE) && Experiments.eff(i) >= tInject - 1) matched = i;
            if (matched != null) break;
            sleep(0.25);
        }
        System.out.println(matched != null ? String.format("  detected after %.2fs: %s", Experiments.eff(matched) - tInject, matched.path("title").asText())
                : "  ! NOT detected within 60 s (miss)");
        Double tNodeBack = null;
        double tRecover;
        if (name.equals("E5a_node_crash")) {
            double end = now() + 900;
            while (now() < end) {
                snapshot(api("/api/v1/overview"), now() + off - tInject, tl);
                try { ssh("true", true); tNodeBack = now() + off; break; } catch (Exception ignored) {}
                sleep(1);
            }
            tRecover = tNodeBack != null ? tNodeBack : now() + off;
            System.out.printf("  vm-3 back (SSH) %.1fs after the crash%n", tRecover - tInject);
        } else if (name.equals("E5b_partition")) {
            while (now() + off - tInject < hold + 3) { snapshot(api("/api/v1/overview"), now() + off - tInject, tl); sleep(0.5); }
            Double heal = lastEvent("heal");
            tRecover = heal != null ? heal - v3off + off : tInject + hold;
            System.out.printf("  healed by vm-3 at +%.2fs%n", tRecover - tInject);
        } else {
            while (now() + off - tInject < hold) { snapshot(api("/api/v1/overview"), now() + off - tInject, tl); sleep(0.5); }
            tRecover = now() + off;
            ssh("sudo " + FAULT + " agent-start", true);
            System.out.println("  agent restarted");
        }
        JsonNode resolved = null;
        double end = now() + 300;
        while (matched != null && now() < end) {
            snapshot(api("/api/v1/overview"), now() + off - tInject, tl);
            for (JsonNode r : api("/api/v1/incidents?limit=120").path("incidents"))
                if (r.path("id").asText().equals(matched.path("id").asText()) && r.path("status").asText().equals("resolved")) resolved = r;
            if (resolved != null) break;
            sleep(0.5);
        }
        if (resolved != null) System.out.printf("  recovery detected %.2fs after the node/link came back%n", resolved.path("resolved_ts").asDouble() - tRecover);
        // wait until node-3's services are UP again (after a crash the JVM services need a while to boot)
        Double tSvcUp = null;
        end = now() + 600;
        while (now() < end) {
            JsonNode o = api("/api/v1/overview");
            snapshot(o, now() + off - tInject, tl);
            boolean any = false, all = true;
            for (JsonNode s : o.path("services"))
                if (s.path("node").asText().equals(NODE)) { any = true; all &= s.path("state").asText("").equals("UP"); }
            if (any && all) { tSvcUp = now() + off; break; }
            sleep(1);
        }
        Experiments.waitSteady(300, 5);
        double tDone = now() + off;

        ObjectNode res = obj();
        res.put("experiment", name).put("rep", String.valueOf(rep)).put("title", title(name)).put("environment", "multi-vm");
        res.put("clock_offset_s", off).put("vm3_clock_offset_s", v3off);
        res.put("t_inject", tInject).put("t_recover", tRecover).put("t_node_back", tNodeBack)
                .put("t_services_up", tSvcUp).put("t_done", tDone);
        res.put("detected", matched != null);
        res.set("t_onset", matched != null ? matched.get("first_seen") : null);
        if (matched != null) res.put("t_detect", Experiments.eff(matched)); else res.putNull("t_detect");
        res.set("t_resolved", resolved != null ? resolved.get("resolved_ts") : null);
        res.put("detect_delay_s", matched != null ? r3(Experiments.eff(matched) - tInject) : null);
        res.put("onset_delay_s", matched != null ? r3(matched.path("first_seen").asDouble() - tInject) : null);
        res.put("recovery_delay_s", resolved != null ? r3(resolved.path("resolved_ts").asDouble() - tRecover) : null);
        res.put("services_up_after_s", tSvcUp != null ? r3(tSvcUp - tRecover) : null);
        ObjectNode tlNode = res.putObject("state_timeline");
        tl.forEach(tlNode::set);
        res.set("matched", matched);
        res.set("resolved", resolved);
        Experiments.classify(res, tInject, tRecover, tDone, i -> Experiments.isNodeHb(i, NODE));
        res.set("series", Experiments.collectSeries("E5", tInject - 60, tDone + 5));
        Path fn = OUT.resolve(name + "_" + rep + ".json");
        save(fn, res);
        Experiments.summaryLine(OUT, res, "services_up_after_s");
        StringBuilder states = new StringBuilder();
        ArrayNode ns = tl.getOrDefault("node:" + NODE, arr());
        for (JsonNode x : ns) states.append(states.length() > 0 ? " -> " : "").append(x.get(1).asText());
        System.out.println("  node-3 states: " + states);
        System.out.printf("  symptoms=%d unexpected=%d aftershock=%d -> %s%n", res.path("symptoms").size(),
                res.path("unexpected").size(), res.path("aftershock").size(), fn);
        return res;
    }

    // ------------------------------------------------------------------ status / summary
    static void status() {
        JsonNode d = api("/api/v1/overview");
        System.out.println("counts: " + d.path("counts"));
        for (JsonNode n : d.path("nodes"))
            System.out.printf("  %-7s %-12s hb_age=%ss services=%s%n", n.path("node").asText(), n.path("state").asText(),
                    n.path("hb_age_s").asText(), n.path("services"));
        for (JsonNode s : d.path("services"))
            if (!s.path("state").asText().equals("UP"))
                System.out.printf("  ! %-13s %s %s %s%n", s.path("service").asText(), s.path("node").asText(), s.path("state").asText(), s.path("reasons"));
        for (JsonNode i : d.path("active_incidents"))
            System.out.println("  incident: " + i.path("title").asText() + " | caused_by: " + i.path("caused_by").asText(""));
    }

    static String rng(List<Double> xs) {
        if (xs.isEmpty()) return "–";
        return String.format("%.2f s (%.2f–%.2f)", mean(xs), xs.stream().min(Double::compare).get(), xs.stream().max(Double::compare).get());
    }

    static void summarize() throws Exception {
        Map<String, List<JsonNode>> runs = new TreeMap<>();
        try (var files = Files.list(OUT)) {
            for (Path p : files.filter(f -> f.getFileName().toString().matches("E5.*_\\d+\\.json")).sorted().toList()) {
                JsonNode r = load(p);
                runs.computeIfAbsent(r.path("experiment").asText(), k -> new ArrayList<>()).add(r);
            }
        }
        for (var e : runs.entrySet()) {
            List<JsonNode> rs = e.getValue();
            List<Double> det = new ArrayList<>(), rec = new ArrayList<>(), back = new ArrayList<>(), up = new ArrayList<>();
            int detected = 0, unexp = 0, sym = 0, aft = 0;
            TreeSet<String> svcStates = new TreeSet<>();
            for (JsonNode r : rs) {
                if (r.path("detected").asBoolean()) detected++;
                if (r.path("detect_delay_s").isNumber()) det.add(r.path("detect_delay_s").asDouble());
                if (r.path("recovery_delay_s").isNumber()) rec.add(r.path("recovery_delay_s").asDouble());
                if (r.path("services_up_after_s").isNumber()) up.add(r.path("services_up_after_s").asDouble());
                if (r.path("t_node_back").isNumber()) back.add(r.path("t_node_back").asDouble() - r.path("t_inject").asDouble());
                unexp += r.path("unexpected").size();
                sym += r.path("symptoms").size();
                aft += r.path("aftershock").size();
                r.path("state_timeline").fields().forEachRemaining(f -> {
                    if (f.getKey().startsWith("svc:")) f.getValue().forEach(x -> svcStates.add(x.get(1).asText()));
                });
            }
            System.out.printf("| %s | %d | %d/%d | %s | %s | %d | %d | %d |%n", e.getKey(), rs.size(), detected, rs.size(),
                    rng(det), rng(rec), unexp, sym, aft);
            System.out.println("    VM back " + rng(back) + ", services UP after recover " + rng(up) + ", service states " + svcStates);
            for (JsonNode r : rs) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode x : r.path("state_timeline").path("node:" + NODE))
                    sb.append(sb.length() > 0 ? " -> " : "").append(x.get(1).asText()).append(String.format("@%.1f", x.get(0).asDouble()));
                System.out.println("    #" + r.path("rep").asText() + ": node-3 " + sb);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("status")) { status(); return; }
        if (args.length > 0 && args[0].equals("summary")) { summarize(); return; }
        if (PEERS.isBlank()) throw new IllegalStateException("set PEERS='<vm-1 IP> <vm-2 IP>' (addresses vm-3 uses to reach them)");
        int start = Integer.parseInt(env("REP_START", "1"));
        for (String item : args.length > 0 ? List.of(args) : List.of("E5c_agent_stop:1")) {
            String[] p = item.split(":");
            int n = p.length > 1 ? Integer.parseInt(p[1]) : 1;
            for (int rep = start; rep < start + n; rep++) {
                try { run(p[0], rep); } catch (Exception e) { e.printStackTrace(System.out); System.out.println("  ! run failed: " + e); }
            }
        }
    }
}
