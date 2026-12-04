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
