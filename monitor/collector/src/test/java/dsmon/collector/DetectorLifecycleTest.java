package dsmon.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dsmon.collector.detect.Detector;
import dsmon.collector.model.Lang;
import dsmon.collector.store.Store;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class DetectorLifecycleTest {
    @Test
    void pctAndRoundHalfEven() {
        assertEquals(2.5, Lang.pct(List.of(1.0, 2.0, 3.0, 4.0), .5), 1e-12);
        assertEquals(3.85, Lang.pct(List.of(1.0, 2.0, 3.0, 4.0), .95), 1e-12);
        assertNull(Lang.pct(List.of(), .5));
        assertEquals(2.0, Lang.round(2.5, 0)); // banker's rounding
        assertEquals("2", Lang.fmt(2.5, 0));
        assertEquals("4", Lang.fmt(3.5, 0));
        assertEquals(0.285, Lang.round(0.2849999, 3), 1e-12);
    }

    @Test
    void envelopeRisesFastDecaysSlowly() {
        assertEquals(10.0, Detector.envelope(null, 10.0));
        assertEquals(10 * 0.85 + 20 * 0.15, Detector.envelope(10.0, 20.0), 1e-9);
        assertEquals(10 * 0.99 + 5 * 0.01, Detector.envelope(10.0, 5.0), 1e-9);
    }

    @Test
    @SuppressWarnings("unchecked")
    void containerExitOpensIncidentAndRecovers() throws Exception {
        Path db = Files.createTempFile("dsmon-test", ".db");
        SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + db, true);
        ds.setDriverClassName("org.sqlite.JDBC");
        Store store = new Store(new JdbcTemplate(ds));
        Detector det = new Detector(store, new ObjectMapper());

        store.ingestHeartbeat(new java.util.LinkedHashMap<>(Map.of("agent", "agent-1", "node", "node-1")));
        store.ingestReport(report("exited"));
        double t = Lang.now();
        det.evaluate(t);
        List<Map<String, Object>> active = det.incidents(true, 50);
        assertEquals(1, active.size());
        assertEquals("svc:payment|container_state", active.get(0).get("key"));
        assertEquals("DOWN", det.svcView.get("payment").get("state"));
        assertEquals(1, det.incidents(false, 10).size()); // persisted to SQLite

        store.ingestReport(report("running"));
        for (int i = 1; i <= 5; i++) det.evaluate(Lang.now()); // real time: the heartbeat must stay fresh
        assertTrue(det.incidents(true, 50).isEmpty(), "resolved after EXIT_TICKS clean ticks");
        assertEquals("resolved", det.incidents(false, 10).get(0).get("status"));
        assertEquals("UNKNOWN", det.svcView.get("payment").get("state")); // no probes in this test -> no availability
    }

    private static Map<String, Object> report(String state) {
        Map<String, Object> c = new java.util.LinkedHashMap<>();
        c.put("id", "c1");
        c.put("service", "payment");
        c.put("role", "app");
        c.put("state", state);
        c.put("exit_code", 0);
        c.put("ip", "10.0.0.2");
        c.put("primary_port", 80);
        c.put("metrics", new java.util.LinkedHashMap<>(Map.of("cpu_pct", 1.0)));
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("agent", "agent-1");
        r.put("node", "node-1");
        r.put("seq", 1);
        r.put("ts", Lang.now());
        r.put("host", new java.util.LinkedHashMap<>(Map.of("host_cpu_pct", 1.0)));
        r.put("containers", new java.util.ArrayList<>(List.of(c)));
        r.put("probes", new java.util.ArrayList<>());
        r.put("events", new java.util.ArrayList<>());
        r.put("tcp_conns", new java.util.ArrayList<>());
        return r;
    }
}
