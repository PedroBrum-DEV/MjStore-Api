# API do MjStore (backend Java)

Todas as respostas são JSON em UTF-8. Dinheiro é número com 2 casas (reais). Datas em ISO-8601 (UTC).
Erros têm sempre o mesmo formato, e o `id` ajuda o suporte a achar o erro nos logs:

```json
{ "erro": { "codigo": "invalido", "mensagem": "Tamanho XXG indisponível para Brasil 1970." }, "id": "M6s9VG-Pp41f" }
```

| Status | Quando |
|---|---|
| 400 | dado inválido ou regra de negócio (cupom vencido, frete inválido...) |
| 401 | sem login, token vencido, senha/código errado |
| 404 | não existe (ou o token do pedido não confere: de propósito, igual) |
| 409 | conflito (sem estoque, e-mail já cadastrado, transição de status inválida) |
| 413 | corpo grande demais (64 KB; imagens 3 MB) |
| 429 | limite de uso; veja o cabeçalho `Retry-After` |
| 502/503 | serviço externo fora do ar, ou Pix ainda não configurado |

## Autenticação

> **No navegador (o site):** o token de acesso fica só na memória da página, e o de renovação vai em **cookie `HttpOnly; Secure; SameSite=Lax; Path=/api/auth`**, que o JavaScript não consegue ler. O back usa esse modo sempre que a requisição traz um `Origin` cadastrado em `CORS_ORIGINS`: o login (`/api/conta/entrar`, `/api/conta/registrar`, `/api/admin/totp/*`) devolve só `acesso` no JSON e o cookie no `Set-Cookie`. Para renovar, `POST /api/auth/renovar?tipo=cliente|admin` (sem corpo; o navegador envia o cookie) e, para sair, `POST /api/auth/sair?tipo=...`. Essas duas rotas **exigem o cabeçalho `Origin` permitido** (defesa contra CSRF) e as chamadas do site usam `credentials: "include"`. Clientes sem `Origin` (scripts, testes) continuam recebendo o token de renovação no JSON, como descrito acima.
> O cookie só é enviado se o site e a API forem do **mesmo domínio** (ex.: `www.loja.com.br` e `api.loja.com.br`). Em domínios diferentes, defina `COOKIE_SAMESITE=None` no back.

- **Cliente e administrador:** `Authorization: Bearer <acesso>`. O token de acesso vale 30 min (cliente) ou 15 min (admin).
  Para renovar, `POST /api/auth/renovar {"renovacao": "..."}`: devolve um par novo e **invalida o anterior**. Usar de novo um token já trocado derruba todas as sessões da pessoa.
- **Comprar sem conta:** o pedido devolve um `token`. Guarde no navegador e envie em `X-Pedido-Token` (ou `?token=`) para ver o pedido.
- **Idempotência:** envie `Idempotency-Key: <8 a 64 caracteres>` ao criar pedido. Repetir a mesma chave (rede ruim, toque duplo) devolve o mesmo pedido, nunca outro.

### Login do administrador (3 chamadas)

```
1. POST /api/admin/entrar            {"email","senha"}
     -> {"etapa":"cadastrar_autenticador"|"codigo", "token_mfa":"..."}      (token_mfa vale 5 min e só serve nas rotas abaixo)

2a. Primeira vez:
    POST /api/admin/totp/iniciar     (Bearer token_mfa)        -> {"segredo","uri"}   (mostre o QR da "uri")
    POST /api/admin/totp/confirmar   {"codigo":"123456"}       -> {"acesso","renovacao","codigos_recuperacao":[8 códigos]}   (mostre UMA vez)

2b. Próximas vezes:
    POST /api/admin/totp/verificar   {"codigo":"123456"}       -> {"acesso","renovacao"}
    (também aceita um código de recuperação "abcd-1234", que vale uma vez)
```

Regras: 5 erros seguidos bloqueiam a conta por 15 min; o mesmo código de 6 dígitos não vale duas vezes; trocar a senha ou resetar o 2FA derruba todas as sessões.

## Fluxo de compra

```
GET  /api/cep/{cep}                           preenche o endereço (ViaCEP, com cache)
POST /api/frete        {"cep","itens":[{"produto":3,"qtd":2}],"cupom"}    -> opções com o "grátis" já aplicado
POST /api/cupons/validar {"codigo","subtotal"}
POST /api/pedidos/simular {itens, pagamento, cupom, cep, servico}         -> subtotal, descontos, frete, total
POST /api/pedidos      (veja abaixo)         cria o pedido e inicia o pagamento
GET  /api/pedidos/{id}   X-Pedido-Token      situação, itens, histórico, "pagamento_info"
POST /api/pedidos/{id}/comprovante           cliente diz que pagou o Pix (a loja confere)
GET  /api/pedidos/{id}/rastreio              status + eventos dos Correios (se houver contrato)
```

**Criar pedido** (o servidor ignora qualquer preço ou total enviado: recalcula tudo pelo banco):

```json
{
  "itens": [{ "produto": 3, "tamanho": "M", "qtd": 2 }],
  "pagamento": "pix",                       // opcional: só existe "pix"
  "cupom": "BEMVINDO5",                     // opcional
  "frete": { "servico": "pac" },            // "pac" ou "sedex", como veio em /api/frete
  "cliente": { "nome": "Ana Souza", "email": "ana@x.com", "tel": "(11) 99999-8888" },
  "endereco": { "cep": "01310-100", "rua": "Av. Paulista", "numero": "1000", "comp": "", "bairro": "Bela Vista", "cidade": "São Paulo", "uf": "SP" }
}
```

Resposta `201`: `id`, `token`, `status`, `total`, `calculo`, `expira_em` e `pagamento_info`: `{"tipo":"pix_manual","copia_e_cola":"000201..."}`. Gere o QR Code a partir desse texto (BR Code). Enquanto o pedido estiver aguardando, o `copia_e_cola` vem em todas as consultas; depois de pago, some.

Quando o cliente paga, `POST /api/pedidos/{id}/comprovante` (com o token) avisa a loja. Quem confirma o recebimento é o administrador, no painel.

Se logado (header `Authorization`), o pedido já entra no histórico da conta.

**Situação do pedido:** `aguardando` → `pago` → `separado` → `enviado` → `entregue` (ou `cancelado`). O estoque só baixa quando a loja confirma o pagamento no painel. Pedido não pago expira (48 h; configurável no painel) e volta o estoque e o cupom.

## Rotas

### Loja e catálogo (público)

| Método | Rota | Quem chama | Limite por IP |
|---|---|---|---|
| GET | `/saude` | público | — |
| GET | `/api/loja` | público | — |
| GET | `/api/produtos` | público | — |
| GET | `/api/produtos/{id}` | público | — |
| GET | `/api/vitrines` | público | — |
| GET | `/api/times` | público | — |
| GET | `/midias/{id}` | público | 600 por 10 min |
| GET | `/api/cep/{cep}` | público | 60 por 10 min |
| POST | `/api/frete` | público | 60 por 10 min |
| POST | `/api/cupons/validar` | público | 20 por 10 min |

### Pedidos

| Método | Rota | Quem chama | Limite por IP |
|---|---|---|---|
| POST | `/api/pedidos/simular` | público | 60 por 10 min |
| POST | `/api/pedidos` | público | 10 por 10 min |
| GET | `/api/pedidos/{id}` | público | 120 por 10 min |
| POST | `/api/pedidos/{id}/comprovante` | público | 10 por 10 min |
| GET | `/api/pedidos/{id}/rastreio` | público | 60 por 10 min |

### Sessão, consentimento e privacidade

| Método | Rota | Quem chama | Limite por IP |
|---|---|---|---|
| POST | `/api/consentimentos` | público | 30 por 10 min |
| POST | `/api/eventos` | público | 120 por 10 min |
| POST | `/api/privacidade/solicitacoes` | público | 5 por hora |
| POST | `/api/auth/renovar` | público | 60 por 10 min |
| POST | `/api/auth/sair` | público | 60 por 10 min |

### Conta do cliente

| Método | Rota | Quem chama | Limite por IP |
|---|---|---|---|
| POST | `/api/conta/registrar` | público | 10 por 10 min |
| POST | `/api/conta/entrar` | público | 10 por 10 min |
| POST | `/api/conta/esqueci-senha` | público | 5 por 10 min |
| POST | `/api/conta/redefinir-senha` | público | 10 por 10 min |
| GET | `/api/conta` | cliente logado | — |
| PUT | `/api/conta` | cliente logado | — |
| POST | `/api/conta/senha` | cliente logado | 10 por 10 min |
| GET | `/api/conta/enderecos` | cliente logado | — |
| POST | `/api/conta/enderecos` | cliente logado | — |
| DELETE | `/api/conta/enderecos/{id}` | cliente logado | — |
| GET | `/api/conta/pedidos` | cliente logado | — |
| GET | `/api/conta/pedidos/{id}` | cliente logado | — |
| POST | `/api/conta/pedidos/vincular` | cliente logado | 20 por 10 min |
| GET | `/api/conta/dados` | cliente logado | 5 por hora |
| DELETE | `/api/conta` | cliente logado | 5 por hora |

### Painel do administrador

| Método | Rota | Quem chama | Limite por IP |
|---|---|---|---|
| POST | `/api/admin/entrar` | público | 10 por 10 min |
| POST | `/api/admin/totp/iniciar` | admin (etapa do código) | 20 por 10 min |
| POST | `/api/admin/totp/confirmar` | admin (etapa do código) | 20 por 10 min |
| POST | `/api/admin/totp/verificar` | admin (etapa do código) | 20 por 10 min |
| GET | `/api/admin/eu` | administrador | — |
| POST | `/api/admin/senha` | administrador | 10 por 10 min |
| GET | `/api/admin/usuarios` | administrador | — |
| POST | `/api/admin/usuarios` | administrador | 10 por 10 min |
| POST | `/api/admin/usuarios/{id}/resetar-2fa` | administrador | — |
| POST | `/api/admin/usuarios/{id}/ativo` | administrador | — |
| GET | `/api/admin/resumo` | administrador | — |
| GET | `/api/admin/produtos` | administrador | — |
| POST | `/api/admin/produtos` | administrador | — |
| PUT | `/api/admin/produtos/{id}` | administrador | — |
| GET | `/api/admin/estoque` | administrador | — |
| PUT | `/api/admin/estoque/{id}` | administrador | — |
| PUT | `/api/admin/vitrines/{chave}` | administrador | — |
| GET | `/api/admin/cupons` | administrador | — |
| POST | `/api/admin/cupons` | administrador | — |
| PUT | `/api/admin/cupons/{code}` | administrador | — |
| DELETE | `/api/admin/cupons/{code}` | administrador | — |
| GET | `/api/admin/configuracoes` | administrador | — |
| PUT | `/api/admin/configuracoes/{chave}` | administrador | — |
| POST | `/api/admin/midias` | administrador | 60 por 10 min |
| GET | `/api/admin/pedidos` | administrador | — |
| GET | `/api/admin/pedidos/{id}` | administrador | — |
| POST | `/api/admin/pedidos/{id}/status` | administrador | — |
| PUT | `/api/admin/pedidos/{id}/rastreio` | administrador | — |
| GET | `/api/admin/auditoria` | administrador | — |
| GET | `/api/admin/privacidade` | administrador | — |
| PUT | `/api/admin/privacidade/{id}` | administrador | — |
| GET | `/api/admin/emails-falhos` | administrador | — |
| POST | `/api/admin/backup` | administrador | 3 por hora |
| GET | `/api/admin/backups` | administrador | — |

## Painel: trocar a situação de um pedido

`POST /api/admin/pedidos/{id}/status` com `{"status":"pago|separado|enviado|entregue|cancelado", "rastreio":"AB123456789BR", "nota":"..."}`.
Só avança uma etapa por vez (`pago` → `separado` → `enviado` → `entregue`); cancelar vale até antes de `entregue` e devolve estoque e cupom. Cada mudança manda e-mail ao cliente e fica na auditoria.
