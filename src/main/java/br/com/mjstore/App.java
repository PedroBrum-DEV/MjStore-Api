package br.com.mjstore;

import br.com.mjstore.dominio.*;
import br.com.mjstore.http.Limite;
import br.com.mjstore.http.Web;
import br.com.mjstore.rotas.Rotas;
import br.com.mjstore.seg.Cripto;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * MjStore backend. Comandos:
 *   (sem argumento) ou "servir"                              inicia a API
 *   criar-admin <email> <nome>                                cria um administrador (a senha é pedida no terminal)
 *   backup                                                   faz um backup agora
 *   restaurar-teste <arquivo> <jdbc> <usuario> <senha>        restaura um backup num banco de TESTE e confere
 */
public final class App {
    /** Tudo o que sobe junto. Os testes usam esta classe para iniciar e parar o servidor. */
    public static final class Servico implements AutoCloseable {
        public Db db; public Web web; public int porta; public Tokens tokens; public Admins admins; public Clientes clientes; public Catalogo catalogo; public Pedidos pedidos;
        public Emails emails; public Lgpd lgpd; public Backup backup; public Ajustes ajustes; public Limite limite;
        private ScheduledExecutorService agenda;
        @Override public void close() { if (agenda != null) agenda.shutdownNow(); if (web != null) web.parar(); if (db != null) db.close(); }
    }

    public static Servico iniciar(Config cfg, boolean tarefas) throws Exception {
        cfg.validarProducao();
        Servico s = new Servico();
        s.db = new Db(cfg);
        Migrator.rodar(s.db);
        byte[] chave = Cripto.chave(cfg.get("APP_ENC_KEY", java.util.Base64.getEncoder().encodeToString(new byte[32])));
        if (!cfg.has("APP_ENC_KEY")) Log.warn("chave_de_desenvolvimento", "aviso", "APP_ENC_KEY ausente: usando chave fraca de desenvolvimento");
        s.limite = new Limite(s.db);
        s.ajustes = new Ajustes(s.db); s.emails = new Emails(cfg, s.db);
        s.tokens = new Tokens(cfg, s.db);
        Frete frete = new Frete(cfg);
        s.catalogo = new Catalogo(s.db); s.pedidos = new Pedidos(cfg, s.db, frete, s.ajustes, s.emails);
        s.admins = new Admins(cfg, s.db, s.tokens, chave, s.emails); s.admins.bootstrap();
        s.clientes = new Clientes(cfg, s.db, s.tokens, s.emails, s.pedidos);
        s.lgpd = new Lgpd(s.db, s.ajustes, s.emails); s.backup = new Backup(cfg, s.db);
        s.web = new Web(cfg, s.tokens, s.limite::excedeu, new Erros(cfg));
        Rotas.registrar(s.web, cfg, s.db, s.tokens, s.admins, s.clientes, s.catalogo, s.pedidos, frete, s.ajustes, new Rastreio(cfg), s.lgpd, new Relatorios(s.db), s.backup);
        s.porta = s.web.iniciar(cfg.porta());
        if (tarefas) agendar(cfg, s);
        Log.info("servidor_iniciado", "porta", s.porta, "ambiente", cfg.get("APP_ENV", "dev"));
        return s;
    }

    private static void agendar(Config cfg, Servico s) {
        s.agenda = Executors.newScheduledThreadPool(2);
        Runnable emails = () -> seguro("emails", () -> s.emails.processar());
        s.agenda.scheduleWithFixedDelay(emails, 10, 15, TimeUnit.SECONDS);
        s.agenda.scheduleWithFixedDelay(() -> seguro("expirar_pedidos", () -> { int n = s.pedidos.expirar(); if (n > 0) Log.info("pedidos_expirados", "qtd", n); }), 1, 10, TimeUnit.MINUTES);
        s.agenda.scheduleAtFixedRate(() -> seguro("manutencao", s.lgpd::manutencao), 2, 24 * 60, TimeUnit.MINUTES);
        if (s.backup.ativo()) {
            int hora = cfg.num("BACKUP_HORA", 6);   // em UTC (6 = 03:00 em Brasília)
            ZonedDateTime agora = ZonedDateTime.now(ZoneOffset.UTC), alvo = agora.withHour(hora).withMinute(0).withSecond(0).withNano(0);
            if (!alvo.isAfter(agora)) alvo = alvo.plusDays(1);
            s.agenda.scheduleAtFixedRate(() -> seguro("backup", s.backup::executar), Duration.between(agora, alvo).toSeconds(), 24 * 3600, TimeUnit.SECONDS);
            Log.info("backup_agendado", "proximo", alvo.toInstant().toString());
        } else Log.warn("backup_desligado", "aviso", "defina BACKUP_DIR e BACKUP_KEY");
    }
    private static void seguro(String nome, Runnable r) { try { r.run(); } catch (Throwable t) { Log.erro("tarefa_falhou", t, "tarefa", nome); } }

    public static void main(String[] args) throws Exception {
        Config cfg = Config.fromEnv();
        String cmd = args.length > 0 ? args[0] : "servir";
        switch (cmd) {
            case "servir" -> { Servico s = iniciar(cfg, true); Runtime.getRuntime().addShutdownHook(new Thread(s::close)); Thread.currentThread().join(); }
            case "criar-admin" -> {
                if (args.length < 3) { System.err.println("Uso: criar-admin <email> <nome>"); System.exit(2); }
                java.io.Console con = System.console(); String senha = con != null ? new String(con.readPassword("Senha (12+ caracteres): ")) : System.getenv("ADMIN_SENHA");
                if (senha == null) { System.err.println("Sem terminal: defina ADMIN_SENHA no ambiente."); System.exit(2); }
                try (Db db = new Db(cfg)) { Migrator.rodar(db); var t = new Tokens(cfg, db);
                    new Admins(cfg, db, t, Cripto.chave(cfg.get("APP_ENC_KEY", java.util.Base64.getEncoder().encodeToString(new byte[32])))).criar(null, "cli", args[1], args[2], senha);
                    System.out.println("Administrador criado. No primeiro login, cadastre o autenticador (QR Code)."); }
            }
            case "backup" -> { try (Db db = new Db(cfg)) { System.out.println(new Backup(cfg, db).executar()); } }
            case "restaurar-teste" -> {
                if (args.length < 5) { System.err.println("Uso: restaurar-teste <arquivo> <jdbc-destino> <usuario> <senha>"); System.exit(2); }
                try (Db db = new Db(cfg)) { System.exit(Backup.restaurarTeste(cfg, Path.of(args[1]), args[2], args[3], args[4], db)); }
            }
            default -> { System.err.println("Comando desconhecido: " + cmd); System.exit(2); }
        }
    }
}
