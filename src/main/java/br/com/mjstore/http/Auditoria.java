package br.com.mjstore.http;

import br.com.mjstore.Json;
import br.com.mjstore.Sql;

import java.util.UUID;

/** Registro de quem mudou o quê. Grava na mesma transação da mudança: se a mudança desfaz, o registro desfaz junto. */
public final class Auditoria {
    private Auditoria() {}
    public static void registrar(Sql s, Principal p, String ip, String tabela, String operacao, String chave, Object antes, Object depois) {
        UUID uid = null; try { if (p != null && p.id() != null) uid = UUID.fromString(p.id()); } catch (IllegalArgumentException ignore) {}
        s.u("insert into auditoria (usuario, email, tabela, operacao, chave, antes, depois, ip) values (?, ?, ?, ?, ?, ?, ?, ?)",
            uid, p == null ? "sistema" : p.email(), tabela, operacao, chave,
            antes == null ? null : Json.pg(antes), depois == null ? null : Json.pg(depois), ip);
    }
}
