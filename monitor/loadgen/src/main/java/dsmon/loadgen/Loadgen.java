package dsmon.loadgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Synthetic user traffic for the Sock Shop (an external client, not monitored).
 * Each virtual user: home -> catalogue -> item -> login -> cart -> order. Every 5 s one CSV row with the
 * client-perceived quality is appended to OUT (ts, requests, errors, p50_ms, p95_ms), so that experiments can show
 * user impact next to what the monitor detected.
 */
public final class Loadgen {
    static String env(String k, String d) { String v = System.getenv(k); return v == null || v.isEmpty() ? d : v; }

    static final String BASE = env("TARGET", "http://edge-router");
    static final int USERS = Integer.parseInt(env("USERS", "6"));
    static final double THINK = Double.parseDouble(env("THINK_S", "0.4"));
    static final Path OUT = Path.of(env("OUT", "/out/loadgen.csv"));
    static final Duration TIMEOUT = Duration.ofMillis((long) (Double.parseDouble(env("TIMEOUT_S", "10")) * 1000));
    static final ObjectMapper JSON = new ObjectMapper();

    record Sample(double ts, boolean ok, double ms) {}

    static final List<Sample> samples = Collections.synchronizedList(new ArrayList<>());

    static void sleep(double s) { try { Thread.sleep((long) (s * 1000)); } catch (InterruptedException ignored) {} }

    static final class User implements Runnable {
        final int idx;
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient http = client();
        List<double[]> items = new ArrayList<>();   // [index into ids, price]
        List<String> ids = new ArrayList<>();

        User(int idx) { this.idx = idx; }

        HttpClient client() {
            return HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(TIMEOUT).build();
        }

        record Resp(int status, String body) {}

        Resp req(String path, String method, String body, String auth) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE + path)).timeout(TIMEOUT);
            if (body != null) b.header("Content-Type", "application/json");
            if (auth != null) b.header("Authorization", auth);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            long t0 = System.nanoTime();
            try {
                HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                // 4xx are business answers (e.g. payment declined), 5xx are failures
                samples.add(new Sample(System.currentTimeMillis() / 1000.0, r.statusCode() < 500, (System.nanoTime() - t0) / 1e6));
                return new Resp(r.statusCode(), r.body());
            } catch (Exception e) {
                samples.add(new Sample(System.currentTimeMillis() / 1000.0, false, (System.nanoTime() - t0) / 1e6));
                return new Resp(0, "");
            }
        }

        int login() {
            String tok = Base64.getEncoder().encodeToString("user:password".getBytes(StandardCharsets.UTF_8));
            int st = req("/login", "GET", null, "Basic " + tok).status;
            if (st != 200) {   // stale session -> start a fresh one next time
                cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
                http = client();
            }
            return st;
        }

        @Override
        public void run() {
            sleep(idx * 0.3);
            for (int it = 1; ; it++) {
                try { iteration(it); } catch (Exception e) { sleep(1); }
            }
        }

        void iteration(int it) throws IOException {
            req("/", "GET", null, null);
            sleep(THINK);
            Resp cat = req("/catalogue?size=6", "GET", null, null);
            if (cat.status == 200 && !cat.body.isEmpty()) {
                try {
                    List<String> ni = new ArrayList<>();
                    List<double[]> np = new ArrayList<>();
                    for (JsonNode x : JSON.readTree(cat.body)) { np.add(new double[]{ni.size(), x.path("price").asDouble()}); ni.add(x.path("id").asText()); }
                    if (!ni.isEmpty()) { ids = ni; items = np; }
                } catch (Exception ignored) {}
            }
            sleep(THINK);
            if (!ids.isEmpty()) req("/catalogue/" + ids.get(ThreadLocalRandom.current().nextInt(ids.size())), "GET", null, null);
            req("/tags", "GET", null, null);
            sleep(THINK);
            if (it % 4 == 1) login();
            req("/cart", "GET", null, null);
            sleep(THINK);
            if (it % 3 == 0 && !ids.isEmpty()) {
                // a real user must be logged in to check out (front-end keeps sessions in memory, so after a front-end
                // restart the old cookie is anonymous) -> log in right before ordering
                login();
                double[] cheap = items.stream().min((a, b) -> Double.compare(a[1], b[1])).orElseThrow();
                req("/cart", "DELETE", null, null);
                req("/cart", "POST", "{\"id\":\"" + ids.get((int) cheap[0]) + "\"}", null);
                sleep(THINK);
                req("/orders", "POST", null, null);
                // the order history of the single test customer grows without bound during a long test and exhausts the
                // orders JVM heap (GC thrash); real users look at it rarely -> 1 in 20 iterations
                if (it % 20 == 0) req("/orders", "GET", null, null);
            }
            sleep(THINK);
        }
    }

    public static void main(String[] args) throws IOException {
        System.out.println("loadgen: " + USERS + " users -> " + BASE);
        for (int i = 0; i < USERS; i++) Thread.ofPlatform().daemon().start(new User(i));
        if (OUT.getParent() != null) Files.createDirectories(OUT.getParent());
        boolean fresh = !Files.exists(OUT);
        try (BufferedWriter w = Files.newBufferedWriter(OUT, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            if (fresh) { w.write("ts,requests,errors,p50_ms,p95_ms\n"); w.flush(); }
            DateTimeFormatter hms = DateTimeFormatter.ofPattern("HH:mm:ss");
            while (true) {
                sleep(5);
                List<Sample> xs;
                synchronized (samples) { xs = new ArrayList<>(samples); samples.clear(); }
                if (xs.isEmpty()) continue;
                List<Double> lat = new ArrayList<>();
                int errs = 0;
                for (Sample s : xs) { lat.add(s.ms); if (!s.ok) errs++; }
                Collections.sort(lat);
                double p50 = lat.get(lat.size() / 2), p95 = lat.get(Math.min(lat.size() - 1, (int) (lat.size() * 0.95)));
                w.write(String.format(Locale.ROOT, "%.3f,%d,%d,%.1f,%.1f%n", System.currentTimeMillis() / 1000.0, xs.size(), errs, p50, p95));
                w.flush();
                System.out.printf(Locale.ROOT, "%s req=%d err=%d p50=%.0fms p95=%.0fms%n", LocalTime.now().format(hms), xs.size(), errs, p50, p95);
            }
        }
    }
}
