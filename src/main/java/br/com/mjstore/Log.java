package br.com.mjstore;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Log em JSON, uma linha por evento. Nunca registre senha, token, CPF, e-mail inteiro ou corpo de requisição. */
public final class Log {
    private Log() {}
    public static void info(String ev, Object... kv) { emit("INFO", ev, kv); }
    public static void warn(String ev, Object... kv) { emit("WARN", ev, kv); }
    public static void erro(String ev, Throwable t, Object... kv) {
        Object[] x = new Object[kv.length + 2]; System.arraycopy(kv, 0, x, 0, kv.length);
        x[kv.length] = "erro"; x[kv.length + 1] = t == null ? "" : t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()).replaceAll("[\\r\\n]+", " ");
        emit("ERROR", ev, x);
    }
    private static void emit(String nivel, String ev, Object[] kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", Instant.now().toString()); m.put("nivel", nivel); m.put("ev", ev);
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        System.out.println(Json.str(m));
    }
    /** a***@dominio.com: para logs e auditoria sem expor o e-mail completo. */
    public static String mascararEmail(String e) {
        if (e == null) return ""; int a = e.indexOf('@'); return a <= 1 ? "***" : e.charAt(0) + "***" + e.substring(a);
    }
}
