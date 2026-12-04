package br.com.mjstore.dominio;

import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;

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
}
