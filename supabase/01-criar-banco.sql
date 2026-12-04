-- ════════════════════════════════════════════════════════════════════════════════════════════
-- MjStore: criação do banco no Supabase (rodar UMA vez, no SQL Editor, como usuário "postgres")
-- ════════════════════════════════════════════════════════════════════════════════════════════
-- O que faz: cria todas as tabelas, carrega o catálogo inicial (188 camisas, 32 times, estoque e configurações)
-- e FECHA a API REST do Supabase (liga RLS e tira o acesso dos papéis anon e authenticated). Só o back-end em Java acessa o banco.
-- É seguro rodar de novo: tudo é "se não existe". Tabelas e dados que já existam (por exemplo, do schema.sql antigo) são mantidos.
-- O Supabase pode avisar sobre "operações destrutivas" (drop trigger, revoke): é esperado, pode confirmar.
-- Este script registra as migrações como aplicadas, então o back-end não repete nada ao iniciar.
-- DEPOIS: (1) rode supabase/02-conferir.sql; (2) crie o administrador pelo back-end (java -jar app.jar criar-admin email "Nome");
--         (3) em Configurações > API, desligue a "Data API" do projeto.
-- Gerado a partir de src/main/resources/db/migration/*.sql. Não edite: mude as migrações e gere de novo.
-- ════════════════════════════════════════════════════════════════════════════════════════════
begin;

create table if not exists schema_migracoes (versao text primary key, checksum text not null, aplicado timestamptz not null default now());

-- ───────────────────────── V1__base.sql ─────────────────────────
-- MjStore: esquema base. Idempotente: cria o que falta e completa tabelas que já existam
-- (por exemplo, as criadas pelo supabase/schema.sql antigo).

-- ───────── administradores ─────────
create table if not exists usuarios_admin (
  id uuid primary key default gen_random_uuid(),
  email text not null,
  nome text not null default '',
  senha_hash text not null,
  totp_segredo text,                         -- cifrado (AES-GCM) com APP_ENC_KEY
  totp_pendente text,                        -- segredo gerado e ainda não confirmado
  totp_ativo boolean not null default false,
  totp_ultimo_passo bigint not null default 0, -- impede reutilizar o mesmo código
  falhas int not null default 0,
  bloqueado_ate timestamptz,
  token_versao int not null default 1,       -- subir este número derruba todos os tokens do usuário
  ativo boolean not null default true,
  criado timestamptz not null default now(),
  ultimo_acesso timestamptz
);
create unique index if not exists ux_admin_email on usuarios_admin (lower(email));
create table if not exists admin_recuperacao (
  id bigserial primary key,
  usuario_id uuid not null references usuarios_admin(id) on delete cascade,
  codigo_hash text not null,
  usado_em timestamptz
);
create index if not exists ix_admin_rec_usuario on admin_recuperacao (usuario_id);

-- ───────── clientes ─────────
create table if not exists clientes (
  id uuid primary key default gen_random_uuid(),
  email text not null,
  senha_hash text not null,
  nome text not null,
  telefone text,
  falhas int not null default 0,
  bloqueado_ate timestamptz,
  token_versao int not null default 1,
  criado timestamptz not null default now(),
  ultimo_acesso timestamptz
);
create unique index if not exists ux_cliente_email on clientes (lower(email));
create table if not exists enderecos (
  id uuid primary key default gen_random_uuid(),
  cliente_id uuid not null references clientes(id) on delete cascade,
  rotulo text not null default '',
  cep text not null, rua text not null, numero text not null, comp text not null default '',
  bairro text not null, cidade text not null, uf text not null,
  criado timestamptz not null default now()
);
create index if not exists ix_end_cliente on enderecos (cliente_id);
create table if not exists redefinicoes_senha (
  token_hash text primary key,
  cliente_id uuid not null references clientes(id) on delete cascade,
  expira timestamptz not null,
  usado boolean not null default false
);
create table if not exists sessoes (
  id uuid primary key default gen_random_uuid(),
  tipo text not null check (tipo in ('admin', 'cliente')),
  usuario_id uuid not null,
  refresh_hash text not null unique,
  criado timestamptz not null default now(),
  expira timestamptz not null,
  revogada boolean not null default false,
  ip text, agente text
);
create index if not exists ix_sessoes_usuario on sessoes (usuario_id);

-- ───────── catálogo ─────────
create table if not exists produtos (
  id int primary key,
  nome text not null,
  subtitulo text not null default '',
  preco numeric(10,2) not null check (preco >= 0),
  preco_antigo numeric(10,2) check (preco_antigo is null or preco_antigo >= 0),
  selo text,
  tamanhos jsonb not null default '[]',
  atributos jsonb not null default '{}',     -- família, tipo, cores, país, gênero, prazo etc.
  imagens jsonb not null default '[]',       -- ["/midias/<id>", ...]
  ativo boolean not null default true,
  criado timestamptz not null default now(),
  atualizado timestamptz not null default now()
);
create table if not exists times (
  id text primary key,
  nome text not null,
  atributos jsonb not null default '{}'
);
create table if not exists estoque (
  produto int primary key,
  qtd int not null default 20 check (qtd >= 0),
  oculto boolean not null default false,
  atualizado timestamptz not null default now()
);
create table if not exists vitrines (
  chave text primary key check (chave in ('promo', 'mais', 'br')),
  ids jsonb not null default '[]',
  atualizado timestamptz not null default now()
);
create table if not exists cupons (
  code text primary key check (code ~ '^[A-Z0-9_-]{3,20}$'),
  nome text not null,
  tipo text not null check (tipo in ('pct', 'fix', 'fr')),
  valor numeric(10,2) not null default 0 check (valor >= 0),
  minimo numeric(10,2) not null default 0 check (minimo >= 0),
  ate date not null,
  ativo boolean not null default true
);
alter table cupons add column if not exists usos int not null default 0;
alter table cupons add column if not exists limite_usos int;
create table if not exists configuracoes (chave text primary key, valor jsonb not null, atualizado timestamptz not null default now());
create table if not exists midias (
  id text primary key,
  nome text not null, tipo text not null, tamanho int not null, sha256 text not null,
  dados bytea not null, criado timestamptz not null default now()
);

-- ───────── pedidos ─────────
create table if not exists pedidos (
  id text primary key check (id ~ '^MJ[0-9A-Z]{4,14}$'),
  criado timestamptz not null default now(),
  pagamento text not null check (pagamento in ('pix', 'cartao')),
  status text not null default 'aguardando' check (status in ('aguardando', 'pago', 'separado', 'enviado', 'entregue', 'cancelado')),
  total numeric(10,2) not null,
  dados jsonb not null,
  rastreio text,
  atualizado timestamptz not null default now()
);
alter table pedidos add column if not exists cliente_id uuid references clientes(id) on delete set null;
alter table pedidos add column if not exists email text;
alter table pedidos add column if not exists idem text;
alter table pedidos add column if not exists mp_ref text;               -- id da preferência ou do pagamento no Mercado Pago
alter table pedidos add column if not exists pago_em timestamptz;
alter table pedidos add column if not exists expira_em timestamptz;
alter table pedidos add column if not exists estoque_baixado boolean not null default false;
alter table pedidos add column if not exists estoque_conflito boolean not null default false;
alter table pedidos add column if not exists pix_informado boolean not null default false;
alter table pedidos add column if not exists cupom text;
alter table pedidos add column if not exists anonimizado_em timestamptz;
create unique index if not exists ux_pedidos_idem on pedidos (idem) where idem is not null;
create index if not exists ix_pedidos_status on pedidos (status, criado desc);
create index if not exists ix_pedidos_cliente on pedidos (cliente_id);
create index if not exists ix_pedidos_email on pedidos (lower(email));
create table if not exists itens_pedido (
  id bigserial primary key,
  pedido_id text not null references pedidos(id) on delete cascade,
  produto int not null, nome text not null, tamanho text not null,
  qtd int not null check (qtd > 0), preco_unit numeric(10,2) not null,
  baixado int not null default 0           -- quanto saiu do estoque quando o pagamento foi confirmado (para devolver se cancelar)
);
create index if not exists ix_itens_pedido on itens_pedido (pedido_id);
create table if not exists pedido_historico (
  id bigserial primary key,
  pedido_id text not null references pedidos(id) on delete cascade,
  status text not null, quando timestamptz not null default now(), por text not null default 'sistema', nota text
);
create index if not exists ix_hist_pedido on pedido_historico (pedido_id);
create table if not exists pagamentos_eventos (
  chave text primary key,            -- "<id do pagamento>:<status>": o mesmo aviso do Mercado Pago só vale uma vez
  pedido_id text, recebido timestamptz not null default now()
);

-- ───────── e-mails (fila com nova tentativa) ─────────
create table if not exists emails_fila (
  id bigserial primary key,
  para text not null, assunto text not null, html text not null, responder_a text,
  tentativas int not null default 0,
  proxima_tentativa timestamptz not null default now(),
  enviado_em timestamptz, erro text,
  criado timestamptz not null default now()
);
create index if not exists ix_emails_pendentes on emails_fila (proxima_tentativa) where enviado_em is null;

-- ───────── auditoria e limites ─────────
create table if not exists auditoria (
  id bigserial primary key,
  quando timestamptz not null default now(),
  usuario uuid, email text,
  tabela text not null, operacao text not null, chave text,
  antes jsonb, depois jsonb
);
alter table auditoria add column if not exists ip text;
create table if not exists limite_uso (k text primary key, n int not null, ate timestamptz not null);

-- Os gatilhos do schema.sql antigo (Supabase) registrariam "sistema" em dobro: a auditoria agora é feita pelo backend, com o usuário real.
drop trigger if exists aud_estoque on estoque;
drop trigger if exists aud_vitrines on vitrines;
drop trigger if exists aud_cupons on cupons;
drop trigger if exists aud_pedidos on pedidos;

-- ───────── LGPD, analytics, backups ─────────
create table if not exists consentimentos (
  id bigserial primary key,
  cliente_id uuid references clientes(id) on delete set null,
  dispositivo text, versao int not null, estatisticas boolean not null default false,
  aceito_em timestamptz not null default now()
);
create table if not exists solicitacoes_privacidade (
  id bigserial primary key,
  email text not null, tipo text not null check (tipo in ('acesso', 'correcao', 'exclusao', 'portabilidade', 'outro')),
  mensagem text, status text not null default 'aberta' check (status in ('aberta', 'em_andamento', 'concluida')),
  criado timestamptz not null default now(), resolvido timestamptz
);
create table if not exists eventos_uso (
  id bigserial primary key,
  quando timestamptz not null default now(),
  nome text not null, props jsonb not null default '{}', dispositivo text   -- sem IP, sem dado pessoal
);
create index if not exists ix_eventos_nome on eventos_uso (nome, quando desc);
create table if not exists backups_log (
  id bigserial primary key, criado timestamptz not null default now(),
  arquivo text, bytes bigint, ok boolean not null, erro text
);
insert into schema_migracoes (versao, checksum) values ('V1__base.sql', 'f5d1b4283db380fc1cc3f72c8fb73e39a085784d34ac8dedb237e2d3255f4eff') on conflict (versao) do nothing;

-- ───────────────────────── V2__catalogo_inicial.sql ─────────────────────────
-- Catálogo inicial (gerado a partir de src/data/catalog.js). Depois disso, o catálogo é editado pelo painel.
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (0, 'Brasil 1970', 'Seleção · Treino', 296.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cg":"sul","pa":"Brasil","cor":"Amarelo","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (1, 'Holanda 1974', 'Seleção · Titular', 249.90, null, 'Novo', '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","t":"plain","c":["#f07a12","#f07a12","#16130f"],"cg":"eur","pa":"Holanda","cor":"Laranja","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (2, 'Argentina 1986', 'Seleção · Titular', 269.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","t":"stripes","c":["#f4f1ea","#7cc3ea","#16130f"],"cg":"sul","pa":"Argentina","cor":"Branco+Azul claro","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (3, 'Alemanha 1990', 'Seleção · Reserva', 239.90, 299.90, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","t":"sash","c":["#f4f1ea","#16130f","#d9a21b"],"cg":"eur","pa":"Alemanha","cor":"Branco+Preto","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (4, 'Alvinegra 1983', 'Clube · Listrada', 259.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"cg":"sul","pa":"Brasil","cor":"Branco+Preto","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (5, 'Colorado 1988', 'Clube · Titular', 259.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","t":"plain","c":["#c4262e","#c4262e","#f4f1ea"],"cg":"sul","pa":"Brasil","cor":"Vermelho","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (6, 'Tricolor 1992', 'Clube · Gola polo', 279.90, null, 'Novo', '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","t":"hoops","c":["#f4f1ea","#c4262e","#1d3f8f"],"cg":"sul","pa":"Brasil","cor":"Branco+Vermelho","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (7, 'Cruz-maltina 1997', 'Clube · Faixa', 249.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","t":"sash","c":["#16130f","#f4f1ea","#c4262e"],"cg":"sul","pa":"Brasil","cor":"Preto+Branco","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (8, 'Corinthians 1983', 'Clube · Titular', 229.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"corinthians","cg":"sul","t":"plain","c":["#f4f1ea","#f4f1ea","#16130f"],"pa":"Brasil","cor":"Branco","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (9, 'Corinthians 1989', 'Clube · Reserva', 249.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"corinthians","cg":"sul","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (10, 'Corinthians 1994', 'Clube · Faixa', 269.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"corinthians","cg":"sul","t":"sash","c":["#f4f1ea","#f4f1ea","#16130f"],"pa":"Brasil","cor":"Branco","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (11, 'Corinthians 1999', 'Clube · Listrada', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"corinthians","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (12, 'Palmeiras 1983', 'Clube · Titular', 239.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"palmeiras","cg":"sul","t":"stripes","c":["#0b7a3b","#f4f1ea","#f4f1ea"],"pa":"Brasil","cor":"Verde+Branco","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (13, 'Palmeiras 1989', 'Clube · Reserva', 259.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"palmeiras","cg":"sul","t":"hoops","c":["#f4f1ea","#0b7a3b","#0b7a3b"],"pa":"Brasil","cor":"Branco+Verde","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (14, 'Palmeiras 1994', 'Clube · Faixa', 279.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"palmeiras","cg":"sul","t":"sash","c":["#0b7a3b","#f4f1ea","#f4f1ea"],"pa":"Brasil","cor":"Verde+Branco","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (15, 'Palmeiras 1999', 'Clube · Listrada', 299.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"palmeiras","cg":"sul","t":"stripes","c":["#f4f1ea","#0b7a3b","#0b7a3b"],"pa":"Brasil","cor":"Branco+Verde","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (16, 'Santos 1983', 'Clube · Titular', 249.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"santos","cg":"sul","t":"plain","c":["#ece8de","#ece8de","#16130f"],"pa":"Brasil","cor":"Branco","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (17, 'Santos 1989', 'Clube · Reserva', 269.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"santos","cg":"sul","t":"hoops","c":["#f4f1ea","#ece8de","#ece8de"],"pa":"Brasil","cor":"Branco","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (18, 'Santos 1994', 'Clube · Faixa', 289.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"santos","cg":"sul","t":"sash","c":["#ece8de","#ece8de","#16130f"],"pa":"Brasil","cor":"Branco","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (19, 'Santos 1999', 'Clube · Listrada', 309.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"santos","cg":"sul","t":"stripes","c":["#f4f1ea","#ece8de","#ece8de"],"pa":"Brasil","cor":"Branco","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (20, 'Flamengo 1983', 'Clube · Titular', 229.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"flamengo","cg":"sul","t":"hoops","c":["#16130f","#c4262e","#f4f1ea"],"pa":"Brasil","cor":"Preto+Vermelho","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (21, 'Flamengo 1989', 'Clube · Reserva', 249.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"flamengo","cg":"sul","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (22, 'Flamengo 1994', 'Clube · Faixa', 269.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"flamengo","cg":"sul","t":"sash","c":["#16130f","#c4262e","#f4f1ea"],"pa":"Brasil","cor":"Preto+Vermelho","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (23, 'Flamengo 1999', 'Clube · Listrada', 289.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"flamengo","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (24, 'São Paulo 1983', 'Clube · Titular', 239.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"sao-paulo","cg":"sul","t":"stripes","c":["#c4262e","#16130f","#f4f1ea"],"pa":"Brasil","cor":"Vermelho+Preto","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (25, 'São Paulo 1989', 'Clube · Reserva', 259.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"sao-paulo","cg":"sul","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Brasil","cor":"Branco+Vermelho","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (26, 'São Paulo 1994', 'Clube · Faixa', 279.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"sao-paulo","cg":"sul","t":"sash","c":["#c4262e","#16130f","#f4f1ea"],"pa":"Brasil","cor":"Vermelho+Preto","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (27, 'São Paulo 1999', 'Clube · Listrada', 299.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"sao-paulo","cg":"sul","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Brasil","cor":"Branco+Vermelho","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (28, 'Botafogo 1983', 'Clube · Titular', 249.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"botafogo","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (29, 'Botafogo 1989', 'Clube · Reserva', 269.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"botafogo","cg":"sul","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (30, 'Botafogo 1994', 'Clube · Faixa', 289.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"botafogo","cg":"sul","t":"sash","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (31, 'Botafogo 1999', 'Clube · Listrada', 309.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"botafogo","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (32, 'Fluminense 1983', 'Clube · Titular', 229.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"fluminense","cg":"sul","t":"stripes","c":["#0b7a3b","#7a1f2b","#f4f1ea"],"pa":"Brasil","cor":"Verde+Grená","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (33, 'Fluminense 1989', 'Clube · Reserva', 249.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"fluminense","cg":"sul","t":"hoops","c":["#f4f1ea","#0b7a3b","#0b7a3b"],"pa":"Brasil","cor":"Branco+Verde","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (34, 'Fluminense 1994', 'Clube · Faixa', 269.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"fluminense","cg":"sul","t":"sash","c":["#0b7a3b","#7a1f2b","#f4f1ea"],"pa":"Brasil","cor":"Verde+Grená","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (35, 'Fluminense 1999', 'Clube · Listrada', 289.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"fluminense","cg":"sul","t":"stripes","c":["#f4f1ea","#0b7a3b","#0b7a3b"],"pa":"Brasil","cor":"Branco+Verde","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (36, 'Vasco da Gama 1983', 'Clube · Titular', 239.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"vasco","cg":"sul","t":"sash","c":["#16130f","#f4f1ea","#c4262e"],"pa":"Brasil","cor":"Preto+Branco","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (37, 'Vasco da Gama 1989', 'Clube · Reserva', 259.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"vasco","cg":"sul","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (38, 'Vasco da Gama 1994', 'Clube · Faixa', 279.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"vasco","cg":"sul","t":"sash","c":["#16130f","#f4f1ea","#c4262e"],"pa":"Brasil","cor":"Preto+Branco","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (39, 'Vasco da Gama 1999', 'Clube · Listrada', 299.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"vasco","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Brasil","cor":"Branco+Preto","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (40, 'Grêmio 1983', 'Clube · Titular', 249.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"gremio","cg":"sul","t":"stripes","c":["#7cc3ea","#16130f","#f4f1ea"],"pa":"Brasil","cor":"Azul claro+Preto","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (41, 'Grêmio 1989', 'Clube · Reserva', 269.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"gremio","cg":"sul","t":"hoops","c":["#f4f1ea","#7cc3ea","#7cc3ea"],"pa":"Brasil","cor":"Branco+Azul claro","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (42, 'Grêmio 1994', 'Clube · Faixa', 289.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"gremio","cg":"sul","t":"sash","c":["#7cc3ea","#16130f","#f4f1ea"],"pa":"Brasil","cor":"Azul claro+Preto","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (43, 'Grêmio 1999', 'Clube · Listrada', 309.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"gremio","cg":"sul","t":"stripes","c":["#f4f1ea","#7cc3ea","#7cc3ea"],"pa":"Brasil","cor":"Branco+Azul claro","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (44, 'Internacional 1983', 'Clube · Titular', 229.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"internacional","cg":"sul","t":"plain","c":["#c4262e","#c4262e","#f4f1ea"],"pa":"Brasil","cor":"Vermelho","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (45, 'Internacional 1989', 'Clube · Reserva', 249.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"internacional","cg":"sul","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Brasil","cor":"Branco+Vermelho","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (46, 'Internacional 1994', 'Clube · Faixa', 269.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"internacional","cg":"sul","t":"sash","c":["#c4262e","#c4262e","#f4f1ea"],"pa":"Brasil","cor":"Vermelho","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (47, 'Internacional 1999', 'Clube · Listrada', 289.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"internacional","cg":"sul","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Brasil","cor":"Branco+Vermelho","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (48, 'River Plate 1983', 'Clube · Titular', 239.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"river-plate","cg":"sul","t":"sash","c":["#f4f1ea","#c4262e","#16130f"],"pa":"Argentina","cor":"Branco+Vermelho","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (49, 'River Plate 1989', 'Clube · Reserva', 259.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"river-plate","cg":"sul","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Argentina","cor":"Branco+Preto","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (50, 'River Plate 1994', 'Clube · Faixa', 279.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"river-plate","cg":"sul","t":"sash","c":["#f4f1ea","#c4262e","#16130f"],"pa":"Argentina","cor":"Branco+Vermelho","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (51, 'River Plate 1999', 'Clube · Listrada', 299.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"river-plate","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Argentina","cor":"Branco+Preto","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (52, 'Boca Juniors 1983', 'Clube · Titular', 249.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"boca-juniors","cg":"sul","t":"hoops","c":["#1d3f8f","#f2c31b","#f2c31b"],"pa":"Argentina","cor":"Azul+Amarelo","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (53, 'Boca Juniors 1989', 'Clube · Reserva', 269.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"boca-juniors","cg":"sul","t":"hoops","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"Argentina","cor":"Branco+Azul","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (54, 'Boca Juniors 1994', 'Clube · Faixa', 289.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"boca-juniors","cg":"sul","t":"sash","c":["#1d3f8f","#f2c31b","#f2c31b"],"pa":"Argentina","cor":"Azul+Amarelo","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (55, 'Boca Juniors 1999', 'Clube · Listrada', 309.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"boca-juniors","cg":"sul","t":"stripes","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"Argentina","cor":"Branco+Azul","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (56, 'Peñarol 1983', 'Clube · Titular', 229.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"penarol","cg":"sul","t":"stripes","c":["#f2c31b","#16130f","#16130f"],"pa":"Uruguai","cor":"Amarelo+Preto","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (57, 'Peñarol 1989', 'Clube · Reserva', 249.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"penarol","cg":"sul","t":"hoops","c":["#f4f1ea","#f2c31b","#f2c31b"],"pa":"Uruguai","cor":"Branco+Amarelo","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (58, 'Peñarol 1994', 'Clube · Faixa', 269.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"penarol","cg":"sul","t":"sash","c":["#f2c31b","#16130f","#16130f"],"pa":"Uruguai","cor":"Amarelo+Preto","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (59, 'Peñarol 1999', 'Clube · Listrada', 289.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"penarol","cg":"sul","t":"stripes","c":["#f4f1ea","#f2c31b","#f2c31b"],"pa":"Uruguai","cor":"Branco+Amarelo","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (60, 'Real Madrid 1983', 'Clube · Titular', 239.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"real-madrid","cg":"eur","t":"plain","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"pa":"Espanha","cor":"Branco","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (61, 'Real Madrid 1989', 'Clube · Reserva', 259.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"real-madrid","cg":"eur","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Espanha","cor":"Branco+Preto","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (62, 'Real Madrid 1994', 'Clube · Faixa', 279.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"real-madrid","cg":"eur","t":"sash","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"pa":"Espanha","cor":"Branco","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (63, 'Real Madrid 1999', 'Clube · Listrada', 299.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"real-madrid","cg":"eur","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Espanha","cor":"Branco+Preto","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (64, 'Barcelona 1983', 'Clube · Titular', 249.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"barcelona","cg":"eur","t":"stripes","c":["#1d3f8f","#7a1f2b","#f2c31b"],"pa":"Espanha","cor":"Azul+Grená","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (65, 'Barcelona 1989', 'Clube · Reserva', 269.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"barcelona","cg":"eur","t":"hoops","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"Espanha","cor":"Branco+Azul","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (66, 'Barcelona 1994', 'Clube · Faixa', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"barcelona","cg":"eur","t":"sash","c":["#1d3f8f","#7a1f2b","#f2c31b"],"pa":"Espanha","cor":"Azul+Grená","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (67, 'Barcelona 1999', 'Clube · Listrada', 309.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"barcelona","cg":"eur","t":"stripes","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"Espanha","cor":"Branco+Azul","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (68, 'Manchester United 1983', 'Clube · Titular', 229.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"manchester-united","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#16130f"],"pa":"Inglaterra","cor":"Vermelho","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (69, 'Manchester United 1989', 'Clube · Reserva', 249.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"manchester-united","cg":"eur","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Inglaterra","cor":"Branco+Vermelho","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (70, 'Manchester United 1994', 'Clube · Faixa', 269.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"manchester-united","cg":"eur","t":"sash","c":["#c4262e","#c4262e","#16130f"],"pa":"Inglaterra","cor":"Vermelho","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (71, 'Manchester United 1999', 'Clube · Listrada', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"manchester-united","cg":"eur","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Inglaterra","cor":"Branco+Vermelho","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (72, 'Liverpool 1983', 'Clube · Titular', 239.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"liverpool","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#f2c31b"],"pa":"Inglaterra","cor":"Vermelho","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (73, 'Liverpool 1989', 'Clube · Reserva', 259.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"liverpool","cg":"eur","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Inglaterra","cor":"Branco+Vermelho","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (74, 'Liverpool 1994', 'Clube · Faixa', 279.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"liverpool","cg":"eur","t":"sash","c":["#c4262e","#c4262e","#f2c31b"],"pa":"Inglaterra","cor":"Vermelho","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (75, 'Liverpool 1999', 'Clube · Listrada', 299.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"liverpool","cg":"eur","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Inglaterra","cor":"Branco+Vermelho","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (76, 'Bayern de Munique 1983', 'Clube · Titular', 249.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"bayern","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#1d3f8f"],"pa":"Alemanha","cor":"Vermelho","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (77, 'Bayern de Munique 1989', 'Clube · Reserva', 269.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"bayern","cg":"eur","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Alemanha","cor":"Branco+Vermelho","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (78, 'Bayern de Munique 1994', 'Clube · Faixa', 289.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"bayern","cg":"eur","t":"sash","c":["#c4262e","#c4262e","#1d3f8f"],"pa":"Alemanha","cor":"Vermelho","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (79, 'Bayern de Munique 1999', 'Clube · Listrada', 309.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"bayern","cg":"eur","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Alemanha","cor":"Branco+Vermelho","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (80, 'Juventus 1983', 'Clube · Titular', 229.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"juventus","cg":"eur","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Itália","cor":"Branco+Preto","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (81, 'Juventus 1989', 'Clube · Reserva', 249.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"juventus","cg":"eur","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Itália","cor":"Branco+Preto","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (82, 'Juventus 1994', 'Clube · Faixa', 269.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"juventus","cg":"eur","t":"sash","c":["#f4f1ea","#16130f","#16130f"],"pa":"Itália","cor":"Branco+Preto","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (83, 'Juventus 1999', 'Clube · Listrada', 289.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"juventus","cg":"eur","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Itália","cor":"Branco+Preto","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (84, 'Milan 1983', 'Clube · Titular', 239.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"milan","cg":"eur","t":"stripes","c":["#c4262e","#16130f","#f4f1ea"],"pa":"Itália","cor":"Vermelho+Preto","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (85, 'Milan 1989', 'Clube · Reserva', 259.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"milan","cg":"eur","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Itália","cor":"Branco+Vermelho","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (86, 'Milan 1994', 'Clube · Faixa', 279.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"milan","cg":"eur","t":"sash","c":["#c4262e","#16130f","#f4f1ea"],"pa":"Itália","cor":"Vermelho+Preto","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (87, 'Milan 1999', 'Clube · Listrada', 299.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"clu","k":"milan","cg":"eur","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Itália","cor":"Branco+Vermelho","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (88, 'Paris Saint-Germain 1983', 'Clube · Titular', 249.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"psg","cg":"eur","t":"plain","c":["#1d3f8f","#1d3f8f","#c4262e"],"pa":"França","cor":"Azul","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (89, 'Paris Saint-Germain 1989', 'Clube · Reserva', 269.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"clu","k":"psg","cg":"eur","t":"hoops","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"França","cor":"Branco+Azul","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (90, 'Paris Saint-Germain 1994', 'Clube · Faixa', 289.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"clu","k":"psg","cg":"eur","t":"sash","c":["#1d3f8f","#1d3f8f","#c4262e"],"pa":"França","cor":"Azul","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (91, 'Paris Saint-Germain 1999', 'Clube · Listrada', 309.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"clu","k":"psg","cg":"eur","t":"stripes","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"França","cor":"Branco+Azul","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (92, 'Brasil 1983', 'Seleção · Titular', 229.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"brasil","cg":"sul","t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"pa":"Brasil","cor":"Amarelo","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (93, 'Brasil 1989', 'Seleção · Reserva', 249.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"brasil","cg":"sul","t":"hoops","c":["#f4f1ea","#f2c31b","#f2c31b"],"pa":"Brasil","cor":"Branco+Amarelo","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (94, 'Brasil 1994', 'Seleção · Faixa', 269.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"brasil","cg":"sul","t":"sash","c":["#f2c31b","#f2c31b","#0b7a3b"],"pa":"Brasil","cor":"Amarelo","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (95, 'Brasil 1999', 'Seleção · Listrada', 289.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"brasil","cg":"sul","t":"stripes","c":["#f4f1ea","#f2c31b","#f2c31b"],"pa":"Brasil","cor":"Branco+Amarelo","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (96, 'Argentina 1983', 'Seleção · Titular', 239.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"argentina","cg":"sul","t":"stripes","c":["#f4f1ea","#7cc3ea","#16130f"],"pa":"Argentina","cor":"Branco+Azul claro","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (97, 'Argentina 1989', 'Seleção · Reserva', 259.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"argentina","cg":"sul","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Argentina","cor":"Branco+Preto","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (98, 'Argentina 1994', 'Seleção · Faixa', 279.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"argentina","cg":"sul","t":"sash","c":["#f4f1ea","#7cc3ea","#16130f"],"pa":"Argentina","cor":"Branco+Azul claro","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (99, 'Argentina 1999', 'Seleção · Listrada', 299.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"argentina","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Argentina","cor":"Branco+Preto","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (100, 'Uruguai 1983', 'Seleção · Titular', 249.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"uruguai","cg":"sul","t":"plain","c":["#7cc3ea","#7cc3ea","#16130f"],"pa":"Uruguai","cor":"Azul claro","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (101, 'Uruguai 1989', 'Seleção · Reserva', 269.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"uruguai","cg":"sul","t":"hoops","c":["#f4f1ea","#7cc3ea","#7cc3ea"],"pa":"Uruguai","cor":"Branco+Azul claro","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (102, 'Uruguai 1994', 'Seleção · Faixa', 289.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"uruguai","cg":"sul","t":"sash","c":["#7cc3ea","#7cc3ea","#16130f"],"pa":"Uruguai","cor":"Azul claro","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (103, 'Uruguai 1999', 'Seleção · Listrada', 309.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"uruguai","cg":"sul","t":"stripes","c":["#f4f1ea","#7cc3ea","#7cc3ea"],"pa":"Uruguai","cor":"Branco+Azul claro","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (104, 'Colômbia 1983', 'Seleção · Titular', 229.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"colombia","cg":"sul","t":"plain","c":["#f2c31b","#f2c31b","#1d3f8f"],"pa":"Colômbia","cor":"Amarelo","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (105, 'Colômbia 1989', 'Seleção · Reserva', 249.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"colombia","cg":"sul","t":"hoops","c":["#f4f1ea","#f2c31b","#f2c31b"],"pa":"Colômbia","cor":"Branco+Amarelo","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (106, 'Colômbia 1994', 'Seleção · Faixa', 269.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"colombia","cg":"sul","t":"sash","c":["#f2c31b","#f2c31b","#1d3f8f"],"pa":"Colômbia","cor":"Amarelo","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (107, 'Colômbia 1999', 'Seleção · Listrada', 289.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"colombia","cg":"sul","t":"stripes","c":["#f4f1ea","#f2c31b","#f2c31b"],"pa":"Colômbia","cor":"Branco+Amarelo","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (108, 'Holanda 1983', 'Seleção · Titular', 239.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"holanda","cg":"eur","t":"plain","c":["#f07a12","#f07a12","#16130f"],"pa":"Holanda","cor":"Laranja","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (109, 'Holanda 1989', 'Seleção · Reserva', 259.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"holanda","cg":"eur","t":"hoops","c":["#f4f1ea","#f07a12","#f07a12"],"pa":"Holanda","cor":"Branco+Laranja","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (110, 'Holanda 1994', 'Seleção · Faixa', 279.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"holanda","cg":"eur","t":"sash","c":["#f07a12","#f07a12","#16130f"],"pa":"Holanda","cor":"Laranja","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (111, 'Holanda 1999', 'Seleção · Listrada', 299.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"holanda","cg":"eur","t":"stripes","c":["#f4f1ea","#f07a12","#f07a12"],"pa":"Holanda","cor":"Branco+Laranja","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (112, 'Alemanha 1983', 'Seleção · Titular', 249.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"alemanha","cg":"eur","t":"plain","c":["#f4f1ea","#f4f1ea","#16130f"],"pa":"Alemanha","cor":"Branco","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (113, 'Alemanha 1989', 'Seleção · Reserva', 269.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"alemanha","cg":"eur","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Alemanha","cor":"Branco+Preto","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (114, 'Alemanha 1994', 'Seleção · Faixa', 289.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"alemanha","cg":"eur","t":"sash","c":["#f4f1ea","#f4f1ea","#16130f"],"pa":"Alemanha","cor":"Branco","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (115, 'Alemanha 1999', 'Seleção · Listrada', 309.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"alemanha","cg":"eur","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Alemanha","cor":"Branco+Preto","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (116, 'Itália 1983', 'Seleção · Titular', 229.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"italia","cg":"eur","t":"plain","c":["#1d3f8f","#1d3f8f","#f4f1ea"],"pa":"Itália","cor":"Azul","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (117, 'Itália 1989', 'Seleção · Reserva', 249.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"italia","cg":"eur","t":"hoops","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"Itália","cor":"Branco+Azul","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (118, 'Itália 1994', 'Seleção · Faixa', 269.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"italia","cg":"eur","t":"sash","c":["#1d3f8f","#1d3f8f","#f4f1ea"],"pa":"Itália","cor":"Azul","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (119, 'Itália 1999', 'Seleção · Listrada', 289.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"italia","cg":"eur","t":"stripes","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"Itália","cor":"Branco+Azul","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (120, 'França 1983', 'Seleção · Titular', 239.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"franca","cg":"eur","t":"plain","c":["#1d3f8f","#1d3f8f","#c4262e"],"pa":"França","cor":"Azul","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (121, 'França 1989', 'Seleção · Reserva', 259.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"franca","cg":"eur","t":"hoops","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"França","cor":"Branco+Azul","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (122, 'França 1994', 'Seleção · Faixa', 279.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"franca","cg":"eur","t":"sash","c":["#1d3f8f","#1d3f8f","#c4262e"],"pa":"França","cor":"Azul","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (123, 'França 1999', 'Seleção · Listrada', 299.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"franca","cg":"eur","t":"stripes","c":["#f4f1ea","#1d3f8f","#1d3f8f"],"pa":"França","cor":"Branco+Azul","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (124, 'Portugal 1983', 'Seleção · Titular', 249.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"portugal","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#0b7a3b"],"pa":"Portugal","cor":"Vermelho","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (125, 'Portugal 1989', 'Seleção · Reserva', 269.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"portugal","cg":"eur","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Portugal","cor":"Branco+Vermelho","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (126, 'Portugal 1994', 'Seleção · Faixa', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"portugal","cg":"eur","t":"sash","c":["#c4262e","#c4262e","#0b7a3b"],"pa":"Portugal","cor":"Vermelho","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (127, 'Portugal 1999', 'Seleção · Listrada', 309.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"portugal","cg":"eur","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Portugal","cor":"Branco+Vermelho","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (128, 'Espanha 1983', 'Seleção · Titular', 229.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"espanha","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#f2c31b"],"pa":"Espanha","cor":"Vermelho","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (129, 'Espanha 1989', 'Seleção · Reserva', 249.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"espanha","cg":"eur","t":"hoops","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Espanha","cor":"Branco+Vermelho","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (130, 'Espanha 1994', 'Seleção · Faixa', 269.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"espanha","cg":"eur","t":"sash","c":["#c4262e","#c4262e","#f2c31b"],"pa":"Espanha","cor":"Vermelho","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (131, 'Espanha 1999', 'Seleção · Listrada', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"sel","k":"espanha","cg":"eur","t":"stripes","c":["#f4f1ea","#c4262e","#c4262e"],"pa":"Espanha","cor":"Branco+Vermelho","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (132, 'Inglaterra 1983', 'Seleção · Titular', 239.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"sel","k":"inglaterra","cg":"eur","t":"plain","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"pa":"Inglaterra","cor":"Branco","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (133, 'Inglaterra 1989', 'Seleção · Reserva', 259.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"inglaterra","cg":"eur","t":"hoops","c":["#f4f1ea","#16130f","#16130f"],"pa":"Inglaterra","cor":"Branco+Preto","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (134, 'Inglaterra 1994', 'Seleção · Faixa', 279.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"sel","k":"inglaterra","cg":"eur","t":"sash","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"pa":"Inglaterra","cor":"Branco","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (135, 'Inglaterra 1999', 'Seleção · Listrada', 299.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"sel","k":"inglaterra","cg":"eur","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"pa":"Inglaterra","cor":"Branco+Preto","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (136, 'Pelé (Brasil)', 'Personalizada · Titular', 299.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"per","j":"Pelé","nm":"PELÉ","nu":10,"t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cor":"Amarelo","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (137, 'Pelé (Brasil)', 'Personalizada · Retrô', 309.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"per","j":"Pelé","nm":"PELÉ","nu":10,"t":"hoops","c":["#f4f1ea","#f2c31b","#0b7a3b"],"cor":"Branco+Amarelo","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (138, 'Maradona (Argentina)', 'Personalizada · Titular', 309.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Maradona","nm":"MARADONA","nu":10,"t":"stripes","c":["#f4f1ea","#7cc3ea","#16130f"],"cor":"Branco+Azul claro","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (139, 'Maradona (Argentina)', 'Personalizada · Retrô', 319.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Maradona","nm":"MARADONA","nu":10,"t":"hoops","c":["#f4f1ea","#7cc3ea","#16130f"],"cor":"Branco+Azul claro","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (140, 'Messi (Argentina)', 'Personalizada · Titular', 319.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"per","j":"Messi","nm":"MESSI","nu":10,"t":"stripes","c":["#f4f1ea","#7cc3ea","#16130f"],"cor":"Branco+Azul claro","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (141, 'Messi (Argentina)', 'Personalizada · Retrô', 329.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"per","j":"Messi","nm":"MESSI","nu":10,"t":"hoops","c":["#f4f1ea","#7cc3ea","#16130f"],"cor":"Branco+Azul claro","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (142, 'Cristiano Ronaldo (Portugal)', 'Personalizada · Titular', 299.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"per","j":"Cristiano Ronaldo","nm":"RONALDO","nu":7,"t":"plain","c":["#c4262e","#c4262e","#0b7a3b"],"cor":"Vermelho","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (143, 'Cristiano Ronaldo (Portugal)', 'Personalizada · Retrô', 309.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Cristiano Ronaldo","nm":"RONALDO","nu":7,"t":"hoops","c":["#f4f1ea","#c4262e","#0b7a3b"],"cor":"Branco+Vermelho","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (144, 'Neymar Jr (Brasil)', 'Personalizada · Titular', 309.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Neymar Jr","nm":"NEYMAR JR","nu":10,"t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cor":"Amarelo","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (145, 'Neymar Jr (Brasil)', 'Personalizada · Retrô', 319.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"per","j":"Neymar Jr","nm":"NEYMAR JR","nu":10,"t":"hoops","c":["#f4f1ea","#f2c31b","#0b7a3b"],"cor":"Branco+Amarelo","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (146, 'Ronaldo Fenômeno (Brasil)', 'Personalizada · Titular', 319.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"per","j":"Ronaldo Fenômeno","nm":"RONALDO","nu":9,"t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cor":"Amarelo","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (147, 'Ronaldo Fenômeno (Brasil)', 'Personalizada · Retrô', 329.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"per","j":"Ronaldo Fenômeno","nm":"RONALDO","nu":9,"t":"hoops","c":["#f4f1ea","#f2c31b","#0b7a3b"],"cor":"Branco+Amarelo","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (148, 'Zidane (França)', 'Personalizada · Titular', 299.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Zidane","nm":"ZIDANE","nu":10,"t":"plain","c":["#1d3f8f","#1d3f8f","#f4f1ea"],"cor":"Azul","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (149, 'Zidane (França)', 'Personalizada · Retrô', 309.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Zidane","nm":"ZIDANE","nu":10,"t":"hoops","c":["#f4f1ea","#1d3f8f","#f4f1ea"],"cor":"Branco+Azul","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (150, 'Cruyff (Holanda)', 'Personalizada · Titular', 309.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"per","j":"Cruyff","nm":"CRUYFF","nu":14,"t":"plain","c":["#f07a12","#f07a12","#16130f"],"cor":"Laranja","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (151, 'Cruyff (Holanda)', 'Personalizada · Retrô', 319.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"per","j":"Cruyff","nm":"CRUYFF","nu":14,"t":"hoops","c":["#f4f1ea","#f07a12","#16130f"],"cor":"Branco+Laranja","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (152, 'Ronaldinho Gaúcho (Brasil)', 'Personalizada · Titular', 319.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"per","j":"Ronaldinho Gaúcho","nm":"RONALDINHO","nu":10,"t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cor":"Amarelo","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (153, 'Ronaldinho Gaúcho (Brasil)', 'Personalizada · Retrô', 329.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Ronaldinho Gaúcho","nm":"RONALDINHO","nu":10,"t":"hoops","c":["#f4f1ea","#f2c31b","#0b7a3b"],"cor":"Branco+Amarelo","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (154, 'Romário (Brasil)', 'Personalizada · Titular', 299.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"per","j":"Romário","nm":"ROMÁRIO","nu":11,"t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cor":"Amarelo","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (155, 'Romário (Brasil)', 'Personalizada · Retrô', 309.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"per","j":"Romário","nm":"ROMÁRIO","nu":11,"t":"hoops","c":["#f4f1ea","#f2c31b","#0b7a3b"],"cor":"Branco+Amarelo","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (156, 'Corinthians 1990 Oversized', 'Oversized · Lisa', 279.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"corinthians","cg":"sul","t":"plain","c":["#f4f1ea","#f4f1ea","#16130f"],"cor":"Branco","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (157, 'Palmeiras 1994 Oversized', 'Oversized · Listrada', 289.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"palmeiras","cg":"sul","t":"stripes","c":["#0b7a3b","#f4f1ea","#f4f1ea"],"cor":"Verde+Branco","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (158, 'Santos 1998 Oversized', 'Oversized · Lisa', 299.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"santos","cg":"sul","t":"plain","c":["#ece8de","#ece8de","#16130f"],"cor":"Branco","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (159, 'Flamengo 2002 Oversized', 'Oversized · Aros', 309.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"flamengo","cg":"sul","t":"hoops","c":["#16130f","#c4262e","#f4f1ea"],"cor":"Preto+Vermelho","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (160, 'São Paulo 1990 Oversized', 'Oversized · Listrada', 279.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"ovs","og":"clu","k":"sao-paulo","cg":"sul","t":"stripes","c":["#c4262e","#16130f","#f4f1ea"],"cor":"Vermelho+Preto","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (161, 'Botafogo 1994 Oversized', 'Oversized · Listrada', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"botafogo","cg":"sul","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"cor":"Branco+Preto","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (162, 'Fluminense 1998 Oversized', 'Oversized · Listrada', 299.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"fluminense","cg":"sul","t":"stripes","c":["#0b7a3b","#7a1f2b","#f4f1ea"],"cor":"Verde+Grená","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (163, 'Vasco da Gama 2002 Oversized', 'Oversized · Faixa', 309.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"vasco","cg":"sul","t":"sash","c":["#16130f","#f4f1ea","#c4262e"],"cor":"Preto+Branco","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (164, 'Grêmio 1990 Oversized', 'Oversized · Listrada', 279.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"gremio","cg":"sul","t":"stripes","c":["#7cc3ea","#16130f","#f4f1ea"],"cor":"Azul claro+Preto","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (165, 'Internacional 1994 Oversized', 'Oversized · Lisa', 289.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"ovs","og":"clu","k":"internacional","cg":"sul","t":"plain","c":["#c4262e","#c4262e","#f4f1ea"],"cor":"Vermelho","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (166, 'River Plate 1998 Oversized', 'Oversized · Faixa', 299.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"river-plate","cg":"sul","t":"sash","c":["#f4f1ea","#c4262e","#16130f"],"cor":"Branco+Vermelho","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (167, 'Boca Juniors 2002 Oversized', 'Oversized · Aros', 309.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"boca-juniors","cg":"sul","t":"hoops","c":["#1d3f8f","#f2c31b","#f2c31b"],"cor":"Azul+Amarelo","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (168, 'Peñarol 1990 Oversized', 'Oversized · Listrada', 279.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"penarol","cg":"sul","t":"stripes","c":["#f2c31b","#16130f","#16130f"],"cor":"Amarelo+Preto","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (169, 'Real Madrid 1994 Oversized', 'Oversized · Lisa', 289.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"real-madrid","cg":"eur","t":"plain","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"cor":"Branco","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (170, 'Barcelona 1998 Oversized', 'Oversized · Listrada', 299.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"ovs","og":"clu","k":"barcelona","cg":"eur","t":"stripes","c":["#1d3f8f","#7a1f2b","#f2c31b"],"cor":"Azul+Grená","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (171, 'Manchester United 2002 Oversized', 'Oversized · Lisa', 309.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"manchester-united","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#16130f"],"cor":"Vermelho","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (172, 'Liverpool 1990 Oversized', 'Oversized · Lisa', 279.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"liverpool","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#f2c31b"],"cor":"Vermelho","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (173, 'Bayern de Munique 1994 Oversized', 'Oversized · Lisa', 289.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"bayern","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#1d3f8f"],"cor":"Vermelho","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (174, 'Juventus 1998 Oversized', 'Oversized · Listrada', 299.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"juventus","cg":"eur","t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"cor":"Branco+Preto","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (175, 'Milan 2002 Oversized', 'Oversized · Listrada', 309.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"ovs","og":"clu","k":"milan","cg":"eur","t":"stripes","c":["#c4262e","#16130f","#f4f1ea"],"cor":"Vermelho+Preto","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (176, 'Paris Saint-Germain 1990 Oversized', 'Oversized · Lisa', 279.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"clu","k":"psg","cg":"eur","t":"plain","c":["#1d3f8f","#1d3f8f","#c4262e"],"cor":"Azul","m":"MjStore","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (177, 'Brasil 1994 Oversized', 'Oversized · Lisa', 289.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"brasil","cg":"sul","t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"cor":"Amarelo","m":"Heritage","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (178, 'Argentina 1998 Oversized', 'Oversized · Listrada', 299.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"argentina","cg":"sul","t":"stripes","c":["#f4f1ea","#7cc3ea","#16130f"],"cor":"Branco+Azul claro","m":"Premium","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (179, 'Uruguai 2002 Oversized', 'Oversized · Lisa', 309.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"uruguai","cg":"sul","t":"plain","c":["#7cc3ea","#7cc3ea","#16130f"],"cor":"Azul claro","m":"Torcedor","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (180, 'Colômbia 1990 Oversized', 'Oversized · Lisa', 279.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"ovs","og":"sel","k":"colombia","cg":"sul","t":"plain","c":["#f2c31b","#f2c31b","#1d3f8f"],"cor":"Amarelo","m":"MjStore","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (181, 'Holanda 1994 Oversized', 'Oversized · Lisa', 289.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"holanda","cg":"eur","t":"plain","c":["#f07a12","#f07a12","#16130f"],"cor":"Laranja","m":"Heritage","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (182, 'Alemanha 1998 Oversized', 'Oversized · Lisa', 299.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"alemanha","cg":"eur","t":"plain","c":["#f4f1ea","#f4f1ea","#16130f"],"cor":"Branco","m":"Premium","g":"Unissex","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (183, 'Itália 2002 Oversized', 'Oversized · Lisa', 309.90, null, null, '["PP","P","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"italia","cg":"eur","t":"plain","c":["#1d3f8f","#1d3f8f","#f4f1ea"],"cor":"Azul","m":"Torcedor","g":"Masculino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (184, 'França 1990 Oversized', 'Oversized · Lisa', 279.90, null, null, '["PP","M","G","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"franca","cg":"eur","t":"plain","c":["#1d3f8f","#1d3f8f","#c4262e"],"cor":"Azul","m":"MjStore","g":"Feminino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (185, 'Portugal 1994 Oversized', 'Oversized · Lisa', 289.90, null, null, '["P","M","G","GG"]'::jsonb, '{"f":"ovs","og":"sel","k":"portugal","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#0b7a3b"],"cor":"Vermelho","m":"Heritage","g":"Unissex","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (186, 'Espanha 1998 Oversized', 'Oversized · Lisa', 299.90, null, null, '["PP","P","M","G","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"espanha","cg":"eur","t":"plain","c":["#c4262e","#c4262e","#f2c31b"],"cor":"Vermelho","m":"Premium","g":"Masculino","e":"Imediata"}'::jsonb) on conflict (id) do nothing;
insert into produtos (id, nome, subtitulo, preco, preco_antigo, selo, tamanhos, atributos) values (187, 'Inglaterra 2002 Oversized', 'Oversized · Lisa', 309.90, null, null, '["PP","P","M","GG","EGG"]'::jsonb, '{"f":"ovs","og":"sel","k":"inglaterra","cg":"eur","t":"plain","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"cor":"Branco","m":"Torcedor","g":"Feminino","e":"Em até 7 dias"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('corinthians', 'Corinthians', '{"t":"plain","c":["#f4f1ea","#f4f1ea","#16130f"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('palmeiras', 'Palmeiras', '{"t":"stripes","c":["#0b7a3b","#f4f1ea","#f4f1ea"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('santos', 'Santos', '{"t":"plain","c":["#ece8de","#ece8de","#16130f"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('flamengo', 'Flamengo', '{"t":"hoops","c":["#16130f","#c4262e","#f4f1ea"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('sao-paulo', 'São Paulo', '{"t":"stripes","c":["#c4262e","#16130f","#f4f1ea"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('botafogo', 'Botafogo', '{"t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('fluminense', 'Fluminense', '{"t":"stripes","c":["#0b7a3b","#7a1f2b","#f4f1ea"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('vasco', 'Vasco da Gama', '{"t":"sash","c":["#16130f","#f4f1ea","#c4262e"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('gremio', 'Grêmio', '{"t":"stripes","c":["#7cc3ea","#16130f","#f4f1ea"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('internacional', 'Internacional', '{"t":"plain","c":["#c4262e","#c4262e","#f4f1ea"],"s":0,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('river-plate', 'River Plate', '{"t":"sash","c":["#f4f1ea","#c4262e","#16130f"],"s":0,"g":"sul","pa":"Argentina"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('boca-juniors', 'Boca Juniors', '{"t":"hoops","c":["#1d3f8f","#f2c31b","#f2c31b"],"s":0,"g":"sul","pa":"Argentina"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('penarol', 'Peñarol', '{"t":"stripes","c":["#f2c31b","#16130f","#16130f"],"s":0,"g":"sul","pa":"Uruguai"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('real-madrid', 'Real Madrid', '{"t":"plain","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"s":0,"g":"eur","pa":"Espanha"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('barcelona', 'Barcelona', '{"t":"stripes","c":["#1d3f8f","#7a1f2b","#f2c31b"],"s":0,"g":"eur","pa":"Espanha"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('manchester-united', 'Manchester United', '{"t":"plain","c":["#c4262e","#c4262e","#16130f"],"s":0,"g":"eur","pa":"Inglaterra"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('liverpool', 'Liverpool', '{"t":"plain","c":["#c4262e","#c4262e","#f2c31b"],"s":0,"g":"eur","pa":"Inglaterra"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('bayern', 'Bayern de Munique', '{"t":"plain","c":["#c4262e","#c4262e","#1d3f8f"],"s":0,"g":"eur","pa":"Alemanha"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('juventus', 'Juventus', '{"t":"stripes","c":["#f4f1ea","#16130f","#16130f"],"s":0,"g":"eur","pa":"Itália"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('milan', 'Milan', '{"t":"stripes","c":["#c4262e","#16130f","#f4f1ea"],"s":0,"g":"eur","pa":"Itália"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('psg', 'Paris Saint-Germain', '{"t":"plain","c":["#1d3f8f","#1d3f8f","#c4262e"],"s":0,"g":"eur","pa":"França"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('brasil', 'Brasil', '{"t":"plain","c":["#f2c31b","#f2c31b","#0b7a3b"],"s":1,"g":"sul","pa":"Brasil"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('argentina', 'Argentina', '{"t":"stripes","c":["#f4f1ea","#7cc3ea","#16130f"],"s":1,"g":"sul","pa":"Argentina"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('uruguai', 'Uruguai', '{"t":"plain","c":["#7cc3ea","#7cc3ea","#16130f"],"s":1,"g":"sul","pa":"Uruguai"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('colombia', 'Colômbia', '{"t":"plain","c":["#f2c31b","#f2c31b","#1d3f8f"],"s":1,"g":"sul","pa":"Colômbia"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('holanda', 'Holanda', '{"t":"plain","c":["#f07a12","#f07a12","#16130f"],"s":1,"g":"eur","pa":"Holanda"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('alemanha', 'Alemanha', '{"t":"plain","c":["#f4f1ea","#f4f1ea","#16130f"],"s":1,"g":"eur","pa":"Alemanha"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('italia', 'Itália', '{"t":"plain","c":["#1d3f8f","#1d3f8f","#f4f1ea"],"s":1,"g":"eur","pa":"Itália"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('franca', 'França', '{"t":"plain","c":["#1d3f8f","#1d3f8f","#c4262e"],"s":1,"g":"eur","pa":"França"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('portugal', 'Portugal', '{"t":"plain","c":["#c4262e","#c4262e","#0b7a3b"],"s":1,"g":"eur","pa":"Portugal"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('espanha', 'Espanha', '{"t":"plain","c":["#c4262e","#c4262e","#f2c31b"],"s":1,"g":"eur","pa":"Espanha"}'::jsonb) on conflict (id) do nothing;
insert into times (id, nome, atributos) values ('inglaterra', 'Inglaterra', '{"t":"plain","c":["#f4f1ea","#f4f1ea","#1d3f8f"],"s":1,"g":"eur","pa":"Inglaterra"}'::jsonb) on conflict (id) do nothing;
insert into estoque (produto, qtd) select id, 20 from produtos on conflict (produto) do nothing;
insert into schema_migracoes (versao, checksum) values ('V2__catalogo_inicial.sql', 'd4f3456eb5037846538e1c9f73af24e8d9418c212c930d05f1b76ae095956f0b') on conflict (versao) do nothing;

-- ───────────────────────── V3__seed_config.sql ─────────────────────────
insert into configuracoes (chave, valor) values
  ('frete_gratis_minimo', '399'),
  ('pix_desconto_pct', '10'),
  ('pedido_expira_horas_cartao', '24'),
  ('pedido_expira_horas_pix', '48'),
  ('retencao_pedidos_anos', '5')
on conflict (chave) do nothing;
insert into vitrines (chave) values ('promo'), ('mais'), ('br') on conflict (chave) do nothing;
insert into cupons (code, nome, tipo, valor, ate) values ('BEMVINDO5', 'Boas-vindas', 'pct', 5, '2099-12-31') on conflict (code) do nothing;
insert into schema_migracoes (versao, checksum) values ('V3__seed_config.sql', 'ed06696d6ec0d04898850a3ab06201a47dd795cf7b473da035eb7afaab11b5bf') on conflict (versao) do nothing;

-- ───────────────────────── V4__fechar_api_do_supabase.sql ─────────────────────────
-- SEGURANÇA: só o backend fala com o banco (pelo usuário dono, que ignora RLS).
-- Em um banco Supabase, tudo o que existe no esquema public fica exposto pela API REST do Supabase aos papéis anon e authenticated
-- (a chave "anon" é pública). Aqui: liga RLS em todas as tabelas, SEM políticas (ninguém além do dono lê ou escreve), e tira as permissões desses papéis.
-- Em um PostgreSQL comum (sem esses papéis) só o RLS é ligado e nada muda para o backend.
-- ATENÇÃO: toda migração futura que criar tabela deve terminar com "alter table <nome> enable row level security;".
do $$
declare t record; r record;
begin
  for t in select c.relname from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = 'public' and c.relkind in ('r', 'p') loop
    execute format('alter table public.%I enable row level security', t.relname);
  end loop;
  for r in select rolname from pg_roles where rolname in ('anon', 'authenticated') loop
    execute format('revoke all on all tables in schema public from %I', r.rolname);
    execute format('revoke all on all sequences in schema public from %I', r.rolname);
    execute format('revoke all on all functions in schema public from %I', r.rolname);
    execute format('alter default privileges in schema public revoke all on tables from %I', r.rolname);
    execute format('alter default privileges in schema public revoke all on sequences from %I', r.rolname);
    execute format('alter default privileges in schema public revoke all on functions from %I', r.rolname);
  end loop;
end $$;
insert into schema_migracoes (versao, checksum) values ('V4__fechar_api_do_supabase.sql', '88663effd4b0d90cceda56701ecd5e018281c64a33a4275eb748751071a1c458') on conflict (versao) do nothing;

commit;
