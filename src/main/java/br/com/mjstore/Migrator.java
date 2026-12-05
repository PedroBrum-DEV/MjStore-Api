package br.com.mjstore;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;

/** Aplica db/migration/*.sql em ordem, uma vez cada. Migração já aplicada não pode ser editada (checksum). */
public final class Migrator {
    private static final List<String> ARQUIVOS = List.of("V1__base.sql", "V2__catalogo_inicial.sql", "V3__seed_config.sql", "V4__fechar_api_do_supabase.sql", "V5__estoque_por_tamanho.sql", "V6__cupons_resgatados.sql");

    public static void rodar(Db db) {
        try (Connection c = db.conexao()) {
            c.setAutoCommit(true);
            try (Statement st = c.createStatement()) {
                st.execute("select pg_advisory_lock(727274)");  // só uma instância migra por vez
                try {
                    st.execute("create table if not exists schema_migracoes (versao text primary key, checksum text not null, aplicado timestamptz not null default now())");
                    for (String f : ARQUIVOS) {
                        String sql; try (InputStream in = Migrator.class.getResourceAsStream("/db/migration/" + f)) {
                            if (in == null) throw new IllegalStateException("Migração ausente: " + f);
                            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        }
                        String ck = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8)));
                        var ja = db.one("select checksum from schema_migracoes where versao = ?", f);
                        if (ja != null) {
                            if (!ck.equals(ja.get("checksum"))) throw new IllegalStateException("Migração " + f + " foi alterada depois de aplicada. Crie uma nova.");
                            continue;
                        }
                        c.setAutoCommit(false);
                        try { st.execute(sql); st.execute("insert into schema_migracoes(versao, checksum) values ('" + f + "', '" + ck + "')"); c.commit(); }
                        catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
                        Log.info("migracao_aplicada", "arquivo", f);
                    }
                } finally { st.execute("select pg_advisory_unlock(727274)"); }
            }
        } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new IllegalStateException("Falha na migração: " + e.getMessage(), e); }
    }
}
