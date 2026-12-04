-- MjStore: conferência depois de criar o banco. Rode no SQL Editor; todas as linhas devem mostrar ok = true.
select 'tabelas no esquema public (25 ou mais)' as item, count(*)::text as valor, count(*) >= 25 as ok from pg_tables where schemaname = 'public'
union all select 'tabelas SEM proteção RLS (deve ser 0)', count(*)::text, count(*) = 0 from pg_tables where schemaname = 'public' and not rowsecurity
union all select 'permissões da API do Supabase (anon/authenticated) nas tabelas (deve ser 0)', count(*)::text, count(*) = 0 from information_schema.role_table_grants where table_schema = 'public' and grantee in ('anon', 'authenticated')
union all select 'camisas cadastradas (188 na primeira vez)', count(*)::text, count(*) >= 188 from produtos
union all select 'times (32)', count(*)::text, count(*) >= 32 from times
union all select 'linhas de estoque (uma por camisa)', count(*)::text, count(*) >= 188 from estoque
union all select 'configurações da loja (5)', count(*)::text, count(*) >= 5 from configuracoes
union all select 'vitrines (3)', count(*)::text, count(*) = 3 from vitrines
union all select 'migrações registradas (4)', count(*)::text, count(*) = 4 from schema_migracoes
union all select 'administradores (0 até rodar o criar-admin)', count(*)::text, true from usuarios_admin;
