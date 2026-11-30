package dsmon.collector.api;

import static dsmon.collector.model.Lang.kv;

import com.fasterxml.jackson.databind.ObjectMapper;
import dsmon.collector.detect.Detector;
import dsmon.collector.model.Lang;
import dsmon.collector.store.Store;
import java.io.File;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP surface:
 *   POST /api/v1/heartbeat, /api/v1/report
 *   GET  /api/v1/{inventory,overview,series,incidents,events,topology,discovery,history,raw,stats}, /healthz
 *   GET  anything else -> dashboard static file (/ = index.html)
 */
@RestController
public class ApiController {
    static final String STATIC = Lang.env("STATIC_DIR", "/app/static");

    private final Store store;
    private final Detector det;
    private final QueryService q;
    private final ObjectMapper mapper;

    public ApiController(Store store, Detector det, QueryService q, ObjectMapper mapper) {
        this.store = store;
        this.det = det;
        this.q = q;
        this.mapper = mapper;
    }

    private static ResponseEntity<Object> json(int code, Object body) {
        return ResponseEntity.status(code).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(byte[] body) throws java.io.IOException {
        if (body == null || body.length == 0) return new LinkedHashMap<>();
        Object o = mapper.readValue(body, Object.class);
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    // ---------------------------------------------------------------- ingest
    @PostMapping("/api/v1/heartbeat")
    public ResponseEntity<Object> heartbeat(@RequestBody(required = false) byte[] body) {
        Map<String, Object> payload;
        try {
            payload = parse(body);
        } catch (java.io.IOException e) {
            return json(400, kv("error", "bad json"));
        }
        store.ingestHeartbeat(payload);
        return json(200, kv("ok", true));
    }

    @PostMapping("/api/v1/report")
    public ResponseEntity<Object> report(@RequestBody(required = false) byte[] body) {
        Map<String, Object> payload;
        try {
            payload = parse(body);
        } catch (java.io.IOException e) {
            return json(400, kv("error", "bad json"));
        }
        double ms = store.ingestReport(payload);
        return json(200, kv("ok", true, "ingest_ms", Lang.round(ms, 3)));
    }

    @PostMapping("/{*path}")
    public ResponseEntity<Object> postNotFound(@RequestBody(required = false) byte[] body) {
        try {
            parse(body);
        } catch (java.io.IOException e) {
            return json(400, kv("error", "bad json"));
        }
        return json(404, kv("error", "not found"));
    }

    // ----------------------------------------------------------------- query
    @GetMapping("/api/v1/inventory")
    public Object inventory() {
        return store.inventory();
    }

    @GetMapping("/api/v1/overview")
    public Object overview() {
        return q.overview();
    }

    @GetMapping("/api/v1/series")
    public Object series(@RequestParam Map<String, String> p) {
        return q.series(p);
    }

    @GetMapping("/api/v1/incidents")
    public Object incidents(@RequestParam Map<String, String> p) {
        return kv("incidents", det.incidents("1".equals(p.get("active")), Integer.parseInt(p.getOrDefault("limit", "50"))));
    }

    @GetMapping("/api/v1/events")
    public Object events(@RequestParam Map<String, String> p) {
        return kv("events", store.query("SELECT * FROM state_event ORDER BY ts DESC LIMIT ?", Integer.parseInt(p.getOrDefault("limit", "100"))));
    }

    @GetMapping("/api/v1/topology")
    public Object topology(@RequestParam Map<String, String> p) {
        return q.topology(p);
    }

    @GetMapping("/api/v1/discovery")
    public Object discovery(@RequestParam Map<String, String> p) {
        return kv("log", store.query("SELECT * FROM discovery ORDER BY ts DESC LIMIT ?", Integer.parseInt(p.getOrDefault("limit", "200"))));
    }

    @GetMapping("/api/v1/history")
    public Object history(@RequestParam Map<String, String> p) {
        return q.history(p);
    }

    /** hot-tier raw exchanges (for accuracy analysis): kind=http|tcp, src, dst, since */
    @GetMapping("/api/v1/raw")
    public Object raw(@RequestParam Map<String, String> p) {
        return q.raw(p);
    }

    @GetMapping("/api/v1/stats")
    public Object stats() {
        return q.stats();
    }

    @GetMapping("/healthz")
    public Object healthz() {
        return kv("ok", true);
    }

    // ---------------------------------------------------------------- static
    @GetMapping({"/", "/{*path}"})
    public ResponseEntity<Object> staticFile(@PathVariable(value = "path", required = false) String path) throws java.io.IOException {
        String p = path == null ? "/" : path;
        String rel = p.equals("/") || p.isEmpty() ? "index.html" : p.replaceFirst("^/+", "");
        File root = new File(STATIC).getAbsoluteFile().toPath().normalize().toFile();
        File f = new File(root, rel).toPath().normalize().toFile();
        if (!f.getPath().startsWith(root.getPath()) || !f.isFile()) return json(404, kv("error", "not found"));
        String ext = f.getName().contains(".") ? f.getName().substring(f.getName().lastIndexOf('.') + 1) : "";
        String ctype = switch (ext) {
            case "html" -> "text/html; charset=utf-8";
            case "js" -> "application/javascript";
            case "css" -> "text/css";
            case "svg" -> "image/svg+xml";
            case "png" -> "image/png";
            default -> "application/octet-stream";
        };
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, ctype).body(Files.readAllBytes(f.toPath()));
    }

    // ---------------------------------------------------------------- errors
    @org.springframework.web.bind.annotation.ExceptionHandler(Exception.class)
    public ResponseEntity<Object> onError(Exception e) {
        if (e instanceof org.springframework.web.ErrorResponse er) {
            return ResponseEntity.status(er.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                .body(kv("error", String.valueOf(e.getMessage())));
        }
        e.printStackTrace();
        return json(HttpStatus.INTERNAL_SERVER_ERROR.value(), kv("error", e.getClass().getSimpleName() + "(" + e.getMessage() + ")"));
    }
}
