package br.com.mjstore;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Servidor falso de Resend, ViaCEP, Melhor Envio e Correios, para os testes não dependerem da internet. */
public final class Externo implements AutoCloseable {
    public final HttpServer srv; public final String base;
    public final List<String[]> chamadas = new CopyOnWriteArrayList<>();          // {metodo, caminho, corpo}
    public volatile int resendStatus = 200;

    public Externo() throws Exception {
        srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String m = ex.getRequestMethod(), p = ex.getRequestURI().getPath(), q = ex.getRequestURI().getRawQuery();
            String corpo = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            chamadas.add(new String[]{m, p + (q == null ? "" : "?" + q), corpo});
            int st = 200; String resp = "{}";
            if (p.equals("/emails")) { st = resendStatus; resp = st == 200 ? "{\"id\":\"e1\"}" : "{\"message\":\"falha\"}"; }
            else if (p.matches("/ws/\\d{8}/json/")) { resp = p.contains("99999999") ? "{\"erro\":true}" : "{\"logradouro\":\"Avenida Paulista\",\"bairro\":\"Bela Vista\",\"localidade\":\"São Paulo\",\"uf\":\"SP\"}"; }
            else if (p.equals("/api/v2/me/shipment/calculate")) resp = "[{\"id\":1,\"price\":\"21.50\",\"custom_price\":\"20.10\",\"delivery_range\":{\"min\":3,\"max\":6}},{\"id\":2,\"price\":\"35.90\",\"delivery_time\":2},{\"id\":3,\"error\":\"fora\"},{\"id\":4,\"price\":\"9.00\"}]";
            else if (p.equals("/token/v1/autentica/cartaopostagem")) resp = "{\"token\":\"TOK-CORREIOS\"}";
            else if (p.startsWith("/srorastro/v1/objetos/")) resp = "{\"objetos\":[{\"eventos\":[{\"dtHrCriado\":\"2026-11-20T10:00:00\",\"descricao\":\"Objeto postado\",\"unidade\":{\"endereco\":{\"cidade\":\"Sao Paulo\",\"uf\":\"SP\"}}}]}]}";
            else { st = 404; }
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json"); ex.sendResponseHeaders(st, b.length); ex.getResponseBody().write(b); ex.close();
        });
        srv.start(); base = "http://127.0.0.1:" + srv.getAddress().getPort();
    }
    public List<String[]> de(String prefixo) { return chamadas.stream().filter(c -> c[1].startsWith(prefixo)).toList(); }
    @Override public void close() { srv.stop(0); }
}
