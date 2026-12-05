package br.com.mjstore.http;

import br.com.mjstore.Config;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.seg.Cripto;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;

/** Servidor HTTP: roteador, cabeçalhos de segurança, CORS, HTTPS, limite de uso, tamanho de corpo e tratamento de erros. */
public final class Web {
    public enum Papel { PUBLICO, CLIENTE, ADMIN, MFA }
    public interface Handler { Object handle(Ctx c) throws Exception; }
    public interface Autenticador { Principal autenticar(String bearer, Papel papel); }
    public interface Relator { void relatar(Throwable t, String reqId, String rota); }
    public interface Limitador { boolean excedeu(String chave, int max, int janelaS); }

    /** Resposta com controle total (binários, status e cabeçalhos próprios). */
    public record Resp(int status, String tipo, byte[] corpo, Map<String, String> cab) {
        public static Resp json(int status, Object o) { return new Resp(status, "application/json; charset=utf-8", Json.str(o).getBytes(StandardCharsets.UTF_8), Map.of()); }
        public static Resp bytes(String tipo, byte[] b, Map<String, String> cab) { return new Resp(200, tipo, b, cab); }
    }

    public final class Rota {
        final String metodo; final String[] segs; final Handler h; final Papel papel;
        String limNome; int limMax, limJanela; int maxCorpo;
        // Corpo máximo por padrão: 16 KB nas rotas públicas (carrinho com 30 itens cabe folgado), 64 KB no painel. Imagens usam corpoMax().
        Rota(String m, String p, Papel papel, Handler h) { this.metodo = m; this.segs = p.substring(1).split("/"); this.papel = papel; this.h = h; this.maxCorpo = p.startsWith("/api/admin") ? 64 * 1024 : 16 * 1024; }
        /** No máximo "max" chamadas por IP a cada "janelaS" segundos. */
        public Rota limite(String nome, int max, int janelaS) { limNome = nome; limMax = max; limJanela = janelaS; return this; }
        public Rota corpoMax(int bytes) { maxCorpo = bytes; return this; }
    }

    public final class Ctx {
        public final HttpExchange ex; public final Map<String, String> caminho = new HashMap<>(), query = new HashMap<>();
        public final String reqId, ip; public Principal usuario; private byte[] corpo; private final int maxCorpo;
        Ctx(HttpExchange ex, String reqId, String ip, int maxCorpo) { this.ex = ex; this.reqId = reqId; this.ip = ip; this.maxCorpo = maxCorpo; }
        public String cab(String n) { return ex.getRequestHeaders().getFirst(n); }
        /** O cabeçalho Origin, se for um dos sites cadastrados em CORS_ORIGINS. Navegadores sempre enviam Origin em POST: serve de defesa contra CSRF. */
        public String origemPermitida() { String o = cab("Origin"); return o != null && cfg.origensCors().contains(o) ? o : null; }
        public String cookie(String nome) {
            String h = cab("Cookie"); if (h == null) return null;
            for (String p : h.split(";")) { int i = p.indexOf('='); if (i > 0 && p.substring(0, i).trim().equals(nome)) return p.substring(i + 1).trim(); }
            return null;
        }
        public String bearer() { String a = cab("Authorization"); return a != null && a.regionMatches(true, 0, "Bearer ", 0, 7) ? a.substring(7).trim() : null; }
        public byte[] bytes() throws IOException {
            if (corpo != null) return corpo;
            String cl = cab("Content-Length");
            try (InputStream in = ex.getRequestBody()) {
                if (cl != null) {
                    long tam; try { tam = Long.parseLong(cl); } catch (NumberFormatException e) { throw ApiError.invalido("Content-Length inválido."); }
                    if (tam > maxCorpo) { descartar(in, tam); throw new ApiError(413, "grande_demais", "Conteúdo grande demais."); }
                }
                ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) { o.write(b, 0, n); if (o.size() > maxCorpo) { descartar(in, TETO_DESCARTE); throw new ApiError(413, "grande_demais", "Conteúdo grande demais."); } }
                return corpo = o.toByteArray();
            }
        }
        /** Corpo como objeto JSON. Corpo vazio vira {}. */
        public Map<String, Object> json() throws IOException {
            byte[] b = bytes(); if (b.length == 0) return new HashMap<>();
            try { return Json.map(new String(b, StandardCharsets.UTF_8)); } catch (IllegalArgumentException e) { throw ApiError.invalido("JSON inválido."); }
        }
    }

    private static final long TETO_DESCARTE = 16L * 1024 * 1024;
    /** Lê e joga fora o corpo de uma requisição recusada (até um teto). Sem isso, a conexão cai antes de o cliente receber o erro. */
    static void descartar(InputStream in, long declarado) {
        try { long resta = Math.min(declarado, TETO_DESCARTE); byte[] b = new byte[16384]; int n; while (resta > 0 && (n = in.read(b, 0, (int) Math.min(b.length, resta))) > 0) resta -= n; }
        catch (IOException ignore) {}
    }

    // Limite geral por IP (em memória, sem tocar no banco): segura varredura e inundação. As rotas sensíveis têm limites próprios, mais apertados.
    private final Map<String, int[]> global = new java.util.concurrent.ConcurrentHashMap<>();
    private boolean passouDoGlobal(String ip) {
        int max = cfg.num("LIMITE_GLOBAL_POR_MIN", 600); if (max <= 0) return false;
        long minuto = System.currentTimeMillis() / 60_000L; String k = ip + ":" + minuto;
        if (global.size() > 50_000) global.keySet().removeIf(x -> !x.endsWith(":" + minuto));
        return global.computeIfAbsent(k, x -> new int[1])[0]++ >= max;
    }

    private final Config cfg; private final Autenticador auth; private final Relator relator; private final Limitador limitador;
    private final List<Rota> rotas = new ArrayList<>(); private HttpServer server;

    public Web(Config cfg, Autenticador auth, Limitador limitador, Relator relator) { this.cfg = cfg; this.auth = auth; this.limitador = limitador; this.relator = relator; }

    public Rota add(String metodo, String caminho, Papel papel, Handler h) { Rota r = new Rota(metodo, caminho, papel, h); rotas.add(r); return r; }
    public Rota get(String c, Papel p, Handler h) { return add("GET", c, p, h); }
    public Rota post(String c, Papel p, Handler h) { return add("POST", c, p, h); }
    public Rota put(String c, Papel p, Handler h) { return add("PUT", c, p, h); }
    public Rota delete(String c, Papel p, Handler h) { return add("DELETE", c, p, h); }

    public int iniciar(int porta) throws IOException {
        // Contra conexões lentas (slowloris): o servidor do JDK não tem prazo por padrão. Estas propriedades precisam estar definidas antes de criar o servidor.
        System.setProperty("sun.net.httpserver.maxReqTime", "20");       // segundos para o cliente terminar de enviar a requisição
        System.setProperty("sun.net.httpserver.maxRspTime", "60");       // segundos para a resposta terminar
        System.setProperty("sun.net.httpserver.idleInterval", "30");     // conexão parada é fechada
        System.setProperty("sun.net.httpserver.maxIdleConnections", "200");
        server = HttpServer.create(new InetSocketAddress(porta), 256);
        server.createContext("/", this::tratar);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        return server.getAddress().getPort();
    }
    public void parar() { if (server != null) server.stop(2); }

    // ───────── ciclo de uma requisição ─────────
    private void tratar(HttpExchange ex) throws IOException {
        long t0 = System.nanoTime();
        String reqId = Cripto.aleatorio(9), ip = ipDe(ex), rotaTxt = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
        int status = 500;
        try {
            Resp r = processar(ex, reqId, ip);
            status = r.status;
            escrever(ex, r, reqId);
        } catch (Throwable t) {   // última rede de proteção: nunca derruba a thread nem vaza detalhe
            try { escrever(ex, Resp.json(500, Map.of("erro", Map.of("codigo", "interno", "mensagem", "Erro interno."), "id", reqId)), reqId); } catch (Throwable ignore) {}
            Log.erro("falha_tratar", t, "id", reqId);
        } finally {
            Log.info("req", "id", reqId, "m", ex.getRequestMethod(), "rota", ex.getRequestURI().getPath(), "status", status, "ms", (System.nanoTime() - t0) / 1_000_000, "ip", Cripto.sha256(ip).substring(0, 10));
            ex.close();
        }
    }

    private Resp processar(HttpExchange ex, String reqId, String ip) {
        String metodo = ex.getRequestMethod(), path = ex.getRequestURI().getPath();
        try {
            if (cfg.exigirHttps() && !"https".equalsIgnoreCase(ex.getRequestHeaders().getFirst("X-Forwarded-Proto")) && !path.equals("/saude"))
                throw ApiError.invalido("Use HTTPS.");
            if (metodo.equals("OPTIONS")) return new Resp(204, null, new byte[0], Map.of());
            if (!path.equals("/saude") && !path.startsWith("/midias/") && passouDoGlobal(ip)) {
                Resp r = erroResp(ApiError.limite("Muitas requisições. Aguarde um minuto e tente de novo."), reqId);
                return new Resp(r.status, r.tipo, r.corpo, Map.of("Retry-After", "60"));
            }
            if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            String[] segs = path.length() <= 1 ? new String[]{""} : path.substring(1).split("/", -1);
            Rota achada = null; Map<String, String> params = null; boolean caminhoExiste = false;
            for (Rota r : rotas) {
                Map<String, String> p = casar(r.segs, segs);
                if (p == null) continue;
                caminhoExiste = true;
                if (r.metodo.equals(metodo)) { achada = r; params = p; break; }
            }
            if (achada == null) throw caminhoExiste ? new ApiError(405, "metodo", "Método não permitido.") : ApiError.naoEncontrado("Rota não encontrada.");

            Ctx c = new Ctx(ex, reqId, ip, achada.maxCorpo);
            c.caminho.putAll(params); parseQuery(ex.getRequestURI().getRawQuery(), c.query);
            if (achada.limNome != null && limitador.excedeu(achada.limNome + ":" + ip, achada.limMax, achada.limJanela)) {
                ApiError e = ApiError.limite("Muitas tentativas. Aguarde um pouco e tente de novo.");
                Resp r = erroResp(e, reqId); Map<String, String> cab = new HashMap<>(r.cab); cab.put("Retry-After", String.valueOf(Math.min(achada.limJanela, 600)));
                return new Resp(r.status, r.tipo, r.corpo, cab);
            }
            if (achada.papel != Papel.PUBLICO) c.usuario = auth.autenticar(c.bearer(), achada.papel);
            Object saida = achada.h.handle(c);
            if (saida == null) return new Resp(204, null, new byte[0], Map.of());
            return saida instanceof Resp r ? r : Resp.json(200, saida);
        } catch (ApiError e) { return erroResp(e, reqId);
        } catch (IllegalArgumentException e) { return erroResp(ApiError.invalido("Dados inválidos."), reqId);
        } catch (Throwable t) {
            Log.erro("erro_nao_tratado", t, "id", reqId, "rota", metodo + " " + path);
            try { relator.relatar(t, reqId, metodo + " " + path); } catch (Throwable ignore) {}
            return Resp.json(500, Map.of("erro", Map.of("codigo", "interno", "mensagem", "Erro interno. Informe o código " + reqId + " ao suporte."), "id", reqId));
        }
    }

    private Resp erroResp(ApiError e, String reqId) { return Resp.json(e.status, Map.of("erro", Map.of("codigo", e.codigo, "mensagem", e.getMessage()), "id", reqId)); }

    private void escrever(HttpExchange ex, Resp r, String reqId) throws IOException {
        var h = ex.getResponseHeaders();
        h.set("X-Request-Id", reqId);
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        h.set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
        h.set("Cross-Origin-Resource-Policy", "cross-origin");
        if (cfg.exigirHttps()) h.set("Strict-Transport-Security", "max-age=63072000; includeSubDomains");
        h.set("Cache-Control", "no-store");
        String origem = ex.getRequestHeaders().getFirst("Origin");
        if (origem != null && cfg.origensCors().contains(origem)) {
            h.set("Access-Control-Allow-Origin", origem); h.set("Vary", "Origin"); h.set("Access-Control-Allow-Credentials", "true");
            h.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
            h.set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Pedido-Token, Idempotency-Key");
            h.set("Access-Control-Max-Age", "600");
        }
        r.cab.forEach(h::set);   // por último: a rota pode trocar o Cache-Control (ex.: imagens)
        if (r.tipo != null) h.set("Content-Type", r.tipo);
        if (r.corpo.length == 0) { ex.sendResponseHeaders(r.status, -1); return; }
        ex.sendResponseHeaders(r.status, r.corpo.length);
        ex.getResponseBody().write(r.corpo);
    }

    private final java.util.concurrent.atomic.AtomicInteger diag = new java.util.concurrent.atomic.AtomicInteger();
    private String ipDe(HttpExchange ex) {
        // Diagnóstico temporário (DIAGNOSTICO_IP=true): mostra nos logs QUANTOS endereços o proxy da hospedagem põe no X-Forwarded-For,
        // para acertar o TRUST_PROXY_HOPS. Registra só contagens e presença de cabeçalhos, nunca o endereço de ninguém.
        if (cfg.bool("DIAGNOSTICO_IP", false) && diag.incrementAndGet() <= 30) {
            String x = ex.getRequestHeaders().getFirst("X-Forwarded-For");
            Log.info("diag_ip", "entradas_xff", x == null || x.isBlank() ? 0 : x.split(",").length, "hops_configurado", cfg.hopsProxy(),
                "cf_connecting_ip", ex.getRequestHeaders().containsKey("Cf-Connecting-Ip"), "x_real_ip", ex.getRequestHeaders().containsKey("X-Real-Ip"), "proto", String.valueOf(ex.getRequestHeaders().getFirst("X-Forwarded-Proto")));
        }
        String remoto = ex.getRemoteAddress().getAddress().getHostAddress();
        int hops = cfg.hopsProxy();
        if (hops <= 0) return remoto;
        String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        if (xff == null || xff.isBlank()) return remoto;
        String[] l = xff.split("\\s*,\\s*");
        // Confia só nos "hops" últimos proxies: o cliente real é o que o proxy mais próximo viu (a posição de trás para frente).
        int i = l.length - hops;
        return (i >= 0 ? l[i] : l[0]).replaceAll("[^0-9a-fA-F:.]", "");
    }

    static Map<String, String> casar(String[] padrao, String[] segs) {
        if (padrao.length != segs.length) return null;
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < padrao.length; i++) {
            if (padrao[i].startsWith("{") && padrao[i].endsWith("}")) { if (segs[i].isEmpty()) return null; m.put(padrao[i].substring(1, padrao[i].length() - 1), URLDecoder.decode(segs[i], StandardCharsets.UTF_8)); }
            else if (!padrao[i].equals(segs[i])) return null;
        }
        return m;
    }
    static void parseQuery(String q, Map<String, String> out) {
        if (q == null || q.isEmpty()) return;
        for (String par : q.split("&")) {
            int i = par.indexOf('='); String k = i < 0 ? par : par.substring(0, i), v = i < 0 ? "" : par.substring(i + 1);
            try { out.putIfAbsent(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8)); } catch (IllegalArgumentException ignore) {}
        }
    }
}
