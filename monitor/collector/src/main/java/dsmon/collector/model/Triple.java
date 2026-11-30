package dsmon.collector.model;

/** (src, dst, port) key of pooled TCP connections. */
public record Triple(String src, String dst, int port) {
}
