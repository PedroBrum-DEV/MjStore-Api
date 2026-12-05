package br.com.mjstore.dominio;

import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Validação de cupom (sempre no servidor). O cliente nunca recebe a lista, só testa um código. */
public final class Cupons {
    private Cupons() {}
    public record Cupom(String code, String nome, String tipo, BigDecimal valor) {
        public boolean freteGratis() { return tipo.equals("fr"); }
        public BigDecimal desconto(BigDecimal subtotal) {
            return switch (tipo) { case "pct" -> subtotal.multiply(valor).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                case "fix" -> valor.min(subtotal); default -> BigDecimal.ZERO; };
        }
    }
    public static Cupom validar(Sql s, String codigo, BigDecimal subtotal) {
        String code = codigo == null ? "" : codigo.strip().toUpperCase();
        if (!code.matches("[A-Z0-9_-]{3,20}")) throw ApiError.invalido("Cupom inválido.");
        var r = s.one("select * from cupons where code = ?", code);
        if (r == null || !Rows.b(r, "ativo")) throw ApiError.invalido("Cupom inválido.");
        if (((LocalDate) r.get("ate")).isBefore(LocalDate.now())) throw ApiError.invalido("Este cupom expirou.");
        if (Rows.d(r, "minimo").signum() > 0 && subtotal.compareTo(Rows.d(r, "minimo")) < 0) throw ApiError.invalido("Cupom válido para pedidos a partir de " + Emails.brl(Rows.d(r, "minimo")) + ".");
        if (r.get("limite_usos") != null && Rows.i(r, "usos") >= Rows.i(r, "limite_usos")) throw ApiError.invalido("Este cupom esgotou.");
        return new Cupom(code, Rows.s(r, "nome"), Rows.s(r, "tipo"), Rows.d(r, "valor"));
    }

    // ───────── cupons que o cliente resgata na conta (validade de 1 semana) ─────────
    public static final int VALIDADE_DIAS = 7;
    /** Modelos disponíveis para resgate. Cada cliente resgata cada modelo uma vez. */
    public record Modelo(String id, String nome, String descricao, String tipo, BigDecimal valor, BigDecimal minimo) {}
    public static final List<Modelo> MODELOS = List.of(
        new Modelo("cinco", "5% de desconto", "Em qualquer compra.", "pct", BigDecimal.valueOf(5), BigDecimal.ZERO),
        new Modelo("dez", "R$ 10 de desconto", "Em compras a partir de R$ 150.", "fix", BigDecimal.TEN, BigDecimal.valueOf(150)),
        new Modelo("dezpct", "10% de desconto", "Em compras a partir de R$ 250.", "pct", BigDecimal.TEN, BigDecimal.valueOf(250)),
        new Modelo("frete", "Frete grátis", "Em compras a partir de R$ 199.", "fr", BigDecimal.ZERO, BigDecimal.valueOf(199)));
    private static final SecureRandom RND = new SecureRandom();
    private static final String ALFA = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static String novoCodigo() { StringBuilder b = new StringBuilder("MJ"); for (int i = 0; i < 6; i++) b.append(ALFA.charAt(RND.nextInt(ALFA.length()))); return b.toString(); }

    /** Os modelos, cada um com o cupom já resgatado pela pessoa (se houver). */
    public static List<Map<String, Object>> meus(Sql s, UUID cliente) {
        var resg = s.q("select modelo, code, ate, usos from cupons where cliente_id = ?", cliente);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Modelo m : MODELOS) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("modelo", m.id()); o.put("nome", m.nome()); o.put("descricao", m.descricao()); o.put("tipo", m.tipo()); o.put("valor", m.valor()); o.put("minimo", m.minimo());
            for (var r : resg) if (m.id().equals(Rows.s(r, "modelo"))) {
                LocalDate ate = (LocalDate) r.get("ate");
                o.put("code", Rows.s(r, "code")); o.put("ate", ate.toString()); o.put("usado", Rows.i(r, "usos") > 0); o.put("expirado", ate.isBefore(LocalDate.now()));
            }
            out.add(o);
        }
        return out;
    }

    public static Map<String, Object> resgatar(Sql s, UUID cliente, String modelo) {
        Modelo m = MODELOS.stream().filter(x -> x.id().equals(modelo)).findFirst().orElseThrow(() -> ApiError.invalido("Cupom não encontrado."));
        if (s.one("select 1 as x from cupons where cliente_id = ? and modelo = ?", cliente, m.id()) != null) throw ApiError.invalido("Você já resgatou este cupom.");
        LocalDate ate = LocalDate.now().plusDays(VALIDADE_DIAS);
        for (int t = 0; t < 5; t++) {
            String code = novoCodigo();
            int n = s.u("insert into cupons (code, nome, tipo, valor, minimo, ate, ativo, limite_usos, cliente_id, modelo) values (?, ?, ?, ?, ?, ?, true, 1, ?, ?) on conflict do nothing",
                code, m.nome(), m.tipo(), m.valor(), m.minimo(), ate, cliente, m.id());
            if (n == 1) return Map.of("ok", true, "code", code, "ate", ate.toString(), "modelo", m.id());
            if (s.one("select 1 as x from cupons where cliente_id = ? and modelo = ?", cliente, m.id()) != null) throw ApiError.invalido("Você já resgatou este cupom.");
        }
        throw ApiError.invalido("Não foi possível resgatar agora. Tente de novo.");
    }
}
