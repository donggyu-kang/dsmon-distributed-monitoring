package dsmon.collector.model;

/** pooled connection counter: {first_seen, count, last_seen} */
public class Conn {
    public double firstSeen;
    public double lastSeen;
    public long count;

    public Conn(double firstSeen) {
        this.firstSeen = firstSeen;
    }

    public Conn copy() {
        Conn c = new Conn(firstSeen);
        c.lastSeen = lastSeen;
        c.count = count;
        return c;
    }
}
