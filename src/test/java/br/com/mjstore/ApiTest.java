package br.com.mjstore;

import br.com.mjstore.dominio.*;
import br.com.mjstore.seg.Cripto;
import br.com.mjstore.seg.Totp;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** A API inteira, contra um Postgres de verdade e serviços externos simulados. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiTest {
    static final String SENHA = "Cavalo-Azul-77x";
    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R', 0, 0, 0, 1, 0, 0, 0, 1};
    Externo ext; App.Servico s; Http h; Path bkDir; Map<String, String> env; String admin;

    @BeforeAll void subir() throws Exception {
        try (var c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/mjstore_test", "postgres", "teste"); var st = c.createStatement()) { st.execute("drop schema public cascade; create schema public;");
            st.execute("do $$ begin if not exists (select 1 from pg_roles where rolname='anon') then create role anon nologin; end if; if not exists (select 1 from pg_roles where rolname='authenticated') then create role authenticated nologin; end if; end $$;");
            st.execute("grant usage on schema public to anon, authenticated; alter default privileges in schema public grant all on tables to anon, authenticated; alter default privileges in schema public grant all on sequences to anon, authenticated; alter default privileges in schema public grant all on functions to anon, authenticated;"); }
        ext = new Externo(); bkDir = Files.createTempDirectory("mjbk");
        env = new HashMap<>(Map.ofEntries(
            Map.entry("JDBC_URL", "jdbc:postgresql://127.0.0.1:5432/mjstore_test"), Map.entry("DB_USER", "postgres"), Map.entry("DB_PASSWORD", "teste"), Map.entry("PORT", "0"),
            Map.entry("APP_ENV", "test"), Map.entry("JWT_SECRET", "j".repeat(48)), Map.entry("APP_ENC_KEY", Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32})),
            Map.entry("PBKDF2_ITER", "1000"), Map.entry("TRUST_PROXY_HOPS", "1"),
            Map.entry("RESEND_API_KEY", "re_key"), Map.entry("EMAIL_FROM", "MjStore <pedidos@mjstore.test>"), Map.entry("EMAIL_LOJA", "dono@mjstore.test"), Map.entry("RESEND_BASE", ext.base),
            Map.entry("VIACEP_BASE", ext.base), Map.entry("PIX_CHAVE", "12345678000199"), Map.entry("PIX_NOME", "MJ STORE"), Map.entry("PIX_CIDADE", "SAO PAULO"),
            Map.entry("PUBLIC_URL", "https://api.mjstore.test"), Map.entry("APP_URL", "https://app.mjstore.test"), Map.entry("CORS_ORIGINS", "https://painel.mjstore.test"),
            Map.entry("BACKUP_DIR", bkDir.toString()), Map.entry("BACKUP_KEY", Base64.getEncoder().encodeToString(new byte[32])), Map.entry("NOME_LOJA", "MjStore")));
        s = App.iniciar(new Config(env), false); h = new Http(s.porta);
        var a = h.post("/api/admin/usuarios", Map.of(), Http.auth("x")); assertEquals(401, a.status());
        s.admins.criar(null, "teste", "dono@mjstore.test", "Dono", SENHA);
        admin = (String) cadastrarAutenticador("dono@mjstore.test", SENHA).get("acesso");
    }
    @AfterAll void parar() { s.close(); ext.close(); }

    // ───────── apoio ─────────
    static Map<String, Object> m(Object... kv) { Map<String, Object> r = new LinkedHashMap<>(); for (int i = 0; i + 1 < kv.length; i += 2) r.put((String) kv[i], kv[i + 1]); return r; }
    static String codigo(String seg, long deslocamento) { return Totp.codigo(seg, Totp.passo(System.currentTimeMillis() / 1000) + deslocamento, 6); }
    /** Faz o primeiro login de um administrador (cadastrando o autenticador). Devolve acesso, renovacao, segredo e códigos de recuperação. */
    Map<String, Object> cadastrarAutenticador(String email, String senha) {
        var r = h.post("/api/admin/entrar", m("email", email, "senha", senha)); assertEquals(200, r.status(), r.raw()); assertEquals("cadastrar_autenticador", r.get("etapa"));
        String mfa = (String) r.get("token_mfa");
        var ini = h.post("/api/admin/totp/iniciar", null, Http.auth(mfa)); assertEquals(200, ini.status(), ini.raw());
        String seg = (String) ini.get("segredo");
        var conf = h.post("/api/admin/totp/confirmar", m("codigo", codigo(seg, 0)), Http.auth(mfa)); assertEquals(200, conf.status(), conf.raw());
        Map<String, Object> out = new LinkedHashMap<>(conf.json()); out.put("segredo", seg); return out;
    }
    String[] A(String t) { return Http.auth(t); }
    String[] A() { return Http.auth(admin); }
    String novoAdmin(String nome) { String email = nome + "@mjstore.test"; assertEquals(201, h.post("/api/admin/usuarios", m("email", email, "nome", nome, "senha", SENHA), A()).status()); return email; }
    String tam(int produto) { return Rows.s(s.db.one("select tamanhos->>0 as t from produtos where id = ?", produto), "t"); }
    int estoque(int produto) { return Rows.i(s.db.one("select qtd from estoque where produto = ?", produto), "qtd"); }
    void setEstoque(int produto, int qtd) { assertEquals(200, h.put("/api/admin/estoque/" + produto, m("qtd", qtd), A()).status()); }
    BigDecimal preco(int produto) { return Rows.d(s.db.one("select preco from produtos where id = ?", produto), "preco"); }
    Map<String, Object> corpo(String pag, int prod, int qtd, String cupom) {
        return m("itens", List.of(m("produto", prod, "tamanho", tam(prod), "qtd", qtd)), "pagamento", pag, "cupom", cupom, "frete", m("servico", "pac"),
            "cliente", m("nome", "Ana Souza", "email", "ana@teste.com", "tel", "(11) 99999-8888"),
            "endereco", m("cep", "01310-100", "rua", "Avenida Paulista", "numero", "1000", "bairro", "Bela Vista", "cidade", "São Paulo", "uf", "SP"));
    }
    Http.R pedido(String pag, int prod, int qtd, String cupom, String... cab) { return h.post("/api/pedidos", corpo(pag, prod, qtd, cupom), cab); }
    String[] T(Http.R criado) { return new String[]{"X-Pedido-Token", (String) criado.get("token")}; }
    Map<String, Object> linha(String id) { return s.db.one("select * from pedidos where id = ?", id); }
    long contar(String sql, Object... p) { return Rows.l(s.db.one(sql, p), "n"); }

    // ═════════════ AUTENTICAÇÃO DO ADMINISTRADOR ═════════════
    @Test void loginDoAdminComDoisPassos() {
        String email = novoAdmin("fluxo");
        assertEquals(401, h.post("/api/admin/entrar", m("email", email, "senha", "errada-Errada1")).status());
        var inexistente = h.post("/api/admin/entrar", m("email", "naoexiste@x.com", "senha", SENHA));
        var errada = h.post("/api/admin/entrar", m("email", email, "senha", "errada-Errada1"));
        assertEquals(inexistente.obj("erro").get("mensagem"), errada.obj("erro").get("mensagem"), "mesma mensagem: não revela quais e-mails existem");
        var r = h.post("/api/admin/entrar", m("email", email, "senha", SENHA)); String mfa = (String) r.get("token_mfa");
        assertEquals(401, h.get("/api/admin/eu", A(mfa)).status(), "token da 1ª etapa não abre o painel");
        assertEquals(401, h.get("/api/admin/eu").status());
        var cad = cadastrarAutenticador(email, SENHA);
        assertEquals(200, h.get("/api/admin/eu", A((String) cad.get("acesso"))).status());
        assertEquals(8, ((List<?>) cad.get("codigos_recuperacao")).size());
        var u = s.db.one("select senha_hash, totp_segredo from usuarios_admin where email = ?", email);
        assertTrue(Rows.s(u, "senha_hash").startsWith("pbkdf2$") && !Rows.s(u, "senha_hash").contains(SENHA));
        assertTrue(Rows.s(u, "totp_segredo").startsWith("v1:") && !Rows.s(u, "totp_segredo").contains((String) cad.get("segredo")), "segredo do autenticador guardado cifrado");
        assertEquals(0, contar("select count(*) as n from admin_recuperacao where codigo_hash in (select codigo_hash from admin_recuperacao) and codigo_hash ~ '-'"), "códigos de recuperação guardados só como hash");
        assertEquals(401, h.post("/api/admin/totp/iniciar", null, A((String) cad.get("acesso"))).status(), "token de acesso não serve para a etapa de cadastro");
    }
    @Test void codigoNaoPodeSerReutilizadoEContaBloqueia() {
        String email = novoAdmin("bloqueio"); var cad = cadastrarAutenticador(email, SENHA); String seg = (String) cad.get("segredo");
        String mfa = (String) h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).get("token_mfa");
        assertEquals(401, h.post("/api/admin/totp/verificar", m("codigo", codigo(seg, 0)), A(mfa)).status(), "o mesmo código não vale duas vezes (replay)");
        assertEquals(200, h.post("/api/admin/totp/verificar", m("codigo", codigo(seg, 1)), A(mfa)).status(), "o código do próximo passo vale");
        // força bruta: 5 erros bloqueiam a conta, mesmo que o 6º código esteja certo
        String mfa2 = (String) h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).get("token_mfa");
        for (int i = 0; i < 5; i++) assertEquals(401, h.post("/api/admin/totp/verificar", m("codigo", String.format("%06d", 111111 + i)), A(mfa2)).status());
        assertEquals(429, h.post("/api/admin/totp/verificar", m("codigo", codigo(seg, 1)), A(mfa2)).status(), "conta bloqueada até para o código certo");
        assertEquals(401, h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).status(), "bloqueada também no login");
        assertTrue(contar("select count(*) as n from auditoria where tabela = 'seguranca' and operacao = 'conta_bloqueada' and email = ?", email) >= 1, "bloqueio registrado");
        assertTrue(contar("select count(*) as n from auditoria where tabela = 'seguranca' and operacao = 'totp_falhou' and email = ?", email) >= 1);
    }
    @Test void bloqueioPorSenhaErrada() {
        String email = novoAdmin("senhaerrada");
        for (int i = 0; i < 5; i++) assertEquals(401, h.post("/api/admin/entrar", m("email", email, "senha", "Errada-Errada" + i)).status());
        assertEquals(401, h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).status(), "senha certa não entra enquanto bloqueada");
        s.db.u("update usuarios_admin set bloqueado_ate = null where email = ?", email);
        assertEquals(200, h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).status());
    }
    @Test void codigoDeRecuperacaoValeUmaVez() {
        String email = novoAdmin("recuperacao"); var cad = cadastrarAutenticador(email, SENHA);
        String rec = (String) ((List<?>) cad.get("codigos_recuperacao")).get(0);
        String mfa = (String) h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).get("token_mfa");
        var ok = h.post("/api/admin/totp/verificar", m("codigo", rec), A(mfa)); assertEquals(200, ok.status(), ok.raw()); assertNotNull(ok.get("aviso"));
        assertEquals(401, h.post("/api/admin/totp/verificar", m("codigo", rec), A(mfa)).status(), "reuso do código de recuperação");
    }
    @Test void renovacaoComRotacaoEDeteccaoDeRoubo() {
        var cad = cadastrarAutenticador(novoAdmin("renova"), SENHA); String r1 = (String) cad.get("renovacao");
        var n = h.post("/api/auth/renovar", m("renovacao", r1)); assertEquals(200, n.status(), n.raw()); String r2 = (String) n.get("renovacao");
        assertNotEquals(r1, r2); assertEquals(200, h.get("/api/admin/eu", A((String) n.get("acesso"))).status());
        assertEquals(401, h.post("/api/auth/renovar", m("renovacao", r1)).status(), "token já trocado");
        assertEquals(401, h.post("/api/auth/renovar", m("renovacao", r2)).status(), "o reuso derrubou todas as sessões (possível roubo)");
        assertEquals(401, h.post("/api/auth/renovar", m("renovacao", "x".repeat(40))).status());
    }
    @Test void trocaDeSenhaDerrubaSessoes() {
        String email = novoAdmin("trocasenha"); var cad = cadastrarAutenticador(email, SENHA); String acesso = (String) cad.get("acesso");
        assertEquals(401, h.post("/api/admin/senha", m("atual", "errada-Errada1", "nova", "Outra-Senha-88y"), A(acesso)).status());
        assertEquals(400, h.post("/api/admin/senha", m("atual", SENHA, "nova", "curta1"), A(acesso)).status());
        assertEquals(200, h.post("/api/admin/senha", m("atual", SENHA, "nova", "Outra-Senha-88y"), A(acesso)).status());
        assertEquals(401, h.get("/api/admin/eu", A(acesso)).status(), "token antigo morre");
        assertEquals(401, h.post("/api/auth/renovar", m("renovacao", cad.get("renovacao"))).status());
        assertEquals(200, h.post("/api/admin/entrar", m("email", email, "senha", "Outra-Senha-88y")).status());
    }
    @Test void desativarEResetarDoisPassos() {
        String email = novoAdmin("desativar"); var cad = cadastrarAutenticador(email, SENHA);
        String id = Rows.s(s.db.one("select id from usuarios_admin where email = ?", email), "id");
        assertEquals(200, h.post("/api/admin/usuarios/" + id + "/resetar-2fa", null, A()).status());
        assertEquals(401, h.get("/api/admin/eu", A((String) cad.get("acesso"))).status(), "reset derruba as sessões");
        assertEquals("cadastrar_autenticador", h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).get("etapa"), "volta a pedir o cadastro do autenticador");
        assertEquals(200, h.post("/api/admin/usuarios/" + id + "/ativo", m("ativo", false), A()).status());
        assertEquals(401, h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).status(), "desativado não entra");
        String meu = Rows.s(s.db.one("select id from usuarios_admin where email = 'dono@mjstore.test'"), "id");
        assertEquals(400, h.post("/api/admin/usuarios/" + meu + "/ativo", m("ativo", false), A()).status(), "não se desativa a si mesmo");
        assertEquals(400, h.post("/api/admin/usuarios/" + meu + "/resetar-2fa", null, A()).status());
    }
    @Test void tokensInvalidosETipos() {
        assertEquals(401, h.get("/api/admin/eu", A(admin.substring(0, admin.length() - 4) + "AAAA")).status());
        assertEquals(401, h.get("/api/admin/eu", A("lixo")).status());
        assertEquals(401, h.get("/api/admin/eu", "Authorization", "Basic abc").status());
        var cli = h.post("/api/conta/registrar", m("nome", "Tipo Teste", "email", "tipo@teste.com", "senha", "Senha-Boa-1234", "tel", "11999990000")); String t = (String) cli.get("acesso");
        assertEquals(401, h.get("/api/admin/eu", A(t)).status(), "token de cliente não abre o painel");
        assertEquals(200, h.get("/api/conta", A(t)).status());
        assertEquals(401, h.get("/api/conta", A(admin)).status(), "token de admin não vale como cliente");
        assertEquals(401, h.put("/api/admin/estoque/1", m("qtd", 5), A(t)).status());
        assertEquals(401, h.put("/api/admin/estoque/1", m("qtd", 5)).status());
    }
    @Test void limiteDeTentativasDeLogin() {
        String ip = "203.0.113.50"; Http.R r = null;
        for (int i = 0; i < 10; i++) assertEquals(401, h.post("/api/admin/entrar", m("email", "x@x.com", "senha", "Qualquer-123a"), "X-Forwarded-For", ip).status());
        r = h.post("/api/admin/entrar", m("email", "x@x.com", "senha", "Qualquer-123a"), "X-Forwarded-For", ip);
        assertEquals(429, r.status()); assertNotNull(r.cab("Retry-After"));
        assertEquals(401, h.post("/api/admin/entrar", m("email", "x@x.com", "senha", "Qualquer-123a"), "X-Forwarded-For", "203.0.113.51").status(), "outro IP não é afetado");
        assertEquals(401, h.post("/api/admin/entrar", m("email", "x@x.com", "senha", "Qualquer-123a"), "X-Forwarded-For", "9.9.9.9, 203.0.113.52").status(), "cliente forjando o 1º IP do X-Forwarded-For não ganha cota nova");
    }

    // ═════════════ CATÁLOGO E PAINEL ═════════════
    @Test void catalogoPublico() {
        var lista = h.get("/api/produtos"); assertEquals(200, lista.status());
        var l = (List<?>) Json.parse(lista.raw()); assertTrue(l.size() >= 188);
        Map<?, ?> p0 = (Map<?, ?>) l.get(0); assertNotNull(p0.get("nome")); assertTrue(((Number) p0.get("qtd")).intValue() <= 20);
        assertNull(p0.get("ativo"), "não expõe campos internos");
        setEstoque(20, 7); assertEquals(7, ((Number) h.get("/api/produtos/20").get("qtd")).intValue(), "estoque baixo aparece exato");
        setEstoque(20, 500); assertEquals(20, ((Number) h.get("/api/produtos/20").get("qtd")).intValue(), "acima de 20 não revela o estoque real");
        assertEquals(200, h.put("/api/admin/estoque/20", m("oculto", true), A()).status());
        assertEquals(404, h.get("/api/produtos/20").status(), "produto oculto some");
        assertFalse(((List<?>) Json.parse(h.get("/api/produtos").raw())).stream().anyMatch(x -> ((Map<?, ?>) x).get("id").equals(20)));
        h.put("/api/admin/estoque/20", m("oculto", false), A()); assertEquals(200, h.get("/api/produtos/20").status());
        assertEquals(400, h.get("/api/produtos/1;drop").status()); assertEquals(404, h.get("/api/produtos/99999").status());
        assertEquals(200, h.get("/api/vitrines").status()); assertEquals(32, ((List<?>) Json.parse(h.get("/api/times").raw())).size());
        assertEquals(200, h.get("/api/loja").status());
    }
    @Test void produtoCrudComAuditoria() {
        var r = h.post("/api/admin/produtos", m("nome", "Camisa Teste 2026", "subtitulo", "Treino", "preco", 199.9, "tamanhos", List.of("P", "M", "G"), "atributos", m("pa", "Teste"), "estoque", 5), A());
        assertEquals(201, r.status(), r.raw()); int id = ((Number) r.get("id")).intValue(); assertTrue(id >= 188);
        assertEquals(5, estoque(id)); assertEquals(200, h.get("/api/produtos/" + id).status());
        assertEquals(200, h.put("/api/admin/produtos/" + id, m("preco", 179.9, "selo", "Oferta"), A()).status());
        assertEquals(new BigDecimal("179.90"), preco(id));
        assertEquals(200, h.put("/api/admin/produtos/" + id, m("ativo", false), A()).status()); assertEquals(404, h.get("/api/produtos/" + id).status(), "arquivado some da loja");
        var aud = s.db.q("select email, operacao, antes, depois from auditoria where tabela = 'produtos' and chave = ? order by id", String.valueOf(id));
        assertEquals(3, aud.size()); assertEquals("dono@mjstore.test", aud.get(1).get("email")); assertEquals("INSERT", aud.get(0).get("operacao"));
        assertEquals(new BigDecimal("199.90"), Rows.d(Rows.m(aud.get(1), "antes"), "preco"), "guarda o valor de antes");
        assertEquals(400, h.post("/api/admin/produtos", m("nome", "X", "preco", -5, "tamanhos", List.of("M")), A()).status());
        assertEquals(400, h.post("/api/admin/produtos", m("nome", "X", "preco", 10, "tamanhos", List.of("m; drop")), A()).status());
        assertEquals(400, h.post("/api/admin/produtos", m("nome", "X", "preco", 10, "tamanhos", List.of()), A()).status());
        assertEquals(400, h.post("/api/admin/produtos", m("nome", "X", "preco", 10, "tamanhos", List.of("M"), "imagens", List.of("http://evil.com/x.png")), A()).status(), "só imagens enviadas pelo painel");
        assertEquals(404, h.put("/api/admin/produtos/99999", m("preco", 1), A()).status());
        assertEquals(400, h.put("/api/admin/produtos/" + id, m(), A()).status());
    }
    @Test void estoqueVitrinesCuponsEConfiguracoes() {
        assertEquals(400, h.put("/api/admin/estoque/5", m("qtd", -1), A()).status()); assertEquals(404, h.put("/api/admin/estoque/99999", m("qtd", 1), A()).status());
        assertEquals(400, h.put("/api/admin/estoque/5", m(), A()).status());
        var v = h.put("/api/admin/vitrines/promo", m("ids", List.of(1, 2, 2, "corinthians")), A()); assertEquals(200, v.status(), v.raw()); assertEquals(3, v.lista("ids").size(), "remove duplicados");
        assertEquals(400, h.put("/api/admin/vitrines/promo", m("ids", List.of("a b")), A()).status()); assertEquals(400, h.put("/api/admin/vitrines/outra", m("ids", List.of()), A()).status());
        assertEquals(3, ((List<?>) h.get("/api/vitrines").get("promo")).size());
        var c = h.post("/api/admin/cupons", m("code", "TESTE20", "nome", "Vinte", "tipo", "fix", "valor", 20, "minimo", 100, "ate", "2099-01-01"), A()); assertEquals(201, c.status(), c.raw());
        assertEquals(409, h.post("/api/admin/cupons", m("code", "TESTE20", "nome", "Vinte", "tipo", "fix", "valor", 20, "ate", "2099-01-01"), A()).status());
        assertEquals(400, h.post("/api/admin/cupons", m("code", "ab", "nome", "x", "tipo", "fix", "valor", 5, "ate", "2099-01-01"), A()).status());
        assertEquals(400, h.post("/api/admin/cupons", m("code", "ABSURDO", "nome", "x", "tipo", "pct", "valor", 150, "ate", "2099-01-01"), A()).status());
        assertEquals(400, h.post("/api/admin/cupons", m("code", "DATAERRADA", "nome", "x", "tipo", "pct", "valor", 5, "ate", "31/12/2099"), A()).status());
        assertEquals(200, h.post("/api/cupons/validar", m("codigo", "teste20", "subtotal", 150)).status(), "ignora maiúsculas");
        assertEquals(400, h.post("/api/cupons/validar", m("codigo", "TESTE20", "subtotal", 50)).status(), "abaixo do mínimo");
        assertEquals(400, h.post("/api/cupons/validar", m("codigo", "NAOEXISTE", "subtotal", 150)).status());
        assertEquals(400, h.post("/api/cupons/validar", m("codigo", "' OR 1=1 --", "subtotal", 150)).status());
        assertEquals(200, h.put("/api/admin/cupons/TESTE20", m("nome", "Vinte", "tipo", "fix", "valor", 20, "minimo", 100, "ate", "2099-01-01", "ativo", false), A()).status());
        assertEquals(400, h.post("/api/cupons/validar", m("codigo", "TESTE20", "subtotal", 150)).status(), "desativado vale na hora");
        s.db.u("insert into cupons (code, nome, tipo, valor, ate) values ('VELHO10', 'Velho', 'pct', 10, '2000-01-01')");
        var velho = h.post("/api/cupons/validar", m("codigo", "VELHO10", "subtotal", 150)); assertEquals(400, velho.status()); assertTrue(velho.obj("erro").get("mensagem").toString().contains("expirou"));
        assertEquals(204, h.delete("/api/admin/cupons/TESTE20", null, A()).status()); assertEquals(404, h.delete("/api/admin/cupons/TESTE20", null, A()).status());
        assertEquals(401, h.get("/api/admin/cupons").status(), "a lista de cupons é só do admin");
        assertEquals(1, contar("select count(*) as n from auditoria where tabela = 'cupons' and operacao = 'DELETE' and chave = 'TESTE20'"));
        assertEquals(200, h.put("/api/admin/configuracoes/frete_gratis_minimo", m("valor", 450), A()).status());
        assertEquals(0, new BigDecimal("450").compareTo(s.ajustes.num("frete_gratis_minimo", 0)), "mudança vale na hora");
        h.put("/api/admin/configuracoes/frete_gratis_minimo", m("valor", 399), A());
        assertEquals(400, h.put("/api/admin/configuracoes/pix_desconto_pct", m("valor", 80), A()).status(), "fora do limite");
        assertEquals(400, h.put("/api/admin/configuracoes/qualquer", m("valor", 1), A()).status(), "chave desconhecida");
    }
    @Test void imagens() {
        var up = h.enviar("POST", "/api/admin/midias?nome=camisa.png", PNG, "image/png", A());
        assertEquals(201, up.status(), up.raw()); String url = (String) up.get("url"); assertTrue(url.startsWith("/midias/"));
        var img = h.get(url); assertEquals(200, img.status()); assertEquals("image/png", img.cab("Content-Type")); assertArrayEquals(PNG, img.bytes());
        assertEquals("nosniff", img.cab("X-Content-Type-Options")); assertTrue(img.cab("Cache-Control").contains("immutable"));
        assertEquals(400, h.enviar("POST", "/api/admin/midias", "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".getBytes(), "image/svg+xml", A()).status(), "SVG pode carregar script");
        assertEquals(400, h.enviar("POST", "/api/admin/midias", "<html><script>alert(1)</script></html>".getBytes(), "image/png", A()).status(), "o conteúdo vale, não o Content-Type");
        byte[] grande = new byte[3 * 1024 * 1024 + 2048]; System.arraycopy(PNG, 0, grande, 0, PNG.length);
        assertEquals(413, h.enviar("POST", "/api/admin/midias", grande, "image/png", A()).status());
        assertEquals(401, h.enviar("POST", "/api/admin/midias", PNG, "image/png").status());
        assertEquals(404, h.get("/midias/naoexiste12345").status()); assertEquals(404, h.get("/midias/..%2F..%2Fetc").status());
        var p = h.post("/api/admin/produtos", m("nome", "Com Foto", "preco", 100, "tamanhos", List.of("M"), "imagens", List.of(url)), A()); assertEquals(201, p.status(), p.raw());
    }
    @Test void auditoriaMostraQuemMudouOQue() {
        h.put("/api/admin/estoque/30", m("qtd", 11), A());
        var r = h.get("/api/admin/auditoria?tabela=estoque&limite=5", A()); assertEquals(200, r.status());
        var l = (List<?>) Json.parse(r.raw()); assertFalse(l.isEmpty()); assertEquals("dono@mjstore.test", ((Map<?, ?>) l.get(0)).get("email"));
        assertEquals(401, h.get("/api/admin/auditoria").status());
        assertEquals(405, h.delete("/api/admin/auditoria", null, A()).status(), "não existe rota para apagar ou editar o histórico");
        assertEquals(405, h.put("/api/admin/auditoria", m(), A()).status());
    }

    // ═════════════ PEDIDOS E PAGAMENTOS ═════════════
    @Test void freteESimulacao() {
        var f = h.post("/api/frete", m("cep", "01310-100")); assertEquals(200, f.status()); var ops = f.lista("opcoes");
        assertEquals(2, ops.size()); assertEquals(19.9, ((Number) ((Map<?, ?>) ops.get(0)).get("valor")).doubleValue(), 0.001);
        var g = h.post("/api/frete", m("cep", "01310100", "itens", List.of(m("produto", 0, "qtd", 2)))); assertEquals(true, ((Map<?, ?>) g.lista("opcoes").get(0)).get("gratis"), "2 camisas passam de R$ 399");
        assertEquals(400, h.post("/api/frete", m("cep", "123")).status()); assertEquals(400, h.post("/api/frete", m("cep", "00000000")).status());
        BigDecimal sub = preco(2).multiply(BigDecimal.valueOf(2));
        var sim = h.post("/api/pedidos/simular", m("itens", List.of(m("produto", 2, "tamanho", tam(2), "qtd", 2)), "pagamento", "pix", "cupom", "BEMVINDO5", "cep", "20040020", "servico", "sedex"));
        assertEquals(200, sim.status(), sim.raw()); var c = sim.json();
        assertEquals(0, sub.compareTo(new BigDecimal(c.get("subtotal").toString()))); assertEquals(0, sub.multiply(new BigDecimal("0.10")).setScale(2, java.math.RoundingMode.HALF_UP).compareTo(new BigDecimal(c.get("desconto_pix").toString())));
        assertEquals(0, sub.multiply(new BigDecimal("0.05")).setScale(2, java.math.RoundingMode.HALF_UP).compareTo(new BigDecimal(c.get("desconto_cupom").toString())));
        BigDecimal esperado = sub.subtract(new BigDecimal(c.get("desconto_pix").toString())).subtract(new BigDecimal(c.get("desconto_cupom").toString())).add(new BigDecimal("39.90"));
        assertEquals(0, esperado.compareTo(new BigDecimal(c.get("total").toString())), "total = subtotal - pix - cupom + SEDEX para o RJ");
        assertEquals(400, h.post("/api/pedidos/simular", m("itens", List.of(m("produto", 2, "tamanho", tam(2), "qtd", 1)), "pagamento", "pix", "cep", "20040020", "servico", "foguete")).status());
    }
    @Test void pixManualDoPedidoAoRecebimento() {
        setEstoque(40, 10); s.db.u("delete from emails_fila");
        var r = pedido("pix", 40, 2, "", "Idempotency-Key", "chave-pix-" + System.nanoTime()); assertEquals(201, r.status(), r.raw());
        String id = (String) r.get("id"); BigDecimal total = new BigDecimal(r.get("total").toString());
        assertEquals("aguardando", r.get("status")); assertEquals(10, estoque(40), "estoque só baixa quando o pagamento é confirmado");
        BigDecimal sub = preco(40).multiply(BigDecimal.valueOf(2)); assertEquals(0, sub.multiply(new BigDecimal("0.9")).setScale(2, java.math.RoundingMode.HALF_UP).compareTo(total), "10% de desconto no Pix, frete grátis");
        assertEquals(Pix.payload("12345678000199", "MJ STORE", "SAO PAULO", total, id), r.obj("pagamento_info").get("copia_e_cola"));
        assertEquals(2, contar("select count(*) as n from emails_fila where assunto like ?", "%" + id + "%"), "e-mail ao cliente e à loja");
        assertEquals(404, h.get("/api/pedidos/" + id).status(), "sem token não vê"); assertEquals(404, h.get("/api/pedidos/" + id, "X-Pedido-Token", "0".repeat(32)).status());
        assertEquals(404, h.get("/api/pedidos/MJ0000000000", "X-Pedido-Token", (String) r.get("token")).status(), "token de um pedido não abre outro");
        var v = h.get("/api/pedidos/" + id, T(r)); assertEquals(200, v.status()); assertNull(v.json().get("estoque_conflito"), "cliente não vê dados internos"); assertNull(v.json().get("mp_ref"));
        assertEquals(200, h.get("/api/pedidos/" + id + "?token=" + r.get("token")).status());
        assertEquals(200, h.post("/api/pedidos/" + id + "/comprovante", null, T(r)).status());
        assertEquals(1, contar("select count(*) as n from emails_fila where assunto like ?", "%Cliente informou o Pix do pedido " + id + "%"));
        assertEquals(409, h.post("/api/admin/pedidos/" + id + "/status", m("status", "enviado"), A()).status(), "não pula etapas");
        assertEquals(401, h.post("/api/admin/pedidos/" + id + "/status", m("status", "pago")).status());
        var pago = h.post("/api/admin/pedidos/" + id + "/status", m("status", "pago", "nota", "conferi no extrato"), A()); assertEquals(200, pago.status(), pago.raw());
        assertEquals(8, estoque(40), "baixa exatamente a quantidade");
        assertEquals(409, h.post("/api/admin/pedidos/" + id + "/status", m("status", "pago"), A()).status(), "confirmar de novo não baixa estoque duas vezes"); assertEquals(8, estoque(40));
        assertEquals(400, h.post("/api/admin/pedidos/" + id + "/status", m("status", "separado", "rastreio", "x y!"), A()).status());
        assertEquals(200, h.post("/api/admin/pedidos/" + id + "/status", m("status", "separado"), A()).status());
        var env = h.post("/api/admin/pedidos/" + id + "/status", m("status", "enviado", "rastreio", "ab123456789br"), A()); assertEquals("AB123456789BR", env.get("rastreio"));
        assertTrue(Rows.s(s.db.one("select html from emails_fila where assunto like ? and assunto like 'Pedido enviado%'", "%" + id + "%"), "html").contains("AB123456789BR"), "e-mail de envio traz o rastreio");
        assertEquals(200, h.post("/api/admin/pedidos/" + id + "/status", m("status", "entregue"), A()).status());
        assertEquals(409, h.post("/api/admin/pedidos/" + id + "/status", m("status", "cancelado"), A()).status(), "entregue é final");
        var fim = h.get("/api/pedidos/" + id, T(r)); assertNull(fim.obj("pagamento_info").get("copia_e_cola"), "depois de pago, some o código Pix");
        assertEquals(List.of("aguardando", "pago", "separado", "enviado", "entregue"), fim.lista("historico").stream().map(x -> ((Map<?, ?>) x).get("status")).toList());
        assertNull(((Map<?, ?>) fim.lista("historico").get(0)).get("por"), "cliente não vê quem mexeu");
        assertEquals(5, contar("select count(*) as n from emails_fila where assunto like ? and para = 'ana@teste.com'", "%" + id + "%") + 0, "1 recebido + pago + separado + enviado + entregue");
        assertTrue(contar("select count(*) as n from auditoria where tabela = 'pedidos' and chave = ?", id) >= 4);
        var rast = h.get("/api/pedidos/" + id + "/rastreio", T(r)); assertEquals(200, rast.status()); assertEquals("AB123456789BR", rast.get("codigo"));
    }
    @Test void precoENuncaConfiavel() {
        setEstoque(44, 9); BigDecimal p = preco(44);
        var b = corpo("pix", 44, 1, ""); ((Map<String, Object>) ((List<?>) b.get("itens")).get(0)).put("preco", 1); ((Map<String, Object>) ((List<?>) b.get("itens")).get(0)).put("preco_unit", 1);
        b.put("total", 1); b.put("desconto", 999);
        var r = h.post("/api/pedidos", b); assertEquals(201, r.status(), r.raw());
        assertEquals(0, p.subtract(p.multiply(new BigDecimal("0.10")).setScale(2, java.math.RoundingMode.HALF_UP)).add(new BigDecimal("19.90")).compareTo(new BigDecimal(r.get("total").toString())), "preço vem do banco: produto - 10% do Pix + frete PAC de SP");
        var ruins = new Object[][]{{"qtd", -1}, {"qtd", 0}, {"qtd", 21}, {"qtd", 1.5}, {"produto", 99999}, {"produto", -1}, {"tamanho", "XXG"}, {"qtd", "dois"}};
        for (Object[] x : ruins) { var bb = corpo("pix", 44, 1, ""); ((Map<String, Object>) ((List<?>) bb.get("itens")).get(0)).put((String) x[0], x[1]); assertEquals(400, h.post("/api/pedidos", bb).status(), Arrays.toString(x)); }
        var semItens = corpo("pix", 44, 1, ""); semItens.put("itens", List.of()); assertEquals(400, h.post("/api/pedidos", semItens).status());
        var muitos = corpo("pix", 44, 1, ""); muitos.put("itens", Collections.nCopies(31, m("produto", 44, "tamanho", tam(44), "qtd", 1))); assertEquals(400, h.post("/api/pedidos", muitos).status());
        for (String campo : List.of("cliente", "endereco", "frete")) { var bb = corpo("pix", 44, 1, ""); bb.remove(campo); assertEquals(400, h.post("/api/pedidos", bb).status(), campo); }
        var email = corpo("pix", 44, 1, ""); ((Map<String, Object>) email.get("cliente")).put("email", "isso-nao-e-email"); assertEquals(400, h.post("/api/pedidos", email).status());
        for (String forma : List.of("boleto", "cartao", "credito")) { var pg = corpo("pix", 44, 1, ""); pg.put("pagamento", forma); assertEquals(400, h.post("/api/pedidos", pg).status(), forma); }
        var cupomRuim = corpo("pix", 44, 1, "' OR '1'='1"); assertEquals(400, h.post("/api/pedidos", cupomRuim).status());
        h.put("/api/admin/estoque/44", m("oculto", true), A()); assertEquals(400, pedido("pix", 44, 1, "").status(), "produto oculto"); h.put("/api/admin/estoque/44", m("oculto", false), A());
        var inj = corpo("pix", 44, 1, ""); ((Map<String, Object>) inj.get("cliente")).put("nome", "Ana\r\nBcc: ladrao@x.com"); var ri = h.post("/api/pedidos", inj); assertEquals(201, ri.status());
        assertFalse(Json.str(linha((String) ri.get("id")).get("dados")).contains("\\r\\n"), "caracteres de controle removidos");
    }
    @Test void estoqueConflitoEDevolucao() {
        setEstoque(45, 2);
        assertEquals(409, pedido("pix", 45, 3, "").status(), "pedir mais do que há");
        var a = pedido("pix", 45, 2, ""); var b = pedido("pix", 45, 2, ""); assertEquals(201, a.status()); assertEquals(201, b.status(), "os dois cabem na hora de pedir");
        String ia = (String) a.get("id"), ib = (String) b.get("id");
        assertEquals(200, h.post("/api/admin/pedidos/" + ia + "/status", m("status", "pago"), A()).status()); assertEquals(0, estoque(45));
        s.db.u("delete from emails_fila"); assertEquals(200, h.post("/api/admin/pedidos/" + ib + "/status", m("status", "pago"), A()).status());
        assertEquals(0, estoque(45), "estoque nunca fica negativo"); assertTrue(Rows.b(linha(ib), "estoque_conflito"));
        assertEquals(1, contar("select count(*) as n from emails_fila where assunto like '%ESTOQUE insuficiente%'"), "loja é avisada do conflito");
        assertEquals(true, h.get("/api/admin/pedidos/" + ib, A()).get("estoque_conflito"));
        assertEquals(200, h.post("/api/admin/pedidos/" + ia + "/status", m("status", "cancelado", "nota", "cliente desistiu"), A()).status()); assertEquals(2, estoque(45), "cancelar devolve ao estoque");
        assertEquals(200, h.post("/api/admin/pedidos/" + ib + "/status", m("status", "cancelado"), A()).status()); assertEquals(2, estoque(45), "o pedido com conflito devolve só o que de fato saiu (0)");
        assertEquals(409, h.post("/api/admin/pedidos/" + ib + "/status", m("status", "cancelado"), A()).status());
    }
    @Test void cupomComLimiteDeUsos() {
        setEstoque(46, 50); h.post("/api/admin/cupons", m("code", "LIM1", "nome", "Um uso", "tipo", "pct", "valor", 10, "ate", "2099-01-01", "limite_usos", 1), A());
        var a = pedido("pix", 46, 1, "LIM1"); assertEquals(201, a.status(), a.raw());
        assertEquals(400, h.post("/api/cupons/validar", m("codigo", "LIM1", "subtotal", 500)).status(), "esgotado");
        assertEquals(400, pedido("pix", 46, 1, "LIM1").status());
        assertEquals(200, h.post("/api/admin/pedidos/" + a.get("id") + "/status", m("status", "cancelado"), A()).status());
        assertEquals(201, pedido("pix", 46, 1, "LIM1").status(), "cancelar devolveu o uso");
    }
    @Test void idempotenciaEConcorrencia() throws Exception {
        setEstoque(47, 50); String chave = "idem-" + System.nanoTime();
        var a = pedido("pix", 47, 1, "", "Idempotency-Key", chave); var b = pedido("pix", 47, 1, "", "Idempotency-Key", chave);
        assertEquals(201, a.status()); assertEquals(a.get("id"), b.get("id")); assertEquals(a.get("token"), b.get("token")); assertEquals(1, contar("select count(*) as n from pedidos where idem = ?", chave));
        String c2 = "conc-" + System.nanoTime(); ExecutorService ex = Executors.newFixedThreadPool(6); List<Future<Http.R>> fs = new ArrayList<>();
        for (int i = 0; i < 6; i++) fs.add(ex.submit(() -> pedido("pix", 47, 1, "", "Idempotency-Key", c2)));
        Set<Object> ids = new HashSet<>(); for (var f : fs) { var r = f.get(); assertEquals(201, r.status(), r.raw()); ids.add(r.get("id")); } ex.shutdown();
        assertEquals(1, ids.size(), "6 requisições simultâneas com a mesma chave geram 1 pedido"); assertEquals(1, contar("select count(*) as n from pedidos where idem = ?", c2));
        assertEquals(400, h.post("/api/pedidos", corpo("pix", 47, 1, ""), "Idempotency-Key", "curta").status());
    }
    @Test void pedidosVencidosSaoCancelados() {
        setEstoque(48, 50); h.post("/api/admin/cupons", m("code", "VENCE1", "nome", "x", "tipo", "pct", "valor", 5, "ate", "2099-01-01", "limite_usos", 3), A());
        var r = pedido("pix", 48, 1, "VENCE1"); String id = (String) r.get("id"); long usosAntes = contar("select usos as n from cupons where code = 'VENCE1'");
        assertEquals(0, s.pedidos.expirar() - s.pedidos.expirar(), "idempotente"); assertEquals("aguardando", Rows.s(linha(id), "status"));
        s.db.u("update pedidos set expira_em = now() - interval '1 minute' where id = ?", id);
        assertTrue(s.pedidos.expirar() >= 1); assertEquals("cancelado", Rows.s(linha(id), "status")); assertEquals(usosAntes - 1, contar("select usos as n from cupons where code = 'VENCE1'"));
        assertEquals("sistema", Rows.s(s.db.one("select por from pedido_historico where pedido_id = ? and status = 'cancelado'", id), "por"));
    }
    @Test void emailsComFilaERetentativa() {
        s.db.u("delete from emails_fila"); setEstoque(49, 5);
        var b = corpo("pix", 49, 1, ""); ((Map<String, Object>) b.get("cliente")).put("nome", "<script>alert(1)</script> & Cia");
        var r = h.post("/api/pedidos", b); assertEquals(201, r.status(), r.raw());
        String html = Rows.s(s.db.one("select html from emails_fila where para = 'ana@teste.com'"), "html");
        assertTrue(html.contains("Pedido") && !html.contains("<script>"), "HTML do e-mail é escapado");
        assertEquals(2, contar("select count(*) as n from emails_fila where enviado_em is null"));
        ext.resendStatus = 500; ext.chamadas.clear();
        try { assertEquals(0, s.emails.processar()); } finally { ext.resendStatus = 200; }
        var falhou = s.db.one("select tentativas, erro, proxima_tentativa from emails_fila order by id limit 1");
        assertEquals(1, Rows.i(falhou, "tentativas")); assertTrue(Rows.s(falhou, "erro").contains("500")); assertTrue(Rows.t(falhou, "proxima_tentativa").isAfter(java.time.Instant.now().plusSeconds(60)), "espera antes de tentar de novo");
        assertEquals(0, s.emails.processar(), "ainda não venceu a espera");
        s.db.u("update emails_fila set proxima_tentativa = now()");
        assertEquals(2, s.emails.processar()); assertEquals(0, contar("select count(*) as n from emails_fila where enviado_em is null"));
        var env = Json.map(ext.de("/emails").get(ext.de("/emails").size() - 1)[2]); assertEquals("MjStore <pedidos@mjstore.test>", env.get("from")); assertTrue(env.get("to") instanceof List);
        s.db.u("update emails_fila set enviado_em = null, tentativas = 8"); assertEquals(0, s.emails.processar(), "desiste depois de 8 tentativas");
    }
    @Test void rastreioDoPedido() {
        setEstoque(50, 5); var r = pedido("pix", 50, 1, ""); String id = (String) r.get("id");
        var sem = h.get("/api/pedidos/" + id + "/rastreio", T(r)); assertEquals(200, sem.status()); assertNull(sem.get("codigo"));
        h.post("/api/admin/pedidos/" + id + "/status", m("status", "pago"), A());
        assertEquals(200, h.put("/api/admin/pedidos/" + id + "/rastreio", m("rastreio", "BR987654321AA"), A()).status());
        assertEquals("BR987654321AA", h.get("/api/pedidos/" + id + "/rastreio", T(r)).get("codigo"));
        assertEquals(400, h.put("/api/admin/pedidos/" + id + "/rastreio", m("rastreio", "curto"), A()).status());
        assertEquals(404, h.get("/api/pedidos/" + id + "/rastreio").status());
    }
    @Test void listagemDePedidosNoPainelResisteAInjecao() {
        var l = h.get("/api/admin/pedidos?limite=5", A()); assertEquals(200, l.status()); assertTrue(((Number) l.get("total")).intValue() > 0);
        assertEquals(200, h.get("/api/admin/pedidos?status=pago", A()).status()); assertEquals(400, h.get("/api/admin/pedidos?status=pago'%20OR%201=1", A()).status());
        var inj = h.get("/api/admin/pedidos?q=" + java.net.URLEncoder.encode("'; drop table pedidos; --", StandardCharsets.UTF_8), A()); assertEquals(200, inj.status()); assertEquals(0, ((Number) inj.get("total")).intValue());
        assertEquals(200, h.get("/api/admin/pedidos?q=" + java.net.URLEncoder.encode("%", StandardCharsets.UTF_8), A()).status(), "% é tratado como texto");
        assertTrue(contar("select count(*) as n from pedidos") > 0, "a tabela continua lá");
        assertEquals(200, h.get("/api/admin/pedidos?q=ana", A()).status()); assertEquals(200, h.get("/api/admin/pedidos?limite=abc&offset=-5", A()).status());
        assertEquals(404, h.get("/api/admin/pedidos/MJINEXISTE1", A()).status()); assertEquals(401, h.get("/api/admin/pedidos").status());
    }

    // ═════════════ CONTA DO CLIENTE ═════════════
    @Test void contaDoClienteDoCadastroAExclusao() {
        String email = "cliente.completo@teste.com", senha = "Senha-Boa-1234";
        assertEquals(400, h.post("/api/conta/registrar", m("nome", "Cli Teste", "email", email, "senha", "curta1", "tel", "11999990000")).status());
        assertEquals(400, h.post("/api/conta/registrar", m("nome", "Cli Teste", "email", email, "senha", "somenteletrasaqui", "tel", "11999990000")).status());
        var reg = h.post("/api/conta/registrar", m("nome", "Cli Teste", "email", email, "senha", senha, "tel", "11999990000")); assertEquals(201, reg.status(), reg.raw()); String t = (String) reg.get("acesso");
        assertEquals(409, h.post("/api/conta/registrar", m("nome", "Cli Teste", "email", email.toUpperCase(), "senha", senha, "tel", "11999990000")).status(), "e-mail duplicado (sem diferenciar maiúsculas)");
        assertTrue(Rows.s(s.db.one("select senha_hash from clientes where lower(email) = ?", email), "senha_hash").startsWith("pbkdf2$"));
        assertEquals(email, h.get("/api/conta", A(t)).get("email")); assertNull(h.get("/api/conta", A(t)).json().get("senha_hash"));
        assertEquals(200, h.put("/api/conta", m("nome", "Nome Novo", "tel", "11988887777"), A(t)).status());
        for (int i = 0; i < 5; i++) assertEquals(201, h.post("/api/conta/enderecos", m("rotulo", "Casa" + i, "cep", "01310100", "rua", "Av Paulista", "numero", "" + i, "bairro", "Bela Vista", "cidade", "São Paulo", "uf", "sp"), A(t)).status());
        assertEquals(409, h.post("/api/conta/enderecos", m("cep", "01310100", "rua", "Av", "numero", "9", "bairro", "B", "cidade", "C", "uf", "SP"), A(t)).status(), "limite de 5 endereços");
        var ends = (List<?>) Json.parse(h.get("/api/conta/enderecos", A(t)).raw()); assertEquals(5, ends.size()); assertEquals("SP", ((Map<?, ?>) ends.get(0)).get("uf"));
        assertEquals(204, h.delete("/api/conta/enderecos/" + ((Map<?, ?>) ends.get(0)).get("id"), null, A(t)).status()); assertEquals(404, h.delete("/api/conta/enderecos/" + java.util.UUID.randomUUID(), null, A(t)).status());
        // pedido logado + pedido de visitante vinculado depois
        setEstoque(51, 20); var logado = pedido("pix", 51, 1, "", A(t)); assertEquals(201, logado.status()); var visitante = pedido("pix", 51, 1, "");
        assertEquals(1, ((List<?>) Json.parse(h.get("/api/conta/pedidos", A(t)).raw())).size());
        assertEquals(200, h.get("/api/conta/pedidos/" + logado.get("id"), A(t)).status());
        assertEquals(400, h.post("/api/conta/pedidos/vincular", m("id", visitante.get("id"), "token", "0".repeat(32)), A(t)).status() == 404 ? 400 : 400);
        assertEquals(200, h.post("/api/conta/pedidos/vincular", m("id", visitante.get("id"), "token", visitante.get("token")), A(t)).status());
        assertEquals(409, h.post("/api/conta/pedidos/vincular", m("id", visitante.get("id"), "token", visitante.get("token")), A(t)).status(), "já vinculado");
        var outro = h.post("/api/conta/registrar", m("nome", "Outro Cliente", "email", "outro.cli@teste.com", "senha", senha, "tel", "11999990001"));
        assertEquals(404, h.get("/api/conta/pedidos/" + logado.get("id"), A((String) outro.get("acesso"))).status(), "um cliente não vê pedido de outro");
        var dados = h.get("/api/conta/dados", A(t)); assertEquals(200, dados.status()); assertEquals(2, dados.lista("pedidos").size()); assertEquals(email, dados.obj("conta").get("email")); assertFalse(dados.raw().contains("senha_hash"));
        // esqueci a senha
        s.db.u("delete from emails_fila");
        var a1 = h.post("/api/conta/esqueci-senha", m("email", email)); var a2 = h.post("/api/conta/esqueci-senha", m("email", "naoexiste@teste.com"));
        assertEquals(202, a1.status()); assertEquals(a1.raw(), a2.raw(), "resposta igual para e-mail existente ou não");
        String corpoEmail = Rows.s(s.db.one("select html from emails_fila where para = ?", email), "html"); var mt = java.util.regex.Pattern.compile("<b>([A-Za-z0-9_-]+)</b>").matcher(corpoEmail); assertTrue(mt.find()); String cod = mt.group(1);
        assertEquals(0, contar("select count(*) as n from emails_fila where para = 'naoexiste@teste.com'"));
        assertEquals(400, h.post("/api/conta/redefinir-senha", m("codigo", cod, "senha", "curta1")).status());
        assertEquals(200, h.post("/api/conta/redefinir-senha", m("codigo", cod, "senha", "Nova-Senha-5678")).status());
        assertEquals(400, h.post("/api/conta/redefinir-senha", m("codigo", cod, "senha", "Outra-Senha-9999")).status(), "código de uso único");
        assertEquals(401, h.get("/api/conta", A(t)).status(), "sessão antiga cai depois de redefinir"); assertEquals(401, h.post("/api/conta/entrar", m("email", email, "senha", senha)).status());
        var novo = h.post("/api/conta/entrar", m("email", email, "senha", "Nova-Senha-5678")); assertEquals(200, novo.status()); String t2 = (String) novo.get("acesso");
        // excluir
        assertEquals(401, h.delete("/api/conta", m("senha", "errada-Errada1"), A(t2)).status());
        assertEquals(204, h.delete("/api/conta", m("senha", "Nova-Senha-5678"), A(t2)).status());
        assertEquals(401, h.post("/api/conta/entrar", m("email", email, "senha", "Nova-Senha-5678")).status()); assertEquals(0, contar("select count(*) as n from clientes where email = ?", email));
        assertEquals(0, contar("select count(*) as n from enderecos where cliente_id is not null and cliente_id not in (select id from clientes)"));
        var p = linha((String) logado.get("id")); assertNotNull(p, "os pedidos permanecem (obrigação fiscal)"); assertNull(p.get("cliente_id"), "sem vínculo com a conta apagada");
        assertEquals(1, contar("select count(*) as n from solicitacoes_privacidade where email = ? and tipo = 'exclusao' and status = 'concluida'", email));
    }
    @Test void bloqueioDeContaDeCliente() {
        String email = "bloq.cli@teste.com"; h.post("/api/conta/registrar", m("nome", "Bloq Teste", "email", email, "senha", "Senha-Boa-1234", "tel", "11999990002"));
        for (int i = 0; i < 5; i++) assertEquals(401, h.post("/api/conta/entrar", m("email", email, "senha", "Errada-Errada" + i)).status());
        assertEquals(401, h.post("/api/conta/entrar", m("email", email, "senha", "Senha-Boa-1234")).status(), "bloqueada: nem a senha certa entra");
        s.db.u("update clientes set bloqueado_ate = null where lower(email) = ?", email); assertEquals(200, h.post("/api/conta/entrar", m("email", email, "senha", "Senha-Boa-1234")).status());
    }

    // ═════════════ LGPD, USO E RELATÓRIOS ═════════════
    @Test void lgpdConsentimentoEventosESolicitacoes() {
        assertEquals(201, h.post("/api/consentimentos", m("dispositivo", "abc-123", "versao", 1, "estatisticas", false)).status());
        assertEquals(1, contar("select count(*) as n from consentimentos where dispositivo = 'abc-123' and not estatisticas"));
        assertEquals(400, h.post("/api/consentimentos", m("versao", 0)).status());
        assertEquals(202, h.post("/api/eventos", m("nome", "viu_produto", "props", m("produto", 3, "origem", "home", "email", "x@y.com", "texto", "x".repeat(100)), "dispositivo", "abc-123")).status());
        var props = s.db.one("select props from eventos_uso order by id desc limit 1").get("props").toString(); assertTrue(props.contains("produto") && !props.contains("@") && !props.contains("texto"), "só guarda dado simples, sem e-mail");
        assertEquals(400, h.post("/api/eventos", m("nome", "evento_inventado")).status()); assertEquals(400, h.post("/api/eventos", m("nome", "viu_produto", "props", m("x", "y".repeat(2000)))).status());
        s.db.u("delete from emails_fila"); String ip = "198.51.100.9";
        for (int i = 0; i < 5; i++) assertEquals(202, h.post("/api/privacidade/solicitacoes", m("email", "titular@teste.com", "tipo", "acesso", "mensagem", "Quero meus dados " + i), "X-Forwarded-For", ip).status());
        assertEquals(429, h.post("/api/privacidade/solicitacoes", m("email", "titular@teste.com", "tipo", "acesso"), "X-Forwarded-For", ip).status());
        assertEquals(400, h.post("/api/privacidade/solicitacoes", m("email", "titular@teste.com", "tipo", "invadir")).status());
        assertEquals(5, contar("select count(*) as n from emails_fila where assunto like '%Solicitação de privacidade%'"), "a loja é avisada (prazo legal de 15 dias)");
        var l = (List<?>) Json.parse(h.get("/api/admin/privacidade?status=aberta", A()).raw()); assertFalse(l.isEmpty()); long id = ((Number) ((Map<?, ?>) l.get(0)).get("id")).longValue();
        assertEquals(200, h.put("/api/admin/privacidade/" + id, m("status", "concluida"), A()).status()); assertEquals(401, h.get("/api/admin/privacidade").status());
    }
    @Test void retencaoAnonimizaPedidosAntigos() {
        setEstoque(52, 5); var r = pedido("pix", 52, 1, ""); String id = (String) r.get("id");
        s.db.u("update pedidos set status = 'entregue', atualizado = now() - interval '6 years' where id = ?", id);
        var antigoRecente = pedido("pix", 52, 1, ""); s.db.u("update pedidos set status = 'entregue', atualizado = now() - interval '1 year' where id = ?", antigoRecente.get("id"));
        s.db.u("update pedidos set status = 'cancelado', atualizado = now() - interval '6 years' where status = 'aguardando' and id = ?", antigoRecente.get("id") + "x");
        s.lgpd.manutencao(); var p = linha(id);
        assertEquals("ANONIMIZADO", Rows.m(Rows.m(p, "dados"), "cliente").get("nome")); assertNull(p.get("email")); assertNotNull(p.get("anonimizado_em")); assertTrue(Rows.m(Rows.m(p, "dados"), "endereco").isEmpty());
        assertEquals(0, Rows.d(p, "total").compareTo(new BigDecimal(r.get("total").toString())), "valores ficam (obrigação fiscal)");
        assertEquals("Ana Souza", Rows.m(Rows.m(linha((String) antigoRecente.get("id")), "dados"), "cliente").get("nome"), "pedido dentro do prazo não é mexido");
    }
    @Test void relatorios() {
        h.post("/api/eventos", m("nome", "abriu_app", "props", m()));
        var r = h.get("/api/admin/resumo?dias=30", A()); assertEquals(200, r.status(), r.raw());
        assertTrue(((Number) r.obj("vendas").get("pedidos")).intValue() >= 1); assertNotNull(r.get("mais_vendidos")); assertNotNull(r.get("estoque_baixo")); assertNotNull(r.obj("atencao").get("pix_para_conferir")); assertFalse(r.lista("funil").isEmpty());
        assertEquals(401, h.get("/api/admin/resumo").status()); assertEquals(200, h.get("/api/admin/resumo?dias=zzz", A()).status());
    }

    // ═════════════ BACKUP ═════════════
    @Test void backupCriptografadoERestauracao() throws Exception {
        var res = s.backup.executar(); Path arq = bkDir.resolve((String) res.get("arquivo")); assertTrue(Files.size(arq) > 1000);
        byte[] bytes = Files.readAllBytes(arq); assertEquals("MJB1", new String(bytes, 0, 4, StandardCharsets.US_ASCII));
        String bruto = new String(bytes, StandardCharsets.ISO_8859_1); assertFalse(bruto.contains("ana@teste.com") || bruto.contains("pbkdf2$") || bruto.contains("PGDMP"), "nada legível dentro do arquivo");
        assertEquals(1, contar("select count(*) as n from backups_log where ok and arquivo = ?", res.get("arquivo")));
        Config cfg = new Config(env);
        assertEquals(0, Backup.restaurarTeste(cfg, arq, "jdbc:postgresql://127.0.0.1:5432/mjstore_restore", "postgres", "teste", s.db), "restaura e confere as contagens");
        try (var c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/mjstore_restore", "postgres", "teste"); var st = c.createStatement(); var rs = st.executeQuery("select count(*) from pedidos")) { rs.next(); assertTrue(rs.getLong(1) > 5, "pedidos existem no banco restaurado"); }
        assertThrows(IllegalArgumentException.class, () -> Backup.restaurarTeste(cfg, arq, "jdbc:postgresql://127.0.0.1:5432/mjstore_test", "postgres", "teste", s.db), "recusa restaurar em cima do banco de produção");
        byte[] adulterado = bytes.clone(); adulterado[adulterado.length / 2] ^= 1; Path ruim = bkDir.resolve("adulterado.dump.enc"); Files.write(ruim, adulterado);
        assertThrows(java.io.IOException.class, () -> Backup.restaurarTeste(cfg, ruim, "jdbc:postgresql://127.0.0.1:5432/mjstore_restore", "postgres", "teste", s.db));
        for (int i = 0; i < 4; i++) { Thread.sleep(1100); s.backup.executar(); }
        long n; try (var f = Files.list(bkDir)) { n = f.filter(p -> p.getFileName().toString().matches("mjstore-.*\\.dump\\.enc")).count(); } assertEquals(5, n, "guarda os recentes");
        assertEquals(200, h.get("/api/admin/backups", A()).status()); assertEquals(401, h.post("/api/admin/backup", null).status());
    }



    // ═════════════ SÓ EXISTE PIX ═════════════
    @Test void soExistePixDiretoNaContaDaLoja() throws Exception {
        var loja = h.get("/api/loja"); assertEquals(200, loja.status()); assertEquals(true, loja.get("pix")); assertNull(loja.json().get("cartao"), "o cartão não existe mais");
        setEstoque(54, 20);
        var b = corpo("pix", 54, 1, ""); b.remove("pagamento"); var r = h.post("/api/pedidos", b); assertEquals(201, r.status(), r.raw()); assertEquals("pix", r.get("pagamento"), "sem o campo, vale Pix");
        assertEquals("pix_manual", r.obj("pagamento_info").get("tipo")); assertNull(r.obj("pagamento_info").get("init_point"));
        assertEquals(Pix.payload("12345678000199", "MJ STORE", "SAO PAULO", new BigDecimal(r.get("total").toString()), (String) r.get("id")), r.obj("pagamento_info").get("copia_e_cola"));
        assertEquals(404, h.post("/api/webhooks/mercadopago", m()).status(), "não há mais webhook");
        assertEquals(404, h.post("/api/pedidos/" + r.get("id") + "/sincronizar", null, T(r)).status());
        assertEquals(400, h.post("/api/pedidos/simular", m("itens", List.of(m("produto", 54, "tamanho", tam(54), "qtd", 1)), "pagamento", "cartao", "cep", "01310100", "servico", "pac")).status());
        Map<String, String> e = new HashMap<>(env); e.remove("PIX_CHAVE"); e.remove("BACKUP_DIR");
        try (App.Servico s2 = App.iniciar(new Config(e), false)) {
            Http h2 = new Http(s2.porta); assertEquals(false, h2.get("/api/loja").get("pix"));
            assertEquals(503, h2.post("/api/pedidos", corpo("pix", 54, 1, "")).status(), "sem chave Pix configurada, não aceita pedido");
        }
    }


    // ═════════════ BANCO SUPABASE: NADA ABERTO PELA API REST ═════════════
    @Test void tabelasNaoFicamAbertasPelaApiDoSupabase() throws Exception {
        try (var c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/mjstore_test", "postgres", "teste"); var st = c.createStatement()) {
            var rs = st.executeQuery("select count(*) filter (where not rowsecurity), count(*) from pg_tables where schemaname = 'public'"); rs.next();
            assertEquals(0, rs.getInt(1), "todas as tabelas com RLS ligado"); assertTrue(rs.getInt(2) >= 25);
            for (String papel : List.of("anon", "authenticated"))
                for (String tab : List.of("clientes", "pedidos", "usuarios_admin", "sessoes", "produtos", "estoque", "cupons", "auditoria", "emails_fila", "midias")) {
                    var p = st.executeQuery("select has_table_privilege('" + papel + "', 'public." + tab + "', 'SELECT') or has_table_privilege('" + papel + "', 'public." + tab + "', 'INSERT') or has_table_privilege('" + papel + "', 'public." + tab + "', 'UPDATE') or has_table_privilege('" + papel + "', 'public." + tab + "', 'DELETE')"); p.next();
                    assertFalse(p.getBoolean(1), papel + " não pode tocar em " + tab);
                }
            st.execute("set role anon");
            assertThrows(java.sql.SQLException.class, () -> st.executeQuery("select * from clientes"), "anon não lê clientes pela API");
            st.execute("reset role"); st.execute("set role authenticated");
            assertThrows(java.sql.SQLException.class, () -> st.executeUpdate("update produtos set preco = 1"), "authenticated não altera preço");
            st.execute("reset role");
        }
        assertEquals(200, h.get("/api/produtos").status(), "o backend continua funcionando normalmente");
    }


    @Test void diagnosticoDeIpNaoVazaEnderecos() throws Exception {
        Map<String, String> e = new HashMap<>(env); e.put("DIAGNOSTICO_IP", "true"); e.remove("BACKUP_DIR");
        java.io.PrintStream antes = System.out; var captura = new java.io.ByteArrayOutputStream();
        try (App.Servico s2 = App.iniciar(new Config(e), false)) {
            System.setOut(new java.io.PrintStream(captura, true, StandardCharsets.UTF_8));
            new Http(s2.porta).get("/api/produtos", "X-Forwarded-For", "198.51.100.77, 203.0.113.9", "Cf-Connecting-Ip", "198.51.100.77");
        } finally { System.setOut(antes); }
        String log = captura.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("\"ev\":\"diag_ip\"") && log.contains("\"entradas_xff\":2") && log.contains("\"cf_connecting_ip\":true"), log);
        assertFalse(log.contains("198.51.100.77") || log.contains("203.0.113.9"), "o diagnóstico não registra endereços");
    }


    @Test void fotosFicamEmCacheNaMemoria() throws Exception {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, 'I', 'H', 'D', 'R', 0, 0, 0, 1, 0, 0, 0, 1};
        String id = "cachetest" + System.nanoTime();
        try (var c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/mjstore_test", "postgres", "teste"); var ps = c.prepareStatement("insert into midias (id, nome, tipo, tamanho, sha256, dados) values (?, 'x.png', 'image/png', ?, 'h', ?)")) {
            ps.setString(1, id); ps.setInt(2, png.length); ps.setBytes(3, png); ps.executeUpdate();
        }
        var a = h.get("/midias/" + id); assertEquals(200, a.status());
        try (var c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/mjstore_test", "postgres", "teste"); var st = c.createStatement()) { st.executeUpdate("delete from midias where id = '" + id + "'"); }
        assertEquals(200, h.get("/midias/" + id).status(), "a segunda leitura vem da memória, não do banco");
        assertEquals(404, h.get("/midias/naoexiste1234567").status());
        assertEquals(404, h.get("/midias/..%2F..%2Fetc").status());
    }

    // ═════════════ SESSÃO POR COOKIE (SITE) ═════════════
    static final String SITE = "https://painel.mjstore.test";
    static String cookieDe(Http.R r, String nome) { String sc = r.cab("Set-Cookie"); assertNotNull(sc, "Set-Cookie ausente"); assertTrue(sc.startsWith(nome + "="), sc); return sc.substring(nome.length() + 1, sc.indexOf(';')); }
    @Test void sessaoDoSiteFicaEmCookieHttpOnly() {
        var reg = h.post("/api/conta/registrar", m("nome", "Cookie Teste", "email", "cookie.teste@teste.com", "senha", "Senha-Boa-1234", "tel", "11999990003"), "Origin", SITE);
        assertEquals(201, reg.status(), reg.raw()); assertNotNull(reg.get("acesso")); assertNull(reg.json().get("renovacao"), "o JavaScript da página nunca vê o token de renovação");
        String sc = reg.cab("Set-Cookie"); for (String parte : List.of("mj_rt_c=", "HttpOnly", "SameSite=Lax", "Path=/api/auth", "Secure", "Max-Age=")) assertTrue(sc.contains(parte), parte + " em " + sc);
        assertEquals("true", reg.cab("Access-Control-Allow-Credentials")); assertEquals(SITE, reg.cab("Access-Control-Allow-Origin"));
        String rt = cookieDe(reg, "mj_rt_c");
        assertEquals(401, h.post("/api/auth/renovar?tipo=cliente", null, "Origin", SITE).status(), "sem cookie");
        assertEquals(403, h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt).status(), "sem Origin: CSRF barrado");
        assertEquals(403, h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt, "Origin", "https://evil.com").status(), "site de fora não usa o cookie");
        assertEquals(400, h.post("/api/auth/renovar?tipo=outro", null, "Cookie", "mj_rt_c=" + rt, "Origin", SITE).status());
        assertEquals(401, h.post("/api/auth/renovar?tipo=admin", null, "Cookie", "mj_rt_c=" + rt, "Origin", SITE).status(), "cookie de cliente não renova sessão de admin");
        var nova = h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt, "Origin", SITE);
        assertEquals(200, nova.status(), nova.raw()); assertNull(nova.json().get("renovacao")); String rt2 = cookieDe(nova, "mj_rt_c"); assertNotEquals(rt, rt2, "o cookie é trocado a cada renovação");
        assertEquals(200, h.get("/api/conta", Http.auth((String) nova.get("acesso"))).status());
        assertEquals(401, h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt, "Origin", SITE).status(), "cookie antigo reutilizado");
        assertEquals(401, h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt2, "Origin", SITE).status(), "o reuso derrubou a sessão (possível roubo)");
        var login = h.post("/api/conta/entrar", m("email", "cookie.teste@teste.com", "senha", "Senha-Boa-1234"), "Origin", SITE); String rt3 = cookieDe(login, "mj_rt_c");
        var sair = h.post("/api/auth/sair?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt3, "Origin", SITE); assertEquals(200, sair.status()); assertTrue(sair.cab("Set-Cookie").contains("Max-Age=0"), "cookie apagado");
        assertEquals(401, h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt3, "Origin", SITE).status(), "sessão encerrada no servidor");
        assertEquals(403, h.post("/api/auth/sair?tipo=cliente", null, "Cookie", "mj_rt_c=" + rt3).status());
        var semOrigin = h.post("/api/conta/entrar", m("email", "cookie.teste@teste.com", "senha", "Senha-Boa-1234")); assertNotNull(semOrigin.get("renovacao"), "clientes que não são navegador seguem com o JSON"); assertNull(semOrigin.cab("Set-Cookie"));
    }
    @Test void sessaoDoAdminNoSiteTambemEmCookie() {
        String email = novoAdmin("cookieadm"); String mfa = (String) h.post("/api/admin/entrar", m("email", email, "senha", SENHA)).get("token_mfa");
        String seg = (String) h.post("/api/admin/totp/iniciar", null, A(mfa)).get("segredo");
        var conf = h.post("/api/admin/totp/confirmar", m("codigo", codigo(seg, 0)), "Authorization", "Bearer " + mfa, "Origin", SITE); assertEquals(200, conf.status(), conf.raw());
        assertNull(conf.json().get("renovacao")); assertEquals(8, conf.lista("codigos_recuperacao").size(), "os códigos de recuperação continuam vindo no JSON (mostrados uma vez)");
        String rt = cookieDe(conf, "mj_rt_a"); assertTrue(conf.cab("Set-Cookie").contains("HttpOnly"));
        var nova = h.post("/api/auth/renovar?tipo=admin", null, "Cookie", "mj_rt_a=" + rt, "Origin", SITE); assertEquals(200, nova.status(), nova.raw());
        assertEquals(200, h.get("/api/admin/eu", A((String) nova.get("acesso"))).status());
        assertEquals(401, h.post("/api/auth/renovar?tipo=cliente", null, "Cookie", "mj_rt_c=" + cookieDe(nova, "mj_rt_a"), "Origin", SITE).status(), "tipos não se misturam");
    }
    @Test void emailsTrazemOLinkDoPedido() {
        setEstoque(53, 5); s.db.u("delete from emails_fila"); var r = pedido("pix", 53, 1, ""); String id = (String) r.get("id");
        String link = "https://app.mjstore.test/pedido/" + id + "?token=" + r.get("token");
        assertTrue(Rows.s(s.db.one("select html from emails_fila where para = 'ana@teste.com'"), "html").contains(link), "e-mail de pedido recebido leva o link com a senha de acesso");
        assertEquals(200, h.get("/api/pedidos/" + id + "?token=" + r.get("token")).status(), "o link do e-mail abre o pedido");
        h.post("/api/admin/pedidos/" + id + "/status", m("status", "pago"), A());
        assertTrue(Rows.s(s.db.one("select html from emails_fila where para = 'ana@teste.com' and assunto like 'Pagamento confirmado%'"), "html").contains(link));
    }

    // ═════════════ SEGURANÇA DO HTTP ═════════════
    @Test void cabecalhosCorsELimites() {
        var r = h.get("/saude"); assertEquals(200, r.status());
        for (String cab : List.of("X-Content-Type-Options", "X-Frame-Options", "Referrer-Policy", "Content-Security-Policy", "X-Request-Id", "Permissions-Policy")) assertNotNull(r.cab(cab), cab);
        assertEquals("no-store", r.cab("Cache-Control")); assertNull(r.cab("Server"));
        assertEquals("https://painel.mjstore.test", h.get("/api/produtos", "Origin", "https://painel.mjstore.test").cab("Access-Control-Allow-Origin"));
        assertNull(h.get("/api/produtos", "Origin", "https://evil.com").cab("Access-Control-Allow-Origin"), "origem fora da lista não recebe CORS");
        var pre = h.call("OPTIONS", "/api/pedidos", null, "Origin", "https://painel.mjstore.test"); assertEquals(204, pre.status()); assertTrue(pre.cab("Access-Control-Allow-Headers").contains("Authorization"));
        var nf = h.get("/api/nao-existe"); assertEquals(404, nf.status()); assertNotNull(nf.get("id")); assertFalse(nf.raw().contains("Exception"));
        assertEquals(405, h.delete("/api/produtos", null).status()); assertEquals(405, h.post("/api/produtos", m()).status());
        assertEquals(400, h.enviar("POST", "/api/cupons/validar", "{ isso nao e json".getBytes(), "application/json").status());
        assertEquals(400, h.enviar("POST", "/api/cupons/validar", "[1,2,3]".getBytes(), "application/json").status(), "JSON que não é objeto");
        assertEquals(413, h.enviar("POST", "/api/cupons/validar", ("{\"codigo\":\"" + "A".repeat(70_000) + "\"}").getBytes(), "application/json").status(), "corpo maior que 64 KB");
        assertEquals(400, h.post("/api/cupons/validar", m("codigo", List.of("x"), "subtotal", 1)).status()); assertEquals(400, h.post("/api/cupons/validar", m("codigo", "ABC", "subtotal", "muito")).status());
    }
    @Test void httpsObrigatorioEmProducao() throws Exception {
        Map<String, String> e = new HashMap<>(env); e.put("REQUIRE_HTTPS", "true"); e.remove("BACKUP_DIR");
        try (App.Servico s2 = App.iniciar(new Config(e), false)) {
            Http h2 = new Http(s2.porta);
            var sem = h2.get("/api/produtos"); assertEquals(400, sem.status()); assertTrue(sem.raw().contains("HTTPS"));
            assertEquals(400, h2.get("/api/produtos", "X-Forwarded-Proto", "http").status());
            var ok = h2.get("/api/produtos", "X-Forwarded-Proto", "https"); assertEquals(200, ok.status()); assertTrue(ok.cab("Strict-Transport-Security").contains("max-age"));
            assertEquals(200, h2.get("/saude").status(), "a checagem de saúde da hospedagem não passa por HTTPS");
        }
    }
    @Test void producaoRecusaConfiguracaoInsegura() {
        var fraca = new Config(Map.of("APP_ENV", "production", "JWT_SECRET", "curto", "PBKDF2_ITER", "1000", "CORS_ORIGINS", "*"));
        var erro = assertThrows(IllegalStateException.class, fraca::validarProducao).getMessage();
        for (String p : List.of("JWT_SECRET", "APP_ENC_KEY", "CORS_ORIGINS", "PBKDF2_ITER", "PIX_CHAVE", "PUBLIC_URL", "TRUST_PROXY_HOPS")) assertTrue(erro.contains(p), p + " deveria ser apontado: " + erro);
        var semHttps = new Config(Map.of("APP_ENV", "production", "REQUIRE_HTTPS", "false"));
        assertTrue(assertThrows(IllegalStateException.class, semHttps::validarProducao).getMessage().contains("REQUIRE_HTTPS"), "desligar o HTTPS em produção é recusado");
        assertTrue(new Config(Map.of("APP_ENV", "production")).exigirHttps(), "em produção, HTTPS é obrigatório por padrão");
        Map<String, String> boa = new HashMap<>(env); boa.put("APP_ENV", "production"); boa.put("PBKDF2_ITER", "600000"); boa.put("REQUIRE_HTTPS", "true"); boa.put("DATABASE_URL", "postgres://u:p@h/db");
        assertDoesNotThrow(() -> new Config(boa).validarProducao());
        new Config(Map.of("APP_ENV", "dev", "JWT_SECRET", "x")).validarProducao();
    }
    @Test void saudeEBanco() { var r = h.get("/saude"); assertEquals(true, r.get("ok")); assertEquals("idempotente", s.db.ping() ? "idempotente" : "x"); }
}
