package br.com.mjstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Configuração por variáveis de ambiente. Nada de segredo no código. */
public final class Config {
    private final Map<String, String> m;
    public Config(Map<String, String> env) { this.m = env; }
    public static Config fromEnv() { return new Config(System.getenv()); }

    public String get(String k, String def) { String v = m.get(k); return v == null || v.isBlank() ? def : v.trim(); }
    public boolean has(String k) { return !get(k, "").isEmpty(); }
    public int num(String k, int def) { try { return Integer.parseInt(get(k, "")); } catch (NumberFormatException e) { return def; } }
    public boolean bool(String k, boolean def) { String v = get(k, ""); return v.isEmpty() ? def : v.equalsIgnoreCase("true") || v.equals("1"); }

    public boolean prod() { return get("APP_ENV", "dev").equalsIgnoreCase("production"); }
    public int porta() { return num("PORT", 8080); }
    public String nomeLoja() { return get("NOME_LOJA", "MjStore"); }
    public String urlPublica() { return get("PUBLIC_URL", "http://localhost:" + porta()).replaceAll("/+$", ""); }
    public String urlApp() { return get("APP_URL", "").replaceAll("/+$", ""); }
    public List<String> origensCors() { String v = get("CORS_ORIGINS", ""); return v.isEmpty() ? List.of() : List.of(v.split("\\s*,\\s*")); }
    public boolean exigirHttps() { return bool("REQUIRE_HTTPS", prod()); }
    public int hopsProxy() { return num("TRUST_PROXY_HOPS", 0); }
    public int pbkdf2() { return num("PBKDF2_ITER", 600_000); }

    /** Em produção, recusa iniciar com configuração insegura (falha fechada). */
    public void validarProducao() {
        if (!prod()) return;
        List<String> e = new ArrayList<>();
        if (get("JWT_SECRET", "").length() < 32) e.add("JWT_SECRET precisa ter 32+ caracteres");
        if (get("APP_ENC_KEY", "").length() < 40) e.add("APP_ENC_KEY precisa ser 32 bytes em base64");
        if (!exigirHttps()) e.add("REQUIRE_HTTPS não pode ser desligado");
        if (hopsProxy() < 1) e.add("TRUST_PROXY_HOPS precisa ser 1 ou mais (o servidor roda atrás do proxy HTTPS da hospedagem)");
        if (origensCors().contains("*")) e.add("CORS_ORIGINS não pode ser *");
        if (pbkdf2() < 210_000) e.add("PBKDF2_ITER abaixo do mínimo seguro (210000)");
        // Sem a InfinitePay a API sobe normalmente (catálogo, contas, painel); só a finalização da compra fica em manutenção.
        if (!has("INFINITEPAY_HANDLE") || !get("INFINITEPAY_API_KEY", "").startsWith("inchk_")) Log.warn("infinitepay_nao_configurada", "acao", "defina INFINITEPAY_HANDLE e INFINITEPAY_API_KEY (inchk_) no Render para liberar o pagamento");
        if (!has("PUBLIC_URL") || !urlPublica().startsWith("https://")) e.add("PUBLIC_URL precisa ser https://");
        if (!has("DATABASE_URL") && !has("JDBC_URL")) e.add("DATABASE_URL não definida");
        if (!e.isEmpty()) throw new IllegalStateException("Configuração insegura para produção: " + String.join("; ", e));
    }
}
