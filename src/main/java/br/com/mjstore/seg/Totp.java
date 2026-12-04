package br.com.mjstore.seg;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** Código de 6 dígitos do app autenticador (RFC 6238: HMAC-SHA1, 30 s). */
public final class Totp {
    private Totp() {}
    private static final String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    public static final long PERIODO = 30;

    public static String novoSegredo() { byte[] b = new byte[20]; new SecureRandom().nextBytes(b); return base32(b); }

    public static String uri(String emissor, String conta, String segredo) {
        String e = URLEncoder.encode(emissor, StandardCharsets.UTF_8).replace("+", "%20"), c = URLEncoder.encode(conta, StandardCharsets.UTF_8).replace("+", "%20");
        return "otpauth://totp/" + e + ":" + c + "?secret=" + segredo + "&issuer=" + e + "&algorithm=SHA1&digits=6&period=30";
    }
    public static long passo(long epochSegundos) { return epochSegundos / PERIODO; }

    public static String codigo(String segredoB32, long passo, int digitos) {
        try {
            byte[] msg = new byte[8];
            for (int i = 0; i < 8; i++) msg[i] = (byte) (passo >> (8 * (7 - i)));
            Mac m = Mac.getInstance("HmacSHA1"); m.init(new SecretKeySpec(decode32(segredoB32), "HmacSHA1"));
            byte[] h = m.doFinal(msg); int o = h[h.length - 1] & 0xf;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
            long mod = 1; for (int i = 0; i < digitos; i++) mod *= 10;
            return String.format("%0" + digitos + "d", bin % mod);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /**
     * Confere o código aceitando 1 passo para trás/frente (relógio do celular). Devolve o passo que bateu
     * ou -1. O chamador deve recusar passo <= ao último usado (impede reuso do mesmo código).
     */
    public static long verificar(String segredo, String digitado, long agoraSegundos) {
        if (digitado == null || !digitado.matches("\\d{6}")) return -1;
        long p = passo(agoraSegundos), achado = -1;
        for (long d = -1; d <= 1; d++) {   // sem retorno antecipado: tempo igual para código certo ou errado
            if (MessageDigest.isEqual(codigo(segredo, p + d, 6).getBytes(StandardCharsets.UTF_8), digitado.getBytes(StandardCharsets.UTF_8))) achado = p + d;
        }
        return achado;
    }

    static String base32(byte[] b) {
        StringBuilder s = new StringBuilder(); int buf = 0, bits = 0;
        for (byte x : b) { buf = (buf << 8) | (x & 0xff); bits += 8; while (bits >= 5) { s.append(B32.charAt((buf >> (bits - 5)) & 31)); bits -= 5; } }
        if (bits > 0) s.append(B32.charAt((buf << (5 - bits)) & 31));
        return s.toString();
    }
    static byte[] decode32(String s) {
        s = s.replace("=", "").toUpperCase(); byte[] out = new byte[s.length() * 5 / 8]; int buf = 0, bits = 0, n = 0;
        for (char c : s.toCharArray()) { int v = B32.indexOf(c); if (v < 0) throw new IllegalArgumentException("base32 inválido"); buf = (buf << 5) | v; bits += 5; if (bits >= 8) { out[n++] = (byte) (buf >> (bits - 8)); bits -= 8; } }
        return out;
    }
}
