package br.com.mjstore.http;

import br.com.mjstore.Db;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Limite de uso por chave (rota + IP). O contador fica no banco: vale para todas as instâncias. */
public final class Limite {
    private final Db db;
    private final Map<String, long[]> memoria = new ConcurrentHashMap<>();
    public Limite(Db db) { this.db = db; }

    /** true = passou do limite. */
    public boolean excedeu(String chave, int max, int janelaS) {
        long janela = Instant.now().getEpochSecond() / janelaS;
        String k = chave + ":" + janela;
        try {
            var r = db.one("insert into limite_uso as l (k, n, ate) values (?, 1, ?) on conflict (k) do update set n = l.n + 1 returning n", k, Instant.now().plusSeconds(janelaS * 2L));
            return Rows.i(r, "n") > max;
        } catch (RuntimeException e) {
            Log.erro("limite_banco_falhou", e);   // banco fora: plano B em memória (por instância)
            long[] v = memoria.compute(k, (kk, o) -> { if (memoria.size() > 20000) memoria.clear(); return new long[]{o == null ? 1 : o[0] + 1}; });
            return v[0] > max;
        }
    }
    /** Limpa contadores vencidos. */
    public int limpar() { return db.u("delete from limite_uso where ate < now()"); }
}
