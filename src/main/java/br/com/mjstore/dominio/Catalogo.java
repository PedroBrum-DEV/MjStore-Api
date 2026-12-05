package br.com.mjstore.dominio;

import br.com.mjstore.Db;
import br.com.mjstore.Json;
import br.com.mjstore.Rows;
import br.com.mjstore.Sql;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.http.Auditoria;
import br.com.mjstore.http.Principal;
import br.com.mjstore.http.Val;
import br.com.mjstore.seg.Cripto;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** Produtos, estoque, vitrines, times e imagens. Leitura pública; escrita só pelo painel (com auditoria). */
public final class Catalogo {
    private static final Pattern TAM = Pattern.compile("^[A-Z0-9]{1,5}$"), MIDIA = Pattern.compile("^/midias/[A-Za-z0-9_-]{10,40}$");
    private static final Set<String> VITRINES = Set.of("promo", "mais", "br");
    private final Db db;
    public Catalogo(Db db) { this.db = db; }

    // ───────── leitura pública ─────────
    private static Map<String, Object> pub(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("nome", r.get("nome")); m.put("subtitulo", r.get("subtitulo")); m.put("preco", r.get("preco")); m.put("preco_antigo", r.get("preco_antigo"));
        m.put("selo", r.get("selo")); m.put("tamanhos", r.get("tamanhos")); m.put("atributos", r.get("atributos")); m.put("imagens", r.get("imagens"));
        int q = r.get("qtd") == null ? 0 : Rows.i(r, "qtd");
        m.put("disponivel", q > 0); m.put("qtd", Math.min(q, 20));   // o exato some acima de 20: não expõe o estoque real
        Map<String, Object> porTam = new LinkedHashMap<>();
        for (var e : Rows.m(r, "por_tam").entrySet()) porTam.put(e.getKey(), e.getValue() instanceof Number n ? Math.min(n.intValue(), 20) : 0);
        m.put("estoque_tam", porTam);   // quantas unidades de cada tamanho (também limitado a 20)
        return m;
    }
    private static final String BASE = "select p.*, coalesce(e.qtd, 0) as qtd, coalesce((select jsonb_object_agg(t.tamanho, t.qtd) from estoque_tam t where t.produto = p.id), '{}'::jsonb) as por_tam "
        + "from produtos p left join estoque e on e.produto = p.id ";
    public List<Map<String, Object>> listar() {
        return db.q(BASE + "where p.ativo and not coalesce(e.oculto, false) order by p.id").stream().map(Catalogo::pub).toList();
    }
    public Map<String, Object> obter(int id) {
        var r = db.one(BASE + "where p.id = ? and p.ativo and not coalesce(e.oculto, false)", id);
        if (r == null) throw ApiError.naoEncontrado("Produto não encontrado.");
        return pub(r);
    }
    public Map<String, Object> vitrines() {
        Map<String, Object> m = new LinkedHashMap<>(); for (String k : List.of("promo", "mais", "br")) m.put(k, List.of());
        for (var r : db.q("select chave, ids from vitrines")) m.put(Rows.s(r, "chave"), r.get("ids"));
        return m;
    }
    public List<Map<String, Object>> times() { return db.q("select id, nome, atributos from times order by nome"); }

    // ───────── painel: produtos ─────────
    private Map<String, Object> campos(Map<String, Object> b, boolean criar) {
        Map<String, Object> c = new LinkedHashMap<>();
        if (criar || b.containsKey("nome")) c.put("nome", Val.txt(b, "nome", 1, 120));
        if (criar || b.containsKey("subtitulo")) c.put("subtitulo", Val.opt(b, "subtitulo", 120));
        if (criar || b.containsKey("preco")) c.put("preco", Val.dinheiro(b, "preco", 0.01, 100000));
        if (b.containsKey("preco_antigo")) c.put("preco_antigo", b.get("preco_antigo") == null ? null : Val.dinheiro(b, "preco_antigo", 0.01, 100000));
        if (b.containsKey("selo")) c.put("selo", b.get("selo") == null ? null : Val.opt(b, "selo", 30));
        if (criar || b.containsKey("tamanhos")) {
            Object v = b.get("tamanhos");
            if (!(v instanceof List<?> l) || l.isEmpty() || l.size() > 12) throw ApiError.invalido("Informe de 1 a 12 tamanhos.");
            List<String> t = new ArrayList<>(); for (Object o : l) { if (!(o instanceof String s) || !TAM.matcher(s).matches() || t.contains(s)) throw ApiError.invalido("Tamanho inválido: " + o); t.add(s); }
            c.put("tamanhos", t);
        }
        if (b.containsKey("atributos")) {
            Object v = b.get("atributos");
            if (!(v instanceof Map) || Json.str(v).length() > 4096) throw ApiError.invalido("Atributos inválidos.");
            c.put("atributos", v);
        }
        if (b.containsKey("imagens")) {
            Object v = b.get("imagens");
            if (!(v instanceof List<?> l) || l.size() > 10) throw ApiError.invalido("No máximo 10 imagens.");
            for (Object o : l) if (!(o instanceof String s) || !MIDIA.matcher(s).matches()) throw ApiError.invalido("Imagem inválida: envie primeiro pelo painel.");
            c.put("imagens", v);
        }
        if (b.containsKey("ativo")) c.put("ativo", Val.bool(b, "ativo", true));
        return c;
    }

    public Map<String, Object> criarProduto(Principal quem, String ip, Map<String, Object> b) {
        Map<String, Object> c = campos(b, true);
        @SuppressWarnings("unchecked") List<String> tams = (List<String>) c.get("tamanhos");
        Map<String, Integer> qt = new LinkedHashMap<>(); for (String t : tams) qt.put(t, 0);
        if (b.containsKey("estoque_tam")) qt.putAll(lerQtds(b.get("estoque_tam"), tams));
        else if (b.containsKey("estoque")) qt.put(tams.get(0), Val.inteiro(b, "estoque", 0, 100000));
        return db.tx(s -> {
            s.q("select pg_advisory_xact_lock(727275)");   // dois cadastros ao mesmo tempo não pegam o mesmo número
            int id = Rows.i(s.one("select coalesce(max(id) + 1, 0) as n from produtos"), "n");
            s.u("insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos, imagens, ativo) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, c.get("nome"), c.getOrDefault("subtitulo", ""), c.get("preco"), c.get("preco_antigo"), c.get("selo"), Json.pg(c.get("tamanhos")),
                Json.pg(c.getOrDefault("atributos", Map.of())), Json.pg(c.getOrDefault("imagens", List.of())), c.getOrDefault("ativo", true));
            for (var e : qt.entrySet()) s.u("insert into estoque_tam (produto, tamanho, qtd) values (?, ?, ?)", id, e.getKey(), e.getValue());   // o gatilho do banco soma o total em "estoque"
            Auditoria.registrar(s, quem, ip, "produtos", "INSERT", String.valueOf(id), null, c);
            return Map.of("id", id);
        });
    }
    public Map<String, Object> atualizarProduto(Principal quem, String ip, int id, Map<String, Object> b) {
        Map<String, Object> c = campos(b, false);
        if (c.isEmpty()) throw ApiError.invalido("Nada para alterar.");
        return db.tx(s -> {
            var antes = s.one("select nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos, imagens, ativo from produtos where id = ? for update", id);
            if (antes == null) throw ApiError.naoEncontrado("Produto não encontrado.");
            // só os nomes de coluna abaixo (lista fixa) entram no SQL: nunca texto vindo do cliente
            StringBuilder set = new StringBuilder(); List<Object> p = new ArrayList<>();
            for (var e : c.entrySet()) {
                set.append(set.length() > 0 ? ", " : "").append(e.getKey()).append(" = ?");
                p.add(Set.of("tamanhos", "atributos", "imagens").contains(e.getKey()) ? Json.pg(e.getValue()) : e.getValue());
            }
            p.add(id);
            s.u("update produtos set " + set + ", atualizado = now() where id = ?", p.toArray());
            if (c.containsKey("tamanhos")) {   // tamanho novo entra com 0; tamanho que saiu deixa de contar no estoque
                @SuppressWarnings("unchecked") List<String> novos = (List<String>) c.get("tamanhos");
                for (var l : s.q("select tamanho from estoque_tam where produto = ?", id)) if (!novos.contains(Rows.s(l, "tamanho"))) s.u("delete from estoque_tam where produto = ? and tamanho = ?", id, Rows.s(l, "tamanho"));
                for (String t : novos) s.u("insert into estoque_tam (produto, tamanho, qtd) values (?, ?, 0) on conflict (produto, tamanho) do nothing", id, t);
            }
            Auditoria.registrar(s, quem, ip, "produtos", "UPDATE", String.valueOf(id), antes, c);
            return Map.of("id", id);
        });
    }

    // ───────── painel: estoque e vitrines ─────────
    /** Lê as quantidades por tamanho ({"P":5,"M":2}). Só aceita tamanhos que a camisa vende e números inteiros de 0 a 100000. */
    private static Map<String, Integer> lerQtds(Object v, java.util.Collection<?> permitidos) {
        if (!(v instanceof Map<?, ?> mp) || mp.isEmpty()) throw ApiError.invalido("Informe a quantidade de cada tamanho.");
        Map<String, Integer> r = new LinkedHashMap<>();
        for (var e : mp.entrySet()) {
            String t = String.valueOf(e.getKey());
            if (!permitidos.contains(t)) throw ApiError.invalido("O tamanho " + t + " não é vendido nesta camisa.");
            if (!(e.getValue() instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()) || n.intValue() < 0 || n.intValue() > 100000) throw ApiError.invalido("Quantidade inválida para o tamanho " + t + ".");
            r.put(t, n.intValue());
        }
        return r;
    }
    /** porTam = {"P":5,"M":2,...} (só os tamanhos enviados mudam). "qtd" é o formato antigo: coloca tudo no primeiro tamanho e zera os outros. */
    public Map<String, Object> definirEstoque(Principal quem, String ip, int produto, Object porTam, Integer qtd, Boolean oculto) {
        if (porTam == null && qtd == null && oculto == null) throw ApiError.invalido("Informe tamanhos e/ou oculto.");
        if (qtd != null && (qtd < 0 || qtd > 100000)) throw ApiError.invalido("Quantidade fora do limite.");
        return db.tx(s -> {
            var prod = s.one("select tamanhos from produtos where id = ?", produto);
            if (prod == null) throw ApiError.naoEncontrado("Produto não encontrado.");
            List<Object> tams = Rows.a(prod, "tamanhos");
            var antes = s.one("select qtd, oculto from estoque where produto = ? for update", produto);
            Map<String, Integer> novas = null;
            if (porTam != null) novas = lerQtds(porTam, tams);
            else if (qtd != null && !tams.isEmpty()) { novas = new LinkedHashMap<>(); for (Object t : tams) novas.put(t.toString(), 0); novas.put(tams.get(0).toString(), qtd); }
            if (novas != null) for (var e : novas.entrySet())
                s.u("insert into estoque_tam (produto, tamanho, qtd, atualizado) values (?, ?, ?, now()) on conflict (produto, tamanho) do update set qtd = excluded.qtd, atualizado = now()", produto, e.getKey(), e.getValue());
            if (oculto != null)
                s.u("insert into estoque (produto, qtd, oculto, atualizado) values (?, coalesce((select sum(qtd) from estoque_tam where produto = ?), 0), ?, now()) on conflict (produto) do update set oculto = excluded.oculto, atualizado = now()", produto, produto, oculto);
            var depois = s.one("select qtd, oculto from estoque where produto = ?", produto);
            Map<String, Object> tamanhos = new LinkedHashMap<>();
            for (var l : s.q("select tamanho, qtd from estoque_tam where produto = ? order by tamanho", produto)) tamanhos.put(Rows.s(l, "tamanho"), l.get("qtd"));
            Auditoria.registrar(s, quem, ip, "estoque", antes == null ? "INSERT" : "UPDATE", String.valueOf(produto), antes, Map.of("qtd", depois == null ? 0 : depois.get("qtd"), "oculto", depois != null && Rows.b(depois, "oculto"), "tamanhos", tamanhos));
            return Map.of("produto", produto, "qtd", depois == null ? 0 : depois.get("qtd"), "oculto", depois != null && Rows.b(depois, "oculto"), "tamanhos", tamanhos);
        });
    }
    public Map<String, Object> estoqueAdmin() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (var r : db.q("select p.id, p.nome, p.ativo, coalesce(e.qtd, 0) as qtd, coalesce(e.oculto, false) as oculto from produtos p left join estoque e on e.produto = p.id order by p.id")) {
            Map<String, Object> x = new LinkedHashMap<>(r); x.put("tamanhos", new LinkedHashMap<String, Object>()); m.put(Rows.s(r, "id"), x);
        }
        for (var t : db.q("select produto, tamanho, qtd from estoque_tam order by produto, tamanho")) {
            @SuppressWarnings("unchecked") Map<String, Object> x = (Map<String, Object>) m.get(Rows.s(t, "produto"));
            if (x != null) { @SuppressWarnings("unchecked") Map<String, Object> tm = (Map<String, Object>) x.get("tamanhos"); tm.put(Rows.s(t, "tamanho"), t.get("qtd")); }
        }
        return m;
    }
    public List<Map<String, Object>> produtosAdmin() { return db.q(BASE + "order by p.id"); }

    public Map<String, Object> definirVitrine(Principal quem, String ip, String chave, List<Object> ids) {
        if (!VITRINES.contains(chave)) throw ApiError.invalido("Vitrine desconhecida.");
        if (ids.size() > 200) throw ApiError.invalido("Vitrine grande demais.");
        List<String> limpos = new ArrayList<>();
        for (Object o : ids) { String v = String.valueOf(o); if (!v.matches("[a-z0-9_-]{1,40}")) throw ApiError.invalido("Identificador inválido: " + v); if (!limpos.contains(v)) limpos.add(v); }
        db.tx(s -> {
            var antes = s.one("select ids from vitrines where chave = ?", chave);
            s.u("insert into vitrines (chave, ids, atualizado) values (?, ?, now()) on conflict (chave) do update set ids = excluded.ids, atualizado = now()", chave, Json.pg(limpos));
            Auditoria.registrar(s, quem, ip, "vitrines", "UPDATE", chave, antes == null ? null : antes.get("ids"), limpos);
            return null;
        });
        return Map.of("chave", chave, "ids", limpos);
    }

    // ───────── imagens (guardadas no banco: entram no backup e funcionam em hospedagem sem disco fixo) ─────────
    public static final int MIDIA_MAX = 3 * 1024 * 1024;
    /** Só JPEG, PNG e WebP, conferidos pelos primeiros bytes (a extensão e o Content-Type do cliente não valem). SVG é recusado: pode carregar script. */
    public static String tipoDaImagem(byte[] b) {
        if (b.length > 12 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8 && (b[2] & 0xff) == 0xFF) return "image/jpeg";
        if (b.length > 12 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G' && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) return "image/png";
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }
    public Map<String, Object> salvarMidia(Principal quem, String ip, String nome, byte[] dados) {
        if (dados.length == 0 || dados.length > MIDIA_MAX) throw ApiError.invalido("A imagem precisa ter até 3 MB.");
        String tipo = tipoDaImagem(dados); if (tipo == null) throw ApiError.invalido("Envie uma imagem JPEG, PNG ou WebP.");
        String id = Cripto.aleatorio(15), limpo = nome == null ? "imagem" : nome.replaceAll("[^\\w .-]", "").strip();
        db.tx(s -> { s.u("insert into midias (id, nome, tipo, tamanho, sha256, dados) values (?, ?, ?, ?, ?, ?)", id, limpo.isEmpty() ? "imagem" : limpo.substring(0, Math.min(80, limpo.length())), tipo, dados.length, Cripto.sha256(dados), dados);
            Auditoria.registrar(s, quem, ip, "midias", "INSERT", id, null, Map.of("tipo", tipo, "bytes", dados.length)); return null; });
        return Map.of("id", id, "url", "/midias/" + id, "tipo", tipo, "bytes", dados.length);
    }
    // Cache das fotos na memória: elas nunca mudam depois de gravadas (o endereço é único por foto) e o banco fica longe da API.
    private static final long CACHE_MAX_BYTES = 48L * 1024 * 1024;
    private final LinkedHashMap<String, Map<String, Object>> cacheMidia = new LinkedHashMap<>(64, 0.75f, true);   // ordem de uso: sai a menos usada
    private long cacheBytes = 0;
    public Map<String, Object> midia(String id) {
        if (!id.matches("[A-Za-z0-9_-]{10,40}")) throw ApiError.naoEncontrado("Imagem não encontrada.");
        synchronized (cacheMidia) { var c = cacheMidia.get(id); if (c != null) return c; }
        var r = db.one("select tipo, dados, sha256 from midias where id = ?", id);
        if (r == null) throw ApiError.naoEncontrado("Imagem não encontrada.");
        int n = ((byte[]) r.get("dados")).length;
        if (n <= CACHE_MAX_BYTES / 4) synchronized (cacheMidia) {
            if (cacheMidia.put(id, r) == null) cacheBytes += n;
            for (var it = cacheMidia.entrySet().iterator(); cacheBytes > CACHE_MAX_BYTES && it.hasNext(); ) { var e = it.next(); cacheBytes -= ((byte[]) e.getValue().get("dados")).length; it.remove(); }
        }
        return r;
    }

    // ───────── painel: cupons ─────────
    public List<Map<String, Object>> cupons() { return db.q("select code, nome, tipo, valor, minimo, ate, ativo, usos, limite_usos from cupons where cliente_id is null order by ate desc, code"); }
    public Map<String, Object> salvarCupom(Principal quem, String ip, String codigo, Map<String, Object> b, boolean criar) {
        String code = codigo.toUpperCase();
        if (!code.matches("[A-Z0-9_-]{3,20}")) throw ApiError.invalido("Código do cupom: 3 a 20 letras, números, - ou _.");
        String tipo = Val.um(Val.txt(b, "tipo", 1, 5), "pct", "fix", "fr");
        BigDecimal valor = tipo.equals("fr") ? BigDecimal.ZERO : Val.dinheiro(b, "valor", 0.01, tipo.equals("pct") ? 100 : 100000);
        BigDecimal min = b.containsKey("minimo") ? Val.dinheiro(b, "minimo", 0, 100000) : BigDecimal.ZERO;
        String ate = Val.txt(b, "ate", 10, 10); java.time.LocalDate dataAte;
        try { dataAte = java.time.LocalDate.parse(ate); } catch (RuntimeException e) { throw ApiError.invalido("Data de validade inválida (use AAAA-MM-DD)."); }
        Integer limite = b.get("limite_usos") == null ? null : Val.inteiro(b, "limite_usos", 1, 1_000_000);
        String nome = Val.txt(b, "nome", 1, 60); boolean ativo = Val.bool(b, "ativo", true);
        return db.tx(s -> {
            var antes = s.one("select * from cupons where code = ?", code);
            if (criar && antes != null) throw ApiError.conflito("Já existe um cupom com esse código.");
            if (!criar && antes == null) throw ApiError.naoEncontrado("Cupom não encontrado.");
            s.u("insert into cupons (code, nome, tipo, valor, minimo, ate, ativo, limite_usos) values (?, ?, ?, ?, ?, ?, ?, ?) on conflict (code) do update set nome = excluded.nome, tipo = excluded.tipo, valor = excluded.valor, minimo = excluded.minimo, ate = excluded.ate, ativo = excluded.ativo, limite_usos = excluded.limite_usos",
                code, nome, tipo, valor, min, dataAte, ativo, limite);
            Auditoria.registrar(s, quem, ip, "cupons", criar ? "INSERT" : "UPDATE", code, antes, Map.of("nome", nome, "tipo", tipo, "valor", valor, "minimo", min, "ate", ate, "ativo", ativo));
            return Map.of("code", code);
        });
    }
    public void excluirCupom(Principal quem, String ip, String codigo) {
        db.tx(s -> {
            var antes = s.one("select * from cupons where code = ?", codigo.toUpperCase());
            if (antes == null) throw ApiError.naoEncontrado("Cupom não encontrado.");
            s.u("delete from cupons where code = ?", codigo.toUpperCase());
            Auditoria.registrar(s, quem, ip, "cupons", "DELETE", codigo.toUpperCase(), antes, null); return null;
        });
    }
}
