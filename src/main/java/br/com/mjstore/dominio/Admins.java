package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.http.Auditoria;
import br.com.mjstore.http.Principal;
import br.com.mjstore.seg.Cripto;
import br.com.mjstore.seg.Senhas;
import br.com.mjstore.seg.Totp;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Login do administrador: senha + código do app autenticador (obrigatório), bloqueio por tentativas e códigos de recuperação. */
public final class Admins {
    private static final int MAX_FALHAS = 5; private static final long BLOQUEIO_MIN = 15;
    private static final String GENERICO = "E-mail ou senha incorretos, ou conta temporariamente bloqueada.";
    private final Config cfg; private final Db db; private final Tokens tokens; private final byte[] chave;
    private final String hashFalso; private final Emails emails;

    public Admins(Config cfg, Db db, Tokens tokens, byte[] chaveCifra) { this(cfg, db, tokens, chaveCifra, null); }
    public Admins(Config cfg, Db db, Tokens tokens, byte[] chaveCifra, Emails emails) {
        this.emails = emails; this.cfg = cfg; this.db = db; this.tokens = tokens; this.chave = chaveCifra; this.hashFalso = Senhas.hash("nao-existe", cfg.pbkdf2());
    }

    /** Cria o administrador indicado no ambiente (ADMIN_BOOTSTRAP_EMAIL/SENHA), se esse e-mail ainda não existir. */
    public void bootstrap() {
        String e = cfg.get("ADMIN_BOOTSTRAP_EMAIL", ""), s = cfg.get("ADMIN_BOOTSTRAP_SENHA", "");
        if (e.isEmpty() || s.isEmpty()) return;
        if (db.one("select 1 as x from usuarios_admin where lower(email) = lower(?)", e) != null) return;   // já existe: não mexe (a senha atual continua valendo)
        criar(null, "sistema", e, "Administrador", s);
        Log.warn("admin_inicial_criado", "email", Log.mascararEmail(e), "aviso", "remova ADMIN_BOOTSTRAP_SENHA do ambiente");
    }

    public Map<String, Object> criar(Principal quem, String ip, String email, String nome, String senha) {
        String erro = Senhas.validar(senha, email, 12); if (erro != null) throw ApiError.invalido(erro);
        String hash = Senhas.hash(senha, cfg.pbkdf2());
        try {
            return db.tx(s -> {
                var r = s.one("insert into usuarios_admin (email, nome, senha_hash) values (?, ?, ?) returning id", email.toLowerCase(), nome, hash);
                Auditoria.registrar(s, quem, ip, "usuarios_admin", "INSERT", r.get("id").toString(), null, Map.of("email", email, "nome", nome));
                return Map.of("id", r.get("id").toString(), "email", email.toLowerCase());
            });
        } catch (Db.DbException e) { if (e.duplicado()) throw ApiError.conflito("Já existe um administrador com esse e-mail."); throw e; }
    }

    // ───────── etapa 1: e-mail e senha ─────────
    public Map<String, Object> entrar(String email, String senha, String ip, String agente) {
        var u = db.one("select * from usuarios_admin where lower(email) = lower(?)", email);
        boolean existe = u != null && Rows.b(u, "ativo");
        boolean bloqueado = existe && u.get("bloqueado_ate") != null && Rows.t(u, "bloqueado_ate").isAfter(Instant.now());
        boolean certa = Senhas.confere(senha, existe ? Rows.s(u, "senha_hash") : hashFalso);   // sempre gasta o tempo do hash
        if (!existe || bloqueado || !certa) {
            if (existe && !bloqueado) falha(u, ip, "login_falhou");
            throw ApiError.naoAutorizado(GENERICO);
        }
        UUID id = (UUID) u.get("id");
        db.u("update usuarios_admin set falhas = 0, bloqueado_ate = null where id = ?", id);
        if (Senhas.precisaRehash(Rows.s(u, "senha_hash"), cfg.pbkdf2())) db.u("update usuarios_admin set senha_hash = ? where id = ?", Senhas.hash(senha, cfg.pbkdf2()), id);
        if (!cfg.bool("ADMIN_2FA", true)) {   // ADMIN_2FA=false: entra só com e-mail e senha (decisão do dono da loja). O padrão continua sendo exigir o código.
            return db.tx(s -> {
                s.u("update usuarios_admin set ultimo_acesso = now() where id = ?", id);
                Auditoria.registrar(s, null, ip, "seguranca", "login_sem_2fa", id.toString(), null, null);
                // Sem 2FA, o aviso por e-mail é o que denuncia um acesso indevido: a loja recebe cada entrada no painel.
                if (emails != null) emails.paraLoja(s, "Acesso ao painel", "<p>Alguém entrou no painel da loja agora (" + Emails.esc(Rows.s(u, "email")) + ").</p><p>Navegador: " + Emails.esc(agente == null ? "?" : agente.substring(0, Math.min(120, agente.length()))) + "</p><p>Se não foi você, troque a senha do painel agora.</p>", null);
                return tokens.emitirSessao(s, "admin", id, Rows.s(u, "email"), Rows.i(u, "token_versao"), ip, agente);
            });
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("etapa", Rows.b(u, "totp_ativo") ? "codigo" : "cadastrar_autenticador");
        r.put("token_mfa", tokens.emitirMfa(id, Rows.s(u, "email"), Rows.i(u, "token_versao")));
        return r;
    }

    // ───────── etapa 2a: primeira vez, cadastrar o autenticador ─────────
    public Map<String, Object> totpIniciar(Principal p) {
        var u = db.one("select email, totp_ativo from usuarios_admin where id = ?", UUID.fromString(p.id()));
        if (Rows.b(u, "totp_ativo")) throw ApiError.conflito("A verificação em dois passos já está ativa.");
        String seg = Totp.novoSegredo();
        db.u("update usuarios_admin set totp_pendente = ? where id = ?", Cripto.cifrar(seg, chave), UUID.fromString(p.id()));
        return Map.of("segredo", seg, "uri", Totp.uri(cfg.nomeLoja(), Rows.s(u, "email"), seg));
    }
    public Map<String, Object> totpConfirmar(Principal p, String codigo, String ip, String agente) {
        UUID id = UUID.fromString(p.id());
        Map<String, Object> res = db.tx(s -> {
            var u = s.one("select * from usuarios_admin where id = ? for update", id);
            if (Rows.b(u, "totp_ativo")) throw ApiError.conflito("A verificação em dois passos já está ativa.");
            if (u.get("totp_pendente") == null) throw ApiError.invalido("Inicie o cadastro do autenticador primeiro.");
            exigirNaoBloqueado(u);
            String seg = Cripto.decifrar(Rows.s(u, "totp_pendente"), chave);
            long passo = Totp.verificar(seg, codigo, Instant.now().getEpochSecond());
            if (passo < 0) { falhaTx(s, u, ip, "totp_falhou"); return null; }   // null = falhou; o erro sai depois do commit, senão o rollback apagaria a contagem
            List<String> codigos = new ArrayList<>();
            s.u("delete from admin_recuperacao where usuario_id = ?", id);
            for (int i = 0; i < 8; i++) { String c = Cripto.aleatorio(6).toLowerCase().replaceAll("[^a-z0-9]", "x").substring(0, 8); c = c.substring(0, 4) + "-" + c.substring(4); codigos.add(c);
                s.u("insert into admin_recuperacao (usuario_id, codigo_hash) values (?, ?)", id, Cripto.sha256(c)); }
            s.u("update usuarios_admin set totp_segredo = ?, totp_pendente = null, totp_ativo = true, totp_ultimo_passo = ?, falhas = 0, ultimo_acesso = now() where id = ?", Cripto.cifrar(seg, chave), passo, id);
            Auditoria.registrar(s, p, ip, "usuarios_admin", "UPDATE", id.toString(), Map.of("totp_ativo", false), Map.of("totp_ativo", true));
            Map<String, Object> r = new LinkedHashMap<>(tokens.emitirSessao(s, "admin", id, Rows.s(u, "email"), Rows.i(u, "token_versao"), ip, agente));
            r.put("codigos_recuperacao", codigos);   // mostrados uma única vez
            return r;
        });
        if (res == null) throw ApiError.naoAutorizado("Código incorreto ou expirado.");
        return res;
    }

    // ───────── etapa 2b: já tem autenticador (ou usa código de recuperação) ─────────
    public Map<String, Object> totpVerificar(Principal p, String codigo, String ip, String agente) {
        UUID id = UUID.fromString(p.id());
        Map<String, Object> res = db.tx(s -> {
            var u = s.one("select * from usuarios_admin where id = ? for update", id);
            if (!Rows.b(u, "totp_ativo")) throw ApiError.invalido("Cadastre o autenticador primeiro.");
            exigirNaoBloqueado(u);
            boolean ok = false; long novoPasso = Rows.l(u, "totp_ultimo_passo"); boolean recuperacao = false;
            String c = codigo == null ? "" : codigo.trim().toLowerCase();
            if (c.matches("\\d{6}")) {
                long passo = Totp.verificar(Cripto.decifrar(Rows.s(u, "totp_segredo"), chave), c, Instant.now().getEpochSecond());
                if (passo > Rows.l(u, "totp_ultimo_passo")) { ok = true; novoPasso = passo; }   // o mesmo código não vale duas vezes
            } else if (c.matches("[a-z0-9]{4}-[a-z0-9]{4}")) {
                ok = s.u("update admin_recuperacao set usado_em = now() where usuario_id = ? and codigo_hash = ? and usado_em is null", id, Cripto.sha256(c)) == 1;
                recuperacao = ok;
            }
            if (!ok) { falhaTx(s, u, ip, "totp_falhou"); return null; }
            s.u("update usuarios_admin set falhas = 0, bloqueado_ate = null, totp_ultimo_passo = ?, ultimo_acesso = now() where id = ?", novoPasso, id);
            Auditoria.registrar(s, p, ip, "seguranca", recuperacao ? "login_codigo_recuperacao" : "login_ok", id.toString(), null, null);
            Map<String, Object> r = new LinkedHashMap<>(tokens.emitirSessao(s, "admin", id, Rows.s(u, "email"), Rows.i(u, "token_versao"), ip, agente));
            if (recuperacao) r.put("aviso", "Você usou um código de recuperação. Restam " + Rows.l(s.one("select count(*) as n from admin_recuperacao where usuario_id = ? and usado_em is null", id), "n") + ".");
            return r;
        });
        if (res == null) throw ApiError.naoAutorizado("Código incorreto ou expirado.");
        return res;
    }

    // ───────── gestão ─────────
    public void trocarSenha(Principal p, String atual, String nova, String ip) {
        UUID id = UUID.fromString(p.id());
        var u = db.one("select senha_hash, email from usuarios_admin where id = ?", id);
        if (!Senhas.confere(atual, Rows.s(u, "senha_hash"))) throw ApiError.naoAutorizado("Senha atual incorreta.");
        String erro = Senhas.validar(nova, Rows.s(u, "email"), 12); if (erro != null) throw ApiError.invalido(erro);
        db.tx(s -> { s.u("update usuarios_admin set senha_hash = ?, token_versao = token_versao + 1 where id = ?", Senhas.hash(nova, cfg.pbkdf2()), id);
            tokens.encerrarTodas(s, id); Auditoria.registrar(s, p, ip, "usuarios_admin", "UPDATE", id.toString(), null, Map.of("senha", "alterada")); return null; });
    }
    /** Outro administrador libera quem perdeu o celular e os códigos de recuperação. */
    public void resetar2fa(Principal p, UUID alvo, String ip) {
        if (alvo.toString().equals(p.id())) throw ApiError.invalido("Peça a outro administrador, ou use um código de recuperação.");
        db.tx(s -> {
            if (s.u("update usuarios_admin set totp_ativo = false, totp_segredo = null, totp_pendente = null, totp_ultimo_passo = 0, token_versao = token_versao + 1 where id = ?", alvo) == 0) throw ApiError.naoEncontrado("Administrador não encontrado.");
            s.u("delete from admin_recuperacao where usuario_id = ?", alvo); tokens.encerrarTodas(s, alvo);
            Auditoria.registrar(s, p, ip, "usuarios_admin", "UPDATE", alvo.toString(), null, Map.of("totp", "resetado")); return null; });
    }
    public void desativar(Principal p, UUID alvo, boolean ativo, String ip) {
        if (alvo.toString().equals(p.id()) && !ativo) throw ApiError.invalido("Você não pode desativar a si mesmo.");
        db.tx(s -> {
            if (s.u("update usuarios_admin set ativo = ?, token_versao = token_versao + 1 where id = ?", ativo, alvo) == 0) throw ApiError.naoEncontrado("Administrador não encontrado.");
            if (!ativo) tokens.encerrarTodas(s, alvo);
            Auditoria.registrar(s, p, ip, "usuarios_admin", "UPDATE", alvo.toString(), null, Map.of("ativo", ativo)); return null; });
    }
    public List<Map<String, Object>> listar() { return db.q("select id, email, nome, totp_ativo, ativo, criado, ultimo_acesso from usuarios_admin order by criado"); }

    // ───────── bloqueio por tentativas ─────────
    private void exigirNaoBloqueado(Map<String, Object> u) { if (u.get("bloqueado_ate") != null && Rows.t(u, "bloqueado_ate").isAfter(Instant.now())) throw ApiError.limite("Conta temporariamente bloqueada. Tente mais tarde."); }
    private void falha(Map<String, Object> u, String ip, String evento) { db.tx(s -> { falhaTx(s, u, ip, evento); return null; }); }
    private void falhaTx(Sql s, Map<String, Object> u, String ip, String evento) {
        UUID id = (UUID) u.get("id");
        var r = s.one("update usuarios_admin set falhas = falhas + 1 where id = ? returning falhas", id);
        boolean trava = Rows.i(r, "falhas") >= MAX_FALHAS;
        if (trava) s.u("update usuarios_admin set falhas = 0, bloqueado_ate = now() + (? * interval '1 minute') where id = ?", BLOQUEIO_MIN, id);
        Auditoria.registrar(s, new Principal("admin", id.toString(), Rows.s(u, "email")), ip, "seguranca", trava ? "conta_bloqueada" : evento, id.toString(), null, null);
    }
}
