package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import org.knowm.xchart.BitmapEncoder;
import org.knowm.xchart.BoxChart;
import org.knowm.xchart.BoxChartBuilder;
import org.knowm.xchart.CategoryChart;
import org.knowm.xchart.CategoryChartBuilder;
import org.knowm.xchart.XYChart;
import org.knowm.xchart.XYChartBuilder;
import org.knowm.xchart.XYSeries;
import org.knowm.xchart.internal.chartpart.Chart;
import org.knowm.xchart.style.Styler;
import org.knowm.xchart.style.markers.SeriesMarkers;
import org.knowm.xchart.style.lines.SeriesLines;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dsmon.tools.Util.*;

/** Generates every report figure (PNG) from results/ (experiments, multi-VM experiments, benchmarks). */
public final class Figures {
    private Figures() {}

    static final Path RES = ROOT.resolve("results");
    static final Path FIG = ROOT.resolve("report").resolve("figures");
    // muted print palette
    static final Color INJECT = new Color(0xa83232), ONSET = new Color(0xb8862b), DETECT = new Color(0x4b4b4b),
            RECOVER = new Color(0x3d7a4f), RESOLVED = new Color(0x5b7fa6), BLUE = new Color(0x2f4f75),
            GREEN = new Color(0x3d7a4f), PURPLE = new Color(0x6d5a8a), GREY = new Color(0x9a9a9a), RED = new Color(0xa83232),
            ORANGE = new Color(0xb8862b), SKY = new Color(0x9db4cc);
    static final List<String> ORDER = List.of("E1_cpu", "E2a_stop", "E2b_hang", "E3_delay", "E4_block", "E5c_agent_stop");

    // ------------------------------------------------------------------ helpers
    static XYChart xy(int w, int h, String title, String x, String y) {
        XYChart c = new XYChartBuilder().width(w).height(h).title(title).xAxisTitle(x).yAxisTitle(y).build();
        style(c);
        c.getStyler().setLegendPosition(Styler.LegendPosition.InsideNW);
        return c;
    }

    static void style(Chart<?, ?> c) {
        var s = c.getStyler();
        s.setChartBackgroundColor(Color.WHITE);
        s.setPlotBackgroundColor(Color.WHITE);
        s.setPlotBorderColor(new Color(0x999999));
        if (s instanceof org.knowm.xchart.style.AxesChartStyler a) a.setPlotGridLinesColor(new Color(0xe5e5e5));
        s.setChartFontColor(new Color(0x1a1a1a));
        s.setChartTitleFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        s.setLegendFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
        s.setLegendBackgroundColor(new Color(255, 255, 255, 220));
        s.setLegendBorderColor(new Color(0xcccccc));
        s.setChartTitleBoxVisible(false);
    }

    static XYSeries line(XYChart c, String name, List<Double> x, List<Double> y, Color col) {
        if (x.isEmpty()) { x = List.of(0.0); y = List.of(0.0); }
        XYSeries s = c.addSeries(name, x, y);
        s.setMarker(SeriesMarkers.NONE);
        s.setLineColor(col);
        s.setLineWidth(1.6f);
        return s;
    }

    static XYSeries dots(XYChart c, String name, List<Double> x, List<Double> y, Color col) {
        if (x.isEmpty()) { x = List.of(-1e9); y = List.of(0.0); }
        XYSeries s = c.addSeries(name, x, y);
        s.setXYSeriesRenderStyle(XYSeries.XYSeriesRenderStyle.Scatter);
        s.setMarker(SeriesMarkers.CIRCLE);
        s.setMarkerColor(col);
        return s;
    }

    static void hline(XYChart c, String name, double y, double x0, double x1, Color col) {
        XYSeries s = c.addSeries(name, List.of(x0, x1), List.of(y, y));
        s.setMarker(SeriesMarkers.NONE);
        s.setLineColor(col);
        s.setLineStyle(SeriesLines.DOT_DOT);
    }

    static void vline(XYChart c, String name, double x, double y0, double y1, Color col, boolean dashed) {
        XYSeries s = c.addSeries(name, List.of(x, x), List.of(y0, y1));
        s.setMarker(SeriesMarkers.NONE);
        s.setLineColor(col);
        s.setLineWidth(1.4f);
        if (dashed) s.setLineStyle(SeriesLines.DASH_DASH);
    }

    static Double num(JsonNode n) { return n == null || n.isNull() || !n.isNumber() ? null : n.asDouble(); }

    /** vertical marks: injected / rule first true / incident opened / fault removed / incident resolved */
    static void marks(XYChart c, JsonNode r, double y0, double y1) {
        double t0 = r.path("t_inject").asDouble();
        vline(c, "fault injected (0s)", 0, y0, y1, INJECT, false);
        Double on = num(r.get("t_onset")), det = num(r.get("t_detect")), res = num(r.get("t_resolved"));
        if (on != null) vline(c, String.format("rule first true (%+.1fs)", on - t0), on - t0, y0, y1, ONSET, true);
        if (det != null) vline(c, String.format("incident opened (%+.1fs)", det - t0), det - t0, y0, y1, DETECT, false);
        double rec = r.path("t_recover").asDouble() - t0;
        vline(c, String.format("fault removed (%+.1fs)", rec), rec, y0, y1, RECOVER, false);
        if (res != null) vline(c, String.format("incident resolved (%+.1fs)", res - t0), res - t0, y0, y1, RESOLVED, true);
    }

    static void save(Chart<?, ?> c, String name) throws Exception {
        Files.createDirectories(FIG);
        BitmapEncoder.saveBitmapWithDPI(c, FIG.resolve(name).toString(), BitmapEncoder.BitmapFormat.PNG, 130);
        System.out.println("  figure " + name + ".png");
    }

    /** several charts side by side in one PNG */
    static void savePanels(String name, String title, Chart<?, ?>... charts) throws Exception {
        List<BufferedImage> imgs = new ArrayList<>();
        for (Chart<?, ?> c : charts) imgs.add(BitmapEncoder.getBufferedImage(c));
        int w = imgs.stream().mapToInt(BufferedImage::getWidth).sum(), top = title == null ? 0 : 34;
        int h = imgs.stream().mapToInt(BufferedImage::getHeight).max().orElse(0) + top;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        if (title != null) {
            g.setColor(new Color(0x111827));
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
            g.drawString(title, 12, 23);
        }
        int x = 0;
        for (BufferedImage i : imgs) { g.drawImage(i, x, top, null); x += i.getWidth(); }
        g.dispose();
        Files.createDirectories(FIG);
        ImageIO.write(out, "png", FIG.resolve(name + ".png").toFile());
        System.out.println("  figure " + name + ".png");
    }

    static List<Double> xs(JsonNode rows, double t0, String tkey) {
        List<Double> l = new ArrayList<>();
        rows.forEach(r -> l.add(r.path(tkey).asDouble() - t0));
        return l;
    }

    static List<Double> ys(JsonNode rows, String key) {
        List<Double> l = new ArrayList<>();
        rows.forEach(r -> l.add(r.path(key).isNumber() ? r.path(key).asDouble() : Double.NaN));
        return l;
    }

    // ------------------------------------------------------------------ data
    static Map<String, List<JsonNode>> loadRuns(Path dir) throws Exception {
        Map<String, List<JsonNode>> runs = new TreeMap<>();
        if (!Files.isDirectory(dir)) return runs;
        try (var files = Files.list(dir)) {
            for (Path p : files.filter(f -> f.getFileName().toString().matches("E\\d.*_\\d+\\.json")).sorted().toList()) {
                JsonNode r = load(p);
                runs.computeIfAbsent(r.path("experiment").asText(), k -> new ArrayList<>()).add(r);
            }
        }
        runs.values().forEach(l -> l.sort((a, b) -> Integer.compare(a.path("rep").asInt(), b.path("rep").asInt())));
        return runs;
    }

    // ------------------------------------------------------------------ per-experiment timelines
    static void timeline(String name, JsonNode r) throws Exception { timeline(name, r, ""); }

    static void timeline(String name, JsonNode r, String prefix) throws Exception {
        JsonNode s = r.path("series");
        double t0 = r.path("t_inject").asDouble();
        double xmax = Math.max(60, r.path("t_done").asDouble() - t0 + 3);
        XYChart c = xy(1120, 440, name + ": " + r.path("title").asText(), "time relative to fault injection (s)", "");
        double y0 = 0, y1;
        switch (name) {
            case "E1_cpu" -> {
                line(c, "catalogue CPU % of limit (cgroup)", xs(s.path("cpu_pct"), t0, "ts"), ys(s.path("cpu_pct"), "value"), BLUE);
                line(c, "CPU throttled % (cpu.stat)", xs(s.path("throttled"), t0, "ts"), ys(s.path("throttled"), "value"), GREY);
                hline(c, "threshold 85%", 85, -30, xmax, RED);
                c.setYAxisTitle("%");
                y1 = 110;
            }
            case "E2a_stop", "E2b_hang" -> {
                Map<String, List<double[]>> by = new TreeMap<>();
                for (JsonNode p : s.path("probe"))
                    by.computeIfAbsent(p.path("src_node").asText(), k -> new ArrayList<>())
                            .add(new double[]{p.path("ts").asDouble() - t0, p.path("ok").asBoolean() ? p.path("l7_ms").asDouble() : -1});
                Color[] cols = {GREEN, BLUE, PURPLE};
                int i = 0;
                for (var e : by.entrySet()) {
                    List<Double> ox = new ArrayList<>(), oy = new ArrayList<>(), fx = new ArrayList<>(), fy = new ArrayList<>();
                    for (double[] v : e.getValue()) {
                        if (v[1] >= 0) { ox.add(v[0]); oy.add(Math.max(0.1, v[1])); } else { fx.add(v[0]); fy.add(2100.0 + 150 * i); }
                    }
                    dots(c, "probe ok from " + e.getKey(), ox, oy, cols[i % 3]);
                    dots(c, "probe FAIL from " + e.getKey() + " (drawn at top)", fx, fy, INJECT);
                    i++;
                }
                c.getStyler().setYAxisLogarithmic(true);
                c.setYAxisTitle("payment probe L7 latency (ms, log)");
                y0 = 0.1;
                y1 = 3000;
            }
            case "E3_delay" -> {
                line(c, "catalogue passive p95 (inbound)", xs(s.path("p95"), t0, "ts"), ys(s.path("p95"), "value"), BLUE);
                line(c, "catalogue probe L7 (median)", xs(s.path("probe_l7"), t0, "ts"), ys(s.path("probe_l7"), "value"), GREEN);
                line(c, "front-end passive p95 (caller)", xs(s.path("fe_p95"), t0, "ts"), ys(s.path("fe_p95"), "value"), PURPLE);
                hline(c, "SLO threshold 250 ms", 250, -30, xmax, RED);
                c.setYAxisTitle("ms");
                double mx = 300;
                for (String k : List.of("p95", "probe_l7", "fe_p95")) for (JsonNode v : s.path(k)) mx = Math.max(mx, v.path("value").asDouble());
                y1 = mx * 1.1;
            }
            case "E4_block" -> {
                String[] lanes = {"HTTP ok", "HTTP timeout/reset", "TCP SYN->SYN/ACK ok", "TCP SYN timeout", "shipping probe ok", "shipping probe fail"};
                List<List<Double>> lx = new ArrayList<>();
                for (int k = 0; k < lanes.length; k++) lx.add(new ArrayList<>());
                for (JsonNode h : s.path("http_raw")) lx.get(h.path(6).isNull() ? 0 : 1).add(h.path(0).asDouble() - t0);
                for (JsonNode t : s.path("tcp")) lx.get(t.path(4).asText().equals("ok") ? 2 : 3).add(t.path(0).asDouble() - t0);
                for (JsonNode p : s.path("probe")) lx.get(p.path("ok").asBoolean() ? 4 : 5).add(p.path("ts").asDouble() - t0);
                Color[] cols = {GREEN, INJECT, BLUE, INJECT, RESOLVED, INJECT};
                for (int k = 0; k < lanes.length; k++) {
                    final double lo = -30, hi = xmax;
                    List<Double> px = lx.get(k).stream().filter(v -> v >= lo && v <= hi).toList();
                    List<Double> py = new ArrayList<>();
                    for (int j = 0; j < px.size(); j++) py.add((double) k);
                    dots(c, lanes[k] + " (" + px.size() + ")", px, py, cols[k]);
                }
                c.setYAxisTitle("lane (0 = HTTP ok ... 5 = probe fail)");
                y0 = -0.5;
                y1 = lanes.length + 1.5;
            }
            default -> {   // E5: heartbeat age as the collector sees it
                List<Double> recv = new ArrayList<>();
                for (JsonNode h : s.path("heartbeat")) recv.add(h.path("recv_ts").asDouble() - t0);
                recv.sort(Double::compare);
                List<Double> gx = new ArrayList<>(), gy = new ArrayList<>();
                int j = 0;
                Double last = null;
                for (double x = -30; x <= xmax; x += 0.25) {
                    while (j < recv.size() && recv.get(j) <= x) last = recv.get(j++);
                    if (last != null) { gx.add(x); gy.add(x - last); }
                }
                line(c, "node-3 heartbeat age (s since last heartbeat)", gx, gy, BLUE);
                hline(c, "SUSPECTED after 3.5 s", 3.5, -30, xmax, ORANGE);
                hline(c, "UNREACHABLE after 8 s", 8, -30, xmax, RED);
                double top = Math.max(12, gy.stream().mapToDouble(Double::doubleValue).max().orElse(10) + 2);
                for (String[] k : new String[][]{{"probe_payment", "payment"}, {"probe_shipping", "shipping"}}) {
                    List<Double> ox = new ArrayList<>(), oy = new ArrayList<>(), fx = new ArrayList<>(), fy = new ArrayList<>();
                    double base = k[1].equals("payment") ? top - 1 : top - 2;
                    for (JsonNode p : s.path(k[0])) {
                        if (p.path("ok").asBoolean()) { ox.add(p.path("ts").asDouble() - t0); oy.add(base); }
                        else { fx.add(p.path("ts").asDouble() - t0); fy.add(base - 0.4); }
                    }
                    dots(c, k[1] + " probe ok (other nodes)", ox, oy, k[1].equals("payment") ? GREEN : PURPLE);
                    dots(c, k[1] + " probe fail", fx, fy, INJECT);
                }
                c.setYAxisTitle("heartbeat age (s)");
                y1 = top;
            }
        }
        marks(c, r, y0, y1);
        c.getStyler().setXAxisMin(-30.0).setXAxisMax(xmax).setYAxisMin(y0).setYAxisMax(y1);
        save(c, "timeline_" + prefix + name);
    }

    // ------------------------------------------------------------------ summary charts
    static List<Double> field(List<JsonNode> rs, String k) {
        List<Double> l = new ArrayList<>();
        for (JsonNode r : rs) if (r.path(k).isNumber()) l.add(r.path(k).asDouble());
        return l;
    }

    static BoxChart box(String title, String y, Map<String, List<Double>> data, int w) {
        BoxChart c = new BoxChartBuilder().width(w).height(420).title(title).yAxisTitle(y).build();
        style(c);
        c.getStyler().setLegendVisible(false);
        data.forEach((k, v) -> { if (!v.isEmpty()) c.addSeries(k, v.size() == 1 ? List.of(v.get(0), v.get(0)) : v); });
        return c;
    }

    static void delays(Map<String, List<JsonNode>> runs, Map<String, List<JsonNode>> mvm) throws Exception {
        Map<String, List<JsonNode>> all = new LinkedHashMap<>();
        for (String n : ORDER) if (runs.containsKey(n) && !n.equals("E5c_agent_stop")) all.put(n, runs.get(n));
        for (String n : List.of("E5a_node_crash", "E5b_partition", "E5c_agent_stop")) if (mvm.containsKey(n)) all.put(n + " (VM)", mvm.get(n));
        Map<String, List<Double>> det = new LinkedHashMap<>(), rec = new LinkedHashMap<>();
        all.forEach((k, v) -> { det.put(k.replace("_", " "), field(v, "detect_delay_s")); rec.put(k.replace("_", " "), field(v, "recovery_delay_s")); });
        savePanels("detection_delays", null,
                box("Detection delay (injection -> incident opened)", "seconds", det, 760),
                box("Recovery detection (fault removed -> resolved)", "seconds", rec, 760));
        // decomposition: observation (inject -> onset) + confirmation (onset -> open)
        CategoryChart c = new CategoryChartBuilder().width(1120).height(420).title("Where the detection time goes")
                .yAxisTitle("mean seconds").build();
        style(c);
        c.getStyler().setStacked(true);
        c.getStyler().setLegendPosition(Styler.LegendPosition.InsideNW);
        c.getStyler().setLabelsVisible(false);
        List<String> names = new ArrayList<>();
        List<Double> a = new ArrayList<>(), b = new ArrayList<>();
        all.forEach((k, v) -> {
            List<Double> on = field(v, "onset_delay_s"), d = field(v, "detect_delay_s");
            if (on.isEmpty()) return;
            names.add(k.replace("_", " "));
            double ma = mean(on), md = mean(d);
            a.add(ma);
            b.add(Math.max(0, md - ma));
        });
        c.addSeries("observation delay (inject -> rule first true)", names, a).setFillColor(SKY);
        c.addSeries("confirmation delay (hysteresis / quorum)", names, b).setFillColor(DETECT);
        save(c, "detection_breakdown");
    }

    static void accuracy() throws Exception {
        Path f = RES.resolve("bench").resolve("B1_accuracy.json");
        if (!Files.exists(f)) return;
        JsonNode rows = load(f);
        List<Double> x = new ArrayList<>();
        rows.forEach(r -> x.add(r.path("injected_ms").asDouble()));
        XYChart a = xy(760, 420, "Measured vs injected delay", "injected netem delay (ms)", "measured (ms)");
        XYChart b = xy(760, 420, "Measured - injected", "injected netem delay (ms)", "measured - injected (ms)");
        String[][] keys = {{"probe_l7_med", "active probe L7 (median)"}, {"passive_p50", "passive HTTP front-end->catalogue (p50)"},
                {"syn_rtt_med", "passive TCP SYN->SYN/ACK RTT (median)"}};
        Color[] cols = {GREEN, BLUE, ORANGE};
        for (int i = 0; i < keys.length; i++) {
            List<Double> y = ys(rows, keys[i][0]), d = new ArrayList<>();
            for (int k = 0; k < y.size(); k++) d.add(y.get(k) - x.get(k));
            line(a, keys[i][1], x, y, cols[i]).setMarker(SeriesMarkers.CIRCLE);
            line(b, keys[i][1], x, d, cols[i]).setMarker(SeriesMarkers.CIRCLE);
        }
        double mx = x.stream().mapToDouble(Double::doubleValue).max().orElse(800);
        XYSeries ideal = line(a, "ideal y = x", List.of(0.0, mx), List.of(0.0, mx), Color.BLACK);
        ideal.setLineStyle(SeriesLines.DOT_DOT);
        savePanels("bench_accuracy", null, a, b);
    }

    static void overhead() throws Exception {
        Path f = RES.resolve("bench").resolve("B2_overhead.json");
        if (!Files.exists(f)) return;
        JsonNode rows = load(f);
        List<Double> x = ys(rows, "containers_on_node");
        XYChart a = xy(520, 400, "Agent CPU", "containers on node-1", "% of one core");
        List<Double> m = new ArrayList<>(), p = new ArrayList<>();
        rows.forEach(r -> { m.add(r.path("agent_cpu_cores_mean").asDouble() * 100); p.add(r.path("agent_cpu_p95").asDouble() * 100); });
        line(a, "mean", x, m, BLUE).setMarker(SeriesMarkers.CIRCLE);
        line(a, "p95", x, p, ORANGE).setMarker(SeriesMarkers.SQUARE);
        XYChart b = xy(520, 400, "Agent memory", "containers on node-1", "MiB");
        line(b, "working set", x, ys(rows, "agent_mem_mb"), GREEN).setMarker(SeriesMarkers.CIRCLE);
        XYChart c = xy(520, 400, "Agent timing", "containers on node-1", "ms (median)");
        line(c, "collection cycle", x, ys(rows, "cycle_ms_med"), DETECT).setMarker(SeriesMarkers.CIRCLE);
        line(c, "report POST", x, ys(rows, "report_ms_med"), ORANGE).setMarker(SeriesMarkers.SQUARE);
        savePanels("bench_overhead", "Agent overhead vs number of monitored containers (2 s cycle)", a, b, c);
    }

    static void ingest() throws Exception {
        Path f = RES.resolve("bench").resolve("B3_ingest.json");
        if (!Files.exists(f)) return;
        JsonNode rows = load(f);
        Map<Integer, List<JsonNode>> by = new TreeMap<>();
        rows.forEach(r -> by.computeIfAbsent(r.path("events_per_report").asInt(), k -> new ArrayList<>()).add(r));
        XYChart a = xy(760, 420, "Throughput", "concurrent senders (simulated agents)", "reports / s");
        XYChart b = xy(760, 420, "Client latency p99", "concurrent senders (simulated agents)", "ms (log)");
        b.getStyler().setYAxisLogarithmic(true);
        Color[] cols = {BLUE, GREEN, ORANGE, INJECT};
        int i = 0;
        for (var e : by.entrySet()) {
            List<Double> x = new ArrayList<>(), r1 = new ArrayList<>(), r2 = new ArrayList<>();
            e.getValue().stream().sorted((p, q) -> Integer.compare(p.path("threads").asInt(), q.path("threads").asInt())).forEach(r -> {
                x.add(r.path("threads").asDouble());
                r1.add(r.path("reports_per_s").asDouble());
                r2.add(Math.max(0.1, r.path("lat_p99_ms").asDouble()));
            });
            line(a, e.getKey() + " events/report", x, r1, cols[i % 4]).setMarker(SeriesMarkers.CIRCLE);
            line(b, e.getKey() + " events/report", x, r2, cols[i % 4]).setMarker(SeriesMarkers.CIRCLE);
            i++;
        }
        savePanels("bench_ingest", "Collector ingest capacity (1 CPU core, 15 containers per report)", a, b);
    }

    static void interval() throws Exception {
        Path f = RES.resolve("bench").resolve("B4_interval.json");
        if (!Files.exists(f)) return;
        Map<String, List<Double>> by = new TreeMap<>();
        for (JsonNode r : load(f))
            if (r.path("detect_delay_s").isNumber())
                by.computeIfAbsent(r.path("probe_interval_s").asInt() + " s", k -> new ArrayList<>()).add(r.path("detect_delay_s").asDouble());
        save(box("Hung-process detection vs probe interval", "detection delay (s)", by, 640), "bench_interval");
    }

    static void soak() throws Exception {
        Path f = RES.resolve("bench").resolve("B5_soak.json");
        if (!Files.exists(f)) return;
        JsonNode r = load(f);
        double t0 = r.path("t0").asDouble();
        XYChart c = xy(1300, 420, String.format("Soak test %d min with load bursts: %d incidents (red lines)",
                r.path("minutes").asInt(), r.path("incidents").size()), "minutes", "requests / s (inbound, passive)");
        c.getStyler().setLegendPosition(Styler.LegendPosition.OutsideE);
        double ymax = 1;
        Color[] cols = {BLUE, GREEN, PURPLE, ORANGE, SKY, GREY, DETECT, RESOLVED};
        int i = 0;
        var it = r.path("series").path("rps").fields();
        while (it.hasNext()) {
            var e = it.next();
            List<Double> x = new ArrayList<>(), y = new ArrayList<>();
            for (JsonNode p : e.getValue()) if (p.get(0).asDouble() >= t0) { x.add((p.get(0).asDouble() - t0) / 60); y.add(p.get(1).asDouble()); }
            if (y.stream().mapToDouble(Double::doubleValue).max().orElse(0) > 1) {
                line(c, e.getKey(), x, y, cols[i++ % cols.length]);
                ymax = Math.max(ymax, y.stream().mapToDouble(Double::doubleValue).max().orElse(0));
            }
        }
        int b = 0;
        for (JsonNode s : r.path("bursts")) {
            double b0 = (s.get(0).asDouble() - t0) / 60, b1 = (s.get(1).asDouble() - t0) / 60;
            XYSeries band = c.addSeries("load burst " + (++b), List.of(b0, b0, b1, b1), List.of(0.0, ymax * 1.05, ymax * 1.05, 0.0));
            band.setMarker(SeriesMarkers.NONE);
            band.setLineColor(ORANGE);
        }
        int k = 0;
        for (JsonNode inc : r.path("incidents")) {
            double x = (inc.path("opened_ts").asDouble() - t0) / 60;
            XYSeries s = c.addSeries("incident " + (++k), List.of(x, x), List.of(0.0, ymax * 1.05));
            s.setMarker(SeriesMarkers.NONE);
            s.setLineColor(INJECT);
            s.setShowInLegend(false);
        }
        save(c, "bench_soak");
    }

    static void userImpact(Map<String, List<JsonNode>> runs) throws Exception {
        Path f = RES.resolve("loadgen.csv");
        if (!Files.exists(f)) return;
        List<double[]> rows = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(f)) {
            br.readLine();
            String l;
            while ((l = br.readLine()) != null) {
                String[] p = l.split(",");
                if (p.length >= 5) rows.add(new double[]{Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                        Double.parseDouble(p[3]), Double.parseDouble(p[4])});
            }
        }
        for (String name : List.of("E2b_hang", "E4_block")) {
            if (!runs.containsKey(name)) continue;
            JsonNode r = runs.get(name).get(0);
            double t0 = r.path("t_inject").asDouble() - r.path("clock_offset_s").asDouble();
            double dur = r.path("t_done").asDouble() - r.path("t_inject").asDouble() + 10;
            List<Double> x = new ArrayList<>(), p95 = new ArrayList<>(), err = new ArrayList<>();
            for (double[] v : rows)
                if (v[0] >= t0 - 60 && v[0] <= t0 + dur) { x.add(v[0] - t0); p95.add(v[4]); err.add(100 * v[2] / Math.max(1, v[1])); }
            if (x.isEmpty()) continue;
            XYChart c = xy(1120, 380, "User-perceived impact during " + name + " (load generator view)",
                    "time relative to fault injection (s)", "p95 (ms) / error %");
            line(c, "user p95 latency (ms)", x, p95, BLUE);
            XYSeries e = line(c, "user error % (of requests in 5 s)", x, err, INJECT);
            e.setMarker(SeriesMarkers.CIRCLE);
            double ymax = Math.max(100, p95.stream().mapToDouble(Double::doubleValue).max().orElse(100)) * 1.1;
            marks(c, r, 0, ymax);
            c.getStyler().setYAxisMin(0.0).setYAxisMax(ymax);
            save(c, "impact_" + name);
        }
    }

    static void table(Map<String, List<JsonNode>> runs, Map<String, List<JsonNode>> mvm) throws Exception {
        StringBuilder sb = new StringBuilder("| 실험 | 환경 | 반복 | 탐지 | 탐지 지연 평균 (min–max) | 관측 지연 평균 | 복구 인지 평균 | 장애 중 독립 오탐 | 원인에 귀속된 증상 | 복구 직후 일시 이벤트 |\n|---|---|---|---|---|---|---|---|---|---|\n");
        Map<String, List<JsonNode>> all = new LinkedHashMap<>();
        for (String n : ORDER) if (runs.containsKey(n)) all.put(n + "|단일 호스트", runs.get(n));
        mvm.forEach((k, v) -> all.put(k + "|GCP VM 3대", v));
        all.forEach((k, rs) -> {
            String[] p = k.split("\\|");
            List<Double> d = field(rs, "detect_delay_s"), o = field(rs, "onset_delay_s"), rc = field(rs, "recovery_delay_s");
            int un = 0, sy = 0, af = 0;
            for (JsonNode r : rs) { un += r.path("unexpected").size(); sy += r.path("symptoms").size(); af += r.path("aftershock").size(); }
            sb.append(String.format("| %s | %s | %d | %d/%d | %s | %s | %s | %d | %d | %d |%n", p[0], p[1], rs.size(), d.size(), rs.size(),
                    d.isEmpty() ? "–" : String.format("%.2f s (%.2f–%.2f)", mean(d), d.stream().min(Double::compare).get(), d.stream().max(Double::compare).get()),
                    o.isEmpty() ? "–" : String.format("%.2f s", mean(o)), rc.isEmpty() ? "–" : String.format("%.2f s", mean(rc)), un, sy, af));
        });
        Files.writeString(FIG.resolve("experiment_table.md"), sb.toString());
        System.out.print(sb);
    }

    /** one row per run: injection / detection / removal / recovery time (KST) and false positives */
    static void runTable(Map<String, List<JsonNode>> runs, Map<String, List<JsonNode>> mvm) throws Exception {
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
                .withZone(java.time.ZoneId.of("Asia/Seoul"));
        java.time.format.DateTimeFormatter hms = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
                .withZone(java.time.ZoneId.of("Asia/Seoul"));
        java.util.function.Function<JsonNode, String> t = n -> n == null || !n.isNumber() ? "–"
                : hms.format(java.time.Instant.ofEpochMilli((long) (n.asDouble() * 1000)));
        StringBuilder sb = new StringBuilder("| 실험 | 회차 | 주입 시점 | 탐지 시점 (지연) | 장애 제거 시점 | 복구 인지 시점 (지연) | 오탐 | 원인에 귀속된 증상 |\n|---|---|---|---|---|---|---|---|\n");
        Map<String, List<JsonNode>> all = new LinkedHashMap<>();
        for (String n : ORDER) if (runs.containsKey(n)) all.put(n, runs.get(n));
        mvm.forEach((k, v) -> all.put(k + " (VM)", v));
        all.forEach((name, rs) -> {
            for (JsonNode r : rs) {
                Double d = num(r.get("detect_delay_s")), rc = num(r.get("recovery_delay_s"));
                sb.append(String.format("| %s | %s | %s | %s | %s | %s | %d | %d |%n", name.replace("_", " "), r.path("rep").asText(),
                        f.format(java.time.Instant.ofEpochMilli((long) (r.path("t_inject").asDouble() * 1000))),
                        r.path("detected").asBoolean() ? t.apply(r.get("t_detect")) + String.format(" (%.1f초)", d) : "미탐",
                        t.apply(r.get("t_recover")),
                        rc != null ? t.apply(r.get("t_resolved")) + String.format(" (%.1f초)", rc) : "–",
                        r.path("unexpected").size(), r.path("symptoms").size()));
            }
        });
        Files.writeString(FIG.resolve("run_table.md"), sb.toString());
        System.out.println("  table run_table.md (" + all.values().stream().mapToInt(List::size).sum() + " runs)");
    }

    public static void main(String[] args) throws Exception {
        Map<String, List<JsonNode>> runs = loadRuns(RES.resolve("experiments"));
        Map<String, List<JsonNode>> mvm = loadRuns(RES.resolve("experiments_multivm"));
        for (var e : runs.entrySet()) {
            try { timeline(e.getKey(), e.getValue().get(0)); } catch (Exception ex) { System.out.println("timeline failed " + e.getKey() + ": " + ex); }
        }
        for (var e : mvm.entrySet()) {
            try { timeline(e.getKey(), e.getValue().get(0), "VM_"); } catch (Exception ex) { System.out.println("timeline failed " + e.getKey() + ": " + ex); }
        }
        if (!runs.isEmpty() || !mvm.isEmpty()) { delays(runs, mvm); table(runs, mvm); runTable(runs, mvm); userImpact(runs); }
        accuracy();
        overhead();
        ingest();
        interval();
        soak();
        System.out.println("figures -> " + FIG);
    }
}
