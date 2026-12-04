package br.com.mjstore.dominio;

import br.com.mjstore.Db;
import br.com.mjstore.Json;
import br.com.mjstore.Rows;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.http.Auditoria;
import br.com.mjstore.http.Principal;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/** Configurações da loja guardadas no banco e editáveis pelo painel (frete grátis, desconto do Pix, prazos). */
public final class Ajustes {
    /** chave -> {mínimo, máximo}: o painel só aceita valores dentro destes limites. */
    private static final Map<String, double[]> PERMITIDAS = Map.of(
        "frete_gratis_minimo", new double[]{0, 100000}, "pix_desconto_pct", new double[]{0, 50},
        "pedido_expira_horas_pix", new double[]{1, 336}, "retencao_pedidos_anos", new double[]{5, 20});
    private final Db db; private volatile long carregadoEm; private volatile Map<String, BigDecimal> cache = Map.of();
    public Ajustes(Db db) { this.db = db; }

    private Map<String, BigDecimal> mapa() {
        if (System.currentTimeMillis() - carregadoEm > 30_000) {
            Map<String, BigDecimal> m = new LinkedHashMap<>();
            for (var r : db.q("select chave, valor from configuracoes")) m.put(Rows.s(r, "chave"), new BigDecimal(String.valueOf(r.get("valor"))));
            cache = m; carregadoEm = System.currentTimeMillis();
        }
        return cache;
    }
    public BigDecimal num(String chave, double padrao) { return mapa().getOrDefault(chave, BigDecimal.valueOf(padrao)); }
    public int inteiro(String chave, int padrao) { return num(chave, padrao).intValue(); }
    public Map<String, BigDecimal> todas() { return new LinkedHashMap<>(mapa()); }

    public Map<String, BigDecimal> definir(Principal quem, String ip, String chave, Object valor) {
        double[] lim = PERMITIDAS.get(chave);
        if (lim == null) throw ApiError.invalido("Configuração desconhecida.");
        if (!(valor instanceof Number n) || n.doubleValue() < lim[0] || n.doubleValue() > lim[1]) throw ApiError.invalido("Valor fora do limite permitido (" + lim[0] + " a " + lim[1] + ").");
        BigDecimal novo = new BigDecimal(n.toString());
        db.tx(s -> {
            var antes = s.one("select valor from configuracoes where chave = ?", chave);
            s.u("insert into configuracoes (chave, valor, atualizado) values (?, ?, now()) on conflict (chave) do update set valor = excluded.valor, atualizado = now()", chave, Json.pg(novo));
            Auditoria.registrar(s, quem, ip, "configuracoes", "UPDATE", chave, antes == null ? null : antes.get("valor"), novo);
            return null;
        });
        carregadoEm = 0;
        return todas();
    }
}
