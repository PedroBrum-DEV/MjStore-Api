package br.com.mjstore.seg;

import br.com.mjstore.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** JWT HS256 mínimo. Só aceita alg=HS256, confere assinatura em tempo constante, emissor e validade. */
public final class Jwt {
    private static final String CAB = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private final byte[] chave;
    public Jwt(String segredo) {
        if (segredo == null || segredo.length() < 32) throw new IllegalArgumentException("JWT_SECRET curto demais (mínimo 32 caracteres)");
        this.chave = segredo.getBytes(StandardCharsets.UTF_8);
    }
    public String emitir(Map<String, Object> claims, Duration validade) {
        Map<String, Object> c = new HashMap<>(claims);
        long agora = Instant.now().getEpochSecond();
        c.put("iss", "mjstore"); c.put("iat", agora); c.put("exp", agora + validade.getSeconds());
        String corpo = CAB + "." + b64(Json.str(c).getBytes(StandardCharsets.UTF_8));
        return corpo + "." + b64(hmac(corpo));
    }
    /** Devolve as claims, ou null se o token for inválido, adulterado ou vencido. */
    public Map<String, Object> verificar(String token) {
        try {
            if (token == null || token.length() > 4096) return null;
            String[] p = token.split("\\.", -1);
            if (p.length != 3) return null;
            Map<String, Object> cab = Json.map(new String(Base64.getUrlDecoder().decode(p[0]), StandardCharsets.UTF_8));
            if (!"HS256".equals(cab.get("alg"))) return null;
            if (!MessageDigest.isEqual(hmac(p[0] + "." + p[1]), Base64.getUrlDecoder().decode(p[2]))) return null;
            Map<String, Object> c = Json.map(new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8));
            if (!"mjstore".equals(c.get("iss"))) return null;
            if (!(c.get("exp") instanceof Number e) || e.longValue() <= Instant.now().getEpochSecond()) return null;
            return c;
        } catch (RuntimeException e) { return null; }
    }
    private byte[] hmac(String s) {
        try { Mac m = Mac.getInstance("HmacSHA256"); m.init(new SecretKeySpec(chave, "HmacSHA256")); return m.doFinal(s.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
}
