package br.com.mjstore.rotas;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;
import br.com.mjstore.dominio.*;
import br.com.mjstore.http.*;
import br.com.mjstore.http.Web.Ctx;
import br.com.mjstore.http.Web.Papel;

import java.io.IOException;
import java.util.*;

/** Todas as rotas da API. Cada rota: quem pode chamar, limite de uso e a chamada ao serviço. */
public final class Rotas {
    private Rotas() {}
    private static UUID uid(Ctx c) { return UUID.fromString(c.usuario.id()); }
    private static String ua(Ctx c) { String u = c.cab("User-Agent"); return u == null ? "" : u; }
    private static Map<String, Object> ok() { return Map.of("ok", true); }

    // ───────── sessão por cookie (navegadores) ─────────
    // Quem chama do site (cabeçalho Origin permitido) recebe o token de renovação só em cookie HttpOnly: o JavaScript da página nunca o vê,
    // então uma falha de XSS não consegue roubar a sessão longa. Clientes sem Origin (testes, scripts) seguem recebendo o token no JSON.
    private static String nomeCookie(String tipo) { return tipo.equals("admin") ? "mj_rt_a" : "mj_rt_c"; }
    private static String cookie(Config cfg, String tipo, String valor, long segundos) {
        String ss = cfg.get("COOKIE_SAMESITE", "Lax"); if (!List.of("Lax", "Strict", "None").contains(ss)) ss = "Lax";
        boolean seguro = cfg.exigirHttps() || cfg.urlPublica().startsWith("https://") || ss.equals("None");
        return nomeCookie(tipo) + "=" + valor + "; Path=/api/auth; Max-Age=" + segundos + "; HttpOnly; SameSite=" + ss + (seguro ? "; Secure" : "");
    }
    static Object comSessao(Ctx c, Config cfg, String tipo, int status, Map<String, Object> sessao) {
        if (c.origemPermitida() == null) return status == 200 ? sessao : Web.Resp.json(status, sessao);
        Map<String, Object> m = new LinkedHashMap<>(sessao); String rt = (String) m.remove("renovacao");
        long vida = tipo.equals("admin") ? Tokens.REFRESH_ADMIN.getSeconds() : Tokens.REFRESH_CLIENTE.getSeconds();
        return new Web.Resp(status, "application/json; charset=utf-8", Json.str(m).getBytes(java.nio.charset.StandardCharsets.UTF_8), Map.of("Set-Cookie", cookie(cfg, tipo, rt, vida)));
    }
    private static String tipoDaQuery(Ctx c) {
        String t = c.query.get("tipo"); if (t == null) return null;
        if (!t.equals("admin") && !t.equals("cliente")) throw ApiError.invalido("Tipo de sessão inválido.");
        return t;
    }

    public static void registrar(Web w, Config cfg, Db db, Tokens tokens, Admins admins, Clientes clientes, Catalogo cat, Pedidos pedidos, Frete frete, Ajustes aj,
                                 Rastreio rastreio, Lgpd lgpd, Relatorios rel, Backup backup) {
        final Papel PUB = Papel.PUBLICO, CLI = Papel.CLIENTE, ADM = Papel.ADMIN, MFA = Papel.MFA;

        // ───────── saúde e loja ─────────
        w.get("/saude", PUB, c -> { boolean b = db.ping(); return Web.Resp.json(b ? 200 : 503, Map.of("ok", b)); });
        w.get("/api/loja", PUB, c -> Map.of("nome", cfg.nomeLoja(), "frete_gratis_minimo", aj.num("frete_gratis_minimo", 399), "pix_desconto_pct", aj.num("pix_desconto_pct", 10), "pix", pedidos.infinitePayAtivo(), "infinitepay", pedidos.infinitePayAtivo(), "endereco_loja", frete.enderecoLoja(), "whatsapp", cfg.get("WHATSAPP_LOJA", "5511925805496")));
        w.get("/api/produtos", PUB, c -> cat.listar());
        w.get("/api/produtos/{id}", PUB, c -> cat.obter(inteiro(c.caminho.get("id"))));
        w.get("/api/vitrines", PUB, c -> cat.vitrines());
        w.get("/api/times", PUB, c -> cat.times());
        w.get("/midias/{id}", PUB, c -> { var m = cat.midia(c.caminho.get("id"));
            return Web.Resp.bytes(Rows.s(m, "tipo"), (byte[]) m.get("dados"), Map.of("Cache-Control", "public, max-age=31536000, immutable", "ETag", "\"" + Rows.s(m, "sha256") + "\"", "Content-Security-Policy", "default-src 'none'; sandbox")); }).limite("midia", 600, 600);
        w.get("/api/cep/{cep}", PUB, c -> frete.buscarCep(c.caminho.get("cep"))).limite("cep", 60, 600);
        w.post("/api/frete", PUB, c -> Map.of("opcoes", pedidos.opcoesFrete(c.json()))).limite("frete", 60, 600);
        w.post("/api/cupons/validar", PUB, c -> {
            var b = c.json(); var cu = Cupons.validar(db, Val.txt(b, "codigo", 3, 20), Val.dinheiro(b, "subtotal", 0, 1_000_000));
            return Map.of("ok", true, "cupom", Map.of("code", cu.code(), "nome", cu.nome(), "tipo", cu.tipo(), "valor", cu.valor())); }).limite("cupom", 20, 600);

        // ───────── pedidos (cliente com ou sem conta) ─────────
        w.post("/api/pedidos/simular", PUB, c -> pedidos.simular(c.json())).limite("simular", 60, 600);
        w.post("/api/pedidos", PUB, c -> {
            var b = c.json(); String idem = c.cab("Idempotency-Key"); if (idem != null && !b.containsKey("idem")) b.put("idem", idem);
            UUID cliente = null;
            if (c.bearer() != null) try { cliente = UUID.fromString(tokens.autenticar(c.bearer(), CLI).id()); } catch (ApiError ignore) {}   // conta é opcional na compra
            return Web.Resp.json(201, pedidos.criar(b, cliente, c.ip));
        }).limite("pedido", 10, 600);
        w.get("/api/pedidos/{id}", PUB, c -> pedidos.obterPublico(c.caminho.get("id"), tokenPedido(c))).limite("pedido_ver", 120, 600);
        // InfinitePay: o cliente volta do pagamento com o número da transação; conferimos na InfinitePay antes de confirmar.
        w.post("/api/pedidos/{id}/infinitepay", PUB, c -> { var b = c.json(); String id = c.caminho.get("id");
            pedidos.obterPublico(id, tokenPedido(c));
            boolean pago = pedidos.confirmarInfinitePay(id, Val.txt(b, "transaction_nsu", 1, 100), Val.txt(b, "slug", 1, 100), "retorno do cliente");
            return Map.of("pago", pago, "pedido", pedidos.obterPublico(id, tokenPedido(c))); }).limite("ip_retorno", 20, 600);
        // Aviso da InfinitePay (webhook). Sem assinatura: só serve de gatilho para a conferência no /payment_check.
        w.post("/api/pagamentos/infinitepay", PUB, c -> { var b = c.json();
            String id = Val.opt(b, "order_nsu", 20), tx = Val.opt(b, "transaction_nsu", 100), slug = Val.opt(b, "invoice_slug", 100);
            if (id.isEmpty() || tx.isEmpty() || slug.isEmpty()) return Web.Resp.json(400, Map.of("ok", false));
            try { boolean pago = pedidos.confirmarInfinitePay(id, tx, slug, "aviso da InfinitePay"); return Web.Resp.json(pago ? 200 : 400, Map.of("ok", pago)); }
            catch (ApiError e) { return Web.Resp.json(e.status >= 500 ? 503 : 200, Map.of("ok", false)); } }).limite("ip_aviso", 120, 600);
        // Troca a forma de pagamento (Pix ↔ cartão) de um pedido ainda não pago.
        w.post("/api/pedidos/{id}/pagamento", PUB, c -> pedidos.linkPagamento(c.caminho.get("id"), tokenPedido(c), Val.txt(c.json(), "metodo", 3, 12))).limite("ip_link", 20, 600);
        w.get("/api/pedidos/{id}/rastreio", PUB, c -> {
            var p = pedidos.obterPublico(c.caminho.get("id"), tokenPedido(c)); String cod = Rows.s(p, "rastreio");
            Map<String, Object> r = new LinkedHashMap<>(); r.put("status", p.get("status")); r.put("codigo", cod);
            if (cod != null) r.put("rastreio", rastreio.consultar(cod)); return r; }).limite("rastreio", 60, 600);

        // ───────── consentimento, uso e privacidade ─────────
        w.post("/api/consentimentos", PUB, c -> { var b = c.json(); UUID cli = null;
            if (c.bearer() != null) try { cli = UUID.fromString(tokens.autenticar(c.bearer(), CLI).id()); } catch (ApiError ignore) {}
            lgpd.registrarConsentimento(cli, Val.opt(b, "dispositivo", 64), Val.inteiro(b, "versao", 1, 1000), Val.bool(b, "estatisticas", false)); return Web.Resp.json(201, ok()); }).limite("consent", 30, 600);
        w.post("/api/eventos", PUB, c -> { var b = c.json(); Object p = b.get("props");
            lgpd.registrarEvento(Val.txt(b, "nome", 1, 40), p instanceof Map<?, ?> ? Val.obj(b, "props") : Map.of(), Val.opt(b, "dispositivo", 64)); return Web.Resp.json(202, ok()); }).limite("eventos", 120, 600);
        w.post("/api/privacidade/solicitacoes", PUB, c -> { var b = c.json();
            lgpd.solicitar(Val.email(b, "email"), Val.txt(b, "tipo", 1, 20), Val.opt(b, "mensagem", 1000)); return Web.Resp.json(202, Map.of("ok", true, "mensagem", "Recebemos o seu pedido. Responderemos em até 15 dias.")); }).limite("privacidade", 5, 3600);

        // ───────── sessão ─────────
        w.post("/api/auth/renovar", PUB, c -> {
            String tipo = tipoDaQuery(c);
            if (tipo == null) return tokens.renovar(Val.txt(c.json(), "renovacao", 20, 200), c.ip, ua(c));   // clientes que não são navegador
            if (c.origemPermitida() == null) throw ApiError.proibido("Origem não permitida.");   // CSRF: só os sites cadastrados podem usar o cookie
            String rt = c.cookie(nomeCookie(tipo)); if (rt == null) throw ApiError.naoAutorizado("Sessão inválida.");
            return comSessao(c, cfg, tipo, 200, tokens.renovar(rt, c.ip, ua(c), tipo));
        }).limite("renovar", 60, 600);
        w.post("/api/auth/sair", PUB, c -> {
            String tipo = tipoDaQuery(c);
            if (tipo == null) { tokens.encerrar(Val.opt(c.json(), "renovacao", 200)); return ok(); }
            if (c.origemPermitida() == null) throw ApiError.proibido("Origem não permitida.");
            tokens.encerrar(c.cookie(nomeCookie(tipo)));
            return new Web.Resp(200, "application/json; charset=utf-8", "{\"ok\":true}".getBytes(), Map.of("Set-Cookie", cookie(cfg, tipo, "", 0)));
        }).limite("sair", 60, 600);

        // ───────── conta do cliente ─────────
        w.post("/api/conta/registrar", PUB, c -> { var b = c.json();
            return comSessao(c, cfg, "cliente", 201, clientes.registrar(Val.txt(b, "nome", 3, 80), Val.email(b, "email"), Val.txt(b, "senha", 1, 128), Val.digitos(b, "tel", 10, 11), c.ip, ua(c))); }).limite("registrar", 10, 600);
        w.post("/api/conta/entrar", PUB, c -> { var b = c.json(); return comSessao(c, cfg, "cliente", 200, clientes.entrar(Val.email(b, "email"), Val.txt(b, "senha", 1, 128), c.ip, ua(c))); }).limite("entrar", 10, 600);
        w.post("/api/conta/esqueci-senha", PUB, c -> { clientes.esqueciSenha(Val.email(c.json(), "email")); return Web.Resp.json(202, Map.of("ok", true, "mensagem", "Se existir uma conta com esse e-mail, enviamos as instruções.")); }).limite("esqueci", 5, 600);
        w.post("/api/conta/redefinir-senha", PUB, c -> { var b = c.json(); clientes.redefinirSenha(Val.txt(b, "codigo", 10, 100), Val.txt(b, "senha", 1, 128)); return ok(); }).limite("redefinir", 10, 600);
        w.get("/api/conta", CLI, c -> clientes.perfil(uid(c)));
        w.put("/api/conta", CLI, c -> { var b = c.json(); clientes.atualizarPerfil(uid(c), Val.txt(b, "nome", 3, 80), Val.digitos(b, "tel", 10, 11)); return clientes.perfil(uid(c)); });
        w.post("/api/conta/senha", CLI, c -> { var b = c.json(); clientes.trocarSenha(uid(c), Val.txt(b, "atual", 1, 128), Val.txt(b, "nova", 1, 128)); return ok(); }).limite("troca_senha", 10, 600);
        w.get("/api/conta/enderecos", CLI, c -> clientes.enderecos(uid(c)));
        w.post("/api/conta/enderecos", CLI, c -> { var e = c.json(); Map<String, String> m = new LinkedHashMap<>();
            m.put("rotulo", Val.opt(e, "rotulo", 30)); m.put("cep", Val.digitos(e, "cep", 8, 8)); m.put("rua", Val.txt(e, "rua", 1, 100)); m.put("numero", Val.txt(e, "numero", 1, 10)); m.put("comp", Val.opt(e, "comp", 40));
            m.put("bairro", Val.txt(e, "bairro", 1, 60)); m.put("cidade", Val.txt(e, "cidade", 1, 60)); m.put("uf", Val.txt(e, "uf", 2, 2).toUpperCase());
            return Web.Resp.json(201, clientes.adicionarEndereco(uid(c), m)); });
        w.delete("/api/conta/enderecos/{id}", CLI, c -> { clientes.removerEndereco(uid(c), uuid(c.caminho.get("id"))); return null; });
        w.get("/api/conta/cupons", CLI, c -> db.tx(s -> Cupons.meus(s, uid(c))));
        w.post("/api/conta/cupons/resgatar", CLI, c -> { String modelo = Val.txt(c.json(), "modelo", 2, 20); return db.tx(s -> Cupons.resgatar(s, uid(c), modelo)); }).limite("resgatar", 20, 600);
        w.get("/api/conta/pedidos", CLI, c -> pedidos.listarDoCliente(uid(c)));
        w.get("/api/conta/pedidos/{id}", CLI, c -> pedidos.obterDoCliente(uid(c), c.caminho.get("id")));
        w.post("/api/conta/pedidos/vincular", CLI, c -> { var b = c.json(); pedidos.vincular(uid(c), Val.txt(b, "id", 6, 16), Val.txt(b, "token", 10, 64)); return ok(); }).limite("vincular", 20, 600);
        w.get("/api/conta/dados", CLI, c -> clientes.exportar(uid(c))).limite("exportar", 5, 3600);
        w.delete("/api/conta", CLI, c -> { clientes.excluir(uid(c), Val.txt(c.json(), "senha", 1, 128)); return null; }).limite("excluir", 5, 3600);

        // ───────── login do administrador ─────────
        w.post("/api/admin/entrar", PUB, c -> { var b = c.json(); var r = admins.entrar(Val.email(b, "email"), Val.txt(b, "senha", 1, 128), c.ip, ua(c)); return r.containsKey("acesso") ? comSessao(c, cfg, "admin", 200, r) : r; }).limite("admin_login", 10, 600);
        w.post("/api/admin/totp/iniciar", MFA, c -> admins.totpIniciar(c.usuario)).limite("admin_totp", 20, 600);
        w.post("/api/admin/totp/confirmar", MFA, c -> comSessao(c, cfg, "admin", 200, admins.totpConfirmar(c.usuario, Val.txt(c.json(), "codigo", 6, 6), c.ip, ua(c)))).limite("admin_totp", 20, 600);
        w.post("/api/admin/totp/verificar", MFA, c -> comSessao(c, cfg, "admin", 200, admins.totpVerificar(c.usuario, Val.txt(c.json(), "codigo", 6, 9), c.ip, ua(c)))).limite("admin_totp", 20, 600);
        w.get("/api/admin/eu", ADM, c -> Map.of("id", c.usuario.id(), "email", c.usuario.email()));
        w.post("/api/admin/senha", ADM, c -> { var b = c.json(); admins.trocarSenha(c.usuario, Val.txt(b, "atual", 1, 128), Val.txt(b, "nova", 1, 128), c.ip); return ok(); }).limite("admin_senha", 10, 600);
        w.get("/api/admin/usuarios", ADM, c -> admins.listar());
        w.post("/api/admin/usuarios", ADM, c -> { var b = c.json(); return Web.Resp.json(201, admins.criar(c.usuario, c.ip, Val.email(b, "email"), Val.txt(b, "nome", 2, 80), Val.txt(b, "senha", 1, 128))); }).limite("admin_criar", 10, 600);
        w.post("/api/admin/usuarios/{id}/resetar-2fa", ADM, c -> { admins.resetar2fa(c.usuario, uuid(c.caminho.get("id")), c.ip); return ok(); });
        w.post("/api/admin/usuarios/{id}/ativo", ADM, c -> { admins.desativar(c.usuario, uuid(c.caminho.get("id")), Val.bool(c.json(), "ativo", true), c.ip); return ok(); });

        // ───────── painel: loja ─────────
        w.get("/api/admin/resumo", ADM, c -> rel.resumo(numero(c.query.get("dias"), 30)));
        w.get("/api/admin/produtos", ADM, c -> cat.produtosAdmin());
        w.post("/api/admin/produtos", ADM, c -> Web.Resp.json(201, cat.criarProduto(c.usuario, c.ip, c.json())));
        w.put("/api/admin/produtos/{id}", ADM, c -> cat.atualizarProduto(c.usuario, c.ip, inteiro(c.caminho.get("id")), c.json()));
        w.get("/api/admin/estoque", ADM, c -> cat.estoqueAdmin());
        w.put("/api/admin/estoque/{id}", ADM, c -> { var b = c.json();
            return cat.definirEstoque(c.usuario, c.ip, inteiro(c.caminho.get("id")), b.containsKey("tamanhos") ? b.get("tamanhos") : null, b.containsKey("qtd") ? Val.inteiro(b, "qtd", 0, 100000) : null, b.containsKey("oculto") ? Val.bool(b, "oculto", false) : null); });
        w.put("/api/admin/vitrines/{chave}", ADM, c -> { var b = c.json(); if (!(b.get("ids") instanceof List<?>)) throw ApiError.invalido("Campo \"ids\" inválido."); return cat.definirVitrine(c.usuario, c.ip, c.caminho.get("chave"), new ArrayList<>((List<?>) b.get("ids"))); });
        w.get("/api/admin/cupons", ADM, c -> cat.cupons());
        w.post("/api/admin/cupons", ADM, c -> { var b = c.json(); return Web.Resp.json(201, cat.salvarCupom(c.usuario, c.ip, Val.txt(b, "code", 3, 20), b, true)); });
        w.put("/api/admin/cupons/{code}", ADM, c -> cat.salvarCupom(c.usuario, c.ip, c.caminho.get("code"), c.json(), false));
        w.delete("/api/admin/cupons/{code}", ADM, c -> { cat.excluirCupom(c.usuario, c.ip, c.caminho.get("code")); return null; });
        w.get("/api/admin/configuracoes", ADM, c -> aj.todas());
        w.put("/api/admin/configuracoes/{chave}", ADM, c -> aj.definir(c.usuario, c.ip, c.caminho.get("chave"), c.json().get("valor")));
        w.post("/api/admin/midias", ADM, c -> Web.Resp.json(201, cat.salvarMidia(c.usuario, c.ip, c.query.get("nome"), c.bytes()))).corpoMax(Catalogo.MIDIA_MAX + 1024).limite("midia_up", 60, 600);

        // ───────── painel: pedidos, auditoria, privacidade, backup ─────────
        w.get("/api/admin/pedidos", ADM, c -> pedidos.listarAdmin(c.query.get("status"), c.query.get("q"), numero(c.query.get("limite"), 30), numero(c.query.get("offset"), 0)));
        w.get("/api/admin/pedidos/{id}", ADM, c -> pedidos.detalheAdmin(c.caminho.get("id")));
        w.post("/api/admin/pedidos/{id}/status", ADM, c -> { var b = c.json(); return pedidos.mudarStatus(c.usuario, c.ip, c.caminho.get("id"), Val.txt(b, "status", 1, 15), Val.opt(b, "rastreio", 40), Val.opt(b, "nota", 300)); });
        w.put("/api/admin/pedidos/{id}/rastreio", ADM, c -> pedidos.definirRastreio(c.usuario, c.ip, c.caminho.get("id"), Val.txt(c.json(), "rastreio", 8, 40)));
        w.get("/api/admin/auditoria", ADM, c -> { String t = c.query.get("tabela"); int lim = Math.max(1, Math.min(200, numero(c.query.get("limite"), 60))), off = Math.max(0, numero(c.query.get("offset"), 0));
            return t == null || t.isEmpty() ? db.q("select * from auditoria order by id desc limit ? offset ?", lim, off) : db.q("select * from auditoria where tabela = ? order by id desc limit ? offset ?", t, lim, off); });
        w.get("/api/admin/privacidade", ADM, c -> lgpd.listarSolicitacoes(c.query.get("status")));
        w.put("/api/admin/privacidade/{id}", ADM, c -> { lgpd.atualizarSolicitacao(c.usuario, c.ip, (long) inteiro(c.caminho.get("id")), Val.txt(c.json(), "status", 1, 20)); return ok(); });
        w.get("/api/admin/emails-falhos", ADM, c -> db.q("select id, para, assunto, tentativas, erro, proxima_tentativa from emails_fila where enviado_em is null and tentativas >= 3 order by id desc limit 50"));
        w.post("/api/admin/backup", ADM, c -> { if (!backup.ativo()) throw new ApiError(503, "indisponivel", "Backup não configurado."); return backup.executar(); }).limite("backup", 3, 3600);
        w.get("/api/admin/backups", ADM, c -> db.q("select id, criado, arquivo, bytes, ok, erro from backups_log order by id desc limit 30"));
    }

    private static String tokenPedido(Ctx c) { String t = c.cab("X-Pedido-Token"); return t != null ? t : c.query.get("token"); }
    private static UUID uuid(String s) { try { return UUID.fromString(s); } catch (IllegalArgumentException e) { throw ApiError.invalido("Identificador inválido."); } }
    private static int inteiro(String s) { try { return Integer.parseInt(s); } catch (NumberFormatException e) { throw ApiError.invalido("Identificador inválido."); } }
    private static int numero(String s, int padrao) { try { return s == null ? padrao : Integer.parseInt(s); } catch (NumberFormatException e) { return padrao; } }
}
