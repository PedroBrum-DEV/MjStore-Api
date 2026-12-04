package br.com.mjstore.dominio;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** Chamadas a serviços externos (Resend, ViaCEP, Melhor Envio, Correios...). Sempre com prazo: nunca fica pendurado. */
public final class Ext {
    private Ext() {}
    public record Resp(int status, String corpo) { public boolean ok() { return status >= 200 && status < 300; } }
    private static final HttpClient C = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    public static Resp get(String url, Map<String, String> cab) { return enviar("GET", url, cab, null, 10); }
    public static Resp post(String url, Map<String, String> cab, String corpo) { return enviar("POST", url, cab, corpo, 15); }

    public static Resp enviar(String metodo, String url, Map<String, String> cab, String corpo, int segundos) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(segundos));
            cab.forEach(b::header);
            b.method(metodo, corpo == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(corpo, StandardCharsets.UTF_8));
            HttpResponse<String> r = C.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Resp(r.statusCode(), r.body());
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return new Resp(0, "interrompido"); }
        catch (Exception e) { return new Resp(0, e.getClass().getSimpleName()); }
    }
}
