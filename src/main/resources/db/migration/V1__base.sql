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
