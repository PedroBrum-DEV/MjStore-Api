package br.com.mjstore;

import br.com.mjstore.dominio.*;
import br.com.mjstore.seg.*;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Testes das peças que não dependem de banco nem de rede. */
class UnidadeTest {
    // ───────── TOTP (vetores oficiais da RFC 6238) ─────────
    @Test void totpRfc6238() {
        String seg = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
        assertEquals("94287082", Totp.codigo(seg, Totp.passo(59), 8));
        assertEquals("07081804", Totp.codigo(seg, Totp.passo(1111111109L), 8));
        assertEquals("14050471", Totp.codigo(seg, Totp.passo(1111111111L), 8));
        assertEquals("65353130", Totp.codigo(seg, Totp.passo(20000000000L), 8));
    }
    @Test void totpJanelaEReuso() {
        String s = Totp.novoSegredo(); long t = 1_700_000_000L, p = Totp.passo(t);
        String c = Totp.codigo(s, p, 6);
        assertEquals(p, Totp.verificar(s, c, t));
        assertEquals(p, Totp.verificar(s, c, t + 30), "aceita 1 passo de folga");
        assertEquals(-1, Totp.verificar(s, c, t + 95), "recusa fora da janela");
        assertEquals(-1, Totp.verificar(s, "12345", t)); assertEquals(-1, Totp.verificar(s, null, t)); assertEquals(-1, Totp.verificar(s, "abcdef", t));
    }

    // ───────── JWT ─────────
    @Test void jwt() {
        Jwt j = new Jwt("k".repeat(40)); String t = j.emitir(Map.of("sub", "u1"), java.time.Duration.ofMinutes(5));
        assertEquals("u1", j.verificar(t).get("sub"));
        assertNull(j.verificar(t.substring(0, t.length() - 3) + "AAA"), "assinatura adulterada");
        assertNull(j.verificar(j.emitir(Map.of(), java.time.Duration.ofSeconds(-1))), "vencido");
        assertNull(new Jwt("z".repeat(40)).verificar(t), "outro segredo");
        String[] p = t.split("\\.");
        String semAssinatura = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes()) + "." + p[1] + ".";
        assertNull(j.verificar(semAssinatura), "alg=none");
        String corpoTroca = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":\"admin\",\"iss\":\"mjstore\",\"exp\":9999999999}".getBytes());
        assertNull(j.verificar(p[0] + "." + corpoTroca + "." + p[2]), "corpo trocado com a assinatura antiga");
        assertNull(j.verificar(null)); assertNull(j.verificar("a.b")); assertNull(j.verificar("x".repeat(5000)));
        assertThrows(IllegalArgumentException.class, () -> new Jwt("curto"));
    }

    // ───────── senhas ─────────
    @Test void senhas() {
        String h = Senhas.hash("Cavalo-Azul-77x", 1000);
        assertTrue(Senhas.confere("Cavalo-Azul-77x", h)); assertFalse(Senhas.confere("cavalo-azul-77x", h));
        assertNotEquals(h, Senhas.hash("Cavalo-Azul-77x", 1000), "sal único");
        assertFalse(Senhas.confere("x", "lixo")); assertFalse(Senhas.confere("x", "pbkdf2$abc$$"));
        assertTrue(Senhas.precisaRehash(h, 600000)); assertFalse(Senhas.precisaRehash(h, 1000));
        assertNotNull(Senhas.validar("curta1", "a@b.com", 12)); assertNotNull(Senhas.validar("apenasletrasaqui", "a@b.com", 12));
        assertNotNull(Senhas.validar("joaosilva12345", "joaosilva@x.com", 12)); assertNotNull(Senhas.validar("aaaaaaaaaaaa1", "a@b.com", 12));
        assertNotNull(Senhas.validar("a1".repeat(70), "a@b.com", 12)); assertNull(Senhas.validar("Cavalo-Azul-77x", "a@b.com", 12));
    }

    // ───────── criptografia ─────────
    @Test void criptoTexto() {
        byte[] k = new byte[32]; new Random(1).nextBytes(k); byte[] outra = k.clone(); outra[0] ^= 1;
        String c = Cripto.cifrar("segredo", k);
        assertEquals("segredo", Cripto.decifrar(c, k)); assertFalse(c.contains("segredo")); assertNotEquals(c, Cripto.cifrar("segredo", k), "IV novo a cada vez");
        assertThrows(IllegalStateException.class, () -> Cripto.decifrar(c, outra));
        assertThrows(IllegalStateException.class, () -> Cripto.decifrar(c.substring(0, c.length() - 4) + "AAAA", k));
        assertThrows(IllegalArgumentException.class, () -> Cripto.chave(Base64.getEncoder().encodeToString(new byte[16])));
    }
    @Test void criptoFluxo() throws Exception {
        byte[] k = new byte[32]; new Random(2).nextBytes(k); byte[] outra = k.clone(); outra[5] ^= 1;
        for (int tam : new int[]{0, 1, 1048575, 1048576, 1048577, 3_500_000}) {
            byte[] o = new byte[tam]; new Random(tam).nextBytes(o);
            ByteArrayOutputStream e = new ByteArrayOutputStream(); Cripto.cifrarFluxo(new ByteArrayInputStream(o), e, k);
            ByteArrayOutputStream d = new ByteArrayOutputStream(); Cripto.decifrarFluxo(new ByteArrayInputStream(e.toByteArray()), d, k);
            assertArrayEquals(o, d.toByteArray(), "tamanho " + tam);
        }
        byte[] o = new byte[3_000_000]; new Random(3).nextBytes(o);
        ByteArrayOutputStream e = new ByteArrayOutputStream(); Cripto.cifrarFluxo(new ByteArrayInputStream(o), e, k); byte[] b = e.toByteArray();
        assertThrows(IOException.class, () -> Cripto.decifrarFluxo(new ByteArrayInputStream(Arrays.copyOf(b, b.length - 40)), new ByteArrayOutputStream(), k), "truncado no meio do último bloco");
        int fimDoBloco2 = 8 + 4 + (1 << 20) + 16 + 4 + (1 << 20) + 16;   // corta exatamente depois de 2 blocos (sem o final)
        assertThrows(IOException.class, () -> Cripto.decifrarFluxo(new ByteArrayInputStream(Arrays.copyOf(b, fimDoBloco2)), new ByteArrayOutputStream(), k), "blocos inteiros removidos do fim");
        byte[] v = b.clone(); v[b.length / 2] ^= 1;
        assertThrows(IOException.class, () -> Cripto.decifrarFluxo(new ByteArrayInputStream(v), new ByteArrayOutputStream(), k), "byte alterado");
        assertThrows(IOException.class, () -> Cripto.decifrarFluxo(new ByteArrayInputStream(b), new ByteArrayOutputStream(), outra), "chave errada");
        byte[] extra = Arrays.copyOf(b, b.length + 4);
        assertThrows(IOException.class, () -> Cripto.decifrarFluxo(new ByteArrayInputStream(extra), new ByteArrayOutputStream(), k), "lixo no fim");
    }

    // ───────── Pix: idêntico ao código original em JavaScript ─────────
    @Test void pixIgualAoJs() {
        assertEquals("00020101021126360014br.gov.bcb.pix0114123456780001995204000053039865406100.005802BR5908MJ STORE6009SAO PAULO62140510MJABC123456304949F",
            Pix.payload("12345678000199", "MJ STORE", "SAO PAULO", new BigDecimal("100"), "MJABC12345"));
        assertEquals("00020101021126410014br.gov.bcb.pix0119loja@mjstore.com.br52040000530398654071234.505802BR5921CAMISAS SAO JOAO LTDA6005BELEM62140510MJ0000TEST630413DE",
            Pix.payload("loja@mjstore.com.br", "Camisas São João Ltda", "Belém", new BigDecimal("1234.5"), "MJ0000TEST"));
        assertEquals("00020101021126360014br.gov.bcb.pix0114+551199999888852040000530398654040.995802BR5907MJSTORE6014RIO DE JANEIRO62140510MJZZZZZZZZ63049080",
            Pix.payload("+5511999998888", "MjStore", "Rio de Janeiro", new BigDecimal("0.99"), "MJZZZZZZZZ"));
        assertEquals("29B1", Pix.crc16("123456789"), "CRC16-CCITT (padrão de verificação)");
    }

    // ───────── frete ─────────
    @Test void ufDoCep() {
        Map<String, String> t = Map.ofEntries(Map.entry("01310100", "SP"), Map.entry("20040020", "RJ"), Map.entry("30140071", "MG"), Map.entry("40020000", "BA"), Map.entry("70040010", "DF"),
            Map.entry("73010000", "DF"), Map.entry("74000000", "GO"), Map.entry("80010000", "PR"), Map.entry("90010000", "RS"), Map.entry("69900000", "AC"), Map.entry("66010000", "PA"),
            Map.entry("78910000", "RO"), Map.entry("69010000", "AM"), Map.entry("69310000", "RR"));
        t.forEach((cep, uf) -> assertEquals(uf, Frete.ufDoCep(cep), cep));
        assertNull(Frete.ufDoCep("00000000")); assertNull(Frete.ufDoCep("123")); assertNull(Frete.ufDoCep(null));
    }
    @Test void freteGratis() {
        var ops = Frete.tabela("01310100");
        assertEquals(new BigDecimal("19.90"), ops.get(0).valor());
        var g = Frete.aplicarGratis(ops, new BigDecimal("399"), false, new BigDecimal("399"));
        assertEquals(0, g.get(0).valor().signum()); assertTrue(g.get(0).gratis()); assertEquals(new BigDecimal("29.90"), g.get(1).valor(), "SEDEX continua pago");
        assertEquals(new BigDecimal("19.90"), Frete.aplicarGratis(ops, new BigDecimal("398.99"), false, new BigDecimal("399")).get(0).valor());
        assertEquals(0, Frete.aplicarGratis(ops, BigDecimal.TEN, true, new BigDecimal("399")).get(0).valor().signum(), "cupom de frete grátis");
        assertTrue(Frete.tabela("00000000").isEmpty());
    }
    @Test void freteMelhorEnvioEFallback() throws Exception {
        try (Externo ext = new Externo()) {
            Config comME = new Config(Map.of("ME_TOKEN", "t", "CEP_ORIGEM", "01001000", "ME_BASE", ext.base));
            var ops = new Frete(comME).cotar("20040020", 2);
            assertEquals(2, ops.size(), "ignora serviço com erro e serviço desconhecido");
            assertEquals("pac", ops.get(0).id()); assertEquals(new BigDecimal("20.10"), ops.get(0).valor(), "usa o preço personalizado"); assertEquals("3 a 6 dias úteis", ops.get(0).prazo());
            assertEquals("melhorenvio", ops.get(0).fonte()); assertEquals("2 dias úteis", ops.get(1).prazo());
            var corpo = ext.de("/api/v2/me/shipment/calculate").get(0)[2];
            assertTrue(corpo.contains("\"postal_code\":\"20040020\"") && corpo.contains("\"weight\":0.6"), corpo);
            Config quebrado = new Config(Map.of("ME_TOKEN", "t", "CEP_ORIGEM", "01001000", "ME_BASE", "http://127.0.0.1:1"));
            assertEquals("tabela", new Frete(quebrado).cotar("20040020", 1).get(0).fonte(), "Melhor Envio fora do ar: usa a tabela");
        }
        assertEquals("tabela", new Frete(new Config(Map.of())).cotar("01310100", 1).get(0).fonte());
        assertThrows(br.com.mjstore.http.ApiError.class, () -> new Frete(new Config(Map.of())).cotar("00000000", 1));
        assertThrows(br.com.mjstore.http.ApiError.class, () -> new Frete(new Config(Map.of())).cotar("123", 1));
    }
    @Test void viaCepComCache() throws Exception {
        try (Externo ext = new Externo()) {
            Frete f = new Frete(new Config(Map.of("VIACEP_BASE", ext.base)));
            assertEquals("Avenida Paulista", f.buscarCep("01310-100").get("rua")); f.buscarCep("01310100");
            assertEquals(1, ext.de("/ws/01310100").size(), "segunda consulta vem do cache");
            assertThrows(br.com.mjstore.http.ApiError.class, () -> f.buscarCep("99999999"));
        }
    }

    // ───────── Correios e Sentry ─────────
    @Test void rastreioCorreios() throws Exception {
        try (Externo ext = new Externo()) {
            Rastreio semContrato = new Rastreio(new Config(Map.of()));
            assertEquals("link", semContrato.consultar("AB123456789BR").get("fonte"));
            Rastreio r = new Rastreio(new Config(Map.of("CORREIOS_USUARIO", "u", "CORREIOS_CODIGO_ACESSO", "c", "CORREIOS_CARTAO", "123", "CORREIOS_BASE", ext.base)));
            var out = r.consultar("AB123456789BR"); r.consultar("AB123456789BR");
            assertEquals("correios", out.get("fonte")); assertEquals("Objeto postado", ((Map<?, ?>) ((List<?>) out.get("eventos")).get(0)).get("descricao"));
            assertEquals(1, ext.de("/srorastro").size(), "cache de 15 min");
            assertTrue(!ext.de("/token").isEmpty());
        }
    }
    @Test void sentryEnvelopeSemDadosPessoais() throws Exception {
        try (Externo ext = new Externo()) {
            Erros e = new Erros(new Config(Map.of("SENTRY_DSN", "http://chavepublica@127.0.0.1:" + ext.srv.getAddress().getPort() + "/42")));
            e.relatar(new IllegalStateException("falhou para maria@exemplo.com"), "req123", "POST /api/x");
            for (int i = 0; i < 50 && ext.de("/api/42/envelope").isEmpty(); i++) Thread.sleep(100);
            String corpo = ext.de("/api/42/envelope").get(0)[2];
            assertTrue(corpo.contains("\"type\":\"event\"") && corpo.contains("req123") && corpo.contains("IllegalStateException"));
            assertFalse(corpo.contains("maria@exemplo.com"), "e-mail mascarado"); assertTrue(corpo.contains("***@***"));
        }
    }
}
