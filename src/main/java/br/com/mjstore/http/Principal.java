package br.com.mjstore.http;

/** Quem está fazendo a requisição. tipo: "admin", "cliente" ou "mfa" (login de admin ainda sem o código). */
public record Principal(String tipo, String id, String email) {
    public boolean admin() { return "admin".equals(tipo); }
}
