package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.seg.Cripto;
import br.com.mjstore.seg.Senhas;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Conta do cliente: cadastro, login, endereços, redefinição de senha e direitos da LGPD (exportar e excluir). */
public final class Clientes {
    private static final int MAX_FALHAS = 5, MAX_ENDERECOS = 5;
    private static final String GENERICO = "E-mail ou senha incorretos, ou conta temporariamente bloqueada.";
    private final Config cfg; private final Db db; private final Tokens tokens; private final Emails emails; private final Pedidos pedidos; private final String hashFalso;

    public Clientes(Config cfg, Db db, Tokens tokens, Emails emails, Pedidos pedidos) {
        this.cfg = cfg; this.db = db; this.tokens = tokens; this.emails = emails; this.pedidos = pedidos; this.hashFalso = Senhas.hash("nao-existe", cfg.pbkdf2());
    }

    public Map<String, Object> registrar(String nome, String email, String senha, String tel, String ip, String agente) {
        String erro = Senhas.validar(senha, email, 10); if (erro != null) throw ApiError.invalido(erro);
        String hash = Senhas.hash(senha, cfg.pbkdf2());
        try {
            return db.tx(s -> {
                var r = s.one("insert into clientes (email, senha_hash, nome, telefone) values (?, ?, ?, ?) returning id", email.toLowerCase(), hash, nome, tel);
                UUID id = (UUID) r.get("id");
                Map<String, Object> out = new LinkedHashMap<>(tokens.emitirSessao(s, "cliente", id, email.toLowerCase(), 1, ip, agente));
                out.put("cliente", Map.of("id", id.toString(), "nome", nome, "email", email.toLowerCase()));
                return out;
            });
        } catch (Db.DbException e) { if (e.duplicado()) throw ApiError.conflito("Já existe uma conta com esse e-mail. Entre ou redefina a senha."); throw e; }
    }

    public Map<String, Object> entrar(String email, String senha, String ip, String agente) {
        var u = db.one("select * from clientes where lower(email) = lower(?)", email);
        boolean existe = u != null, bloqueado = existe && u.get("bloqueado_ate") != null && Rows.t(u, "bloqueado_ate").isAfter(Instant.now());
        boolean certa = Senhas.confere(senha, existe ? Rows.s(u, "senha_hash") : hashFalso);
        if (!existe || bloqueado || !certa) {
            if (existe && !bloqueado) db.u("update clientes set bloqueado_ate = case when falhas + 1 >= ? then now() + interval '15 minutes' else bloqueado_ate end, "
                + "falhas = case when falhas + 1 >= ? then 0 else falhas + 1 end where id = ?", MAX_FALHAS, MAX_FALHAS, u.get("id"));
            throw ApiError.naoAutorizado(GENERICO);
        }
        UUID id = (UUID) u.get("id");
        if (Senhas.precisaRehash(Rows.s(u, "senha_hash"), cfg.pbkdf2())) db.u("update clientes set senha_hash = ? where id = ?", Senhas.hash(senha, cfg.pbkdf2()), id);
        return db.tx(s -> { s.u("update clientes set falhas = 0, bloqueado_ate = null, ultimo_acesso = now() where id = ?", id);
            Map<String, Object> out = new LinkedHashMap<>(tokens.emitirSessao(s, "cliente", id, Rows.s(u, "email"), Rows.i(u, "token_versao"), ip, agente));
            out.put("cliente", Map.of("id", id.toString(), "nome", Rows.s(u, "nome"), "email", Rows.s(u, "email"))); return out; });
    }

    // ───────── senha ─────────
    /** Sempre responde igual, exista a conta ou não (não revela quem tem cadastro). */
    public void esqueciSenha(String email) {
        var u = db.one("select id, nome, email from clientes where lower(email) = lower(?)", email);
        if (u == null) { Senhas.gastarTempo("x", 1000); return; }
        String token = Cripto.aleatorio(24);
        db.tx(s -> { s.u("delete from redefinicoes_senha where cliente_id = ?", u.get("id"));
            s.u("insert into redefinicoes_senha (token_hash, cliente_id, expira) values (?, ?, ?)", Cripto.sha256(token), u.get("id"), Instant.now().plus(Duration.ofHours(1)));
            emails.redefinirSenha(s, Rows.s(u, "email"), Rows.s(u, "nome"), token); return null; });
    }
    public void redefinirSenha(String token, String nova) {
        var r = db.one("select cliente_id, c.email from redefinicoes_senha rs join clientes c on c.id = rs.cliente_id where rs.token_hash = ? and not rs.usado and rs.expira > now()", Cripto.sha256(token == null ? "" : token));
        if (r == null) throw ApiError.invalido("Código inválido ou vencido. Peça um novo.");
        String erro = Senhas.validar(nova, Rows.s(r, "email"), 10); if (erro != null) throw ApiError.invalido(erro);
        UUID id = (UUID) r.get("cliente_id");
        db.tx(s -> {
            if (s.u("update redefinicoes_senha set usado = true where token_hash = ? and not usado", Cripto.sha256(token)) == 0) throw ApiError.invalido("Código inválido ou vencido. Peça um novo.");
            s.u("update clientes set senha_hash = ?, token_versao = token_versao + 1, falhas = 0, bloqueado_ate = null where id = ?", Senhas.hash(nova, cfg.pbkdf2()), id);
            tokens.encerrarTodas(s, id); return null; });
    }
    public void trocarSenha(UUID id, String atual, String nova) {
        var u = db.one("select senha_hash, email from clientes where id = ?", id);
        if (!Senhas.confere(atual, Rows.s(u, "senha_hash"))) throw ApiError.naoAutorizado("Senha atual incorreta.");
        String erro = Senhas.validar(nova, Rows.s(u, "email"), 10); if (erro != null) throw ApiError.invalido(erro);
        db.tx(s -> { s.u("update clientes set senha_hash = ?, token_versao = token_versao + 1 where id = ?", Senhas.hash(nova, cfg.pbkdf2()), id); tokens.encerrarTodas(s, id); return null; });
    }

    // ───────── perfil e endereços ─────────
    public Map<String, Object> perfil(UUID id) {
        var u = db.one("select id, email, nome, telefone, criado from clientes where id = ?", id);
        if (u == null) throw ApiError.naoEncontrado("Conta não encontrada.");
        Map<String, Object> m = new LinkedHashMap<>(u); m.put("enderecos", enderecos(id)); return m;
    }
    public void atualizarPerfil(UUID id, String nome, String tel) { db.u("update clientes set nome = ?, telefone = ? where id = ?", nome, tel, id); }
    public List<Map<String, Object>> enderecos(UUID id) { return db.q("select id, rotulo, cep, rua, numero, comp, bairro, cidade, uf from enderecos where cliente_id = ? order by criado desc", id); }
    public Map<String, Object> adicionarEndereco(UUID id, Map<String, String> e) {
        return db.tx(s -> {
            if (Rows.l(s.one("select count(*) as n from enderecos where cliente_id = ?", id), "n") >= MAX_ENDERECOS) throw ApiError.conflito("Você pode salvar até " + MAX_ENDERECOS + " endereços.");
            var r = s.one("insert into enderecos (cliente_id, rotulo, cep, rua, numero, comp, bairro, cidade, uf) values (?, ?, ?, ?, ?, ?, ?, ?, ?) returning id",
                id, e.get("rotulo"), e.get("cep"), e.get("rua"), e.get("numero"), e.get("comp"), e.get("bairro"), e.get("cidade"), e.get("uf"));
            return Map.of("id", r.get("id").toString());
        });
    }
    public void removerEndereco(UUID cliente, UUID endereco) { if (db.u("delete from enderecos where id = ? and cliente_id = ?", endereco, cliente) == 0) throw ApiError.naoEncontrado("Endereço não encontrado."); }

    // ───────── LGPD ─────────
    /** Direito de acesso e portabilidade: tudo o que guardamos sobre o cliente. */
    public Map<String, Object> exportar(UUID id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("gerado_em", Instant.now()); m.put("conta", db.one("select id, email, nome, telefone, criado, ultimo_acesso from clientes where id = ?", id)); m.put("enderecos", enderecos(id));
        List<Map<String, Object>> ps = new ArrayList<>();
        for (var p : db.q("select * from pedidos where cliente_id = ? order by criado", id)) {
            Map<String, Object> v = new LinkedHashMap<>(); v.put("id", p.get("id")); v.put("criado", p.get("criado")); v.put("status", p.get("status")); v.put("pagamento", p.get("pagamento")); v.put("total", p.get("total"));
            v.put("rastreio", p.get("rastreio")); v.put("dados", p.get("dados")); v.put("historico", db.q("select status, quando from pedido_historico where pedido_id = ? order by id", p.get("id"))); ps.add(v);
        }
        m.put("pedidos", ps); m.put("consentimentos", db.q("select versao, estatisticas, aceito_em from consentimentos where cliente_id = ? order by aceito_em", id));
        return m;
    }
    /**
     * Direito de eliminação. Apaga conta, endereços, sessões e consentimentos. Os pedidos ficam (obrigação fiscal e garantia),
     * sem vínculo com a conta, e são anonimizados quando vence o prazo de retenção (veja Lgpd.manutencao).
     */
    public void excluir(UUID id, String senha) {
        var u = db.one("select senha_hash, email from clientes where id = ?", id);
        if (u == null) throw ApiError.naoEncontrado("Conta não encontrada.");
        if (!Senhas.confere(senha, Rows.s(u, "senha_hash"))) throw ApiError.naoAutorizado("Senha incorreta.");
        db.tx(s -> {
            s.u("insert into solicitacoes_privacidade (email, tipo, mensagem, status, resolvido) values (?, 'exclusao', 'Exclusão pela própria conta', 'concluida', now())", Rows.s(u, "email"));
            s.u("delete from consentimentos where cliente_id = ?", id);
            s.u("delete from sessoes where usuario_id = ?", id);
            s.u("delete from clientes where id = ?", id);   // enderecos e redefinicoes_senha saem em cascata; pedidos.cliente_id vira nulo
            return null; });
    }
}
