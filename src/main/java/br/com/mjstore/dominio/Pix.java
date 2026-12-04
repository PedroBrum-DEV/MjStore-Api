package br.com.mjstore.dominio;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;

/** "Pix copia e cola" (BR Code estático com valor), padrão do Banco Central. */
public final class Pix {
    private Pix() {}
    private static String tlv(String id, String v) { return id + String.format("%02d", v.length()) + v; }
    private static String limpar(String s, int max) {
        String t = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").replaceAll("[^A-Za-z0-9 ]", "").toUpperCase().trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
    public static String crc16(String s) {
        int crc = 0xFFFF;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) { crc ^= (b & 0xff) << 8; for (int i = 0; i < 8; i++) crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF; }
        return String.format("%04X", crc);
    }
    public static String payload(String chave, String nome, String cidade, BigDecimal valor, String txid) {
        String nm = limpar(nome, 25), cd = limpar(cidade, 15), tx = limpar(txid, 25).replace(" ", "");
        String p = tlv("00", "01") + tlv("01", "11") + tlv("26", tlv("00", "br.gov.bcb.pix") + tlv("01", chave.trim())) + tlv("52", "0000") + tlv("53", "986")
            + tlv("54", valor.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()) + tlv("58", "BR") + tlv("59", nm.isEmpty() ? "LOJA" : nm) + tlv("60", cd.isEmpty() ? "BRASIL" : cd)
            + tlv("62", tlv("05", tx.isEmpty() ? "***" : tx)) + "6304";
        return p + crc16(p);
    }
}
