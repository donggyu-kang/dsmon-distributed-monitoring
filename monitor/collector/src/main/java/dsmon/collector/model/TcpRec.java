package dsmon.collector.model;

import java.util.Arrays;
import java.util.List;

/** normalized tcp handshake event (ts, src, dst, port, result, rtt_ms) */
public record TcpRec(double ts, String src, String dst, int port, String result, Double rtt) {
    public List<Object> toList() {
        return Arrays.asList(ts, src, dst, port, result, rtt);
    }
}
