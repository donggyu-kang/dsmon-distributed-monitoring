package dsmon.collector.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small language helpers: env, percentile, rounding, formatting, truthiness. */
public final class Lang {
    private Lang() {
    }

    public static double now() {
        Instant i = Instant.now();
        return i.getEpochSecond() + i.getNano() / 1e9;
    }

    public static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null ? d : v;
    }

    public static double envD(String k, double d) {
        String v = System.getenv(k);
        return v == null ? d : Double.parseDouble(v);
    }

    public static int envI(String k, int d) {
        String v = System.getenv(k);
        return v == null ? d : Integer.parseInt(v);
    }

    /** linear-interpolated percentile (store.pct) */
    public static Double pct(Collection<Double> values, double q) {
        if (values == null || values.isEmpty()) return null;
        List<Double> s = new ArrayList<>(values);
        Collections.sort(s);
        double k = (s.size() - 1) * q;
        int f = (int) k;
        int c = Math.min(f + 1, s.size() - 1);
        return s.get(f) + (s.get(c) - s.get(f)) * (k - f);
    }

    /** round(x, n): correctly rounded, ties to even on the exact binary value */
    public static double round(double x, int n) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return x;
        return new BigDecimal(x).setScale(n, RoundingMode.HALF_EVEN).doubleValue();
    }

    public static Double round(Double x, int n) {
        return x == null ? null : round(x.doubleValue(), n);
    }

    /** fixed-point format with n decimals */
    public static String fmt(double x, int n) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return Double.toString(x);
        return new BigDecimal(x).setScale(n, RoundingMode.HALF_EVEN).toPlainString();
    }

    public static boolean truthy(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.doubleValue() != 0;
        if (o instanceof CharSequence s) return s.length() > 0;
        if (o instanceof Collection<?> c) return !c.isEmpty();
        if (o instanceof Map<?, ?> m) return !m.isEmpty();
        return true;
    }

    /** value of a number-ish json field, null when absent */
    public static Double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    public static double numOr(Object o, double d) {
        return o instanceof Number n ? n.doubleValue() : d;
    }

    /** text form of a json value used in evidence strings (None / True / False) */
    public static String str(Object o) {
        if (o == null) return "None";
        if (o instanceof Boolean b) return b ? "True" : "False";
        return String.valueOf(o);
    }

    public static void inc(Map<String, Integer> m, String k) {
        m.merge(k, 1, Integer::sum);
    }

    /** Counter.most_common(n): count desc, ties by first insertion; returns [[key, count], ...] */
    public static List<List<Object>> mostCommon(Map<String, Integer> m, int n) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(m.entrySet());
        es.sort((x, y) -> Integer.compare(y.getValue(), x.getValue())); // stable
        List<List<Object>> out = new ArrayList<>();
        for (int i = 0; i < Math.min(n, es.size()); i++) {
            out.add(new ArrayList<>(List.of(es.get(i).getKey(), es.get(i).getValue())));
        }
        return out;
    }

    /** ordered dict literal: kv("a", 1, "b", 2) */
    public static Map<String, Object> kv(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
