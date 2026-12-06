package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.http.Auditoria;
import br.com.mjstore.http.Principal;
import br.com.mjstore.http.Val;
import br.com.mjstore.seg.Cripto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Pedidos: cálculo no servidor, estoque, cupom, pagamento e a máquina de estados do pedido. */
public final class Pedidos {
    public static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("^MJ[0-9A-Z]{4,14}$");
    private static final String ALFA = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final Map<String, Set<String>> TRANSICOES = Map.of(
        "aguardando", Set.of("pago", "cancelado"), "pago", Set.of("separado", "cancelado"), "separado", Set.of("enviado", "cancelado"),
        "enviado", Set.of("entregue"), "entregue", Set.of(), "cancelado", Set.of());
    private static final SecureRandom RND = new SecureRandom();

    public record Linha(int produto, String nome, String tamanho, int qtd, BigDecimal precoUnit) {}
    public record Calculo(List<Linha> linhas, BigDecimal subtotal, BigDecimal descPix, BigDecimal descCupom, BigDecimal frete, BigDecimal total, Frete.Opcao opcao, Cupons.Cupom cupom) {}

    private final Config cfg; private final Db db; private final Frete frete; private final Ajustes aj; private final Emails emails; private final String segredo;
    public Pedidos(Config cfg, Db db, Frete frete, Ajustes aj, Emails emails) {
        this.cfg = cfg; this.db = db; this.frete = frete; this.aj = aj; this.emails = emails;
        this.segredo = cfg.get("JWT_SECRET", "dev-only-" + "x".repeat(40));
    }

    /** Senha de acesso do pedido (para quem comprou sem conta). Derivada do número com HMAC: não precisa ser guardada. */
    public String token(String id) { return Cripto.hmacHex(segredo, "pedido:" + id).substring(0, 32); }
    /** Link do pedido no site (com a senha de acesso), para os e-mails. Sem APP_URL, sem link. */
    private String link(String id) { return cfg.urlApp().isEmpty() ? null : cfg.urlApp() + "/pedido/" + id + "?token=" + token(id); }
    private void exigirToken(String id, String t) { if (t == null || !ID.matcher(id).matches() || !Cripto.igual(token(id), t)) throw ApiError.naoEncontrado("Pedido não encontrado."); }

    // ───────── cálculo (nunca confia em preço vindo do app) ─────────
    public Calculo calcular(Sql s, List<Map<String, Object>> itens, String cupom, String cep, String servico, String pagamento) {
        Map<String, Integer> juntos = new LinkedHashMap<>();
        for (Map<String, Object> i : itens) {
            int prod = Val.inteiro(i, "produto", 0, 1_000_000); String tam = Val.txt(i, "tamanho", 1, 5); int q = Val.inteiro(i, "qtd", 1, 20);
            juntos.merge(prod + "|" + tam, q, Integer::sum);
        }
        List<Linha> linhas = new ArrayList<>(); Map<Integer, Integer> porProduto = new HashMap<>(); BigDecimal sub = BigDecimal.ZERO; int totalQtd = 0;
        for (var e : juntos.entrySet()) {
            String[] k = e.getKey().split("\\|"); int prod = Integer.parseInt(k[0]), q = e.getValue();
            if (q > 20) throw ApiError.invalido("Máximo de 20 unidades por modelo e tamanho.");
            var p = s.one("select p.nome, p.preco, p.tamanhos, p.ativo, coalesce((select t.qtd from estoque_tam t where t.produto = p.id and t.tamanho = ?), 0) as qtd, coalesce(e.oculto, false) as oculto from produtos p left join estoque e on e.produto = p.id where p.id = ?", k[1], prod);
            if (p == null || !Rows.b(p, "ativo") || Rows.b(p, "oculto")) throw ApiError.invalido("Um dos produtos não está mais disponível.");
            if (!Rows.a(p, "tamanhos").contains(k[1])) throw ApiError.invalido("Tamanho " + k[1] + " indisponível para " + Rows.s(p, "nome") + ".");
            if (q > Rows.i(p, "qtd")) throw ApiError.conflito("Estoque insuficiente de " + Rows.s(p, "nome") + " no tamanho " + k[1] + ".");   // o estoque é por tamanho
            BigDecimal preco = Rows.d(p, "preco");
            linhas.add(new Linha(prod, Rows.s(p, "nome"), k[1], q, preco)); sub = sub.add(preco.multiply(BigDecimal.valueOf(q))); totalQtd += q;
        }
        Cupons.Cupom c = cupom == null || cupom.isBlank() ? null : Cupons.validar(s, cupom, sub);
        BigDecimal descCupom = c == null ? BigDecimal.ZERO : c.desconto(sub);
        BigDecimal descPix = "pix".equals(pagamento) ? sub.multiply(aj.num("pix_desconto_pct", 10)).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        List<Frete.Opcao> ops = Frete.aplicarGratis(frete.cotar(cep, totalQtd), sub, c != null && c.freteGratis(), aj.num("frete_gratis_minimo", 399));
        Frete.Opcao op = ops.stream().filter(o -> o.id().equals(servico)).findFirst().orElseThrow(() -> ApiError.invalido("Escolha uma forma de entrega válida."));
        BigDecimal total = sub.subtract(descPix).subtract(descCupom).add(op.valor()).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return new Calculo(linhas, sub.setScale(2, RoundingMode.HALF_UP), descPix, descCupom, op.valor(), total, op, c);
    }

    /** Simula o pedido (para o app mostrar o total antes de pagar). */
    public Map<String, Object> simular(Map<String, Object> b) {
        var itens = Val.lista(b, "itens", 1, 30);
        String pag = formaDePagamento(b);
        Calculo c = db.tx(s -> calcular(s, itens, Val.opt(b, "cupom", 20), Val.digitos(b, "cep", 8, 8), Val.txt(b, "servico", 1, 10), pag));
        return resumoCalculo(c);
    }
    private Map<String, Object> resumoCalculo(Calculo c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("subtotal", c.subtotal()); m.put("desconto_pix", c.descPix()); m.put("desconto_cupom", c.descCupom()); m.put("frete", c.frete()); m.put("total", c.total());
        m.put("entrega", Map.of("id", c.opcao().id(), "nome", c.opcao().nome(), "prazo", c.opcao().prazo(), "gratis", c.opcao().gratis()));
        return m;
    }

    /** Opções de frete para o CEP já com o "frete grátis" aplicado quando há itens (para o app mostrar antes do pagamento). */
    public List<Map<String, Object>> opcoesFrete(Map<String, Object> b) {
        String cep = Val.digitos(b, "cep", 8, 8); int qtd = 1; BigDecimal sub = BigDecimal.ZERO; boolean cupomFrete = false;
        if (b.get("itens") instanceof List<?>) {
            qtd = 0;
            for (Map<String, Object> i : Val.lista(b, "itens", 1, 30)) {
                int q = Val.inteiro(i, "qtd", 1, 20); qtd += q;
                var p = db.one("select preco from produtos where id = ? and ativo", Val.inteiro(i, "produto", 0, 1_000_000));
                if (p != null) sub = sub.add(Rows.d(p, "preco").multiply(BigDecimal.valueOf(q)));
            }
            String cu = Val.opt(b, "cupom", 20);
            if (!cu.isBlank()) try { cupomFrete = Cupons.validar(db, cu, sub).freteGratis(); } catch (ApiError ignore) {}
        }
        List<Frete.Opcao> ops = Frete.aplicarGratis(frete.cotar(cep, qtd), sub, cupomFrete, aj.num("frete_gratis_minimo", 399));
        return ops.stream().map(o -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("id", o.id()); m.put("nome", o.nome()); m.put("valor", o.valor()); m.put("prazo", o.prazo()); m.put("gratis", o.gratis()); return m; }).toList();
    }

    // ───────── criação ─────────
    public Map<String, Object> criar(Map<String, Object> b, UUID clienteId, String ip) {
        var itens = Val.lista(b, "itens", 1, 30);
        String pagamento = formaDePagamento(b);
        var cli = Val.obj(b, "cliente"); String nome = Val.txt(cli, "nome", 3, 80), email = Val.email(cli, "email"), tel = Val.digitos(cli, "tel", 10, 11);
        var e = Val.obj(b, "endereco"); Map<String, Object> end = new LinkedHashMap<>();
        end.put("cep", Val.digitos(e, "cep", 8, 8)); end.put("rua", Val.txt(e, "rua", 1, 100)); end.put("numero", Val.txt(e, "numero", 1, 10)); end.put("comp", Val.opt(e, "comp", 40));
        end.put("bairro", Val.txt(e, "bairro", 1, 60)); end.put("cidade", Val.txt(e, "cidade", 1, 60)); end.put("uf", Val.txt(e, "uf", 2, 2).toUpperCase());
        String servico = Val.txt(Val.obj(b, "frete"), "servico", 1, 10), cupom = Val.opt(b, "cupom", 20), idem = Val.opt(b, "idem", 64);
        if (!idem.isEmpty() && !idem.matches("[A-Za-z0-9_-]{8,64}")) throw ApiError.invalido("Chave de idempotência inválida.");
        if (!cfg.has("PIX_CHAVE")) throw new ApiError(503, "indisponivel", "O Pix ainda não está configurado.");

        if (!idem.isEmpty()) { var ja = db.one("select * from pedidos where idem = ?", idem); if (ja != null) return respostaCriacao(ja); }

        Map<String, Object> cliente = new LinkedHashMap<>(); cliente.put("nome", nome); cliente.put("email", email); cliente.put("tel", tel);
        Map<String, Object> criado = null;
        for (int tentativa = 0; tentativa < 4 && criado == null; tentativa++) {
            String id = novoId();
            try {
                criado = db.tx(s -> {
                    Calculo c = calcular(s, itens, cupom, (String) end.get("cep"), servico, pagamento);
                    if (c.cupom() != null && s.u("update cupons set usos = usos + 1 where code = ? and (limite_usos is null or usos < limite_usos)", c.cupom().code()) == 0) throw ApiError.conflito("Este cupom esgotou.");
                    Instant expira = Instant.now().plus(Duration.ofHours(aj.inteiro("pedido_expira_horas_pix", 48)));
                    List<Map<String, Object>> its = new ArrayList<>();
                    for (Linha l : c.linhas()) { its.add(Map.of("produto", l.produto(), "nome", l.nome(), "tamanho", l.tamanho(), "qtd", l.qtd(), "preco_unit", l.precoUnit())); }
                    Map<String, Object> dados = new LinkedHashMap<>();
                    dados.put("cliente", cliente); dados.put("endereco", end); dados.put("itens", its); dados.put("calculo", resumoCalculo(c));
                    dados.put("frete", Map.of("id", c.opcao().id(), "nome", c.opcao().nome(), "prazo", c.opcao().prazo(), "valor", c.frete(), "fonte", c.opcao().fonte(), "gratis", c.opcao().gratis()));
                    if (c.cupom() != null) dados.put("cupom", c.cupom().code());
                    dados.put("pagamento_info", Map.of("tipo", "pix_manual"));
                    s.u("insert into pedidos (id, pagamento, total, dados, email, cliente_id, idem, expira_em, cupom) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        id, pagamento, c.total(), Json.pg(dados), email, clienteId, idem.isEmpty() ? null : idem, expira, c.cupom() == null ? null : c.cupom().code());
                    for (Linha l : c.linhas()) s.u("insert into itens_pedido (pedido_id, produto, nome, tamanho, qtd, preco_unit) values (?, ?, ?, ?, ?, ?)", id, l.produto(), l.nome(), l.tamanho(), l.qtd(), l.precoUnit());
                    s.u("insert into pedido_historico (pedido_id, status, por) values (?, 'aguardando', 'cliente')", id);
                    emails.pedidoCriado(s, id, dados, c.total(), pagamento, "Pague o Pix pelo site e envie o comprovante no nosso WhatsApp (11) 92580-5496, informando o número do pedido. Sem o comprovante no WhatsApp, o pedido não é computado e é cancelado automaticamente.", link(id));
                    return s.one("select * from pedidos where id = ?", id);
                });
            } catch (Db.DbException ex) {
                if (!ex.duplicado()) throw ex;
                if (!idem.isEmpty()) { var ja = db.one("select * from pedidos where idem = ?", idem); if (ja != null) return respostaCriacao(ja); }   // corrida entre duas requisições iguais
            }
        }
        if (criado == null) throw new ApiError(503, "indisponivel", "Não foi possível criar o pedido agora. Tente novamente.");

        return respostaCriacao(criado);
    }

    /** Só existe Pix (QR Code e copia e cola, direto na conta da loja). O campo é opcional; qualquer outro valor é recusado. */
    private static String formaDePagamento(Map<String, Object> b) {
        String f = Val.opt(b, "pagamento", 10);
        if (!f.isEmpty() && !f.equals("pix")) throw ApiError.invalido("Forma de pagamento indisponível: o pagamento é por Pix.");
        return "pix";
    }

    private static String novoId() { StringBuilder sb = new StringBuilder("MJ"); for (int i = 0; i < 10; i++) sb.append(ALFA.charAt(RND.nextInt(ALFA.length()))); return sb.toString(); }

    // ───────── visões ─────────
    private Map<String, Object> pagamentoInfo(Map<String, Object> p) {
        Map<String, Object> dados = Rows.m(p, "dados"), info = new LinkedHashMap<>(Rows.m(dados, "pagamento_info"));
        if ("pix".equals(Rows.s(p, "pagamento")) && "pix_manual".equals(info.get("tipo")) && "aguardando".equals(Rows.s(p, "status")))
            info.put("copia_e_cola", Pix.payload(cfg.get("PIX_CHAVE", ""), cfg.get("PIX_NOME", cfg.nomeLoja()), cfg.get("PIX_CIDADE", "SAO PAULO"), Rows.d(p, "total"), Rows.s(p, "id")));
        if (!"aguardando".equals(Rows.s(p, "status"))) { info.remove("copia_e_cola"); }
        return info;
    }
    private Map<String, Object> respostaCriacao(Map<String, Object> p) {
        Map<String, Object> v = visao(p, false); v.put("token", token(Rows.s(p, "id"))); return v;
    }
    /** Visão do pedido. Para o cliente, sem dados internos (conflito de estoque). */
    public Map<String, Object> visao(Map<String, Object> p, boolean admin) {
        Map<String, Object> d = Rows.m(p, "dados"), m = new LinkedHashMap<>(); String id = Rows.s(p, "id");
        m.put("id", id); m.put("status", p.get("status")); m.put("pagamento", p.get("pagamento")); m.put("total", p.get("total")); m.put("criado", p.get("criado")); m.put("expira_em", p.get("expira_em"));
        m.put("pago_em", p.get("pago_em")); m.put("rastreio", p.get("rastreio")); m.put("itens", d.get("itens")); m.put("calculo", d.get("calculo")); m.put("frete", d.get("frete")); m.put("endereco", d.get("endereco"));
        m.put("cliente", d.get("cliente")); m.put("cupom", p.get("cupom")); m.put("pix_informado", p.get("pix_informado")); m.put("pagamento_info", pagamentoInfo(p));
        m.put("historico", db.q("select status, quando, por, nota from pedido_historico where pedido_id = ? order by id", id).stream().map(h -> { Map<String, Object> x = new LinkedHashMap<>(h); if (!admin) { x.remove("por"); x.remove("nota"); } return x; }).toList());
        if (admin) { m.put("estoque_conflito", p.get("estoque_conflito")); m.put("estoque_baixado", p.get("estoque_baixado")); m.put("cliente_id", p.get("cliente_id")); }
        return m;
    }
    public Map<String, Object> obterPublico(String id, String token) {
        exigirToken(id, token);
        var p = db.one("select * from pedidos where id = ?", id); if (p == null) throw ApiError.naoEncontrado("Pedido não encontrado.");
        return visao(p, false);
    }
    public Map<String, Object> obterDoCliente(UUID cliente, String id) {
        var p = db.one("select * from pedidos where id = ? and cliente_id = ?", id, cliente); if (p == null) throw ApiError.naoEncontrado("Pedido não encontrado.");
        Map<String, Object> v = visao(p, false); v.put("token", token(id)); return v;
    }
    public List<Map<String, Object>> listarDoCliente(UUID cliente) {
        return db.q("select id, criado, status, pagamento, total, rastreio from pedidos where cliente_id = ? order by criado desc limit 200", cliente);
    }
    public void vincular(UUID cliente, String id, String token) {
        exigirToken(id, token);
        if (db.u("update pedidos set cliente_id = ? where id = ? and cliente_id is null", cliente, id) == 0) throw ApiError.conflito("Este pedido já está vinculado a uma conta.");
    }

    // ───────── painel ─────────
    public Map<String, Object> listarAdmin(String status, String q, int limite, int offset) {
        StringBuilder w = new StringBuilder(" where 1=1"); List<Object> p = new ArrayList<>();
        if (status != null && !status.isEmpty()) { Val.um(status, "aguardando", "pago", "separado", "enviado", "entregue", "cancelado"); w.append(" and status = ?"); p.add(status); }
        if (q != null && !q.isBlank()) { String like = "%" + q.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"; w.append(" and (id ilike ? or email ilike ? or dados->'cliente'->>'nome' ilike ?)"); p.add(like); p.add(like); p.add(like); }
        long total = Rows.l(db.one("select count(*) as n from pedidos" + w, p.toArray()), "n");
        p.add(Math.max(1, Math.min(100, limite))); p.add(Math.max(0, offset));
        var rows = db.q("select id, criado, status, pagamento, total, email, dados->'cliente'->>'nome' as cliente, rastreio, pix_informado, estoque_conflito from pedidos" + w + " order by criado desc limit ? offset ?", p.toArray());
        return Map.of("total", total, "pedidos", rows);
    }
    public Map<String, Object> detalheAdmin(String id) {
        var p = db.one("select * from pedidos where id = ?", id); if (p == null) throw ApiError.naoEncontrado("Pedido não encontrado.");
        return visao(p, true);
    }

    // ───────── pagamento confirmado ─────────
    /** Confirma o pagamento uma única vez: baixa o estoque, muda o status, avisa o cliente. Devolve false se já estava confirmado. */
    private boolean confirmarTx(Sql s, Map<String, Object> p, String por, String nota) {
        if (!"aguardando".equals(Rows.s(p, "status"))) return false;
        String id = Rows.s(p, "id"); List<String> faltas = new ArrayList<>();
        for (var it : s.q("select id, produto, tamanho, nome, qtd from itens_pedido where pedido_id = ? order by produto, tamanho", id)) {
            var e = s.one("select qtd from estoque_tam where produto = ? and tamanho = ? for update", it.get("produto"), it.get("tamanho"));
            int q = Rows.i(it, "qtd"), tem = e == null ? 0 : Rows.i(e, "qtd"), baixa = Math.min(q, tem);
            if (baixa > 0) s.u("update estoque_tam set qtd = qtd - ?, atualizado = now() where produto = ? and tamanho = ?", baixa, it.get("produto"), it.get("tamanho"));
            s.u("update itens_pedido set baixado = ? where id = ?", baixa, it.get("id"));
            if (baixa < q) faltas.add(Rows.s(it, "nome") + " tam. " + Rows.s(it, "tamanho") + " (pediu " + q + ", havia " + tem + ")");
        }
        s.u("update pedidos set status = 'pago', pago_em = now(), atualizado = now(), estoque_baixado = true, estoque_conflito = ? where id = ?", !faltas.isEmpty(), id);
        s.u("insert into pedido_historico (pedido_id, status, por, nota) values (?, 'pago', ?, ?)", id, por, nota);
        emails.statusMudou(s, id, "pago", null, Rows.m(p, "dados"), Rows.d(p, "total"), Rows.s(p, "pagamento"), link(id));
        if (!faltas.isEmpty()) emails.alertaEstoque(s, id, String.join("; ", faltas));
        return true;
    }
    private void cancelarTx(Sql s, Map<String, Object> p, String por, String nota) {
        String st = Rows.s(p, "status"), id = Rows.s(p, "id");
        if (st.equals("cancelado") || st.equals("entregue")) throw ApiError.conflito("Este pedido não pode mais ser cancelado.");
        if (Rows.b(p, "estoque_baixado")) {
            for (var it : s.q("select id, produto, tamanho, baixado from itens_pedido where pedido_id = ? and baixado > 0", id)) {
                s.u("insert into estoque_tam (produto, tamanho, qtd) values (?, ?, ?) on conflict (produto, tamanho) do update set qtd = estoque_tam.qtd + excluded.qtd, atualizado = now()", it.get("produto"), it.get("tamanho"), it.get("baixado"));
                s.u("update itens_pedido set baixado = 0 where id = ?", it.get("id"));
            }
        }
        if (p.get("cupom") != null) s.u("update cupons set usos = greatest(usos - 1, 0) where code = ?", p.get("cupom"));
        s.u("update pedidos set status = 'cancelado', atualizado = now(), estoque_baixado = false where id = ?", id);
        s.u("insert into pedido_historico (pedido_id, status, por, nota) values (?, 'cancelado', ?, ?)", id, por, nota);
        emails.statusMudou(s, id, "cancelado", null, Rows.m(p, "dados"), Rows.d(p, "total"), Rows.s(p, "pagamento"), link(id));
    }

    public static String validarRastreio(String r) {
        String c = r == null ? "" : r.strip().toUpperCase().replace(" ", "");
        if (!c.matches("[A-Z0-9]{8,30}")) throw ApiError.invalido("Código de rastreio inválido (8 a 30 letras e números).");
        return c;
    }

    public Map<String, Object> mudarStatus(Principal quem, String ip, String id, String novo, String rastreio, String nota) {
        if (!TRANSICOES.containsKey(novo)) throw ApiError.invalido("Status inválido.");
        String cod = rastreio == null || rastreio.isBlank() ? null : validarRastreio(rastreio);
        db.tx(s -> {
            var p = s.one("select * from pedidos where id = ? for update", id);
            if (p == null) throw ApiError.naoEncontrado("Pedido não encontrado.");
            String atual = Rows.s(p, "status");
            if (!TRANSICOES.get(atual).contains(novo)) throw ApiError.conflito("Não é possível mudar de \"" + atual + "\" para \"" + novo + "\".");
            switch (novo) {
                case "pago" -> confirmarTx(s, p, quem.email(), nota == null || nota.isBlank() ? "confirmado pelo painel" : nota);
                case "cancelado" -> cancelarTx(s, p, quem.email(), nota);
                default -> {
                    s.u("update pedidos set status = ?, atualizado = now(), rastreio = coalesce(?, rastreio) where id = ?", novo, cod, id);
                    s.u("insert into pedido_historico (pedido_id, status, por, nota) values (?, ?, ?, ?)", id, novo, quem.email(), nota);
                    emails.statusMudou(s, id, novo, cod != null ? cod : Rows.s(p, "rastreio"), Rows.m(p, "dados"), Rows.d(p, "total"), Rows.s(p, "pagamento"), link(id));
                }
            }
            Auditoria.registrar(s, quem, ip, "pedidos", "UPDATE", id, Map.of("status", atual), Map.of("status", novo, "rastreio", cod == null ? "" : cod));
            return null;
        });
        return detalheAdmin(id);
    }
    public Map<String, Object> definirRastreio(Principal quem, String ip, String id, String rastreio) {
        String cod = validarRastreio(rastreio);
        db.tx(s -> {
            var p = s.one("select rastreio from pedidos where id = ? for update", id); if (p == null) throw ApiError.naoEncontrado("Pedido não encontrado.");
            s.u("update pedidos set rastreio = ?, atualizado = now() where id = ?", cod, id);
            Auditoria.registrar(s, quem, ip, "pedidos", "UPDATE", id, Map.of("rastreio", Objects.toString(p.get("rastreio"), "")), Map.of("rastreio", cod)); return null; });
        return detalheAdmin(id);
    }

    /** O cliente avisa que pagou o Pix. Não muda o status: só avisa a loja para conferir o extrato. */
    public void informarComprovante(String id, String token) {
        exigirToken(id, token);
        db.tx(s -> {
            var p = s.one("select * from pedidos where id = ? for update", id);
            if (p == null || !"pix".equals(Rows.s(p, "pagamento")) || !"aguardando".equals(Rows.s(p, "status"))) throw ApiError.conflito("Este pedido não está aguardando Pix.");
            if (Rows.b(p, "pix_informado")) return null;
            s.u("update pedidos set pix_informado = true where id = ?", id);
            emails.avisoLoja(s, "Cliente informou o Pix do pedido " + id, "Confira o valor de " + Emails.brl(Rows.d(p, "total")) + " no extrato e confirme o pagamento no painel.");
            return null;
        });
    }

    // ───────── manutenção ─────────
    /** Cancela pedidos que passaram do prazo sem pagamento. */
    public int expirar() {
        int n = 0;
        for (var r : db.q("select id from pedidos where status = 'aguardando' and expira_em is not null and expira_em < now() order by expira_em limit 100")) {
            String id = Rows.s(r, "id");
            try { n += db.tx(s -> { var p = s.one("select * from pedidos where id = ? for update", id);
                if (p == null || !"aguardando".equals(Rows.s(p, "status"))) return 0; cancelarTx(s, p, "sistema", "prazo de pagamento expirou"); return 1; }); }
            catch (RuntimeException e) { Log.erro("expirar_falhou", e, "pedido", id); }
        }
        return n;
    }
}
