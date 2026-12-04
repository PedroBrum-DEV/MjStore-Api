package br.com.mjstore;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Leitura tipada de linhas do banco e de JSON. */
public final class Rows {
    private Rows() {}
    public static String s(Map<String, Object> r, String k) { Object v = r == null ? null : r.get(k); return v == null ? null : v.toString(); }
    public static long l(Map<String, Object> r, String k) { Object v = r.get(k); return v == null ? 0 : ((Number) v).longValue(); }
    public static int i(Map<String, Object> r, String k) { return (int) l(r, k); }
    public static boolean b(Map<String, Object> r, String k) { Object v = r.get(k); return v instanceof Boolean x && x; }
    public static BigDecimal d(Map<String, Object> r, String k) { Object v = r.get(k); return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString()); }
    public static Instant t(Map<String, Object> r, String k) { return (Instant) r.get(k); }
    @SuppressWarnings("unchecked") public static Map<String, Object> m(Map<String, Object> r, String k) { Object v = r.get(k); return v instanceof Map ? (Map<String, Object>) v : Map.of(); }
    @SuppressWarnings("unchecked") public static List<Object> a(Map<String, Object> r, String k) { Object v = r.get(k); return v instanceof List ? (List<Object>) v : List.of(); }
    public static BigDecimal reais(BigDecimal v) { return v.setScale(2, RoundingMode.HALF_UP); }
}
