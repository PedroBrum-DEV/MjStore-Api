package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.http.Principal;
import br.com.mjstore.http.Web;
import br.com.mjstore.seg.Cripto;
import br.com.mjstore.seg.Jwt;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Emissão e validação de tokens. Acesso: JWT curto. Renovação: token opaco, guardado só como hash e trocado a cada uso. */
public final class Tokens implements Web.Autenticador {
    public static final Duration ACESSO_ADMIN = Duration.ofMinutes(15), REFRESH_ADMIN = Duration.ofHours(12);
    public static final Duration ACESSO_CLIENTE = Duration.ofMinutes(30), REFRESH_CLIENTE = Duration.ofDays(30);
    public static final Duration MFA = Duration.ofMinutes(5);
    private final Db db; private final Jwt jwt;
    public Tokens(Config cfg, Db db) { this.db = db; this.jwt = new Jwt(cfg.get("JWT_SECRET", "dev-only-" + "x".repeat(40))); }
    public Jwt jwt() { return jwt; }

    /** Token temporário do login de administrador: só serve para a etapa do código de 6 dígitos. */
    public String emitirMfa(UUID id, String email, int tv) { return jwt.emitir(Map.of("sub", id.toString(), "tipo", "mfa", "email", email, "tv", tv), MFA); }

    public Map<String, Object> emitirSessao(Sql s, String tipo, UUID id, String email, int tv, String ip, String agente) {
        boolean admin = tipo.equals("admin");
        String refresh = Cripto.aleatorio(32);
        Instant expira = Instant.now().plus(admin ? REFRESH_ADMIN : REFRESH_CLIENTE);
        s.u("insert into sessoes (tipo, usuario_id, refresh_hash, expira, ip, agente) values (?, ?, ?, ?, ?, ?)", tipo, id, Cripto.sha256(refresh), expira, ip, agente == null ? null : agente.substring(0, Math.min(200, agente.length())));
        Duration ttl = admin ? ACESSO_ADMIN : ACESSO_CLIENTE;
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("acesso", jwt.emitir(Map.of("sub", id.toString(), "tipo", tipo, "email", email, "tv", tv), ttl));
        r.put("renovacao", refresh); r.put("expira_em_s", ttl.getSeconds());
        return r;
    }

    /** Troca o token de renovação por um par novo. Reuso de um token já trocado indica roubo: derruba todas as sessões. */
    public Map<String, Object> renovar(String refresh, String ip, String agente) { return renovar(refresh, ip, agente, null); }
    /** tipoEsperado ("admin" ou "cliente") impede usar o cookie de um tipo para renovar o outro. */
    public Map<String, Object> renovar(String refresh, String ip, String agente, String tipoEsperado) {
        if (refresh == null || refresh.length() < 20 || refresh.length() > 200) throw ApiError.naoAutorizado("Sessão inválida.");
        String h = Cripto.sha256(refresh);
        Map<String, Object> res = db.tx(s -> {
            var r = s.one("select id, tipo, usuario_id, expira, revogada from sessoes where refresh_hash = ? for update", h);
            if (r == null) throw ApiError.naoAutorizado("Sessão inválida.");
            UUID uid = (UUID) r.get("usuario_id"); String tipo = Rows.s(r, "tipo");
            if (tipoEsperado != null && !tipoEsperado.equals(tipo)) throw ApiError.naoAutorizado("Sessão inválida.");
            if (Rows.b(r, "revogada")) { s.u("update sessoes set revogada = true where usuario_id = ?", uid); return null; }  // reuso = possível roubo: derruba tudo (e o erro sai depois do commit)
            if (Rows.t(r, "expira").isBefore(Instant.now())) throw ApiError.naoAutorizado("Sessão expirada.");
            var u = s.one("select email, token_versao" + (tipo.equals("admin") ? ", ativo" : ", true as ativo") + " from " + (tipo.equals("admin") ? "usuarios_admin" : "clientes") + " where id = ?", uid);
            if (u == null || !Rows.b(u, "ativo")) throw ApiError.naoAutorizado("Sessão inválida.");
            s.u("update sessoes set revogada = true where id = ?", r.get("id"));
            return emitirSessao(s, tipo, uid, Rows.s(u, "email"), Rows.i(u, "token_versao"), ip, agente);
        });
        if (res == null) throw ApiError.naoAutorizado("Sessão inválida.");
        return res;
    }
    public void encerrar(String refresh) { if (refresh != null) db.u("update sessoes set revogada = true where refresh_hash = ?", Cripto.sha256(refresh)); }
    public void encerrarTodas(Sql s, UUID usuario) { s.u("update sessoes set revogada = true where usuario_id = ?", usuario); }

    @Override public Principal autenticar(String bearer, Web.Papel papel) {
        var c = jwt.verificar(bearer);
        if (c == null) throw ApiError.naoAutorizado("Faça login para continuar.");
        String tipo = String.valueOf(c.get("tipo"));
        String esperado = switch (papel) { case ADMIN -> "admin"; case CLIENTE -> "cliente"; case MFA -> "mfa"; default -> "?"; };
        if (!tipo.equals(esperado)) throw ApiError.naoAutorizado("Faça login para continuar.");
        UUID id; try { id = UUID.fromString(String.valueOf(c.get("sub"))); } catch (IllegalArgumentException e) { throw ApiError.naoAutorizado("Faça login para continuar."); }
        // O token só vale enquanto o usuário existir, estiver ativo e não tiver trocado de senha / sido resetado (token_versao).
        boolean admin = !tipo.equals("cliente");
        var u = db.one("select token_versao" + (admin ? ", ativo" : ", true as ativo") + ", email from " + (admin ? "usuarios_admin" : "clientes") + " where id = ?", id);
        if (u == null || !Rows.b(u, "ativo") || !(c.get("tv") instanceof Number tv) || tv.intValue() != Rows.i(u, "token_versao")) throw ApiError.naoAutorizado("Sessão encerrada. Entre novamente.");
        return new Principal(tipo, id.toString(), Rows.s(u, "email"));
    }
}
