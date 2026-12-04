# MjStore: guia de publicação (Render + site + domínio na Hostinger)

São **dois repositórios no GitHub**: `mjstore-api` (a API em Java, com o `render.yaml` e o backup) e `mjstore-site` (a loja, em Expo). Faça os passos **na ordem**. Reserve umas 2 horas, a maior parte esperando o Render construir e o DNS propagar.

## Leia antes (3 avisos)
1. **Vercel grátis é só para uso pessoal e não comercial.** A política da Vercel diz que um site de loja exige o plano **Pro (US$ 20/mês)**. O site está pronto para a Vercel **e** para o **Cloudflare Pages**, que é grátis e permite uso comercial. Recomendo o Cloudflare Pages.
2. **A API vai no Render, plano Starter (cerca de US$ 7 por mês, cobrado por segundo de uso).** Ele **nunca dorme**, mas pede um cartão de crédito na hora de criar. Tem 512 MB de memória e 0,5 CPU: é pouco para Java, e eu não testei o consumo real. Depois da primeira semana, olhe **Render, seu serviço, Metrics**: se a memória viver perto de 512 MB, ou o serviço reiniciar sozinho, suba para um plano maior (o Standard, de 2 GB, custa cerca de US$ 25). O **disco do Render é apagado a cada reinício**, por isso o backup fica no GitHub (passo 9).
3. **O Render não tem região no Brasil.** A API fica em Virginia (EUA). Cada consulta ao banco leva uns 100 a 150 ms se o Supabase estiver em São Paulo. Para uma loja pequena é aceitável; só não espere uma loja "instantânea".

## Passo 1: guarde as chaves secretas
No seu computador, dentro da pasta `scripts` do pacote `mjstore-api`, rode `node gerar-chaves.js`. Copie as 3 linhas (`JWT_SECRET`, `APP_ENC_KEY`, `BACKUP_KEY`) para um cofre de senhas. **Nunca** coloque no GitHub, no chat nem no e-mail. (A `BACKUP_KEY` não é usada no plano grátis; guarde mesmo assim.)

## Passo 2: suba os dois pacotes para o GitHub (repositórios PRIVADOS)
1. Crie uma conta em github.com e **dois** repositórios **Private**: `mjstore-api` e `mjstore-site`.
2. O jeito mais fácil: instale o **GitHub Desktop**. Para cada pacote: *File, New repository* (com o nome certo), **extraia o zip** e copie **todo o conteúdo** da pasta extraída para dentro do repositório (não a pasta em si), clique em *Commit* e em *Publish repository*, deixando **marcado "Keep this code private"**.
3. A pasta `.github` (no pacote da API) começa com ponto e fica oculta no Mac: aperte `Cmd + Shift + .` no Finder para vê-la.
4. Confira no site do GitHub: o `mjstore-api` deve ter `Dockerfile`, `pom.xml`, `render.yaml`, `src`, `supabase`, `scripts` e `.github`; o `mjstore-site` deve ter `package.json`, `app`, `src`, `public` e `vercel.json`. Não pode haver `node_modules` nem arquivo `.env` em nenhum.

## Passo 3: crie a API no Render
1. Em render.com, entre **com o GitHub**. Clique em **New +**, depois **Blueprint**, e escolha o repositório `mjstore-api`.
2. O Render lê o `render.yaml` e **pergunta os valores abaixo**. Para o `DATABASE_URL`: no Supabase, botão **Connect**, aba **Session pooler**, copie a URI e troque `[YOUR-PASSWORD]` pela senha do banco. Prefira uma senha só com letras e números; caracteres especiais quebram a leitura.

| Pergunta | O que colocar |
|---|---|
| `DATABASE_URL` | a URI do Session pooler (porta 5432) |
| `JWT_SECRET`, `APP_ENC_KEY` | do passo 1 |
| `PIX_CHAVE` | a chave Pix do CNPJ da loja |
| `PUBLIC_URL` | `https://api.SEUDOMINIO.com.br` |
| `APP_URL` e `CORS_ORIGINS` | `https://www.SEUDOMINIO.com.br` (os dois iguais, sem barra no final) |
| `RESEND_API_KEY`, `EMAIL_FROM` | pode deixar vazio no primeiro teste (sem eles, nenhum e-mail sai) |
| `EMAIL_LOJA` | e-mail do dono |
| `ADMIN_BOOTSTRAP_EMAIL`, `ADMIN_BOOTSTRAP_SENHA` | e-mail e uma senha forte (12+ caracteres, com letras e números) do primeiro administrador |

3. Clique **Apply**. O Render pede um **cartão de crédito** (o plano Starter é pago). O primeiro build leva de 5 a 10 minutos. Quando terminar, abra `https://mjstore-api.onrender.com/saude` (o endereço exato aparece no topo da página do serviço). Deve mostrar `{"ok":true}`.
4. **Se o build falhar, o `Dockerfile` pode ter um problema que eu não consegui testar.** Copie a mensagem de erro dos logs e me mande.
5. Se aparecer `Configuração de produção inválida: ...` nos logs, a mensagem lista exatamente o que falta ou está errado.

## Passo 4: acerte o `TRUST_PROXY_HOPS` (rápido, mas importante)
Esse número diz ao servidor quantos proxies da hospedagem existem na frente dele; é com ele que o limite de tentativas de login enxerga o IP de cada pessoa. Errado, todo mundo vira "o mesmo IP".
1. Abra o endereço `/saude` umas 3 vezes, depois vá em **Render, seu serviço, Logs**, e procure por `diag_ip`.
2. Veja `entradas_xff`. Se for **1**, está certo. Se for **2**, vá em **Environment** e mude `TRUST_PROXY_HOPS` para **2**.
3. Depois mude `DIAGNOSTICO_IP` para `false` e salve. (Esse diagnóstico só grava contagens, nunca o IP de ninguém.)

## Passo 5: publique o site
O site precisa de duas variáveis na hora de construir: `EXPO_PUBLIC_API_URL` = `https://api.SEUDOMINIO.com.br` e `SITE_URL` = `https://www.SEUDOMINIO.com.br`.

**Opção A, Cloudflare Pages (grátis, recomendada)**
1. dash.cloudflare.com, **Workers & Pages**, **Create**, **Pages**, **Connect to Git**, escolha o repositório `mjstore-site`.
2. **Root directory:** deixe em branco. **Build command:** `npm run build:web`. **Build output directory:** `dist`.
3. Em **Environment variables**, crie `EXPO_PUBLIC_API_URL`, `SITE_URL` e `NODE_VERSION` = `20`. Clique em **Save and Deploy**.
4. Depois, em **Custom domains**, adicione `www.SEUDOMINIO.com.br`.

**Opção B, Vercel (grátis só para testes; para a loja real exige o plano Pro)**
1. **Antes**, abra `vercel.json` no GitHub e troque `api.SEUDOMINIO.com.br` pelo seu (**2 lugares**: `img-src` e `connect-src`). Se esquecer, o build falha com uma mensagem clara.
2. vercel.com, **Add New, Project**, importe o repositório `mjstore-site`. **Root Directory:** deixe como está. Em **Environment Variables**, as duas variáveis acima. **Deploy**.
3. Depois, em **Settings, Domains**, adicione `www.SEUDOMINIO.com.br`.

## Passo 6: aponte o domínio (Hostinger)
No hPanel: **Domínios**, o seu domínio, **DNS / Nameservers**, aba **DNS records**. Para cada serviço, clique **Add record**:

| Tipo | Nome | Aponta para |
|---|---|---|
| CNAME | `api` | o valor que o **Render** mostra em *Settings, Custom Domains* (algo como `mjstore-api.onrender.com`) |
| CNAME | `www` | o valor que o **Cloudflare Pages ou a Vercel** mostra ao adicionar o domínio |

- No campo **Name** vai só `api` ou `www`: a Hostinger acrescenta o domínio sozinha.
- Se já existir um registro `www` (a Hostinger cria um por padrão), **edite ou apague** antes: não pode haver dois.
- Primeiro adicione o domínio dentro do Render (**Settings, Custom Domains, Add `api.SEUDOMINIO.com.br`**) e do site, copie o valor que eles mostram, e só então crie o registro na Hostinger. Depois clique em **Verify** em cada serviço. O certificado HTTPS é emitido sozinho; o DNS pode levar de minutos a algumas horas (até 24 h).
- Não use o CDN da Hostinger sobre o `www` se o domínio tiver hospedagem lá.
- Quer que `SEUDOMINIO.com.br` (sem www) também abra o site? No Cloudflare Pages ou na Vercel, adicione-o e siga o que eles pedirem (na Hostinger, para o domínio raiz usa-se **ALIAS** ou **A**, não CNAME).

**Por que `api` e `www` do mesmo domínio?** Porque o login usa um cookie protegido que só funciona entre endereços do mesmo domínio. Com os endereços de teste (`...onrender.com` e `...pages.dev`), o login do cliente e do painel **não funciona**; a navegação e a compra como visitante funcionam.

## Passo 7: confira as variáveis finais no Render
Se mudou algo, em **Environment**: `PUBLIC_URL` = `https://api.SEUDOMINIO.com.br`, `APP_URL` e `CORS_ORIGINS` = `https://www.SEUDOMINIO.com.br`. Para testar também por um endereço provisório, `CORS_ORIGINS` aceita vários separados por vírgula.

## Passo 8: entre no painel e remova a senha inicial
1. Abra `https://www.SEUDOMINIO.com.br/admin`, entre com o e-mail e a senha do `ADMIN_BOOTSTRAP_...`.
2. Escaneie o QR Code com o Google Authenticator (ou similar), digite o código e **guarde os 8 códigos de recuperação**.
3. **Volte ao Render, Environment, e apague `ADMIN_BOOTSTRAP_EMAIL` e `ADMIN_BOOTSTRAP_SENHA`.**
4. No painel: cadastre as fotos, confira preços e estoque (aba **Estoque**) e preencha os dados da empresa em `src/config.js` do `mjstore-site`.

## Passo 9: ligue o backup e o alerta de queda
- **Backup:** o Supabase grátis não faz backup, e o disco do Render é apagado a cada reinício. Por isso o `mjstore-api` tem um backup diário no GitHub. No repositório **`mjstore-api`**, **Settings, Secrets and variables, Actions, New repository secret**, crie `DATABASE_URL` (a mesma do Render) e `BACKUP_SENHA` (uma senha longa só para isso; guarde no cofre). Depois vá em **Actions, backup-banco, Run workflow** para testar. O arquivo, **criptografado**, fica 30 dias em *Artifacts*.
- **Restaurar um backup:** `openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -in backup.dump.enc -out backup.dump` (pede a senha) e, num banco vazio, `pg_restore --no-owner --clean --if-exists -d "URL_DO_BANCO" backup.dump`.
- O repositório **`mjstore-api` precisa ser privado**.
- **Alerta de queda (opcional, grátis):** crie uma conta no **UptimeRobot** e adicione um monitor *HTTP(s)* em `https://api.SEUDOMINIO.com.br/saude` a cada 5 minutos. Como a API não dorme, ele não é necessário para mantê-la acordada, mas avisa por e-mail se ela cair.

## Passo 10: teste final (faça uma compra de verdade)
- [ ] A página inicial abre com as camisas e as fotos.
- [ ] Escolher camisa, tamanho, sacola, CEP, frete, **Pagar com Pix**: aparece o QR Code e o "copia e cola".
- [ ] Ler o QR Code com o app do seu banco e conferir: valor, nome do recebedor e cidade. **Pague um valor baixo de verdade** (por exemplo, um produto de teste de R$ 1).
- [ ] No painel, aba **Pedidos**, o pedido aparece; confira o recebimento no extrato e clique em **Confirmar pagamento**.
- [ ] O estoque baixou 1. O e-mail ao cliente saiu (se o Resend estiver configurado).
- [ ] `https://www.SEUDOMINIO.com.br/admin` pede senha e código; sair e entrar de novo funciona.
- [ ] Testou no **celular** e em dois navegadores diferentes (por exemplo, Chrome e Safari).

## Problemas comuns
| O que acontece | O que fazer |
|---|---|
| A API não sobe | Render, *Logs*: a mensagem `Configuração de produção inválida` diz o que falta. |
| O site abre em branco | Veja o *log do build* do site: deve haver "URL da API embutida no site confere". Abra o console do navegador (F12) e procure erros em vermelho. |
| "Failed to fetch" ou erro de CORS | `CORS_ORIGINS` precisa ser **exatamente** o endereço do site, com `https://`, sem barra no final. |
| O painel volta a pedir login toda hora | Site e API precisam ser do mesmo domínio (`www.` e `api.`) e `COOKIE_SAMESITE=Lax`. |
| A API reinicia sozinha ou fica lenta | Provável falta de memória: veja *Metrics* no Render e, se for o caso, suba de plano. Mande-me o trecho dos *Logs* antes do reinício. |
| Muitas tentativas bloqueadas para gente normal | `TRUST_PROXY_HOPS` errado: refaça o passo 4. |
| O build do Docker falha | Copie o log e me mande. |

Mais detalhes técnicos: `README.md` do `mjstore-api` (API, banco, segurança) e `README.md` e `CHECKLIST.md` do `mjstore-site` (site e pendências).
