package dsmon.agent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;

/** Small helpers (rounding, epoch time, env defaults, file reads). */
final class Util {
    private Util() {
    }

    static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null ? d : v;
    }

    static double envD(String k, double d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : Double.parseDouble(v.trim());
    }

    /** time.time() */
    static double now() {
        java.time.Instant i = java.time.Instant.now();
        return i.getEpochSecond() + i.getNano() / 1e9;
    }

    /** round(x, n): exact decimal expansion of the double, half-even. */
    static double round(double x, int n) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return x;
        return new BigDecimal(x).setScale(n, RoundingMode.HALF_EVEN).doubleValue();
    }

    static String read(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (Exception e) {
            return null;
        }
    }

    static String read(String path, String dflt) {
        String s = read(path);
        return s == null ? dflt : s;
    }
}
