-- CUPONS RESGATADOS: cada cliente resgata, na sua conta, cupons de modelos fixos (ver Cupons.java).
-- Cada resgate vira uma linha comum em "cupons", com código único, uso único e validade de 1 semana,
-- então a validação do cupom no pedido continua a mesma (data, ativo, limite de usos).
alter table cupons add column if not exists cliente_id uuid references clientes(id) on delete cascade;
alter table cupons add column if not exists modelo text;
create unique index if not exists cupons_cliente_modelo on cupons (cliente_id, modelo) where cliente_id is not null;
