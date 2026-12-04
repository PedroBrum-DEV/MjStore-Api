package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Json;
import br.com.mjstore.Log;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Acompanhamento da encomenda. Com contrato dos Correios (CORREIOS_USUARIO, CORREIOS_CODIGO_ACESSO, CORREIOS_CARTAO)
 * consulta os eventos reais; sem contrato, devolve só o código e o endereço do site dos Correios.
 */
public final class Rastreio {
    private final Config cfg;
    private final Map<String, Object[]> cache = new ConcurrentHashMap<>();
    private volatile String token; private volatile long tokenAte;
    public Rastreio(Config cfg) { this.cfg = cfg; }
    public boolean ativo() { return cfg.has("CORREIOS_USUARIO") && cfg.has("CORREIOS_CODIGO_ACESSO") && cfg.has("CORREIOS_CARTAO"); }
    private String base() { return cfg.get("CORREIOS_BASE", "https://api.correios.com.br"); }

    private synchronized String token() {
        if (token != null && System.currentTimeMillis() < tokenAte) return token;
        String basic = Base64.getEncoder().encodeToString((cfg.get("CORREIOS_USUARIO", "") + ":" + cfg.get("CORREIOS_CODIGO_ACESSO", "")).getBytes(StandardCharsets.UTF_8));
        Ext.Resp r = Ext.post(base() + "/token/v1/autentica/cartaopostagem", Map.of("Authorization", "Basic " + basic, "Content-Type", "application/json"), Json.str(Map.of("numero", cfg.get("CORREIOS_CARTAO", ""))));
        if (!r.ok()) { Log.warn("correios_token_falhou", "status", r.status()); return null; }
        token = String.valueOf(Json.map(r.corpo()).get("token")); tokenAte = System.currentTimeMillis() + 50 * 60_000L;   // o token dura ~1 h
        return token;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> consultar(String codigo) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("codigo", codigo); out.put("site", "https://rastreamento.correios.com.br/app/index.php"); out.put("eventos", List.of()); out.put("fonte", "link");
        if (!ativo()) return out;
        Object[] c = cache.get(codigo);
        if (c != null && System.currentTimeMillis() - (Long) c[0] < 15 * 60_000L) return (Map<String, Object>) c[1];
        try {
            String t = token(); if (t == null) return out;
            Ext.Resp r = Ext.get(base() + "/srorastro/v1/objetos/" + codigo + "?resultado=T", Map.of("Authorization", "Bearer " + t, "Accept", "application/json"));
            if (!r.ok()) { Log.warn("correios_rastreio_falhou", "status", r.status()); return out; }
            List<Map<String, Object>> eventos = new ArrayList<>();
            Object objs = Json.map(r.corpo()).get("objetos");
            if (objs instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> o && o.get("eventos") instanceof List<?> ev)
                for (Object x : ev) if (x instanceof Map<?, ?> e) {
                    Map<String, Object> ev1 = new LinkedHashMap<>();
                    ev1.put("quando", e.get("dtHrCriado")); ev1.put("descricao", e.get("descricao"));
                    Object un = e.get("unidade"); String local = "";
                    if (un instanceof Map<?, ?> u) { Object end = u.get("endereco"); if (end instanceof Map<?, ?> en) local = Objects.toString(en.get("cidade"), "") + (en.get("uf") == null ? "" : "/" + en.get("uf")); }
                    ev1.put("local", local); eventos.add(ev1);
                }
            out.put("eventos", eventos); out.put("fonte", "correios");
            if (cache.size() > 2000) cache.clear();
            cache.put(codigo, new Object[]{System.currentTimeMillis(), out});
        } catch (RuntimeException e) { Log.erro("correios_erro", e); }
        return out;
    }
}
