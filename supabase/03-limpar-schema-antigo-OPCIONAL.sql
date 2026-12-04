-- OPCIONAL. Só rode se você JÁ tinha rodado o antigo supabase/schema.sql (da versão com login pelo Supabase).
-- Apaga o que sobrou dele e o back-end novo não usa: funções, políticas e a tabela "admins" antiga (os administradores agora ficam em usuarios_admin).
-- NÃO apaga estoque, vitrines, cupons nem pedidos. Se não tinha rodado o schema antigo, não faz nada e não precisa rodar.
begin;
drop function if exists public.is_admin() cascade;
drop function if exists public.registrar_auditoria() cascade;
drop function if exists public.limite(text, int, int) cascade;
drop function if exists public.validar_cupom(text, numeric) cascade;
drop policy if exists estoque_ler on public.estoque;
drop policy if exists estoque_admin on public.estoque;
drop policy if exists vitrines_ler on public.vitrines;
drop policy if exists vitrines_admin on public.vitrines;
drop policy if exists cupons_admin on public.cupons;
drop policy if exists pedidos_admin on public.pedidos;
drop policy if exists auditoria_ler on public.auditoria;
drop table if exists public.admins cascade;
commit;
