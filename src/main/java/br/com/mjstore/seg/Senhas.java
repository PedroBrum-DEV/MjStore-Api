package br.com.mjstore.seg;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/** Senhas com PBKDF2-HMAC-SHA256 (600 mil iterações por padrão, recomendação OWASP) e sal único. */
public final class Senhas {
    private Senhas() {}
    private static final SecureRandom RND = new SecureRandom();
    private static final Set<String> COMUNS = Set.of("123456789012", "senha1234567", "password1234", "qwertyuiop12", "mjstore12345", "administrador", "1234567890ab");

    public static String hash(String senha, int iter) {
        byte[] sal = new byte[16]; RND.nextBytes(sal);
        return "pbkdf2$" + iter + "$" + Base64.getEncoder().encodeToString(sal) + "$" + Base64.getEncoder().encodeToString(calc(senha, sal, iter));
    }
    public static boolean confere(String senha, String guardado) {
        try {
            String[] p = guardado.split("\\$");
            if (p.length != 4 || !p[0].equals("pbkdf2")) return false;
            int iter = Integer.parseInt(p[1]);
            return MessageDigest.isEqual(calc(senha, Base64.getDecoder().decode(p[2]), iter), Base64.getDecoder().decode(p[3]));
        } catch (RuntimeException e) { return false; }
    }
    public static boolean precisaRehash(String guardado, int iterAtual) {
        try { return Integer.parseInt(guardado.split("\\$")[1]) < iterAtual; } catch (RuntimeException e) { return true; }
    }
    private static byte[] calc(String senha, byte[] sal, int iter) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(senha.toCharArray(), sal, iter, 256)).getEncoded();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    /** Gasta o mesmo tempo quando o usuário não existe, para não revelar quais e-mails têm conta. */
    public static void gastarTempo(String senha, int iter) { calc(senha, new byte[16], iter); }

    /** Devolve a mensagem de erro, ou null se a senha serve. */
    public static String validar(String senha, String email, int minimo) {
        if (senha == null || senha.length() < minimo) return "A senha precisa ter pelo menos " + minimo + " caracteres.";
        if (senha.length() > 128) return "A senha pode ter no máximo 128 caracteres.";
        String local = email == null ? "" : email.toLowerCase().split("@")[0];
        if (local.length() >= 4 && senha.toLowerCase().contains(local)) return "A senha não pode conter o seu e-mail.";
        if (COMUNS.contains(senha.toLowerCase()) || senha.chars().distinct().count() < 5) return "Escolha uma senha menos previsível.";
        boolean letra = senha.chars().anyMatch(Character::isLetter), num = senha.chars().anyMatch(Character::isDigit);
        if (!letra || !num) return "Use letras e números na senha.";
        return null;
    }
}
