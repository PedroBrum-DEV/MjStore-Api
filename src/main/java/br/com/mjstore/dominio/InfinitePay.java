package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Json;
import br.com.mjstore.Log;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checkout Integrado da InfinitePay (https://www.infinitepay.io/checkout-documentacao).
 * O cliente paga numa página da InfinitePay (Pix ou cartão em até 12x) e o dinheiro cai na conta InfinitePay da loja.
 *
 * Ativo quando INFINITEPAY_HANDLE (a InfiniteTag, sem o $) e INFINITEPAY_API_KEY (começa com inchk_) estão definidas.
 * A chave é necessária para dar o desconto do Pix dentro da página de pagamento.
 *
 * O aviso de pagamento (webhook) não tem assinatura: nunca confiamos nele sozinho. Todo pagamento é conferido
 * no /payment_check da InfinitePay antes de o pedido virar "pago".
 */
public final class InfinitePay {
    private static final String BASE = "https://api.checkout.infinitepay.io";
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX").withZone(ZoneId.of("America/Sao_Paulo"));
    private final Config cfg;

    public InfinitePay(Config cfg) { this.cfg = cfg; }

    public boolean ativo() { return !handle().isEmpty() && cfg.get("INFINITEPAY_API_KEY", "").startsWith("inchk_"); }
    public String handle() { return cfg.get("INFINITEPAY_HANDLE", "").replaceFirst("^\\$", "").trim(); }
    private Map<String, String> cab() { return Map.of("Content-Type", "application/json", "Accept", "application/json", "X-Api-Key", cfg.get("INFINITEPAY_API_KEY", "")); }

    public static long centavos(BigDecimal v) { return v.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact(); }

    public record Link(String url, String slug) {}

    /** Cria o link de pagamento do pedido. Devolve null se a InfinitePay não respondeu (o pedido tenta de novo depois). */
    public Link criarLink(String pedidoId, List<Map<String, Object>> itens, BigDecimal frete, BigDecimal total, Map<String, Object> cliente,
                          Map<String, Object> end, String urlRetorno, String urlAviso, Instant validoAte, BigDecimal pixPct, String metodo) {
        List<Map<String, Object>> its = new ArrayList<>();
        long soma = 0;
        for (var it : itens) {
            long preco = centavos(new BigDecimal(String.valueOf(it.get("preco_unit")))); int q = ((Number) it.get("qtd")).intValue();
            its.add(Map.of("description", (it.get("nome") + " · tam. " + it.get("tamanho")), "price", preco, "quantity", q)); soma += preco * q;
        }
        long fr = centavos(frete == null ? BigDecimal.ZERO : frete);
        if (fr > 0) { its.add(Map.of("description", "Frete", "price", fr, "quantity", 1)); soma += fr; }
        long tot = centavos(total);
        // Com cupom (desconto no pedido todo), os itens não fecham com o total: manda um item único com o valor final.
        if (soma != tot) its = List.of(Map.of("description", "Pedido " + pedidoId + " · MjStore", "price", tot, "quantity", 1));

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("handle", handle()); b.put("items", its); b.put("order_nsu", pedidoId);
        if (urlRetorno != null) b.put("redirect_url", urlRetorno);
        if (urlAviso != null) b.put("webhook_url", urlAviso);
        String tel = String.valueOf(cliente.get("tel")).replaceAll("\\D", "");
        b.put("customer", Map.of("name", cliente.get("nome"), "email", cliente.get("email"), "phone_number", "+55" + tel));
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("cep", end.get("cep")); a.put("street", end.get("rua")); a.put("number", end.get("numero")); a.put("neighborhood", end.get("bairro"));
        a.put("city", end.get("cidade")); a.put("state", end.get("uf")); String comp = String.valueOf(end.getOrDefault("comp", "")); if (!comp.isBlank()) a.put("complement", comp);
        b.put("address", a);
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("single_payment", true); op.put("require_delivery_address", false);
        // O cliente escolhe no site: o link abre só com a forma escolhida (pix ou cartão).
        op.put("payment_methods_enabled", "pix".equals(metodo) ? List.of("pix") : "cartao".equals(metodo) ? List.of("credit_card") : List.of("credit_card", "pix"));
        if (validoAte != null) op.put("valid_until", ISO.format(validoAte));
        if (!"cartao".equals(metodo) && pixPct != null && pixPct.signum() > 0 && pixPct.compareTo(BigDecimal.valueOf(100)) < 0) op.put("discounts", Map.of("pix", pixPct));
        b.put("options", op);

        Ext.Resp r = Ext.post(BASE + "/links", cab(), Json.str(b));
        if (!r.ok()) { Log.warn("infinitepay_link", "pedido", pedidoId, "status", r.status(), "corpo", resumo(r.corpo())); return null; }
        Map<String, Object> m; try { m = Json.map(r.corpo()); } catch (Exception e) { Log.warn("infinitepay_link_json", "pedido", pedidoId); return null; }
        String url = acharUrl(m);
        if (url == null) { Log.warn("infinitepay_link_sem_url", "pedido", pedidoId, "corpo", resumo(r.corpo())); return null; }
        Object slug = m.containsKey("slug") ? m.get("slug") : m.get("invoice_slug");
        return new Link(url, slug == null ? null : String.valueOf(slug));
    }

    /** O endereço do checkout pode vir em "url", "link" ou dentro de "data". Só aceita https da InfinitePay. */
    @SuppressWarnings("unchecked")
    private static String acharUrl(Map<String, Object> m) {
        for (String k : List.of("url", "link", "checkout_url", "payment_url")) {
            Object v = m.get(k); if (v instanceof String s && seguro(s)) return s;
        }
        for (Object v : m.values()) {
            if (v instanceof Map<?, ?> sub) { String s = acharUrl((Map<String, Object>) sub); if (s != null) return s; }
            if (v instanceof String s && seguro(s)) return s;
        }
        return null;
    }
    private static boolean seguro(String s) {
        try { var u = java.net.URI.create(s); String h = u.getHost() == null ? "" : u.getHost().toLowerCase();
            return "https".equals(u.getScheme()) && (h.equals("infinitepay.io") || h.endsWith(".infinitepay.io") || h.equals("invoice.infinitepay.io")); }
        catch (Exception e) { return false; }
    }

    public record Conferencia(boolean pago, long valor, long valorPago, String forma, int parcelas) {}

    /** Pergunta à InfinitePay se o pagamento existe e foi aprovado. Devolve null se não deu para conferir agora. */
    public Conferencia conferir(String pedidoId, String transacao, String slug) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("handle", handle()); b.put("order_nsu", pedidoId); b.put("transaction_nsu", transacao); b.put("slug", slug);
        Ext.Resp r = Ext.post(BASE + "/payment_check", cab(), Json.str(b));
        if (!r.ok()) { Log.warn("infinitepay_conferir", "pedido", pedidoId, "status", r.status()); return null; }
        Map<String, Object> m; try { m = Json.map(r.corpo()); } catch (Exception e) { return null; }
        boolean ok = Boolean.TRUE.equals(m.get("success")) && Boolean.TRUE.equals(m.get("paid"));
        return new Conferencia(ok, num(m.get("amount")), num(m.get("paid_amount")), String.valueOf(m.getOrDefault("capture_method", "")), (int) num(m.get("installments")));
    }
    private static long num(Object o) { if (o instanceof Number n) return n.longValue(); try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0; } }
    private static String resumo(String s) { return s == null ? "" : s.length() > 300 ? s.substring(0, 300) : s; }
}
