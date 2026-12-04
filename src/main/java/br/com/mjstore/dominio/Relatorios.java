package br.com.mjstore.dominio;

import br.com.mjstore.Db;
import br.com.mjstore.Rows;

import java.util.*;

/** Números para o painel: vendas, produtos mais vendidos, estoque baixo e funil de uso. */
public final class Relatorios {
    private final Db db;
    public Relatorios(Db db) { this.db = db; }

    public Map<String, Object> resumo(int dias) {
        int d = Math.max(1, Math.min(365, dias));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("periodo_dias", d);
        m.put("pedidos_por_status", db.q("select status, count(*) as qtd from pedidos group by status order by status"));
        var v = db.one("select count(*) as pedidos, coalesce(sum(total), 0) as receita, coalesce(avg(total), 0)::numeric(10,2) as ticket_medio from pedidos where status in ('pago', 'separado', 'enviado', 'entregue') and pago_em >= now() - (? * interval '1 day')", d);
        m.put("vendas", v);
        m.put("receita_por_dia", db.q("select to_char(pago_em at time zone 'America/Sao_Paulo', 'YYYY-MM-DD') as dia, count(*) as pedidos, sum(total) as receita from pedidos where status in ('pago', 'separado', 'enviado', 'entregue') and pago_em >= now() - (? * interval '1 day') group by 1 order by 1", d));
        m.put("mais_vendidos", db.q("select i.produto, i.nome, sum(i.qtd) as qtd, sum(i.qtd * i.preco_unit) as receita from itens_pedido i join pedidos p on p.id = i.pedido_id where p.status in ('pago', 'separado', 'enviado', 'entregue') and p.pago_em >= now() - (? * interval '1 day') group by i.produto, i.nome order by qtd desc limit 10", d));
        m.put("estoque_baixo", db.q("select p.id, p.nome, e.qtd from produtos p join estoque e on e.produto = p.id where p.ativo and not e.oculto and e.qtd <= 5 order by e.qtd, p.id limit 30"));
        m.put("atencao", Map.of(
            "pix_para_conferir", Rows.l(db.one("select count(*) as n from pedidos where status = 'aguardando' and pagamento = 'pix' and pix_informado"), "n"),
            "conflitos_de_estoque", Rows.l(db.one("select count(*) as n from pedidos where estoque_conflito and status in ('pago', 'separado')"), "n"),
            "emails_com_falha", Rows.l(db.one("select count(*) as n from emails_fila where enviado_em is null and tentativas >= 3"), "n"),
            "solicitacoes_privacidade_abertas", Rows.l(db.one("select count(*) as n from solicitacoes_privacidade where status <> 'concluida'"), "n")));
        m.put("funil", db.q("select nome, count(*) as qtd from eventos_uso where quando >= now() - (? * interval '1 day') group by nome order by qtd desc", d));
        return m;
    }
}
