# MjStore: backend em Java

API da loja: catálogo, frete, pedidos, pagamento por Pix (QR Code e copia e cola, direto na conta da loja), estoque, cupons, conta do cliente, painel do administrador com verificação em dois passos, e-mails, LGPD, auditoria e backup criptografado.

Java 21 · servidor HTTP do próprio JDK · Jackson · JDBC (PostgreSQL) · HikariCP. **Só quatro dependências de terceiros** (veja `pom.xml`): menos código de fora para auditar e atualizar.

> **Por que não Spring Boot?** Este código foi escrito e testado num ambiente sem acesso ao Maven Central, onde só dá para compilar com o que já está instalado. Sem Spring, foi possível compilar e **rodar toda a suíte contra um Postgres real**. A separação em camadas (`http/`, `dominio/`, `rotas/`, `seg/`) permite trocar o servidor HTTP por Spring depois, sem reescrever as regras de negócio. O custo: roteamento, autenticação e validação são código nosso (testado, mas mais para manter do que num framework).

## O que ele resolve

| Pendência da lista | Como |
|---|---|
| Sessão do site em cookie HttpOnly, com defesa contra CSRF | token de renovação nunca fica visível ao JavaScript da página |
| Login real do admin + senha forte | e-mail e senha (PBKDF2-HMAC-SHA256, 600 mil iterações, sal único), política de senha, bloqueio após 5 erros |
| Verificação em dois passos | TOTP (RFC 6238, testado com os vetores oficiais), código não reutilizável, 8 códigos de recuperação, reset por outro admin |
| Banco com acesso só para o administrador | o app nunca fala com o banco: tudo passa pela API, que autoriza cada rota |
| Limite de tentativas / abuso | limite por IP e por rota guardado no banco (vale em várias instâncias) + bloqueio de conta |
| Registro de quem alterou preço, estoque, cupom | tabela `auditoria` na mesma transação da mudança, com antes/depois e e-mail |
| Backup automático | `pg_dump` diário, **criptografado (AES-256-GCM)**, retenção, e comando de **teste de restauração** |
| HTTPS | recusa HTTP em produção, HSTS, valida a configuração ao iniciar |
| Atualizar e auditar bibliotecas | versões fixas no `pom.xml` e perfil OWASP `dependency-check` |
| Cupons do painel valendo no pedido | cupons só no banco, validados no servidor |
| Pagamento e baixa de estoque | Pix direto na conta da loja (QR Code e copia e cola); a loja confirma o recebimento no painel; o estoque baixa uma única vez ao confirmar |
| Frete por CEP | Melhor Envio (preço real) com tabela por região como plano B |
| Pedidos com status, e-mail, rastreio | máquina de estados, fila de e-mail com nova tentativa, consulta aos Correios (se houver contrato) |
| Conta do cliente, histórico, endereços | cadastro, login, renovação, redefinição de senha por e-mail |
| Cadastro de produtos e fotos pelo painel | API de produtos e upload de imagens (JPEG, PNG, WebP) |
| Mudanças valendo para todos os clientes | tudo no banco central |
| LGPD | consentimento registrado, exportar e excluir a conta, solicitações do titular, anonimização após o prazo de retenção |
| Monitoramento de erros e estatísticas | Sentry (opcional), logs em JSON sem dado pessoal, `/saude`, eventos de uso anônimos e resumo no painel |

**Não incluído:** nota fiscal (exige dados fiscais, contador e um emissor como Focus NFe/Bling), e a publicação (hospedagem, domínio, contas). O site (front-end Expo) já consome esta API: veja o `README.md` do projeto do site. O produto é só web: não há app de celular.

## Rodar localmente

Precisa de Java 21, Maven e um PostgreSQL 14+.

```bash
docker run -d --name mjdb -e POSTGRES_PASSWORD=teste -p 5432:5432 postgres:16
docker exec mjdb psql -U postgres -c "create database mjstore"

export DATABASE_URL=postgres://postgres:teste@localhost:5432/mjstore
export JWT_SECRET=$(openssl rand -base64 48 | tr -d '/+=')
export APP_ENC_KEY=$(openssl rand -base64 32)
export PBKDF2_ITER=100000          # só em desenvolvimento: deixa o login mais rápido
mvn package -DskipTests && java -jar target/mjstore-backend.jar criar-admin dono@minhaloja.com "Dono"
java -jar target/mjstore-backend.jar          # http://localhost:8080/saude
```

As tabelas são criadas sozinhas na primeira execução (`src/main/resources/db/migration`), junto com os 188 produtos e os 32 times do catálogo atual. O esquema é **idempotente**: roda também por cima de um banco que já tenha as tabelas do `supabase/schema.sql` antigo (estoque, vitrines, cupons e pedidos são mantidos e completados).

**Primeiro login:** `POST /api/admin/entrar` → a API pede o cadastro do autenticador (QR Code) → guarde os 8 códigos de recuperação. Veja `docs/API.md`.

## Variáveis de ambiente
Para gerar as três chaves secretas (`JWT_SECRET`, `APP_ENC_KEY`, `BACKUP_KEY`) sem terminal avançado: `node scripts/gerar-chaves.js`.


Todas em `.env.example`, comentadas. Em produção (`APP_ENV=production`) o servidor **se recusa a iniciar** se faltar `JWT_SECRET`, `APP_ENC_KEY`, `PUBLIC_URL` https, `TRUST_PROXY_HOPS`, `PIX_CHAVE`, ou se houver `CORS_ORIGINS=*`, HTTPS desligado ou `PBKDF2_ITER` baixo.

## Publicar

1. Banco PostgreSQL (o do Supabase serve: use a string de conexão; com `sslmode=require`).
2. Hospedagem de containers (Render, Railway, Fly.io, Cloud Run ou uma VPS) com o `Dockerfile`. O proxy da hospedagem faz o HTTPS: configure `TRUST_PROXY_HOPS=1`. A API só aceita requisições que cheguem com `X-Forwarded-Proto: https`.
3. Defina as variáveis do `.env.example`. **Guarde `APP_ENC_KEY`, `JWT_SECRET` e `BACKUP_KEY` em um cofre de senhas.** Perder a `APP_ENC_KEY` obriga a resetar o 2FA de todos os admins; trocar a `JWT_SECRET` derruba as sessões e invalida o token de acesso dos pedidos de quem comprou sem conta.
4. Pix: defina `PIX_CHAVE` (a chave do CNPJ da loja), `PIX_NOME` e `PIX_CIDADE`. O pagamento cai direto na conta da loja; quem confirma é o dono, no painel.
5. Resend: verifique o domínio e preencha `RESEND_API_KEY` e `EMAIL_FROM`.
6. Crie o admin: `java -jar app.jar criar-admin ...` (a senha é digitada no terminal e não fica em arquivo).

A API pode rodar em mais de uma instância: limites de uso, fila de e-mails e migrações são coordenados pelo banco.

## Fotos das camisas
Para cadastrar muitas fotos de uma vez: `tools/LEIA-ME-FOTOS.md` (a ferramenta `tools/fotos_para_sql.py` gera os SQL; o catálogo para nomear os arquivos está em `tools/catalogo-produtos.csv`).

## Usando um banco Supabase
**Scripts prontos em `supabase/`** (para rodar no SQL Editor do projeto, como usuário `postgres`):
1. `01-criar-banco.sql`: cria as tabelas, carrega o catálogo e fecha a API REST do Supabase. Pode rodar de novo sem problema, e registra as migrações como aplicadas (o back não repete nada). São ~96 KB; se o editor do navegador travar, rode pelo `psql` (`psql "$DATABASE_URL" -f supabase/01-criar-banco.sql`).
2. `02-conferir.sql`: todas as linhas devem mostrar `ok = true`.
3. `03-limpar-schema-antigo-OPCIONAL.sql`: só se você já tinha rodado o antigo `schema.sql`.
Rodar o script à mão é opcional: se preferir, o back cria tudo sozinho na primeira subida, com o mesmo resultado.

O back só precisa de um PostgreSQL 14 ou mais novo, e o do Supabase serve. Pontos de atenção:
- **O back é o único que fala com o banco.** A migração `V4` liga RLS em todas as tabelas, sem políticas, e tira as permissões dos papéis `anon` e `authenticated`. Sem isso, a API REST do próprio Supabase (que usa a chave `anon`, pública) leria e alteraria as tabelas sem passar pelo back (testado). Como segunda camada, **desligue a "Data API" do projeto** em Configurações > API. Toda migração futura que criar tabela precisa ligar o RLS também.
- **Conexão:** use a string do usuário `postgres` (o dono das tabelas) e `sslmode=require`. Use a conexão **direta** ou o **Session pooler** (porta 5432). **Não use o Transaction pooler (porta 6543):** ele não aceita os comandos preparados e os travamentos de sessão que o back usa nas migrações. A conexão direta do Supabase pode ser só IPv6; se a hospedagem da API não tiver IPv6, use o Session pooler.
- **Plano:** o plano grátis pausa o projeto após uma semana sem uso e não faz backup. Para a loja, use o plano pago.
- **Senhas:** a string de conexão contém a senha do banco. Ela vai só nas variáveis de ambiente da hospedagem da API, nunca em chat, e-mail ou no código. Se ela já foi colada em algum lugar, troque a senha do banco.
- O que o antigo `supabase/schema.sql` criou (estoque, vitrines, cupons, pedidos) é mantido e completado pelas migrações.

## Backup e restauração

Com `BACKUP_DIR` e `BACKUP_KEY` definidos, o servidor faz um backup por dia (`BACKUP_HORA`, em UTC) e mantém `BACKUP_RETENCAO_DIAS` dias (nunca menos de 3 arquivos). Cada arquivo é `pg_dump` **criptografado e autenticado**: não abre sem a chave, e qualquer alteração, corte ou troca de ordem é detectada.

- O `pg_dump` precisa ser de versão **igual ou maior** que a do banco (Supabase usa 15 ou 17).
- **Copie a pasta para fora do servidor** (outro provedor ou bucket): backup no mesmo disco não protege de perder o disco.
- **Teste a restauração** num banco de teste vazio, nunca no de produção (o comando se recusa a apontar para o banco real):

```bash
java -jar app.jar restaurar-teste /var/backups/mjstore/mjstore-AAAAMMDDThhmmssZ.dump.enc \
     jdbc:postgresql://localhost:5432/mjstore_teste postgres SENHA
```

Ele decifra, restaura e compara a contagem de linhas das tabelas principais com o banco atual.

## Testes

```bash
docker exec mjdb psql -U postgres -c "create database mjstore_test" -c "create database mjstore_restore"
mvn test       # os testes usam postgres/teste em localhost:5432
```

52 testes: 13 unitários (TOTP com vetores da RFC 6238, JWT adulterado/`alg=none`, senhas, criptografia e backup truncado/adulterado, BR Code Pix igual ao código original em JavaScript, frete) e 39 de integração contra Postgres real com Resend, ViaCEP, Melhor Envio e Correios simulados. Cobrem o login com 2FA e os bloqueios, preço nunca confiado, estoque e conflito, Pix (código idêntico ao original, só existe Pix), cupons, idempotência com requisições simultâneas, fila de e-mail, conta e exclusão (LGPD), backup e restauração, injeção de SQL, cabeçalhos, CORS, HTTPS, sessão por cookie HttpOnly e links nos e-mails.

## O que **ainda não foi verificado** com serviço de verdade

Estes pontos foram testados contra simulações do serviço, não contra o serviço real. Faça um teste em ambiente de homologação:

- **Resend:** envio real, domínio verificado, reputação do remetente.
- **Melhor Envio e Correios (rastreio):** formato das respostas das APIs reais (escrito conforme a documentação que conheço; as respostas são lidas com tolerância e há plano B).
- **Sentry:** recebimento do evento.
- **`pg_dump`/`pg_restore` contra o seu banco** (versão do cliente) e o `docker build`.
- `mvn package` e o perfil `-Pseguranca` (OWASP): não pude rodar o Maven aqui. O código compilou e passou nos testes com `javac` e JUnit 5, com versões de Jackson, JDBC e Hikari ligeiramente diferentes das do `pom.xml`.

## Limitações conhecidas

- O estoque é **por modelo**, não por tamanho (como no app atual).
- A baixa do estoque acontece quando o pagamento é confirmado. Dois clientes podem pedir a última unidade ao mesmo tempo; o segundo Pix é confirmado e o pedido fica marcado com **conflito de estoque** (alerta por e-mail à loja, e o painel mostra) para você trocar ou reembolsar. O reembolso é feito por Pix, manualmente, pelo banco da loja.
- Quem compra sem conta pode informar o e-mail de outra pessoa e disparar 1 ou 2 e-mails a ela. O limite de 10 pedidos por IP a cada 10 minutos reduz o abuso.
- Senhas usam PBKDF2 (padrão do JDK, aprovado pela OWASP). O Argon2id seria um pouco melhor, mas exige biblioteca extra.
- O IP aparece nos logs só como hash, mas é gravado na auditoria e nas sessões do admin (segurança).
- A tabela de frete é **estimativa por região**. Para o valor real dos Correios, configure o Melhor Envio.

## Pagamento: só Pix, confirmado pelo dono
Não há gateway de pagamento. O pedido mostra o QR Code e o "copia e cola" (BR Code com o número do pedido como identificador), e o dinheiro cai direto na conta da loja. Por isso:
- **A confirmação é manual.** O cliente avisa que pagou ("Já paguei" ou comprovante no WhatsApp), a loja confere o extrato e confirma no painel (aba Pedidos). O pedido não é liberado nem o estoque baixa sozinho.
- O painel destaca os pedidos em que o cliente avisou o pagamento ("Pix para conferir" no Resumo).
- Pedidos sem pagamento expiram (padrão: 48 h, ajustável no painel) e devolvem estoque e cupom.
- Dois pedidos do mesmo valor podem ser confundidos no extrato: confira também o nome do pagador e o horário. Se o volume crescer, o passo seguinte é um Pix com cobrança por API de um banco ou provedor, que confirma sozinho (não incluído).
