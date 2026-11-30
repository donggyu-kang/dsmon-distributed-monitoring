package dsmon.collector.model;

import java.util.Arrays;
import java.util.List;

/** normalized http exchange (ts, src, dst, endpoint, status, latency_ms, err) */
public record HttpRec(double ts, String src, String dst, String ep, int status, double lat, String err) {
    public List<Object> toList() {
        return Arrays.asList(ts, src, dst, ep, status, lat, err);
    }
}
