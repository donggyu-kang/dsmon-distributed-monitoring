package dsmon.agent;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Passive, zero-instrumentation traffic observer.
 *
 * The raw bytes of a container's network namespace come from
 * {@code nsenter -t <pid> -n tcpdump -i eth0 -U -s 512 -w - 'ip and tcp'}: its stdout is a pcap stream that is parsed
 * here, so {@link #handle} sees Ethernet frames (first 512 bytes) and reconstructs TCP handshakes and HTTP exchanges.
 * Direction is "source IP == container IP" and timestamps are the pcap header values.
 */
final class Sniffer {
    static final int SNAPLEN = 512;
    static final int SYN = 0x02, RST = 0x04, ACK = 0x10, FIN = 0x01;
    static final double HTTP_TIMEOUT_S = Util.envD("HTTP_TIMEOUT_S", 5);
    static final double SYN_TIMEOUT_S = Util.envD("SYN_TIMEOUT_S", 2.5);
    private static final String[] HTTP_METHODS = {"GET ", "POST ", "PUT ", "DELETE ", "PATCH ", "HEAD ", "OPTIONS "};
    private static final Pattern ID_RE = Pattern.compile("^(?=.*\\d)[0-9a-fA-F-]{6,}$|^\\d+$");

    static String normalizePath(String raw) {
        int q = raw.indexOf('?');
        String path = q >= 0 ? raw.substring(0, q) : raw;
        List<String> segs = new ArrayList<>();
        for (String s : path.split("/")) if (!s.isEmpty()) segs.add(s);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(4, segs.size()); i++) {
            String s = segs.get(i);
            sb.append('/').append(ID_RE.matcher(s).find() || s.length() > 40 ? "{id}" : s);
        }
        return segs.isEmpty() ? "/" : sb.toString();
    }

    /** (local port, remote ip, remote port) */
    private record Key(int lport, int rip, int rport) {
    }

    private record Pending(double t, String role, String method, String path) {
    }

    private static final class Syn {
        double t0;
        int retries;

        Syn(double t0) {
            this.t0 = t0;
        }
    }

    final String cid, service, ip;
    final long pid;
    private final int lip;
    private final Consumer<Map<String, Object>> sink;
    private final Thread reader, sweeper;
    private volatile boolean stopped;
    private volatile Process proc;
    private volatile boolean alive = true;
    final AtomicLong packets = new AtomicLong(), bytes = new AtomicLong();
    volatile String error;

    private final Map<Key, Syn> pendingSyn = new HashMap<>();
    private final Map<Key, Double> failedSyn = new HashMap<>();
    private final Map<Key, ArrayDeque<Pending>> httpPending = new HashMap<>();

    Sniffer(String cid, String service, long pid, String ip, Consumer<Map<String, Object>> sink) {
        this.cid = cid;
        this.service = service;
        this.pid = pid;
        this.ip = ip;
        this.lip = ipToInt(ip);
        this.sink = sink;
        this.reader = new Thread(this::run, "sniff-" + service);
        this.reader.setDaemon(true);
        this.sweeper = new Thread(this::sweepLoop, "sweep-" + service);
        this.sweeper.setDaemon(true);
    }

    void start() {
        reader.start();
        sweeper.start();
    }

    boolean isAlive() {
        return alive;
    }

    /** Terminates tcpdump (SIGTERM, then SIGKILL) and waits so that no zombie/orphan is left behind. */
    void stop() {
        stopped = true;
        Process p = proc;
        if (p != null) {
            p.destroy();
            try {
                if (!p.waitFor(2, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    p.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        sweeper.interrupt();
    }

    // ------------------------------------------------------------------ io
    private void run() {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("nsenter", "-t", String.valueOf(pid), "-n", "tcpdump", "-Z", "root", "-i", "eth0",
                "-U", "-s", String.valueOf(SNAPLEN), "-w", "-", "ip and tcp");
            pb.redirectError(ProcessBuilder.Redirect.PIPE);
            p = pb.start();
            proc = p;
            if (stopped) p.destroy();
            final Process fp = p;
            final StringBuilder errTail = new StringBuilder();
            Thread errT = new Thread(() -> drain(fp.getErrorStream(), errTail), "sniff-err-" + service);
            errT.setDaemon(true);
            errT.start();
            try {
                readPcap(new DataInputStream(new BufferedInputStream(p.getInputStream(), 1 << 16)));
            } catch (EOFException e) {
                // tcpdump exited
            } catch (IOException e) {
                if (!stopped) error = e.toString();
            }
            if (!stopped) {
                int code = p.waitFor();
                errT.join(500);
                String tail;
                synchronized (errTail) {
                    tail = errTail.toString().trim();
                }
                error = "tcpdump exited code " + code + (tail.isEmpty() ? "" : ": " + tail);
            }
        } catch (Exception e) { // container gone, no permission, nsenter missing, ...
            if (!stopped) error = e.toString();
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
            alive = false;
        }
    }

    private static void drain(InputStream in, StringBuilder tail) {
        byte[] b = new byte[1024];
        try {
            int n;
            while ((n = in.read(b)) > 0) {
                synchronized (tail) {
                    tail.append(new String(b, 0, n, StandardCharsets.ISO_8859_1));
                    if (tail.length() > 400) tail.delete(0, tail.length() - 400);
                }
            }
        } catch (IOException ignored) {
        }
    }

    /** Parses the pcap stream: 24-byte global header, then (16-byte record header + captured bytes) records. */
    private void readPcap(DataInputStream in) throws IOException {
        byte[] gh = new byte[24];
        in.readFully(gh);
        int magicBE = ByteBuffer.wrap(gh, 0, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        ByteOrder bo;
        boolean nanos;
        switch (magicBE) {
            case 0xa1b2c3d4 -> {
                bo = ByteOrder.BIG_ENDIAN;
                nanos = false;
            }
            case 0xd4c3b2a1 -> {
                bo = ByteOrder.LITTLE_ENDIAN;
                nanos = false;
            }
            case 0xa1b23c4d -> {
                bo = ByteOrder.BIG_ENDIAN;
                nanos = true;
            }
            case 0x4d3cb2a1 -> {
                bo = ByteOrder.LITTLE_ENDIAN;
                nanos = true;
            }
            default -> throw new IOException("not a pcap stream (magic " + Integer.toHexString(magicBE) + ")");
        }
        int linktype = ByteBuffer.wrap(gh, 20, 4).order(bo).getInt();
        if (linktype != 1) throw new IOException("unexpected pcap linktype " + linktype + " (need Ethernet)");
        byte[] rh = new byte[16];
        byte[] data = new byte[SNAPLEN + 64];
        while (!stopped) {
            in.readFully(rh);
            ByteBuffer b = ByteBuffer.wrap(rh).order(bo);
            long sec = b.getInt() & 0xffffffffL;
            long frac = b.getInt() & 0xffffffffL;
            int incl = b.getInt();
            if (incl < 0 || incl > 65535) throw new IOException("bad pcap record length " + incl);
            if (incl > data.length) data = new byte[incl];
            in.readFully(data, 0, incl);
            double ts = sec + frac / (nanos ? 1e9 : 1e6);
            packets.incrementAndGet();
            handle(data, incl, ts);
        }
    }

    // --------------------------------------------------------------- parse
    private static int u8(byte[] d, int i) {
        return d[i] & 0xff;
    }

    private static int u16(byte[] d, int i) {
        return (u8(d, i) << 8) | u8(d, i + 1);
    }

    private static int ip4(byte[] d, int i) {
        return (u8(d, i) << 24) | (u8(d, i + 1) << 16) | (u8(d, i + 2) << 8) | u8(d, i + 3);
    }

    private static boolean startsWith(byte[] d, int off, int end, String p) {
        if (end - off < p.length()) return false;
        for (int i = 0; i < p.length(); i++) if (d[off + i] != (byte) p.charAt(i)) return false;
        return true;
    }

    private synchronized void handle(byte[] data, int len, double now) {
        if (len < 34) return;
        int ipo = 14;
        int ihl = (data[ipo] & 0x0F) * 4;
        int totalLen = u16(data, ipo + 2);
        int src = ip4(data, ipo + 12), dst = ip4(data, ipo + 16);
        int tcp = ipo + ihl;
        if (len - tcp < 20) return;
        int sport = u16(data, tcp), dport = u16(data, tcp + 2);
        int doff = (u8(data, tcp + 12) >> 4) * 4;
        int flags = u8(data, tcp + 13);
        int plen = totalLen - ihl - doff;
        int pStart = Math.min(len, tcp + doff);
        int pEnd = plen > 0 ? Math.min(len, tcp + doff + Math.min(plen, 64)) : pStart;
        boolean hasPayload = plen > 0 && pEnd > pStart;
        bytes.addAndGet(totalLen);
        boolean outgoing = src == lip; // pcap carries no PACKET_OUTGOING flag
        Key key;
        if (src == lip) key = new Key(sport, dst, dport);
        else if (dst == lip) key = new Key(dport, src, sport);
        else return;

        // ---- TCP handshake tracking (local side = client) ----
        if ((flags & SYN) != 0 && (flags & ACK) == 0) {
            if (outgoing) {
                Syn ent = pendingSyn.get(key);
                if (ent != null) ent.retries++;
                else if (!failedSyn.containsKey(key)) pendingSyn.put(key, new Syn(now));
            }
            return;
        }
        if ((flags & SYN) != 0 && (flags & ACK) != 0 && !outgoing) {
            Syn ent = pendingSyn.remove(key);
            if (ent != null) emitConn(key, "ok", (now - ent.t0) * 1000.0, ent.retries);
            return;
        }
        if ((flags & RST) != 0) {
            Syn ent = pendingSyn.remove(key);
            if (ent != null && !outgoing) emitConn(key, "refused", (now - ent.t0) * 1000.0, ent.retries);
            closeHttp(key, now, "reset");
            return;
        }

        // ---- HTTP/1.x ----
        if (hasPayload) {
            boolean isReq = false;
            for (String m : HTTP_METHODS) {
                if (startsWith(data, pStart, pEnd, m)) {
                    isReq = true;
                    break;
                }
            }
            if (isReq) {
                String line = new String(data, pStart, pEnd - pStart, StandardCharsets.ISO_8859_1);
                int crlf = line.indexOf("\r\n");
                if (crlf >= 0) line = line.substring(0, crlf);
                String[] parts = line.split(" ", 3);
                String method, path;
                if (parts.length >= 2) {
                    method = parts[0];
                    path = parts[1];
                } else {
                    method = "?";
                    path = "/";
                }
                ArrayDeque<Pending> q = httpPending.computeIfAbsent(key, k -> new ArrayDeque<>());
                if (q.size() < 64) q.addLast(new Pending(now, outgoing ? "client" : "server", method, normalizePath(path)));
            } else if (startsWith(data, pStart, pEnd, "HTTP/1.")) {
                ArrayDeque<Pending> q = httpPending.get(key);
                if (q != null && !q.isEmpty()) {
                    Pending p = q.pollFirst();
                    long status;
                    try {
                        status = Long.parseLong(new String(data, pStart + 9, Math.max(0, Math.min(3, pEnd - pStart - 9)),
                            StandardCharsets.ISO_8859_1).trim());
                    } catch (NumberFormatException | IndexOutOfBoundsException e) {
                        status = 0;
                    }
                    emitHttp(key, p.t, p.role, p.method, p.path, status, (now - p.t) * 1000.0, null);
                }
            }
        }
        if ((flags & FIN) != 0) {
            // connection closed while requests are still waiting for a response == error
            closeHttp(key, now, "closed");
        }
    }

    private void closeHttp(Key key, double now, String reason) {
        ArrayDeque<Pending> q = httpPending.remove(key);
        if (q == null) return;
        for (Pending p : q) emitHttp(key, p.t, p.role, p.method, p.path, 0, (now - p.t) * 1000.0, reason);
    }

    private void sweepLoop() {
        while (!stopped) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            sweep(Util.now());
        }
    }

    private synchronized void sweep(double now) {
        for (var it = pendingSyn.entrySet().iterator(); it.hasNext();) {
            var e = it.next();
            if (now - e.getValue().t0 > SYN_TIMEOUT_S) {
                it.remove();
                failedSyn.put(e.getKey(), now);
                emitConn(e.getKey(), "timeout", (now - e.getValue().t0) * 1000.0, e.getValue().retries);
            }
        }
        failedSyn.values().removeIf(t -> now - t > 30);
        for (var it = httpPending.entrySet().iterator(); it.hasNext();) {
            var e = it.next();
            ArrayDeque<Pending> q = e.getValue();
            while (!q.isEmpty() && now - q.peekFirst().t > HTTP_TIMEOUT_S) {
                Pending p = q.pollFirst();
                emitHttp(e.getKey(), p.t, p.role, p.method, p.path, 0, (now - p.t) * 1000.0, "timeout");
            }
            if (q.isEmpty()) it.remove();
        }
    }

    // ---------------------------------------------------------------- emit
    private void emitConn(Key key, String result, double ms, int retries) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("kind", "tcp");
        r.put("ts", Util.now());
        r.put("src_ip", ip);
        r.put("dst_ip", intToIp(key.rip));
        r.put("dst_port", (long) key.rport);
        r.put("result", result);
        r.put("rtt_ms", Util.round(ms, 3));
        r.put("syn_retries", (long) retries);
        r.put("observer", service);
        sink.accept(r);
    }

    private void emitHttp(Key key, double t0, String role, String method, String path, long status, double ms, String error) {
        String r = intToIp(key.rip);
        String cli, srv;
        int sport;
        if (role.equals("client")) {
            cli = ip;
            srv = r;
            sport = key.rport;
        } else {
            cli = r;
            srv = ip;
            sport = key.lport;
        }
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("kind", "http");
        rec.put("ts", t0);
        rec.put("role", role);
        rec.put("src_ip", cli);
        rec.put("dst_ip", srv);
        rec.put("dst_port", (long) sport);
        rec.put("method", method);
        rec.put("path", path);
        rec.put("status", status);
        rec.put("latency_ms", Util.round(ms, 3));
        rec.put("error", error);
        rec.put("observer", service);
        sink.accept(rec);
    }

    static int ipToInt(String ip) {
        String[] p = ip.split("\\.");
        return (Integer.parseInt(p[0]) << 24) | (Integer.parseInt(p[1]) << 16) | (Integer.parseInt(p[2]) << 8) | Integer.parseInt(p[3]);
    }

    static String intToIp(int v) {
        return ((v >>> 24) & 0xff) + "." + ((v >>> 16) & 0xff) + "." + ((v >>> 8) & 0xff) + "." + (v & 0xff);
    }

    // ===================================================== /proc/<pid>/net/tcp
    /** Result of {@link #readTcpTable}. */
    record TcpTable(Set<Integer> listen, List<String[]> established /* lip, lport, rip, rport */) {
    }

    /** Parses /proc/<pid>/net/tcp{,6} of the container netns (visible because the agent runs with pid: host). */
    static TcpTable readTcpTable(long pid) {
        Set<Integer> listen = new HashSet<>();
        List<String[]> est = new ArrayList<>();
        for (String fn : new String[] {"tcp", "tcp6"}) {
            String txt = Util.read(Resources.PROC_ROOT + "/" + pid + "/net/" + fn);
            if (txt == null) continue;
            String[] lines = txt.split("\n");
            for (int i = 1; i < lines.length; i++) {
                String[] p = lines[i].trim().split("\\s+");
                if (p.length < 4) continue;
                String[] l = p[1].split(":"), r = p[2].split(":");
                String st = p[3];
                int lport = Integer.parseInt(l[1], 16), rport = Integer.parseInt(r[1], 16);
                if (st.equals("0A")) {
                    String lip = l[0].equals("00000000000000000000000001000000") ? "::1" : hexIp(l[0]);
                    if (lip != null && (lip.startsWith("127.") || lip.equals("::1"))) {
                        continue; // loopback-only listener (e.g. Docker embedded DNS 127.0.0.11) is not a service port
                    }
                    listen.add(lport);
                } else if (st.equals("01")) {
                    String lip = hexIp(l[0]), rip = hexIp(r[0]);
                    if (lip != null && rip != null) est.add(new String[] {lip, String.valueOf(lport), rip, String.valueOf(rport)});
                }
            }
        }
        return new TcpTable(listen, est);
    }

    private static String hexIp(String h) {
        try {
            String x = null;
            if (h.length() == 8) x = h;
            else if (h.length() == 32 && h.startsWith("0000000000000000FFFF0000")) x = h.substring(24);
            if (x == null) return null;
            long v = Long.parseLong(x, 16); // little-endian dump of the network-order address
            return (v & 0xff) + "." + ((v >> 8) & 0xff) + "." + ((v >> 16) & 0xff) + "." + ((v >> 24) & 0xff);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static List<Integer> sorted(Set<Integer> s) {
        List<Integer> l = new ArrayList<>(s);
        Collections.sort(l);
        return l;
    }
}
