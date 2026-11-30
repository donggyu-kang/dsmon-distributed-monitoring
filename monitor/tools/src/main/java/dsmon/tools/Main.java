package dsmon.tools;

import java.util.Arrays;

/**
 * DSMon experiment tooling (one jar, several sub-commands):
 * <pre>
 *   chaos       &lt;fault&gt; ...         fault injector (E1-E5)
 *   experiments E1_cpu:5 ...         automated fault-injection experiments
 *   bench       accuracy|overhead|ingest|interval|soak
 *   screenshots normal|discovery|e4map
 *   multivm     E5a_node_crash:3 ... | status | summary   (real-VM node failures)
 *   figures                          report figures from results/
 *   report      [architecture]       REPORT.md -> HTML -> PDF (or the architecture figure)
 * </pre>
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); return; }
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        switch (args[0]) {
            case "chaos" -> Chaos.main(rest);
            case "experiments" -> Experiments.main(rest);
            case "bench" -> Bench.main(rest);
            case "screenshots" -> Screens.main(rest);
            case "multivm" -> MultiVm.main(rest);
            case "figures" -> Figures.main(rest);
            case "report" -> Report.main(rest);
            case "demo" -> Demo.main(rest);
            default -> usage();
        }
    }

    static void usage() {
        System.out.println("usage: dsmon-tools chaos|experiments|bench|screenshots|multivm|figures|report ...");
    }
}
