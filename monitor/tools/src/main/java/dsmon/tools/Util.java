package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Shared helpers: shell commands, collector API, JSON files, small statistics. */
public final class Util {
    private Util() {}

    public static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    /** repository root inside the tools container (the repo is mounted at /work) */
    public static final Path ROOT = Path.of(env("ROOT", ".")).toAbsolutePath().normalize();
    public static final String API = env("API", "http://localhost:8080");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isEmpty() ? def : v;
    }

    public static double now() { return System.currentTimeMillis() / 1000.0; }

    public static void sleep(double s) {
        try { Thread.sleep((long) (s * 1000)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ------------------------------------------------------------------ processes
    public record Result(int code, String out, String err) {}

    public static Result run(List<String> cmd) {
        try {
            Process p = new ProcessBuilder(cmd).start();
            byte[] out = p.getInputStream().readAllBytes();
            byte[] err = p.getErrorStream().readAllBytes();
            int code = p.waitFor();
            return new Result(code, new String(out, StandardCharsets.UTF_8).strip(), new String(err, StandardCharsets.UTF_8).strip());
        } catch (IOException e) {
            return new Result(-1, "", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "", "interrupted");
        }
    }

    /** run a command; throw on a non-zero exit code */
    public static String sh(String... cmd) {
        Result r = run(List.of(cmd));
        if (r.code != 0) throw new IllegalStateException(String.join(" ", cmd) + " -> " + r.code + ": " + r.err);
        return r.out;
    }

    /** run a command and ignore its exit code */
    public static String shq(String... cmd) { return run(List.of(cmd)).out; }

    // ------------------------------------------------------------------ HTTP / JSON
    public static JsonNode api(String path) { return api(API, path, 10, 3); }

    public static JsonNode api(String base, String path, int timeoutS, int retries) {
        for (int i = 0; ; i++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(timeoutS)).GET().build();
                HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() >= 400) throw new IOException("HTTP " + r.statusCode() + " " + path);
                return JSON.readTree(r.body());
            } catch (Exception e) {
                if (i >= retries - 1) throw new IllegalStateException(e);
                sleep(1);
            }
        }
    }

    public static String q(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    public static ObjectNode obj() { return JSON.createObjectNode(); }

    public static ArrayNode arr() { return JSON.createArrayNode(); }

    public static void save(Path p, Object o) {
        try {
            Files.createDirectories(p.getParent());
            JSON.writeValue(p.toFile(), o);
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    public static JsonNode load(Path p) {
        try { return JSON.readTree(p.toFile()); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    public static void append(Path p, String line) {
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, line + "\n", StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    // ------------------------------------------------------------------ statistics
    public static Double median(List<Double> xs) {
        if (xs.isEmpty()) return null;
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }

    /** nearest-rank percentile, q in [0,1] */
    public static Double pctl(List<Double> xs, double q) {
        if (xs.isEmpty()) return null;
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(Math.min(s.size() - 1, (int) (q * (s.size() - 1) + 0.5)));
    }

    public static Double mean(List<Double> xs) {
        return xs.isEmpty() ? null : xs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    public static Double r3(Double x) { return x == null ? null : Math.round(x * 1000) / 1000.0; }
}
