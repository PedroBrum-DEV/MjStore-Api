package br.com.mjstore.dominio;

import br.com.mjstore.Db;
import br.com.mjstore.Json;
import br.com.mjstore.Log;
import br.com.mjstore.Rows;
import br.com.mjstore.http.ApiError;
import br.com.mjstore.http.Auditoria;
import br.com.mjstore.http.Principal;
import br.com.mjstore.http.Val;

import java.util.*;

/** Consentimento, solicitações de titular, análise de uso sem dado pessoal e retenção/anonimização. */
public final class Lgpd {
    private static final Set<String> EVENTOS = Set.of("abriu_app", "viu_produto", "adicionou_sacola", "iniciou_checkout", "escolheu_pix", "pedido_criado", "buscou", "aplicou_cupom");
    private final Db db; private final Ajustes aj; private final Emails emails;
    public Lgpd(Db db, Ajustes aj, Emails emails) { this.db = db; this.aj = aj; this.emails = emails; }

    public void registrarConsentimento(UUID cliente, String dispositivo, int versao, boolean estatisticas) {
        db.u("insert into consentimentos (cliente_id, dispositivo, versao, estatisticas) values (?, ?, ?, ?)", cliente, dispositivo.isEmpty() ? null : dispositivo, versao, estatisticas);
    }
    /** Evento de uso. O app só envia se a pessoa aceitou "estatísticas"; aqui não guardamos IP nem nada que identifique. */
    public void registrarEvento(String nome, Map<String, Object> props, String dispositivo) {
        if (!EVENTOS.contains(nome)) throw ApiError.invalido("Evento desconhecido.");
        if (Json.str(props).length() > 1024) throw ApiError.invalido("Dados do evento grandes demais.");
        Map<String, Object> limpas = new LinkedHashMap<>();
        for (var e : props.entrySet()) if (e.getValue() instanceof Number || e.getValue() instanceof Boolean || (e.getValue() instanceof String s && s.length() <= 60 && !s.contains("@"))) limpas.put(e.getKey(), e.getValue());
        db.u("insert into eventos_uso (nome, props, dispositivo) values (?, ?, ?)", nome, Json.pg(limpas), dispositivo.isEmpty() ? null : dispositivo);
    }
    public void solicitar(String email, String tipo, String mensagem) {
        Val.um(tipo, "acesso", "correcao", "exclusao", "portabilidade", "outro");
        db.tx(s -> {
            s.u("insert into solicitacoes_privacidade (email, tipo, mensagem) values (?, ?, ?)", email, tipo, mensagem);
            emails.avisoLoja(s, "Solicitação de privacidade (" + tipo + ")", "De: " + email + ". " + mensagem + " Prazo para responder: 15 dias (LGPD, art. 19)."); return null; });
    }
    public List<Map<String, Object>> listarSolicitacoes(String status) {
        return status == null || status.isEmpty() ? db.q("select * from solicitacoes_privacidade order by criado desc limit 200") : db.q("select * from solicitacoes_privacidade where status = ? order by criado desc limit 200", Val.um(status, "aberta", "em_andamento", "concluida"));
    }
    public void atualizarSolicitacao(Principal quem, String ip, long id, String status) {
        Val.um(status, "aberta", "em_andamento", "concluida");
        db.tx(s -> { if (s.u("update solicitacoes_privacidade set status = ?, resolvido = case when ? = 'concluida' then now() else null end where id = ?", status, status, id) == 0) throw ApiError.naoEncontrado("Solicitação não encontrada.");
            Auditoria.registrar(s, quem, ip, "solicitacoes_privacidade", "UPDATE", String.valueOf(id), null, Map.of("status", status)); return null; });
    }

    /** Rotina diária: apaga o que venceu e anonimiza pedidos antigos (depois do prazo fiscal/de garantia). */
    public Map<String, Object> manutencao() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("sessoes", db.u("delete from sessoes where expira < now() - interval '7 days' or (revogada and criado < now() - interval '7 days')"));
        r.put("redefinicoes", db.u("delete from redefinicoes_senha where expira < now() - interval '1 day'"));
        r.put("emails", db.u("delete from emails_fila where enviado_em is not null and enviado_em < now() - interval '30 days'"));
        r.put("eventos", db.u("delete from eventos_uso where quando < now() - interval '13 months'"));
        r.put("limites", db.u("delete from limite_uso where ate < now()"));
        r.put("pagamentos_eventos", db.u("delete from pagamentos_eventos where recebido < now() - interval '90 days'"));
        int anos = aj.inteiro("retencao_pedidos_anos", 5);
        r.put("pedidos_anonimizados", db.u("update pedidos set dados = jsonb_set(jsonb_set(jsonb_set(dados, '{cliente}', '{\"nome\":\"ANONIMIZADO\"}'::jsonb), '{endereco}', '{}'::jsonb), '{pagamento_info}', '{}'::jsonb), "
            + "email = null, anonimizado_em = now() where anonimizado_em is null and status in ('entregue', 'cancelado') and atualizado < now() - (? * interval '1 year')", anos));
        Log.info("manutencao", "resultado", r);
        return r;
    }
}
