package br.com.mjstore.seg;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

public final class Cripto {
    private Cripto() {}
    private static final SecureRandom RND = new SecureRandom();

    public static String sha256(String s) { return sha256(s.getBytes(StandardCharsets.UTF_8)); }
    public static String sha256(byte[] b) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); } catch (Exception e) { throw new IllegalStateException(e); } }
    public static String aleatorio(int bytes) { byte[] b = new byte[bytes]; RND.nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    public static String hmacHex(String chave, String msg) {
        try { Mac m = Mac.getInstance("HmacSHA256"); m.init(new SecretKeySpec(chave.getBytes(StandardCharsets.UTF_8), "HmacSHA256")); return HexFormat.of().formatHex(m.doFinal(msg.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static boolean igual(String a, String b) { return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)); }
    public static byte[] chave(String base64) {
        byte[] k = Base64.getDecoder().decode(base64.trim());
        if (k.length != 32) throw new IllegalArgumentException("A chave precisa ter 32 bytes em base64 (ex.: openssl rand -base64 32)");
        return k;
    }

    /** Texto pequeno (segredo do autenticador): AES-256-GCM com IV aleatório. Formato "v1:" + base64(iv + cifrado). */
    public static String cifrar(String texto, byte[] chave) {
        try {
            byte[] iv = new byte[12]; RND.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(chave, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(texto.getBytes(StandardCharsets.UTF_8));
            return "v1:" + Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static String decifrar(String guardado, byte[] chave) {
        try {
            if (!guardado.startsWith("v1:")) throw new IllegalArgumentException("formato desconhecido");
            byte[] b = Base64.getDecoder().decode(guardado.substring(3));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(chave, "AES"), new GCMParameterSpec(128, b, 0, 12));
            return new String(c.doFinal(b, 12, b.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) { throw new IllegalStateException("Não foi possível decifrar (chave errada ou dado adulterado)"); }
    }

    // ───────── Arquivos grandes (backup): blocos de 1 MiB, cada um autenticado ─────────
    // Formato: "MJB1" + prefixo do nonce (4 bytes) + blocos [tamanho (4 bytes)][cifrado+tag]. O nonce de cada bloco é
    // prefixo + contador; o contador e o marcador "último bloco" entram como dado autenticado, então reordenar,
    // remover ou cortar o arquivo faz a decifragem falhar.
    private static final int BLOCO = 1 << 20;
    private static final byte[] MAGIA = "MJB1".getBytes(StandardCharsets.US_ASCII);

    public static void cifrarFluxo(InputStream in, OutputStream out, byte[] chave) throws IOException {
        try {
            byte[] prefixo = new byte[4]; RND.nextBytes(prefixo);
            out.write(MAGIA); out.write(prefixo);
            byte[] buf = new byte[BLOCO], prox = new byte[BLOCO];
            int n = in.readNBytes(buf, 0, BLOCO); long ctr = 0;
            while (true) {
                int m = n == BLOCO ? in.readNBytes(prox, 0, BLOCO) : 0;
                boolean ultimo = m == 0;
                byte[] ct = bloco(Cipher.ENCRYPT_MODE, chave, prefixo, ctr++, ultimo, buf, n);
                out.write(ByteBuffer.allocate(4).putInt(ct.length).array()); out.write(ct);
                if (ultimo) break;
                byte[] t = buf; buf = prox; prox = t; n = m;
            }
            out.flush();
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("Falha ao cifrar", e); }
    }
    public static void decifrarFluxo(InputStream in, OutputStream out, byte[] chave) throws IOException {
        try {
            byte[] mg = in.readNBytes(4), prefixo = in.readNBytes(4);
            if (!MessageDigest.isEqual(mg, MAGIA) || prefixo.length != 4) throw new IOException("Arquivo não é um backup MjStore");
            long ctr = 0; boolean viuUltimo = false;
            while (true) {
                byte[] tam = in.readNBytes(4);
                if (tam.length == 0) break;
                if (tam.length != 4 || viuUltimo) throw new IOException("Backup truncado ou com dados extras");
                int len = ByteBuffer.wrap(tam).getInt();
                if (len < 16 || len > BLOCO + 16) throw new IOException("Backup corrompido");
                byte[] ct = in.readNBytes(len);
                if (ct.length != len) throw new IOException("Backup truncado");
                byte[] pt;
                try { pt = bloco(Cipher.DECRYPT_MODE, chave, prefixo, ctr, false, ct, ct.length); }
                catch (javax.crypto.AEADBadTagException e) { pt = bloco(Cipher.DECRYPT_MODE, chave, prefixo, ctr, true, ct, ct.length); viuUltimo = true; }
                out.write(pt); ctr++;
            }
            if (!viuUltimo) throw new IOException("Backup truncado (sem bloco final)");
            out.flush();
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("Falha ao decifrar (chave errada ou arquivo adulterado)", e); }
    }
    private static byte[] bloco(int modo, byte[] chave, byte[] prefixo, long ctr, boolean ultimo, byte[] dados, int len) throws Exception {
        byte[] iv = ByteBuffer.allocate(12).put(prefixo).putLong(ctr).array();
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(modo, new SecretKeySpec(chave, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(ByteBuffer.allocate(9).putLong(ctr).put((byte) (ultimo ? 1 : 0)).array());
        return c.doFinal(dados, 0, len);
    }
}
