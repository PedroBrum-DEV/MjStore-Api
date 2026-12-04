package br.com.mjstore.http;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Validação de entrada. Tudo que vem do cliente passa por aqui antes de ser usado. */
public final class Val {
    private Val() {}
    public static final Pattern EMAIL = Pattern.compile("^[^\\s@]{1,64}@[^\\s@]{1,190}\\.[^\\s@.]{2,}$");

    public static String txt(Map<String, Object> m, String k, int min, int max) {
        Object v = m.get(k);
        if (v != null && !(v instanceof String)) throw ApiError.invalido("Campo \"" + k + "\" inválido.");
        String s = v == null ? "" : ((String) v).strip().replaceAll("\\p{Cntrl}", "");
        if (s.length() < min) throw ApiError.invalido(min == 1 || min == 0 && max == 0 ? "Campo \"" + k + "\" é obrigatório." : "Campo \"" + k + "\" muito curto.");
        if (s.length() > max) throw ApiError.invalido("Campo \"" + k + "\" muito longo.");
        return s;
    }
    public static String opt(Map<String, Object> m, String k, int max) { return txt(m, k, 0, max); }
    public static String email(Map<String, Object> m, String k) {
        String e = txt(m, k, 3, 254).toLowerCase();
        if (!EMAIL.matcher(e).matches()) throw ApiError.invalido("E-mail inválido.");
        return e;
    }
    public static String digitos(Map<String, Object> m, String k, int min, int max) {
        String d = txt(m, k, min, 40).replaceAll("\\D", "");
        if (d.length() < min || d.length() > max) throw ApiError.invalido("Campo \"" + k + "\" inválido.");
        return d;
    }
    public static int inteiro(Map<String, Object> m, String k, int min, int max) {
        Object v = m.get(k);
        if (!(v instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) throw ApiError.invalido("Campo \"" + k + "\" precisa ser inteiro.");
        long x = n.longValue(); if (x < min || x > max) throw ApiError.invalido("Campo \"" + k + "\" fora do limite.");
        return (int) x;
    }
    public static BigDecimal dinheiro(Map<String, Object> m, String k, double min, double max) {
        Object v = m.get(k);
        if (!(v instanceof Number n)) throw ApiError.invalido("Campo \"" + k + "\" precisa ser número.");
        BigDecimal d = new BigDecimal(n.toString()).setScale(2, java.math.RoundingMode.HALF_UP);
        if (d.doubleValue() < min || d.doubleValue() > max) throw ApiError.invalido("Campo \"" + k + "\" fora do limite.");
        return d;
    }
    public static boolean bool(Map<String, Object> m, String k, boolean padrao) { Object v = m.get(k); return v instanceof Boolean b ? b : padrao; }
    @SuppressWarnings("unchecked") public static Map<String, Object> obj(Map<String, Object> m, String k) {
        Object v = m.get(k); if (!(v instanceof Map)) throw ApiError.invalido("Campo \"" + k + "\" é obrigatório."); return (Map<String, Object>) v;
    }
    @SuppressWarnings("unchecked") public static List<Map<String, Object>> lista(Map<String, Object> m, String k, int min, int max) {
        Object v = m.get(k);
        if (!(v instanceof List<?> l) || l.size() < min || l.size() > max) throw ApiError.invalido("Campo \"" + k + "\" inválido.");
        for (Object o : l) if (!(o instanceof Map)) throw ApiError.invalido("Campo \"" + k + "\" inválido.");
        return (List<Map<String, Object>>) v;
    }
    public static <T extends Enum<T>> String um(String valor, String... permitidos) {
        for (String p : permitidos) if (p.equals(valor)) return valor;
        throw ApiError.invalido("Valor inválido: " + valor);
    }
}
