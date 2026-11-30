package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

import java.util.List;
import java.util.regex.Pattern;

import static dsmon.tools.Util.*;

/**
 * Evidence screenshots that are not tied to a single fault experiment.
 * <pre>
 *   normal     overview + service map in steady state, map with a selected path, search, API JSON views
 *   discovery  a brand-new service ("recommender", in no config) starts calling catalogue
 *              -> it appears on the map and in the discovery log without any restart
 *   e4map      E4 again, map screenshot once the edge incident is confirmed
 *   now:NAME[:SEARCH]  overview + map of the current state (e.g. while a node fault is active)
 * </pre>
 */
public final class Screens {
    private Screens() {}

    static void normal(Shooter s) {
        Page page = s.page();
        page.navigate(API + "/");
        page.waitForTimeout(6000);
        s.shot("overview_normal");
        page.click("button[data-view=map]");
        page.waitForTimeout(4000);
        s.shot("map_normal");
        // click a node -> upstream / downstream path highlight + detail panel
        for (String name : List.of("orders", "orders-db")) {
            Locator node = page.locator("#topo g[transform]").filter(new Locator.FilterOptions()
                    .setHas(page.locator("text").filter(new Locator.FilterOptions().setHasText(Pattern.compile("^" + name.replace("-", "\\-") + "$")))));
            node.first().dispatchEvent("click");   // the map re-renders every 3 s; dispatch is not racy
            page.waitForTimeout(1500);
            s.shot("map_select_" + name);
            page.locator("#topo").dispatchEvent("click");
            page.waitForTimeout(800);
        }
        page.fill("#map-search", "user");
        page.waitForTimeout(3500);
        s.shot("map_search_user");
        page.fill("#map-search", "");
        for (String[] v : new String[][]{{"/api/v1/overview", "api_overview"}, {"/api/v1/topology?minutes=5", "api_topology"},
                {"/api/v1/stats", "api_stats"}}) {
            page.navigate(API + v[0]);
            page.waitForTimeout(800);
            s.shot(v[1]);
        }
    }

    static void discovery(Shooter s) {
        Page page = s.page();
        shq("docker", "rm", "-f", "recommender");
        page.navigate(API + "/");
        page.click("button[data-view=map]");
        page.waitForTimeout(3000);
        s.shot("discovery_before");
        double t0 = now();
        sh("docker", "run", "-d", "--name", "recommender", "--network", "sockshop", "--ip", "172.30.0.222",
                "--label", "sim.node=node-2", "--label", "com.docker.compose.service=recommender", "busybox:1.36", "sh", "-c",
                "while true; do wget -q -O /dev/null http://catalogue/catalogue?size=3; wget -q -O /dev/null http://catalogue/tags; sleep 0.5; done");
        Double seen = null;
        while (now() - t0 < 60) {
            for (JsonNode e : api("/api/v1/topology?minutes=1").path("edges"))
                if (e.path("src").asText().equals("recommender") && e.path("dst").asText().equals("catalogue")) { seen = now() - t0; break; }
            if (seen != null) break;
            sleep(0.5);
        }
        System.out.println("new edge recommender->catalogue visible after " + seen + " s");
        page.waitForTimeout(4000);
        page.fill("#map-search", "recommender");
        page.waitForTimeout(3500);
        s.shot("discovery_after");
        page.fill("#map-search", "");
        shq("docker", "rm", "-f", "recommender");
        try {
            java.nio.file.Files.writeString(ROOT.resolve("results").resolve("discovery_latency.txt"),
                    "recommender->catalogue edge visible in topology API after " + seen + " s\n");
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    static void e4map(Shooter s) {
        Page page = s.page();
        Experiments.waitSteady(300, 20);
        Chaos.block("orders", "shipping");
        try {
            double t0 = now();
            outer:
            while (now() - t0 < 90) {
                for (JsonNode i : api("/api/v1/incidents?active=1").path("incidents"))
                    if (i.path("entity").asText().equals("orders->shipping") && i.path("rule").asText().equals("edge_failure")) break outer;
                sleep(0.5);
            }
            System.out.printf("edge incident open after %.1fs%n", now() - t0);
            page.navigate(API + "/");
            page.click("button[data-view=map]");
            page.fill("#map-search", "shipping");
            page.waitForTimeout(4000);
            s.shot("E4_block_fault_map_confirmed");
            page.fill("#map-search", "");
            page.waitForTimeout(3500);
            s.shot("E4_block_fault_map_full");
        } finally {
            Chaos.unblock("orders", "shipping");
        }
    }

    public static void main(String[] args) {
        List<String> steps = args.length > 0 ? List.of(args) : List.of("normal", "discovery");
        try (Shooter s = new Shooter(API)) {
            if (s.page() == null) throw new IllegalStateException("browser not available");
            for (String st : steps) {
                switch (st) {
                    case "normal" -> normal(s);
                    case "discovery" -> discovery(s);
                    case "e4map" -> e4map(s);
                    default -> {
                        if (st.startsWith("now:")) {   // now:<name>[:<map search>] -> overview + map of the current state
                            String[] p = st.split(":", 3);
                            s.page().navigate(API + "/");
                            s.page().waitForTimeout(4000);
                            s.shot(p[1] + "_overview", "overview", null);
                            s.shot(p[1] + "_map", "map", p.length > 2 ? p[2] : "");
                        } else System.out.println("unknown step " + st);
                    }
                }
            }
        }
    }
}
