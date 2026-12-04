package br.com.mjstore.dominio;

import br.com.mjstore.Config;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.http.Web;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Envia erros inesperados ao Sentry (se SENTRY_DSN estiver definido). Nunca envia corpo de requisição, senha ou token; e-mails são mascarados. */
public final class Erros implements Web.Relator {
    private final Config cfg; private final String dsn;
    private final AtomicInteger naJanela = new AtomicInteger(); private volatile long janelaAte;
    public Erros(Config cfg) { this.cfg = cfg; this.dsn = cfg.get("SENTRY_DSN", ""); }

    @Override public void relatar(Throwable t, String reqId, String rota) {
        if (dsn.isEmpty()) return;
        long agora = System.currentTimeMillis();
        if (agora > janelaAte) { janelaAte = agora + 60_000; naJanela.set(0); }
        if (naJanela.incrementAndGet() > 30) return;   // no máximo 30 por minuto: um erro em laço não derruba o plano
        Thread.ofVirtual().start(() -> {
            try {
                URI u = URI.create(dsn); String chave = u.getUserInfo(), projeto = u.getPath().replaceAll("^/", "");
                String eventoId = UUID.randomUUID().toString().replace("-", "");
                List<Map<String, Object>> frames = new ArrayList<>();
                for (StackTraceElement e : t.getStackTrace()) frames.add(Map.of("filename", String.valueOf(e.getFileName()), "function", e.getClassName() + "." + e.getMethodName(), "lineno", e.getLineNumber()));
                Collections.reverse(frames);   // o Sentry espera do mais antigo para o mais recente
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("event_id", eventoId); ev.put("timestamp", Instant.now().toString()); ev.put("platform", "java"); ev.put("level", "error");
                ev.put("environment", cfg.get("APP_ENV", "dev")); ev.put("release", "mjstore-backend@1.0.0");
                ev.put("exception", Map.of("values", List.of(Map.of("type", t.getClass().getName(), "value", String.valueOf(t.getMessage()).replaceAll("[\\w.+-]+@[\\w-]+\\.[\\w.]+", "***@***"), "stacktrace", Map.of("frames", frames)))));
                ev.put("tags", Map.of("request_id", reqId, "rota", rota));
                String corpo = Json.str(Map.of("event_id", eventoId, "sent_at", Instant.now().toString(), "dsn", dsn)) + "\n" + Json.str(Map.of("type", "event")) + "\n" + Json.str(ev) + "\n";
                Ext.Resp r = Ext.post(u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/api/" + projeto + "/envelope/",
                    Map.of("Content-Type", "application/x-sentry-envelope", "X-Sentry-Auth", "Sentry sentry_version=7, sentry_client=mjstore-backend/1.0, sentry_key=" + chave), corpo);
                if (!r.ok()) Log.warn("sentry_falhou", "status", r.status());
            } catch (RuntimeException e) { Log.warn("sentry_erro", "erro", e.getClass().getSimpleName()); }
        });
    }
}
