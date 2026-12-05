-- ESTOQUE POR TAMANHO: cada camisa passa a ter uma quantidade para cada tamanho (P, M, G, GG...).
-- A tabela "estoque" continua existindo: guarda o total (a soma dos tamanhos, mantida por um gatilho) e a marca "oculto".
create table if not exists estoque_tam (
  produto int not null references produtos(id) on delete cascade,
  tamanho text not null check (tamanho ~ '^[A-Z0-9]{1,5}$'),
  qtd int not null default 0 check (qtd >= 0),
  atualizado timestamptz not null default now(),
  primary key (produto, tamanho)
);

-- Divide o estoque atual entre os tamanhos de cada camisa (o resto da divisão fica no primeiro tamanho).
-- Depois ajuste as quantidades reais pelo painel (Camisas e estoque).
insert into estoque_tam (produto, tamanho, qtd)
select p.id, t.tam,
       (coalesce(e.qtd, 0) / greatest(jsonb_array_length(p.tamanhos), 1))
       + case when t.ord = 1 then coalesce(e.qtd, 0) % greatest(jsonb_array_length(p.tamanhos), 1) else 0 end
from produtos p
left join estoque e on e.produto = p.id
cross join lateral jsonb_array_elements_text(p.tamanhos) with ordinality as t(tam, ord)
where t.tam ~ '^[A-Z0-9]{1,5}$'
on conflict (produto, tamanho) do nothing;

create or replace function sync_estoque_total() returns trigger language plpgsql as $f$
declare pid int := coalesce(new.produto, old.produto);
begin
  insert into estoque (produto, qtd, atualizado)
  values (pid, (select coalesce(sum(qtd), 0) from estoque_tam where produto = pid), now())
  on conflict (produto) do update set qtd = excluded.qtd, atualizado = now();
  return null;
end
$f$;
drop trigger if exists estoque_tam_total on estoque_tam;
create trigger estoque_tam_total after insert or update or delete on estoque_tam for each row execute function sync_estoque_total();

alter table estoque_tam enable row level security;
do $r$
declare r record;
begin
  for r in select rolname from pg_roles where rolname in ('anon', 'authenticated') loop
    execute format('revoke all on public.estoque_tam from %I', r.rolname);
  end loop;
end $r$;
