package br.com.mjstore;

import java.util.List;
import java.util.Map;

/** Acesso ao banco. Só consultas parametrizadas: nunca concatene valores no SQL. */
public interface Sql {
    List<Map<String, Object>> q(String sql, Object... p);
    int u(String sql, Object... p);
    default Map<String, Object> one(String sql, Object... p) { var r = q(sql, p); return r.isEmpty() ? null : r.get(0); }
}
