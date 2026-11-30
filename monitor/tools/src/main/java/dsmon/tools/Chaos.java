package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static dsmon.tools.Util.*;

/**
 * Fault injector for the experiments (E1-E5). Every fault is injected from OUTSIDE the target containers with a
 * privileged helper container (dsmon/chaos: alpine + iproute2/iptables/nsenter) that enters the target's cgroup or
 * network namespace. The target images are never modified.
 *
 * <pre>
 *   cpu      svc sec [workers]   CPU burner placed inside the target's cgroup          (E1)
 *   stop svc / start svc          graceful stop of the container                         (E2a)
 *   hang svc / resume svc         SIGSTOP the service process: port stays open, no reply (E2b)
 *   delay svc ms [jitter]         tc netem delay on the service's egress                 (E3)
 *   block src dst / unblock       iptables DROP of src->dst inside the dst netns         (E4)
 *   node-kill node / node-start   kill every container of a logical node incl. its agent
 *   node-partition / node-heal    disconnect a logical node's containers from the network
 *   agent-stop node / agent-start only the monitoring agent dies                         (E5c)
 * </pre>
 */
public final class Chaos {
    private Chaos() {}

    static final String IMAGE = env("CHAOS_IMAGE", "dsmon/chaos:latest");
    static final String NET = "sockshop";
    static final String AGENT_FMT = env("AGENT_CONTAINER", "dsmon-agent-%s-1");

    static String cid(String svc) {
        String out = sh("docker", "ps", "-aq", "--filter", "label=com.docker.compose.service=" + svc,
                "--filter", "label=sim.app=sockshop");
        if (out.isEmpty()) throw new IllegalStateException("no container for service " + svc);
        return out.lines().findFirst().orElseThrow();
    }

    static String fullId(String svc) { return sh("docker", "inspect", "-f", "{{.Id}}", cid(svc)); }

    static String pid(String svc) { return sh("docker", "inspect", "-f", "{{.State.Pid}}", cid(svc)); }

    static String ip(String svc) {
        return sh("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", cid(svc));
    }

    static String helper(String script, boolean detach) {
        List<String> a = new ArrayList<>(List.of("docker", "run", "--rm", "--privileged", "--pid", "host", "--cgroupns", "host",
                "--network", "none", "-v", "/sys/fs/cgroup:/sys/fs/cgroup", "--label", "sim.role=chaos"));
        if (detach) a.add("-d");
        a.addAll(List.of(IMAGE, "sh", "-c", script));
        Util.Result r = Util.run(a);
        if (r.code() != 0) throw new IllegalStateException("helper failed: " + r.err());
        return r.out();
    }

    static List<String> nodeContainers(String node) {
        String out = sh("docker", "ps", "-aq", "--filter", "label=sim.node=" + node);
        return out.isEmpty() ? List.of() : out.lines().toList();
    }

    static String cgroupProcs(String svc) { return "/sys/fs/cgroup/docker/" + fullId(svc) + "/cgroup.procs"; }

    // ------------------------------------------------------------------ faults
    public static String cpu(String svc, String seconds, String workers) {
        String cg = cgroupProcs(svc);
        return helper("for i in $(seq " + workers + "); do sh -c 'echo $$ > " + cg + "; exec timeout " + seconds
                + " sh -c \"while :; do :; done\"' & done; wait", true);
    }

    public static String cpuStop() {
        // the burners were moved into the target's cgroup, so killing the helper is not enough.
        // bracket trick: the pattern must not match the helper's own "sh -c <pattern>" command line
        helper("pkill -f '[w]hile :; do :; done'; pkill -f '[t]imeout [0-9]+ sh -c'; echo stopped", false);
        for (String c : shq("docker", "ps", "-q", "--filter", "label=sim.role=chaos").split("\\s+"))
            if (!c.isBlank()) shq("docker", "kill", c);
        return "stopped";
    }

    public static String stop(String svc) { return sh("docker", "stop", "-t", "2", cid(svc)); }

    public static String start(String svc) { return sh("docker", "start", cid(svc)); }

    /** SIGSTOP every process of the container (not cgroup.freeze, so the runtime still says "running") */
    public static String hang(String svc) {
        String cg = cgroupProcs(svc);
        return helper("for p in $(cat " + cg + "); do kill -STOP $p; done; echo stopped $(cat " + cg + " | wc -l) procs", false);
    }

    public static String resume(String svc) {
        String cg = cgroupProcs(svc);
        return helper("for p in $(cat " + cg + "); do kill -CONT $p; done; echo resumed", false);
    }

    public static String delay(String svc, String ms, String jitter) {
        String j = Integer.parseInt(jitter) != 0 ? " " + jitter + "ms distribution normal" : "";
        return helper("nsenter -t " + pid(svc) + " -n tc qdisc replace dev eth0 root netem delay " + ms + "ms" + j, false);
    }

    public static String undelay(String svc) {
        return helper("nsenter -t " + pid(svc) + " -n tc qdisc del dev eth0 root 2>/dev/null; echo ok", false);
    }

    public static String block(String src, String dst) {
        return helper("nsenter -t " + pid(dst) + " -n iptables -I INPUT -s " + ip(src) + " -j DROP && echo blocked", false);
    }

    public static String unblock(String src, String dst) {
        return helper("nsenter -t " + pid(dst) + " -n iptables -D INPUT -s " + ip(src) + " -j DROP; echo unblocked", false);
    }

    public static String nodeKill(String node) {
        List<String> ids = nodeContainers(node);
        List<String> a = new ArrayList<>(List.of("docker", "update", "--restart", "no"));
        a.addAll(ids);
        Util.run(a);   // do not let the restart policy hide the failure
        a = new ArrayList<>(List.of("docker", "kill"));
        a.addAll(ids);
        return Util.run(a).out();
    }

    public static String nodeStart(String node) {
        List<String> ids = nodeContainers(node);
        List<String> a = new ArrayList<>(List.of("docker", "start"));
        a.addAll(ids);
        String out = Util.run(a).out();
        a = new ArrayList<>(List.of("docker", "update", "--restart", "unless-stopped"));
        a.addAll(ids);
        Util.run(a);
        return out;
    }

    public static String nodePartition(String node) {
        var state = obj();
        for (String c : nodeContainers(node)) {
            JsonNode info;
            try {
                info = JSON.readTree(sh("docker", "inspect", "-f", "{{json (index .NetworkSettings.Networks \"" + NET + "\")}}", c));
            } catch (Exception e) { continue; }
            // keep IP *and* DNS aliases (compose registers the service name as an alias);
            // re-connecting without them silently breaks service-name resolution
            var st = state.putObject(c);
            st.put("ip", info.path("IPAddress").asText(""));
            var al = st.putArray("aliases");
            info.path("Aliases").forEach(al::add);
            st.put("service", sh("docker", "inspect", "-f", "{{index .Config.Labels \"com.docker.compose.service\"}}", c));
            shq("docker", "network", "disconnect", "-f", NET, c);
        }
        save(stateFile(node), state);
        return state.toString();
    }

    public static String nodeHeal(String node) {
        JsonNode state = load(stateFile(node));
        state.fields().forEachRemaining(e -> {
            TreeSet<String> aliases = new TreeSet<>();
            e.getValue().path("aliases").forEach(a -> aliases.add(a.asText()));
            aliases.add(e.getValue().path("service").asText());
            connect(e.getKey(), e.getValue().path("ip").asText(""), aliases);
        });
        return "healed";
    }

    static Path stateFile(String node) { return ROOT.resolve("results").resolve(".partition-" + node + ".json"); }

    static void connect(String c, String ipAddr, Iterable<String> aliases) {
        List<String> a = new ArrayList<>(List.of("docker", "network", "connect"));
        if (!ipAddr.isEmpty()) a.addAll(List.of("--ip", ipAddr));
        for (String al : aliases) if (!al.isEmpty() && !al.equals("<no value>")) a.addAll(List.of("--alias", al));
        a.addAll(List.of(NET, c));
        Util.run(a);
    }

    static String agentName(String node) { return String.format(AGENT_FMT, node.substring(node.lastIndexOf('-') + 1)); }

    public static String agentStop(String node) { return sh("docker", "stop", "-t", "1", agentName(node)); }

    public static String agentStart(String node) { return sh("docker", "start", agentName(node)); }

    // ------------------------------------------------------------------ CLI
    static String arg(String[] a, int i, String def) { return a.length > i ? a[i] : def; }

    public static void main(String[] a) {
        Map<String, java.util.function.Function<String[], String>> cmd = new LinkedHashMap<>();
        cmd.put("cpu", x -> cpu(x[1], arg(x, 2, "60"), arg(x, 3, "2")));
        cmd.put("cpu-stop", x -> cpuStop());
        cmd.put("stop", x -> stop(x[1]));
        cmd.put("start", x -> start(x[1]));
        cmd.put("hang", x -> hang(x[1]));
        cmd.put("resume", x -> resume(x[1]));
        cmd.put("delay", x -> delay(x[1], x[2], arg(x, 3, "0")));
        cmd.put("undelay", x -> undelay(x[1]));
        cmd.put("block", x -> block(x[1], x[2]));
        cmd.put("unblock", x -> unblock(x[1], x[2]));
        cmd.put("node-kill", x -> nodeKill(x[1]));
        cmd.put("node-start", x -> nodeStart(x[1]));
        cmd.put("node-partition", x -> nodePartition(x[1]));
        cmd.put("node-heal", x -> nodeHeal(x[1]));
        cmd.put("agent-stop", x -> agentStop(x[1]));
        cmd.put("agent-start", x -> agentStart(x[1]));
        if (a.length < 1 || !cmd.containsKey(a[0])) {
            System.out.println("usage: chaos " + String.join(" | ", cmd.keySet()));
            System.exit(1);
        }
        System.out.println(cmd.get(a[0]).apply(a));
    }
}
