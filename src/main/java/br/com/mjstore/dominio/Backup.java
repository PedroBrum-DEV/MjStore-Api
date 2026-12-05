package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;
import br.com.mjstore.seg.Cripto;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Backup do banco: pg_dump (formato custom) → criptografado com AES-256-GCM → arquivo em BACKUP_DIR.
 * Guarda os últimos BACKUP_RETENCAO_DIAS dias (mínimo de 3 arquivos). Copie a pasta para fora do servidor (outro provedor).
 * Restaurar: java -jar mjstore-backend.jar restaurar-teste <arquivo> <jdbc-destino> <usuario> <senha>
 */
public final class Backup {
    private final Config cfg; private final Db db;
    public Backup(Config cfg, Db db) { this.cfg = cfg; this.db = db; }
    public boolean ativo() { return cfg.has("BACKUP_DIR") && cfg.has("BACKUP_KEY"); }

    record Conexao(String host, int porta, String banco, String usuario, String senha, String ssl) {
        static Conexao de(String jdbc, String usuario, String senha) {
            URI u = URI.create(jdbc.substring(5));   // tira "jdbc:"
            String ssl = null; if (u.getQuery() != null) for (String p : u.getQuery().split("&")) if (p.startsWith("sslmode=")) ssl = p.substring(8);
            return new Conexao(u.getHost(), u.getPort() < 0 ? 5432 : u.getPort(), u.getPath().substring(1), usuario, senha, ssl);
        }
        List<String> args() { return List.of("-h", host, "-p", String.valueOf(porta), "-U", usuario, "-d", banco); }
        void ambiente(ProcessBuilder pb) { pb.environment().put("PGPASSWORD", senha == null ? "" : senha); if (ssl != null) pb.environment().put("PGSSLMODE", ssl); }
    }

    public Map<String, Object> executar() {
        if (!ativo()) throw new IllegalStateException("Backup não configurado (BACKUP_DIR e BACKUP_KEY).");
        Path dir = Path.of(cfg.get("BACKUP_DIR", "")); Path destino = null;
        try {
            Files.createDirectories(dir);
            byte[] chave = Cripto.chave(cfg.get("BACKUP_KEY", ""));
            String nome = "mjstore-" + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now()) + ".dump.enc";
            Path tmp = dir.resolve(nome + ".parcial"); destino = dir.resolve(nome);
            Conexao c = Conexao.de(db.jdbcUrl, db.usuario, db.senha);
            List<String> cmd = new ArrayList<>(List.of(cfg.get("PG_DUMP_PATH", "pg_dump"), "--format=custom", "--no-owner", "--no-privileges", "--schema=public")); cmd.addAll(c.args());
            ProcessBuilder pb = new ProcessBuilder(cmd); c.ambiente(pb);
            Process p = pb.start();
            StringBuilder err = new StringBuilder(); Thread t = Thread.ofVirtual().start(() -> { try (var r = new BufferedReader(new InputStreamReader(p.getErrorStream()))) { String l; while ((l = r.readLine()) != null && err.length() < 2000) err.append(l).append(' '); } catch (IOException ignore) {} });
            try (InputStream in = p.getInputStream(); OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) { Cripto.cifrarFluxo(in, out, chave); }
            int code = p.waitFor(); t.join(2000);
            if (code != 0) { Files.deleteIfExists(tmp); throw new IOException("pg_dump terminou com erro " + code + ": " + err); }
            Files.move(tmp, destino, StandardCopyOption.ATOMIC_MOVE);
            long bytes = Files.size(destino);
            db.u("insert into backups_log (arquivo, bytes, ok) values (?, ?, true)", nome, bytes);
            limpar(dir);
            Log.info("backup_ok", "arquivo", nome, "bytes", bytes);
            return Map.of("arquivo", nome, "bytes", bytes);
        } catch (Exception e) {
            try { db.u("insert into backups_log (arquivo, ok, erro) values (?, false, ?)", destino == null ? null : destino.getFileName().toString(), String.valueOf(e.getMessage()).substring(0, Math.min(400, String.valueOf(e.getMessage()).length()))); } catch (RuntimeException ignore) {}
            Log.erro("backup_falhou", e);
            throw new IllegalStateException("Backup falhou: " + e.getMessage(), e);
        }
    }
    private void limpar(Path dir) throws IOException {
        int dias = cfg.num("BACKUP_RETENCAO_DIAS", 30);
        List<Path> arqs; try (var s = Files.list(dir)) { arqs = s.filter(f -> f.getFileName().toString().matches("mjstore-.*\\.dump\\.enc")).sorted(Comparator.comparing((Path f) -> f.getFileName().toString()).reversed()).toList(); }
        Instant limite = Instant.now().minus(Duration.ofDays(dias));
        for (int i = 3; i < arqs.size(); i++) if (Files.getLastModifiedTime(arqs.get(i)).toInstant().isBefore(limite)) Files.deleteIfExists(arqs.get(i));
    }

    /**
     * Teste de restauração: decifra o backup, restaura num banco de TESTE e compara a contagem de linhas com o banco atual.
     * É a única prova de que o backup serve. Nunca aponte o destino para o banco de produção.
     */
    public static int restaurarTeste(Config cfg, Path arquivo, String jdbcDestino, String usuario, String senha, Db origem) throws Exception {
        byte[] chave = Cripto.chave(cfg.get("BACKUP_KEY", ""));
        Conexao dest = Conexao.de(jdbcDestino, usuario, senha), orig = Conexao.de(origem.jdbcUrl, origem.usuario, origem.senha);
        if (dest.host().equals(orig.host()) && dest.porta() == orig.porta() && dest.banco().equals(orig.banco())) throw new IllegalArgumentException("O destino é o banco de produção. Use um banco de TESTE vazio.");
        Path plano = Files.createTempFile("mjstore-restore", ".dump");
        try {
            try (InputStream in = new BufferedInputStream(Files.newInputStream(arquivo)); OutputStream out = Files.newOutputStream(plano)) { Cripto.decifrarFluxo(in, out, chave); }
            System.out.println("1/3 backup decifrado (assinatura e integridade ok)");
            List<String> cmd = new ArrayList<>(List.of(cfg.get("PG_RESTORE_PATH", "pg_restore"), "--no-owner", "--no-privileges", "--clean", "--if-exists", "--exit-on-error")); cmd.addAll(dest.args()); cmd.add(plano.toString());
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true); dest.ambiente(pb);
            Process p = pb.start(); String saida = new String(p.getInputStream().readAllBytes());
            if (p.waitFor() != 0) { System.out.println("FALHA ao restaurar:\n" + saida); return 1; }
            System.out.println("2/3 restauração concluída");
            Properties pr = new Properties(); pr.setProperty("user", usuario); pr.setProperty("password", senha == null ? "" : senha);
            int diferencas = 0;
            try (Connection2 c = new Connection2(jdbcDestino, pr)) {
                for (String tab : List.of("produtos", "estoque", "estoque_tam", "pedidos", "itens_pedido", "clientes", "usuarios_admin", "cupons", "auditoria")) {
                    long a = origem.one("select count(*) as n from " + tab) .get("n") instanceof Number n ? n.longValue() : -1, b = c.contar(tab);
                    boolean ok = b >= 0 && b <= a + 0 && (a - b) <= Math.max(5, a / 100);   // pode ter havido gravações depois do backup; diferença pequena é normal
                    System.out.printf("   %-16s original=%d restaurado=%d %s%n", tab, a, b, ok ? "ok" : "DIFERENTE");
                    if (!ok) diferencas++;
                }
            }
            System.out.println(diferencas == 0 ? "3/3 TESTE DE RESTAURAÇÃO APROVADO" : "3/3 REPROVADO: " + diferencas + " tabela(s) diferente(s)");
            return diferencas == 0 ? 0 : 2;
        } finally { Files.deleteIfExists(plano); }
    }

    /** Conexão JDBC mínima só para contar linhas no banco de teste. */
    private static final class Connection2 implements AutoCloseable {
        private final java.sql.Connection c;
        Connection2(String url, Properties p) throws java.sql.SQLException { c = java.sql.DriverManager.getConnection(url, p); }
        long contar(String tab) { try (var st = c.createStatement(); var rs = st.executeQuery("select count(*) from " + tab)) { rs.next(); return rs.getLong(1); } catch (java.sql.SQLException e) { return -1; } }
        @Override public void close() throws java.sql.SQLException { c.close(); }
    }
}
