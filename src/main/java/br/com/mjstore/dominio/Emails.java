package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Db;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;
import br.com.mjstore.Sql;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * E-mails por fila no banco: o pedido grava o e-mail na mesma transação; um processo em segundo plano envia
 * (Resend) e tenta de novo com espera crescente se falhar. Assim nenhum e-mail se perde por queda momentânea.
 */
public final class Emails {
    private final Config cfg; private final Db db;
    public Emails(Config cfg, Db db) { this.cfg = cfg; this.db = db; }

    public static String esc(Object o) { return String.valueOf(o == null ? "" : o).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;"); }
    public static String brl(Object v) { BigDecimal d = new BigDecimal(String.valueOf(v)).setScale(2, java.math.RoundingMode.HALF_UP); return "R$ " + String.format(java.util.Locale.GERMANY, "%,.2f", d); }
    private String lojaEmail() { return cfg.get("EMAIL_LOJA", ""); }

    public void enfileirar(Sql s, String para, String assunto, String html, String responderA) {
        if (para == null || para.isBlank()) return;
        s.u("insert into emails_fila (para, assunto, html, responder_a) values (?, ?, ?, ?)", para, assunto, html, responderA);
    }
    public void paraLoja(Sql s, String assunto, String html, String responderA) { if (!lojaEmail().isEmpty()) enfileirar(s, lojaEmail(), "[Loja] " + assunto, html, responderA); }

    // ───────── modelos ─────────
    private String layout(String titulo, String intro, String corpo) {
        return "<div style=\"font-family:Arial,sans-serif;max-width:560px;color:#111\"><h2 style=\"margin:0 0 8px\">" + esc(titulo) + "</h2><p style=\"margin:0 0 16px\">" + esc(intro) + "</p>"
            + corpo + "<p style=\"color:#707072;font-size:12px;margin-top:24px\">" + esc(cfg.nomeLoja()) + "</p></div>";
    }
    @SuppressWarnings("unchecked")
    private String resumo(String id, Map<String, Object> d, BigDecimal total, String pagamento) {
        StringBuilder it = new StringBuilder();
        for (Object o : (List<Object>) d.getOrDefault("itens", List.of())) { Map<String, Object> i = (Map<String, Object>) o;
            it.append(esc(i.get("qtd"))).append("x ").append(esc(i.get("nome"))).append(" (").append(esc(i.get("tamanho"))).append(") ").append(brl(i.get("preco_unit"))).append("<br>"); }
        Map<String, Object> e = (Map<String, Object>) d.getOrDefault("endereco", Map.of()), f = (Map<String, Object>) d.getOrDefault("frete", Map.of());
        String end = e.isEmpty() ? "" : esc(e.get("rua")) + ", " + esc(e.get("numero")) + (esc(e.get("comp")).isEmpty() ? "" : " (" + esc(e.get("comp")) + ")") + " - " + esc(e.get("bairro")) + ", " + esc(e.get("cidade")) + "/" + esc(e.get("uf")) + ", CEP " + esc(e.get("cep"));
        return "<table style=\"font-size:14px;border-collapse:collapse\">" + lin("Pedido", "<b>" + esc(id) + "</b>") + lin("Pagamento", "Pix")
            + lin("Itens", it.toString()) + lin("Entrega", esc(f.get("nome")) + " · " + esc(f.get("prazo"))) + (f.get("endereco_loja") != null ? lin("Loja", esc(f.get("endereco_loja"))) : "") + lin("Endereço", end) + lin("Total", "<b>" + brl(total) + "</b>") + "</table>";
    }
    @SuppressWarnings("unchecked")
    private static String tipoEntrega(Map<String, Object> d) { return d.get("frete") instanceof Map<?, ?> f ? String.valueOf(((Map<String, Object>) f).get("id")) : ""; }
    @SuppressWarnings("unchecked")
    private static String d_loja(Map<String, Object> d) { return d.get("frete") instanceof Map<?, ?> f ? String.valueOf(((Map<String, Object>) f).getOrDefault("endereco_loja", "")) : ""; }
    private static String lin(String a, String b) { return "<tr><td style=\"padding:4px 12px 4px 0;color:#707072;vertical-align:top\">" + esc(a) + "</td><td style=\"padding:4px 0\">" + b + "</td></tr>"; }

    private static String comLink(String corpo, String link) {
        return link == null ? corpo : corpo + "<p style=\"margin-top:16px\"><a href=\"" + esc(link) + "\" style=\"background:#111;color:#fff;padding:10px 18px;border-radius:20px;text-decoration:none\">Acompanhar o pedido</a></p>";
    }
    @SuppressWarnings("unchecked")
    public void pedidoCriado(Sql s, String id, Map<String, Object> d, BigDecimal total, String pagamento, String instrucao, String link) {
        Map<String, Object> c = (Map<String, Object>) d.getOrDefault("cliente", Map.of());
        String corpo = resumo(id, d, total, pagamento);
        enfileirar(s, Rows.s(c, "email"), "Pedido " + id + " recebido", layout("Recebemos o seu pedido", instrucao, comLink(corpo, link)), lojaEmail());
        paraLoja(s, "Novo pedido " + id, layout("Novo pedido", "Cliente: " + c.get("nome") + " · " + c.get("email") + " · " + c.get("tel"), corpo), Rows.s(c, "email"));
    }
    @SuppressWarnings("unchecked")
    public void statusMudou(Sql s, String id, String status, String rastreio, Map<String, Object> d, BigDecimal total, String pagamento, String link) {
        Map<String, Object> c = (Map<String, Object>) d.getOrDefault("cliente", Map.of());
        String[] t = switch (status) {
            case "pago" -> new String[]{"Pagamento confirmado", "Recebemos o pagamento do pedido " + id + ". Vamos separar as suas camisas."};
            case "separado" -> "retirada".equals(tipoEntrega(d)) ? new String[]{"Pronto para retirada", "O pedido " + id + " está pronto. Pode retirar na loja: " + d_loja(d) + "."}
                : "uber".equals(tipoEntrega(d)) ? new String[]{"Pronto para a Uber Moto", "O pedido " + id + " está pronto. Chame a Uber Moto com coleta na loja (" + d_loja(d) + ") e envie os dados da corrida pelo WhatsApp da loja."}
                : new String[]{"Pedido separado", "O pedido " + id + " foi separado e será enviado em breve."};
            case "enviado" -> new String[]{"Pedido enviado", "O pedido " + id + " saiu para entrega." + (rastreio == null || rastreio.isBlank() ? "" : " Código de rastreio: " + rastreio + ".")};
            case "entregue" -> new String[]{"Pedido entregue", "O pedido " + id + " foi entregue. Obrigado pela compra!"};
            case "cancelado" -> new String[]{"Pedido cancelado", "O pedido " + id + " foi cancelado. Se já pagou, o reembolso é feito pela loja; fale com a gente se tiver dúvida."};
            default -> null;
        };
        if (t == null) return;
        enfileirar(s, Rows.s(c, "email"), t[0] + " · " + id, layout(t[0], t[1], comLink(resumo(id, d, total, pagamento), link)), lojaEmail());
    }
    public void redefinirSenha(Sql s, String email, String nome, String token) {
        String link = cfg.urlApp().isEmpty() ? "" : cfg.urlApp() + "/redefinir-senha?token=" + token;
        String corpo = "<p>Use este código no app para criar uma nova senha (vale por 1 hora):</p><p style=\"font-size:20px;letter-spacing:1px\"><b>" + esc(token) + "</b></p>"
            + (link.isEmpty() ? "" : "<p><a href=\"" + esc(link) + "\">Ou abra este link</a></p>") + "<p style=\"color:#707072\">Se não foi você, ignore este e-mail: a sua senha continua a mesma.</p>";
        enfileirar(s, email, "Redefinição de senha", layout("Redefinir senha", "Olá, " + nome + ".", corpo), null);
    }
    public void alertaEstoque(Sql s, String id, String detalhe) {
        paraLoja(s, "ESTOQUE insuficiente no pedido " + id, layout("Atenção: estoque insuficiente", "O pagamento do pedido " + id + " foi confirmado, mas faltou estoque: " + detalhe, "<p>Entre em contato com o cliente para trocar ou reembolsar.</p>"), null);
    }
    public void avisoLoja(Sql s, String assunto, String texto) { paraLoja(s, assunto, layout(assunto, texto, ""), null); }

    // ───────── envio ─────────
    /** Envia até 10 e-mails vencidos. Devolve quantos foram enviados. Chamado de tempos em tempos. */
    public int processar() {
        String key = cfg.get("RESEND_API_KEY", ""), de = cfg.get("EMAIL_FROM", "");
        if (key.isEmpty() || de.isEmpty()) return 0;
        // "aluga" os e-mails por 5 min para que duas instâncias não enviem o mesmo
        List<Map<String, Object>> lote = db.q("update emails_fila set proxima_tentativa = now() + interval '5 minutes', tentativas = tentativas + 1 where id in "
            + "(select id from emails_fila where enviado_em is null and proxima_tentativa <= now() and tentativas < 8 order by id limit 10 for update skip locked) "
            + "returning id, para, assunto, html, responder_a, tentativas");
        int ok = 0;
        for (Map<String, Object> e : lote) {
            Map<String, Object> corpo = new java.util.LinkedHashMap<>();
            corpo.put("from", de); corpo.put("to", List.of(e.get("para"))); corpo.put("subject", e.get("assunto")); corpo.put("html", e.get("html"));
            if (e.get("responder_a") != null) corpo.put("reply_to", e.get("responder_a"));
            Ext.Resp r = Ext.post(cfg.get("RESEND_BASE", "https://api.resend.com") + "/emails", Map.of("Authorization", "Bearer " + key, "Content-Type", "application/json"), Json.str(corpo));
            long id = Rows.l(e, "id");
            if (r.ok()) { db.u("update emails_fila set enviado_em = now(), erro = null where id = ?", id); ok++; }
            else {
                int tent = Rows.i(e, "tentativas"); long espera = Math.min(720, 1L << tent); // 2, 4, 8... minutos, no máximo 12 h
                db.u("update emails_fila set erro = ?, proxima_tentativa = now() + (? * interval '1 minute') where id = ?", "HTTP " + r.status() + " " + r.corpo().substring(0, Math.min(150, r.corpo().length())), espera, id);
                Log.warn("email_falhou", "id", id, "status", r.status(), "tentativa", tent);
            }
        }
        return ok;
    }
}
