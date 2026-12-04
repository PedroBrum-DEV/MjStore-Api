insert into configuracoes (chave, valor) values
  ('frete_gratis_minimo', '399'),
  ('pix_desconto_pct', '10'),
  ('pedido_expira_horas_cartao', '24'),
  ('pedido_expira_horas_pix', '48'),
  ('retencao_pedidos_anos', '5')
on conflict (chave) do nothing;
insert into vitrines (chave) values ('promo'), ('mais'), ('br') on conflict (chave) do nothing;
insert into cupons (code, nome, tipo, valor, ate) values ('BEMVINDO5', 'Boas-vindas', 'pct', 5, '2099-12-31') on conflict (code) do nothing;
