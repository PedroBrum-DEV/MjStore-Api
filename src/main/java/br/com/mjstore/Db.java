package br.com.mjstore;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.postgresql.util.PGobject;

import java.net.URI;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public final class Db implements Sql, AutoCloseable {
    public static final class DbException extends RuntimeException {
        public final String estado;
        DbException(SQLException e) { super(e.getMessage(), e); this.estado = e.getSQLState(); }
        public boolean duplicado() { return "23505".equals(estado); }
    }

    private final HikariDataSource ds;
    public final String jdbcUrl, usuario, senha;

    public Db(Config c) {
        String url = c.get("JDBC_URL", ""), user = c.get("DB_USER", ""), pass = c.get("DB_PASSWORD", "");
        if (url.isEmpty()) {  // DATABASE_URL no formato postgres://usuario:senha@host:porta/banco?sslmode=require
            URI u = URI.create(c.get("DATABASE_URL", "postgres://postgres@localhost:5432/mjstore").replaceFirst("^postgres(ql)?://", "http://"));
            String[] ui = u.getUserInfo() == null ? new String[]{"postgres"} : u.getUserInfo().split(":", 2);
            user = java.net.URLDecoder.decode(ui[0], java.nio.charset.StandardCharsets.UTF_8);
            pass = ui.length > 1 ? java.net.URLDecoder.decode(ui[1], java.nio.charset.StandardCharsets.UTF_8) : "";
            url = "jdbc:postgresql://" + u.getHost() + ":" + (u.getPort() < 0 ? 5432 : u.getPort()) + u.getPath() + (u.getQuery() == null ? "" : "?" + u.getQuery());
        }
        this.jdbcUrl = url; this.usuario = user; this.senha = pass;
        HikariConfig h = new HikariConfig();
        h.setJdbcUrl(url); h.setUsername(user); h.setPassword(pass);
        h.setMaximumPoolSize(c.num("DB_POOL", 10)); h.setConnectionTimeout(8000); h.setPoolName("mjstore");
        h.addDataSourceProperty("ApplicationName", "mjstore-backend");
        ds = new HikariDataSource(h);
    }

    @Override public List<Map<String, Object>> q(String sql, Object... p) { try (Connection c = ds.getConnection()) { return Exec.q(c, sql, p); } catch (SQLException e) { throw new DbException(e); } }
    @Override public int u(String sql, Object... p) { try (Connection c = ds.getConnection()) { return Exec.u(c, sql, p); } catch (SQLException e) { throw new DbException(e); } }

    /** Transação: tudo ou nada. Qualquer exceção desfaz. */
    public <T> T tx(Function<Sql, T> fn) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try { T r = fn.apply(new Tx(c)); c.commit(); return r; }
            catch (Throwable e) { try { c.rollback(); } catch (SQLException ignore) {} throw e; }
        } catch (SQLException e) { throw new DbException(e); }
    }
    public Connection conexao() throws SQLException { return ds.getConnection(); }
    public boolean ping() { try { return q("select 1 as x").size() == 1; } catch (RuntimeException e) { return false; } }
    @Override public void close() { ds.close(); }

    private record Tx(Connection c) implements Sql {
        @Override public List<Map<String, Object>> q(String sql, Object... p) { try { return Exec.q(c, sql, p); } catch (SQLException e) { throw new DbException(e); } }
        @Override public int u(String sql, Object... p) { try { return Exec.u(c, sql, p); } catch (SQLException e) { throw new DbException(e); } }
    }

    static final class Exec {
        static void bind(PreparedStatement ps, Object[] p) throws SQLException {
            for (int i = 0; i < p.length; i++) {
                Object v = p[i];
                if (v == null) ps.setObject(i + 1, null);
                else if (v instanceof Instant t) ps.setObject(i + 1, OffsetDateTime.ofInstant(t, ZoneOffset.UTC));
                else if (v instanceof LocalDate d) ps.setObject(i + 1, d);
                else if (v instanceof Json.Jsonb j) { PGobject o = new PGobject(); o.setType("jsonb"); o.setValue(Json.str(j.valor())); ps.setObject(i + 1, o); }
                else if (v instanceof byte[] b) ps.setBytes(i + 1, b);
                else ps.setObject(i + 1, v);
            }
        }
        static List<Map<String, Object>> q(Connection c, String sql, Object[] p) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bind(ps, p);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= n; i++) row.put(md.getColumnLabel(i).toLowerCase(), conv(rs.getObject(i)));
                        out.add(row);
                    }
                    return out;
                }
            }
        }
        static int u(Connection c, String sql, Object[] p) throws SQLException { try (PreparedStatement ps = c.prepareStatement(sql)) { bind(ps, p); return ps.executeUpdate(); } }
        static Object conv(Object v) {
            if (v instanceof Timestamp t) return t.toInstant();
            if (v instanceof java.sql.Date d) return d.toLocalDate();
            if (v instanceof OffsetDateTime o) return o.toInstant();
            if (v instanceof PGobject o) { String t = o.getType(); return ("json".equals(t) || "jsonb".equals(t)) && o.getValue() != null ? Json.parse(o.getValue()) : o.getValue(); }
            return v;
        }
    }
}
