package br.com.mjstore;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Cliente HTTP dos testes. Cada teste usa um IP diferente (X-Forwarded-For) para os limites de uso não se misturarem. */
public final class Http {
    public record R(int status, String raw, HttpHeaders h, byte[] bytes) {
        @SuppressWarnings("unchecked") public Map<String, Object> json() { return (Map<String, Object>) Json.parse(raw); }
        public Object get(String k) { return json().get(k); }
        @SuppressWarnings("unchecked") public Map<String, Object> obj(String k) { return (Map<String, Object>) json().get(k); }
        @SuppressWarnings("unchecked") public java.util.List<Object> lista(String k) { return (java.util.List<Object>) json().get(k); }
        public String cab(String n) { return h.firstValue(n).orElse(null); }
    }
    private static final HttpClient C = HttpClient.newHttpClient();
    private static final AtomicInteger IPS = new AtomicInteger(10);
    public static String ipNovo() { int n = IPS.incrementAndGet(); return "10." + (n >> 8 & 255) + "." + (n & 255) + ".7"; }

    private final String base;
    public Http(int porta) { this.base = "http://127.0.0.1:" + porta; }

    public R call(String metodo, String caminho, Object corpo, String... cab) {
        byte[] b = corpo == null ? null : corpo instanceof byte[] x ? x : Json.str(corpo).getBytes(StandardCharsets.UTF_8);
        return enviar(metodo, caminho, b, corpo instanceof byte[] ? "application/octet-stream" : "application/json", cab);
    }
    public R enviar(String metodo, String caminho, byte[] corpo, String tipo, String... cab) {
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base + caminho));
            boolean temIp = false;
            for (int i = 0; i + 1 < cab.length; i += 2) { rb.header(cab[i], cab[i + 1]); if (cab[i].equalsIgnoreCase("X-Forwarded-For")) temIp = true; }
            if (!temIp) rb.header("X-Forwarded-For", ipNovo());
            if (corpo != null) rb.header("Content-Type", tipo);
            rb.method(metodo, corpo == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(corpo));
            HttpResponse<byte[]> r = C.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new R(r.statusCode(), new String(r.body(), StandardCharsets.UTF_8), r.headers(), r.body());
        } catch (Exception e) { throw new RuntimeException(e); }
    }
    public R get(String c, String... cab) { return call("GET", c, null, cab); }
    public R post(String c, Object b, String... cab) { return call("POST", c, b, cab); }
    public R put(String c, Object b, String... cab) { return call("PUT", c, b, cab); }
    public R delete(String c, Object b, String... cab) { return call("DELETE", c, b, cab); }
    public static String[] auth(String token) { return new String[]{"Authorization", "Bearer " + token}; }
}
