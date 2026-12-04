# Fotos das camisas: da pasta para o Supabase

A ferramenta `fotos_para_sql.py` lê uma pasta de fotos e gera arquivos SQL. Você roda esses arquivos no Supabase e as fotos aparecem na loja. Dá para rodar de novo quantas vezes quiser: nada duplica.

## 1. Nomeie as fotos
Use a lista `catalogo-produtos.csv` (id, nome e tipo de cada camisa). Três jeitos, do mais simples ao mais manual:

| Nome do arquivo | O que acontece |
|---|---|
| `Brasil 1970.jpg`, `alemanha-1990-reserva.jpg`, `Pelé Brasil titular.jpg` | casa pelo nome da camisa (sem acento, maiúscula ou hífen fazem diferença nenhuma) |
| `12.jpg`, `12-2.jpg`, `012_3.jpg` | o número é o **id** do produto; o segundo número é a ordem da foto |
| qualquer nome (`IMG_2031.jpg`) | junto vai um arquivo `mapa.csv` com linhas `arquivo,id` |

- **Mais de uma foto por camisa:** acrescente `frente`, `costas` ou um número de 1 a 20 (`Brasil 1970 frente.jpg`, `Brasil 1970 costas.jpg`, `Brasil 1970 3.jpg`). A primeira é a foto principal (a da vitrine).
- **Camisas com o mesmo nome** (as "Personalizadas" têm versão Titular e Retrô): escreva qual é no nome (`Messi Argentina retrô.jpg`). Se não escrever, a foto **não é cadastrada** e aparece no relatório. A ferramenta nunca chuta.
- Formatos aceitos: JPG, PNG, WebP e HEIC (fotos do iPhone, se o pacote `pillow-heif` estiver instalado; senão, converta para JPG).

## 2. Gere os arquivos SQL
```bash
pip install pillow                       # uma vez
python3 fotos_para_sql.py --fotos MINHAS_FOTOS --saida SQL_PRONTO [--mapa mapa.csv]
```
Opções: `--lado 1200` (lado maior da foto grande), `--qualidade 82`, `--mb-por-arquivo 2.2`.

O que a ferramenta faz com cada foto: endireita (celular girado), **remove os metadados** (GPS, modelo da câmera), troca fundo transparente por branco, converte para JPEG e gera a **foto grande** (até 1200 px) e uma **miniatura** (480 px) para o catálogo e a vitrine ficarem leves.

Saída em `SQL_PRONTO/`: `fotos-01.sql`, `fotos-02.sql`... , `fotos-conferir.sql` e `relatorio-fotos.txt`. **Leia o relatório**: ele diz quais fotos entraram, quais **não casaram** com nenhuma camisa (e por quê), quais foram ignoradas e quais têm resolução baixa.

## 3. Rode no Supabase
- **SQL Editor** (pelo navegador): abra cada `fotos-NN.sql`, cole e clique em *Run*, um por vez. Cada arquivo tem uns 2 MB. Para a loja inteira (188 camisas com 2 fotos) são cerca de 21 arquivos.
- **Mais rápido, pelo terminal**, com a mesma string de conexão do Render (porta 5432):
  ```bash
  for f in SQL_PRONTO/fotos-[0-9]*.sql; do psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -q -f "$f"; done
  ```
  (com `--mb-por-arquivo 20` saem poucos arquivos grandes).
- Por fim rode `fotos-conferir.sql`: mostra quantas camisas têm foto, quantas fotos existem e o espaço usado.

As fotos aparecem na loja na hora (o site lê direto da API). Se o navegador mostrar a foto antiga, atualize a página.

## Valores de referência (teste com 188 camisas × 2 fotos)
- Foto grande: ~80 a 200 KB; miniatura: ~10 a 30 KB. No banco: ~30 a 80 MB. O plano grátis do Supabase tem 500 MB, e o Pro tem 8 GB.
- O arquivo SQL fica ~40% maior que as fotos (o conteúdo vai em texto).
- O servidor guarda as fotos mais pedidas em memória (até 48 MB), então o banco não é consultado a toda visita.

## Cuidados
- **Substitui** as fotos que a camisa já tinha. Para trocar só uma, rode apenas ela.
- Só use fotos que você tem direito de usar. Escudos e marcas de clubes e seleções podem exigir autorização.
- Fotos enviadas pelo painel (aba Produtos) também funcionam, mas não geram miniatura: ficam mais pesadas no catálogo. Para muitas fotos, prefira este caminho.
