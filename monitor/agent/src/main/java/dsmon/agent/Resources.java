package dsmon.agent;

import java.io.File;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Resource metric readers: cgroup v2 + procfs. 
 * Value types: counters are integers (Long), rates / percentages are doubles, "no limit" is null.
 */
final class Resources {
    private Resources() {
    }

    static final String CGROUP_ROOT = Util.env("CGROUP_ROOT", "/host/cgroup");
    static final String PROC_ROOT = Util.env("PROC_ROOT", "/proc");

    static Map<String, Long> kv(String text) {
        Map<String, Long> out = new HashMap<>();
        if (text == null) return out;
        for (String line : text.split("\n")) {
            String[] p = line.trim().split("\\s+");
            if (p.length == 2) {
                try {
                    out.put(p[0], Long.parseLong(p[1]));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    static String findCgroupDir(String cid) {
        for (String cand : new String[] {CGROUP_ROOT + "/docker/" + cid, CGROUP_ROOT + "/system.slice/docker-" + cid + ".scope"}) {
            if (new File(cand).isDirectory()) return cand;
        }
        return null;
    }

    private static long toLong(String s, long d) {
        if (s == null || s.isBlank()) return d;
        return Long.parseLong(s.trim());
    }

    /** Keeps the previous counter values so that rates can be computed. */
    static final class ContainerSampler {
        private record Prev(double ts, long cpu, long rx, long tx, long rd, long wr, long throttled) {
        }

        private final Map<String, Prev> prev = new HashMap<>();

        /** @return metrics map, or null when the cgroup directory does not exist */
        Map<String, Object> sample(String cid, long pid) {
            String cg = findCgroupDir(cid);
            double now = Util.now();
            if (cg == null) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Long> cpu = kv(Util.read(cg + "/cpu.stat"));
            long usage = cpu.getOrDefault("usage_usec", 0L);
            long throttled = cpu.getOrDefault("throttled_usec", 0L);
            Double quotaCores = null; // cpu.max: "<quota> <period>" or "max <period>"
            String[] cpumax = Util.read(cg + "/cpu.max", "max 100000").trim().split("\\s+");
            if (cpumax.length > 1 && !cpumax[0].equals("max")) {
                quotaCores = Long.parseLong(cpumax[0]) / (double) Long.parseLong(cpumax[1]);
            }
            long memCur = toLong(Util.read(cg + "/memory.current"), 0);
            String memMaxRaw = Util.read(cg + "/memory.max", "max").trim();
            Long memMax = memMaxRaw.equals("max") || memMaxRaw.isEmpty() ? null : Long.parseLong(memMaxRaw);
            Map<String, Long> mstat = kv(Util.read(cg + "/memory.stat"));
            long memWs = Math.max(0, memCur - mstat.getOrDefault("inactive_file", 0L)); // working set (like kubelet)
            Map<String, Long> mev = kv(Util.read(cg + "/memory.events"));
            long frozen = kv(Util.read(cg + "/cgroup.events")).getOrDefault("frozen", 0L);
            long pids = toLong(Util.read(cg + "/pids.current"), 0);
            long rd = 0, wr = 0;
            String io = Util.read(cg + "/io.stat");
            if (io != null) {
                for (String line : io.split("\n")) {
                    String[] t = line.trim().split("\\s+");
                    for (int i = 1; i < t.length; i++) {
                        int eq = t[i].indexOf('=');
                        if (eq < 0) continue;
                        String k = t[i].substring(0, eq);
                        if (k.equals("rbytes")) rd += Long.parseLong(t[i].substring(eq + 1));
                        else if (k.equals("wbytes")) wr += Long.parseLong(t[i].substring(eq + 1));
                    }
                }
            }
            long rx = 0, tx = 0, rxDrop = 0, txDrop = 0;
            if (pid != 0) {
                String[] lines = Util.read(PROC_ROOT + "/" + pid + "/net/dev", "").split("\n");
                for (int i = 2; i < lines.length; i++) {
                    int c = lines[i].indexOf(':');
                    if (c < 0) continue;
                    if (lines[i].substring(0, c).trim().equals("lo")) continue;
                    String[] f = lines[i].substring(c + 1).trim().split("\\s+");
                    if (f.length >= 12) {
                        rx += Long.parseLong(f[0]);
                        rxDrop += Long.parseLong(f[3]);
                        tx += Long.parseLong(f[8]);
                        txDrop += Long.parseLong(f[11]);
                    }
                }
            }
            m.put("mem_bytes", memWs);
            m.put("mem_limit_bytes", memMax == null ? 0L : memMax);
            m.put("mem_pct", memMax != null && memMax != 0 ? Util.round(100.0 * memWs / memMax, 2) : null);
            m.put("oom_kills", mev.getOrDefault("oom_kill", 0L));
            m.put("pids", pids);
            m.put("frozen", frozen);
            m.put("cpu_limit_cores", quotaCores);
            Prev pv = prev.get(cid);
            prev.put(cid, new Prev(now, usage, rx, tx, rd, wr, throttled));
            if (pv != null) {
                double dt = now - pv.ts;
                if (dt > 0) {
                    double cores = (usage - pv.cpu) / 1e6 / dt;
                    m.put("cpu_cores", Util.round(cores, 4));
                    // % of the container's CPU limit (or of one core if unlimited)
                    m.put("cpu_pct", Util.round(100.0 * cores / (quotaCores != null ? quotaCores : 1.0), 2));
                    m.put("cpu_throttled_pct", Util.round(100.0 * (throttled - pv.throttled) / 1e6 / dt, 2));
                    m.put("net_rx_bps", Util.round((rx - pv.rx) / dt, 1));
                    m.put("net_tx_bps", Util.round((tx - pv.tx) / dt, 1));
                    m.put("disk_read_bps", Util.round((rd - pv.rd) / dt, 1));
                    m.put("disk_write_bps", Util.round((wr - pv.wr) / dt, 1));
                }
            }
            m.put("net_rx_drops", rxDrop);
            m.put("net_tx_drops", txDrop);
            return m;
        }

        void forget(Set<String> aliveIds) {
            prev.keySet().removeIf(k -> !aliveIds.contains(k));
        }
    }

    /** Physical host (Docker VM) CPU / memory / load from procfs. */
    static final class HostSampler {
        private long[] prev; // total, idle

        Map<String, Object> sample() {
            Map<String, Object> m = new LinkedHashMap<>();
            String[] line = Util.read(PROC_ROOT + "/stat", "cpu 0 0 0 0").split("\n")[0].trim().split("\\s+");
            long[] vals = new long[8];
            for (int i = 1; i < Math.min(line.length, 9); i++) vals[i - 1] = Long.parseLong(line[i]);
            long total = 0;
            for (long v : vals) total += v;
            long idle = vals[3] + vals[4];
            if (prev != null) {
                long dtTotal = total - prev[0], dtIdle = idle - prev[1];
                if (dtTotal > 0) m.put("host_cpu_pct", Util.round(100.0 * (dtTotal - dtIdle) / dtTotal, 2));
            }
            prev = new long[] {total, idle};
            Map<String, Long> mi = new HashMap<>();
            for (String l : Util.read(PROC_ROOT + "/meminfo", "").split("\n")) {
                int c = l.indexOf(':');
                if (c < 0) continue;
                String[] v = l.substring(c + 1).trim().split("\\s+");
                mi.put(l.substring(0, c), !v[0].isEmpty() ? Long.parseLong(v[0]) * 1024 : 0L);
            }
            long mt = mi.getOrDefault("MemTotal", 0L);
            if (mt != 0) {
                m.put("host_mem_total", mt);
                m.put("host_mem_pct", Util.round(100.0 * (mt - mi.getOrDefault("MemAvailable", 0L)) / mt, 2));
            }
            String[] la = Util.read(PROC_ROOT + "/loadavg", "0 0 0").trim().split("\\s+");
            m.put("host_load1", Double.parseDouble(la[0]));
            m.put("host_ncpu", Runtime.getRuntime().availableProcessors());
            return m;
        }
    }
}
