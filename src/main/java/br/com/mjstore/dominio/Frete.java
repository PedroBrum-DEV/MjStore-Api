package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.http.ApiError;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Frete por CEP. Com ME_TOKEN e CEP_ORIGEM usa o Melhor Envio (preço real dos Correios);
 * sem isso, ou se ele falhar, usa a tabela estimada por região (origem: São Paulo).
 */
public final class Frete {
    public record Opcao(String id, String nome, BigDecimal valor, String prazo, String fonte, boolean gratis) {
        Opcao comValor(BigDecimal v, boolean g) { return new Opcao(id, nome, v, prazo, fonte, g); }
    }
    private final Config cfg;
    private final Map<String, Object[]> cacheCep = new ConcurrentHashMap<>();
    public Frete(Config cfg) { this.cfg = cfg; }

    public static String soDigitos(String s) { return s == null ? "" : s.replaceAll("\\D", ""); }
    public static boolean cepValido(String cep) { return soDigitos(cep).length() == 8; }

    private static final int[][] FAIXAS = {
        {1000, 19999, 0}, {20000, 28999, 1}, {29000, 29999, 2}, {30000, 39999, 3}, {40000, 48999, 4}, {49000, 49999, 5}, {50000, 56999, 6}, {57000, 57999, 7},
        {58000, 58999, 8}, {59000, 59999, 9}, {60000, 63999, 10}, {64000, 64999, 11}, {65000, 65999, 12}, {66000, 68899, 13}, {68900, 68999, 14}, {69000, 69299, 15},
        {69300, 69399, 16}, {69400, 69899, 15}, {69900, 69999, 17}, {70000, 72799, 18}, {72800, 72999, 19}, {73000, 73699, 18}, {73700, 76799, 19}, {76800, 76999, 20},
        {77000, 77999, 21}, {78000, 78899, 22}, {78900, 78999, 20}, {79000, 79999, 23}, {80000, 87999, 24}, {88000, 89999, 25}, {90000, 99999, 26}};
    private static final String[] UFS = {"SP", "RJ", "ES", "MG", "BA", "SE", "PE", "AL", "PB", "RN", "CE", "PI", "MA", "PA", "AP", "AM", "RR", "AC", "DF", "GO", "RO", "TO", "MT", "MS", "PR", "SC", "RS"};

    public static String ufDoCep(String cep) {
        String d = soDigitos(cep); if (d.length() != 8) return null;
        int n = Integer.parseInt(d.substring(0, 5));
        for (int[] f : FAIXAS) if (n >= f[0] && n <= f[1]) return UFS[f[2]];
        return null;
    }
    // grupo -> {PAC valor, PAC prazo, SEDEX valor, SEDEX prazo}. Valores ESTIMADOS: ajuste à tarifa real da loja ou use o Melhor Envio.
    private static final Map<String, Object[]> TABELA = new HashMap<>();
    static {
        reg(new Object[]{"19.90", "3 a 5", "29.90", "1 a 2"}, "SP");
        reg(new Object[]{"24.90", "4 a 7", "39.90", "2 a 3"}, "RJ", "MG", "ES");
        reg(new Object[]{"27.90", "5 a 8", "44.90", "2 a 4"}, "PR", "SC", "RS");
        reg(new Object[]{"32.90", "6 a 9", "52.90", "3 a 4"}, "DF", "GO", "MT", "MS");
        reg(new Object[]{"36.90", "7 a 11", "59.90", "3 a 5"}, "BA", "SE", "AL", "PE", "PB", "RN", "CE", "PI", "MA");
        reg(new Object[]{"44.90", "9 a 14", "74.90", "4 a 7"}, "PA", "AP", "AM", "RR", "AC", "RO", "TO");
    }
    private static void reg(Object[] v, String... ufs) { for (String u : ufs) TABELA.put(u, v); }

    public static List<Opcao> tabela(String cep) {
        Object[] g = TABELA.get(ufDoCep(cep));
        if (g == null) return List.of();
        return List.of(new Opcao("pac", "PAC", new BigDecimal((String) g[0]), g[1] + " dias úteis", "tabela", false),
                       new Opcao("sedex", "SEDEX", new BigDecimal((String) g[2]), g[3] + " dias úteis", "tabela", false));
    }

    public static final String ENDERECO_LOJA_PADRAO = "Rua Guilherme Vokurka, 181 - Jardim Piracuama, São Paulo - SP, 05763-410";
    /** Endereço da loja (retirada e ponto de coleta da Uber Moto). Configurável por LOJA_ENDERECO. */
    public String enderecoLoja() { String e = cfg.get("LOJA_ENDERECO", ""); return e.isBlank() ? ENDERECO_LOJA_PADRAO : e.trim(); }
    /** Uber Moto só faz sentido na Grande São Paulo (CEPs 01000-000 a 09999-999). */
    public static boolean atendeUber(String cep) { String d = soDigitos(cep); if (d.length() != 8) return false; int n = Integer.parseInt(d.substring(0, 5)); return n >= 1000 && n <= 9999; }

    /** Opções para o CEP (Correios + retirada na loja + Uber Moto quando atende), sem o desconto de frete grátis. */
    public List<Opcao> cotar(String cep, int qtd) {
        List<Opcao> ops = new ArrayList<>(cotarCorreios(cep, qtd));
        ops.add(new Opcao("retirada", "Retirar na loja", BigDecimal.ZERO, "Pronto em até 1 dia útil após o pagamento", "loja", false));
        if (atendeUber(cep)) ops.add(new Opcao("uber", "Uber Moto", BigDecimal.ZERO, "Você chama e paga a Uber Moto direto no app", "uber", false));
        return ops;
    }
    private static boolean correios(Opcao o) { return o.id().equals("pac") || o.id().equals("sedex"); }

    @SuppressWarnings("unchecked")
    private List<Opcao> cotarCorreios(String cep, int qtd) {
        if (!cepValido(cep)) throw ApiError.invalido("CEP inválido.");
        String token = cfg.get("ME_TOKEN", ""), origem = soDigitos(cfg.get("CEP_ORIGEM", ""));
        if (!token.isEmpty() && origem.length() == 8) {
            try {
                int n = Math.max(1, Math.min(20, qtd));
                Map<String, Object> corpo = Map.of("from", Map.of("postal_code", origem), "to", Map.of("postal_code", soDigitos(cep)), "services", "1,2",
                    "products", List.of(Map.of("id", "camisas", "width", 25, "height", Math.min(30, 3 * n), "length", 30, "weight", 0.3 * n, "insurance_value", 0, "quantity", 1)));
                Ext.Resp r = Ext.post(cfg.get("ME_BASE", "https://melhorenvio.com.br") + "/api/v2/me/shipment/calculate",
                    Map.of("Authorization", "Bearer " + token, "Content-Type", "application/json", "Accept", "application/json", "User-Agent", cfg.nomeLoja() + " (" + cfg.get("EMAIL_LOJA", "contato") + ")"), Json.str(corpo));
                if (r.ok()) {
                    List<Opcao> ops = new ArrayList<>();
                    Object raiz = Json.parse(r.corpo());
                    if (raiz instanceof List<?> l) for (Object o : l) {
                        Map<String, Object> x = (Map<String, Object>) o;
                        Object id = x.get("id"); Object preco = x.get("custom_price") != null ? x.get("custom_price") : x.get("price");
                        if (x.get("error") != null || preco == null || !(id instanceof Number num) || (num.intValue() != 1 && num.intValue() != 2)) continue;
                        String prazo = x.get("delivery_range") instanceof Map<?, ?> dr ? dr.get("min") + " a " + dr.get("max") + " dias úteis" : x.get("delivery_time") + " dias úteis";
                        ops.add(new Opcao(num.intValue() == 1 ? "pac" : "sedex", num.intValue() == 1 ? "PAC" : "SEDEX", new BigDecimal(String.valueOf(preco)).setScale(2, RoundingMode.HALF_UP), prazo, "melhorenvio", false));
                    }
                    if (!ops.isEmpty()) return ops;
                } else Log.warn("melhor_envio_falhou", "status", r.status());
            } catch (RuntimeException e) { Log.erro("melhor_envio_erro", e); }
        }
        List<Opcao> t = tabela(cep);
        if (t.isEmpty()) throw ApiError.invalido("Não atendemos este CEP.");
        return t;
    }

    /** A opção dos Correios mais barata sai grátis acima do mínimo ou com cupom de frete grátis (retirada e Uber já não cobram nada). */
    public static List<Opcao> aplicarGratis(List<Opcao> ops, BigDecimal subtotal, boolean cupomFrete, BigDecimal minimo) {
        if (ops.stream().noneMatch(Frete::correios) || !(cupomFrete || subtotal.compareTo(minimo) >= 0)) return ops;
        BigDecimal menor = ops.stream().filter(Frete::correios).map(Opcao::valor).min(Comparator.naturalOrder()).get();
        boolean[] usado = {false}; List<Opcao> out = new ArrayList<>();
        for (Opcao o : ops) { if (!usado[0] && correios(o) && o.valor().compareTo(menor) == 0) { usado[0] = true; out.add(o.comValor(BigDecimal.ZERO, true)); } else out.add(o); }
        return out;
    }

    /** Endereço pelo CEP (ViaCEP), com cache de 24 h. O app chama o nosso servidor: o ViaCEP não vê o IP do cliente. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> buscarCep(String cep) {
        String d = soDigitos(cep); if (d.length() != 8) throw ApiError.invalido("CEP inválido.");
        Object[] c = cacheCep.get(d);
        if (c != null && System.currentTimeMillis() - (Long) c[0] < 86_400_000L) { if (c[1] == null) throw ApiError.naoEncontrado("CEP não encontrado."); return (Map<String, Object>) c[1]; }
        Ext.Resp r = Ext.get(cfg.get("VIACEP_BASE", "https://viacep.com.br") + "/ws/" + d + "/json/", Map.of("Accept", "application/json"));
        if (!r.ok()) throw new ApiError(502, "indisponivel", "Não foi possível consultar o CEP agora. Preencha o endereço manualmente.");
        Map<String, Object> j = Json.map(r.corpo());
        if (cacheCep.size() > 5000) cacheCep.clear();
        if (Boolean.TRUE.equals(j.get("erro"))) { cacheCep.put(d, new Object[]{System.currentTimeMillis(), null}); throw ApiError.naoEncontrado("CEP não encontrado."); }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cep", d); m.put("rua", Objects.toString(j.get("logradouro"), "")); m.put("bairro", Objects.toString(j.get("bairro"), "")); m.put("cidade", Objects.toString(j.get("localidade"), "")); m.put("uf", Objects.toString(j.get("uf"), ""));
        cacheCep.put(d, new Object[]{System.currentTimeMillis(), m});
        return m;
    }
}
