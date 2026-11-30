package dsmon.agent;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Active, black-box health probes: TCP connect + L7 liveness.
 * On first contact the protocol of each (ip, port) is fingerprinted: "banner" (server talks first),
 * "http" (reply starts with HTTP/), "amqp" (reply starts with AMQP), otherwise "tcp" (connect only).
 */
final class Prober {
    static final int CONNECT_TIMEOUT_MS = 1000;
    static final int L7_TIMEOUT_MS = 2000;

    private final Map<String, String> proto = new ConcurrentHashMap<>();
    private final Map<String, String> httpPath = new ConcurrentHashMap<>();
    private final Map<String, Integer> silent = new ConcurrentHashMap<>();

    /** Probe result; field names/types are the report contract. */
    static Map<String, Object> blank(double ts, String service, String ip, int port, String proto) {
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("ts", ts);
        r.put("service", service);
        r.put("ip", ip);
        r.put("port", (long) port);
        r.put("tcp_ok", false);
        r.put("tcp_ms", null);
        r.put("l7_ok", false);
        r.put("l7_ms", null);
        r.put("status", null);
        r.put("error", null);
        r.put("proto", proto);
        return r;
    }

    Map<String, Object> probe(String service, String ip, int port) {
        String key = ip + ":" + port;
        Map<String, Object> res = blank(Util.now(), service, ip, port, proto.get(key));
        Socket s = new Socket();
        long t0 = System.nanoTime();
        try {
            s.connect(new InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
        } catch (SocketTimeoutException e) {
            res.put("error", "connect_timeout");
            close(s);
            return res;
        } catch (IOException e) {
            res.put("error", connectError(e));
            close(s);
            return res;
        }
        long t1 = System.nanoTime();
        res.put("tcp_ok", true);
        res.put("tcp_ms", Util.round((t1 - t0) / 1e6, 3));
        try {
            l7(s, key, ip, res, t1);
        } finally {
            close(s);
        }
        res.put("proto", proto.get(key));
        return res;
    }

    private static String connectError(IOException e) {
        String m = String.valueOf(e.getMessage());
        if (e instanceof ConnectException && m.toLowerCase().contains("refused")) return "refused";
        if (e instanceof NoRouteToHostException || m.toLowerCase().contains("unreachable") || m.toLowerCase().contains("no route")) {
            return "unreachable";
        }
        return "oserr_-1";
    }

    private static void close(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static double ms(long from) {
        return Util.round((System.nanoTime() - from) / 1e6, 3);
    }

    private static boolean startsWith(byte[] d, int n, String p) {
        byte[] pb = p.getBytes(StandardCharsets.US_ASCII);
        if (n < pb.length) return false;
        for (int i = 0; i < pb.length; i++) if (d[i] != pb[i]) return false;
        return true;
    }

    private void l7(Socket s, String key, String ip, Map<String, Object> res, long t1) {
        String pr = proto.get(key);
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            s.setSoTimeout(L7_TIMEOUT_MS);
            if (pr == null || pr.equals("banner")) {
                s.setSoTimeout(pr == null ? 300 : L7_TIMEOUT_MS);
                try {
                    byte[] b = new byte[64];
                    int n = in.read(b);
                    if (n > 0) {
                        proto.put(key, "banner");
                        res.put("l7_ok", true);
                        res.put("l7_ms", ms(t1));
                        return;
                    }
                    if (pr != null) { // proto == "banner" and the peer closed
                        res.put("error", "closed");
                        return;
                    }
                } catch (SocketTimeoutException e) {
                    if (pr != null) {
                        res.put("error", "l7_timeout");
                        return;
                    }
                }
                s.setSoTimeout(L7_TIMEOUT_MS);
            }
            if ("tcp".equals(pr)) {
                res.put("l7_ok", true); // nothing more we can check
                return;
            }
            String path = httpPath.getOrDefault(key, "/health");
            long t2 = System.nanoTime();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + ip + "\r\nUser-Agent: dsm-probe\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            byte[] d = new byte[128];
            int n = in.read(d);
            double msv = ms(t2);
            if (n < 0) n = 0;
            if (startsWith(d, n, "HTTP/")) {
                proto.put(key, "http");
                long code;
                try {
                    code = Long.parseLong(new String(d, 9, Math.max(0, Math.min(3, n - 9)), StandardCharsets.ISO_8859_1).trim());
                } catch (NumberFormatException e) {
                    code = 0;
                }
                if (code == 404 && path.equals("/health")) httpPath.put(key, "/");
                res.put("status", code);
                res.put("l7_ms", msv);
                boolean ok = code > 0 && code < 500;
                res.put("l7_ok", ok);
                if (!ok) res.put("error", "http_" + code);
            } else if (startsWith(d, n, "AMQP")) {
                proto.put(key, "amqp");
                res.put("l7_ok", true);
                res.put("l7_ms", msv);
            } else if (n > 0) {
                proto.putIfAbsent(key, "tcp");
                res.put("l7_ok", true);
                res.put("l7_ms", msv);
            } else {
                if (pr == null) {
                    proto.put(key, "tcp");
                    res.put("l7_ok", true);
                } else {
                    res.put("error", "closed");
                }
            }
        } catch (SocketTimeoutException e) {
            res.put("error", "l7_timeout");
            res.put("l7_ms", L7_TIMEOUT_MS * 1.0);
            if (pr == null) {
                // Never answered yet. Only after many silent attempts do we accept that it is a
                // "speak-only-when-spoken-to-in-its-own-protocol" server (raw TCP); otherwise a service that is
                // hung at discovery time would be misclassified.
                int n = silent.merge(key, 1, Integer::sum);
                if (n >= 5) proto.put(key, "tcp");
            }
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage()).toLowerCase();
            res.put("error", e instanceof SocketException && m.contains("reset") ? "reset" : "oserr_-1");
        }
    }
}
