package dsmon.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/**
 * Minimal Docker Engine API client over the UNIX socket.
 * Plain HTTP/1.1 written by hand on a java.nio SocketChannel (Java 16+ UNIX domain sockets), read-only GETs.
 */
final class DockerApi {
    static final String DOCKER_SOCK = "/var/run/docker.sock";
    private static final ObjectMapper M = new ObjectMapper();
    private final String sockPath;

    DockerApi() {
        this(DOCKER_SOCK);
    }

    DockerApi(String sockPath) {
        this.sockPath = sockPath;
    }

    JsonNode listContainers(boolean all) throws IOException {
        return get("/containers/json?all=" + (all ? "1" : "0"));
    }

    JsonNode inspect(String cid) throws IOException {
        return get("/containers/" + cid + "/json");
    }

    private JsonNode get(String path) throws IOException {
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            ch.connect(UnixDomainSocketAddress.of(sockPath));
            String req = "GET " + path + " HTTP/1.1\r\nHost: localhost\r\nAccept: application/json\r\n"
                + "Connection: close\r\n\r\n";
            ByteBuffer rb = ByteBuffer.wrap(req.getBytes(StandardCharsets.US_ASCII));
            while (rb.hasRemaining()) ch.write(rb);
            ByteArrayOutputStream raw = new ByteArrayOutputStream(64 * 1024);
            ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
            while (ch.read(buf) >= 0) {
                raw.write(buf.array(), 0, buf.position());
                buf.clear();
            }
            return parse(path, raw.toByteArray());
        }
    }

    private static JsonNode parse(String path, byte[] b) throws IOException {
        int he = indexOf(b, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII), 0);
        if (he < 0) throw new IOException("docker api " + path + ": malformed response");
        String head = new String(b, 0, he, StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        boolean chunked = false;
        for (String l : lines) {
            String ll = l.toLowerCase();
            if (ll.startsWith("transfer-encoding:") && ll.contains("chunked")) chunked = true;
        }
        byte[] body;
        int off = he + 4;
        if (chunked) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] crlf = "\r\n".getBytes(StandardCharsets.US_ASCII);
            while (off < b.length) {
                int le = indexOf(b, crlf, off);
                if (le < 0) break;
                int size = Integer.parseInt(new String(b, off, le - off, StandardCharsets.US_ASCII).split(";")[0].trim(), 16);
                if (size == 0) break;
                out.write(b, le + 2, size);
                off = le + 2 + size + 2;
            }
            body = out.toByteArray();
        } else {
            body = java.util.Arrays.copyOfRange(b, off, b.length);
        }
        if (status >= 300) {
            throw new IOException("docker api " + path + " -> " + status + ": "
                + new String(body, 0, Math.min(200, body.length), StandardCharsets.UTF_8));
        }
        return M.readTree(body);
    }

    private static int indexOf(byte[] a, byte[] p, int from) {
        outer:
        for (int i = from; i <= a.length - p.length; i++) {
            for (int j = 0; j < p.length; j++) if (a[i + j] != p[j]) continue outer;
            return i;
        }
        return -1;
    }
}
