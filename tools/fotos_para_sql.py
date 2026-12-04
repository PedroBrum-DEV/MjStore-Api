#!/usr/bin/env python3
"""
MjStore: transforma uma pasta de fotos em scripts SQL para o Supabase.

  python3 fotos_para_sql.py --fotos MINHAS_FOTOS --saida SQL_PRONTO [--mapa mapa.csv]

O que faz com cada foto: endireita (EXIF), tira os metadados (GPS, câmera), converte para JPEG, gera a foto grande (até 1200 px) e uma
MINIATURA (480 px) para as vitrines e o catálogo ficarem leves. Depois escreve os arquivos SQL (fotos-01.sql, fotos-02.sql...) que guardam as
imagens na tabela "midias" e ligam cada uma ao produto. Rodar o mesmo SQL de novo não duplica nada.

Como o arquivo é ligado ao produto (nesta ordem):
  1. --mapa: um CSV "arquivo,id" que você escreve à mão (serve para fotos como IMG_2031.jpg);
  2. nome do arquivo só com números: "12.jpg", "12-2.jpg" (id 12; o 2 é a ordem da foto);
  3. nome do arquivo com o nome da camisa: "Brasil 1970.jpg", "alemanha-1990-reserva-2.jpg", "Pelé Brasil titular.jpg".
Palavras como "frente" e "costas" e números pequenos (1 a 20) definem a ordem das fotos do mesmo produto; a primeira é a principal.
Se o nome servir para mais de um produto, ou para nenhum, a foto NÃO é cadastrada e aparece no relatório (nunca chuta).
"""
import argparse, base64, csv, hashlib, io, json, os, re, sys, unicodedata
from pathlib import Path
try:
    from PIL import Image, ImageOps
except ImportError:
    sys.exit("Falta o Pillow. Instale com:  pip install pillow")
try:
    import pillow_heif; pillow_heif.register_heif_opener()   # fotos do iPhone (HEIC), se o pacote existir
except Exception:
    pass

GRANDE, MINI, QUALIDADE_G, QUALIDADE_M, MAX_BYTES, MAX_ARQ = 1200, 480, 82, 78, 3 * 1024 * 1024 - 1024, 2_200_000
FORMATOS = {".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif"}
ORDEM_PALAVRAS = {"frente": 1, "costas": 2, "detalhe": 3, "etiqueta": 4}

def norm(s):
    s = unicodedata.normalize("NFD", s.lower()); s = "".join(c for c in s if unicodedata.category(c) != "Mn")
    return re.sub(r"[^a-z0-9]+", " ", s).strip()

def carregar_catalogo(caminho):
    with open(caminho, encoding="utf-8", newline="") as f:
        return [{"id": int(r["id"]), "nome": r["nome"], "sub": r["subtitulo"], "tn": norm(r["nome"]).split(), "ts": norm(r["subtitulo"].split("·")[-1]).split()} for r in csv.DictReader(f)]

def casar(stem, catalogo):
    """Devolve (id, ordem, aviso). id None = não casou."""
    m = re.fullmatch(r"\s*(\d{1,3})(?:[\s_-]+(\d{1,2}))?\s*", stem)
    if m:
        pid = int(m.group(1))
        return (pid, int(m.group(2) or 1), None) if any(p["id"] == pid for p in catalogo) else (None, 1, f"não existe produto com id {pid}")
    toks = norm(stem).split(); conj = set(toks)
    cands = [p for p in catalogo if p["tn"] and all(t in conj for t in p["tn"])]
    if not cands: return None, 1, "nenhum produto tem esse nome"
    mais = max(len(p["tn"]) for p in cands); cands = [p for p in cands if len(p["tn"]) == mais]   # "brasil 1970 retro" ganha de "brasil 1970"
    if len(cands) > 1:
        cands = [p for p in cands if any(t in conj for t in p["ts"])] or cands
    if len(cands) > 1: return None, 1, "serve para mais de um produto (" + "; ".join(f"{p['id']}: {p['nome']} · {p['sub']}" for p in cands[:4]) + "): acrescente titular, reserva, retrô... no nome ou use o id"
    p = cands[0]; usados = set(p["tn"]); resto = [t for t in toks if t not in usados or toks.count(t) > p["tn"].count(t)]
    ordem = 1
    for t in resto:
        if t in ORDEM_PALAVRAS: ordem = ORDEM_PALAVRAS[t]
        elif t.isdigit() and 1 <= int(t) <= 20: ordem = int(t)
    return p["id"], ordem, None

def processar(caminho):
    with Image.open(caminho) as im:
        im = ImageOps.exif_transpose(im)
        if im.mode in ("RGBA", "LA", "P"):
            im = im.convert("RGBA"); fundo = Image.new("RGB", im.size, (255, 255, 255)); fundo.paste(im, mask=im.split()[-1]); im = fundo
        else: im = im.convert("RGB")
        w0, h0 = im.size; out = {}
        for nome, lado, q in (("grande", GRANDE, QUALIDADE_G), ("mini", MINI, QUALIDADE_M)):
            c = im.copy(); c.thumbnail((lado, lado), Image.LANCZOS)
            while True:
                b = io.BytesIO(); c.save(b, "JPEG", quality=q, optimize=True, progressive=True)   # sem EXIF: save() não copia metadados
                if b.tell() <= MAX_BYTES or q <= 40: break
                q -= 8
            out[nome] = b.getvalue()
        return out, (w0, h0)

def sql_txt(s): return "'" + s.replace("'", "''") + "'"

def main():
    ap = argparse.ArgumentParser(); ap.add_argument("--fotos", required=True); ap.add_argument("--saida", required=True); ap.add_argument("--mapa"); ap.add_argument("--catalogo", default=str(Path(__file__).with_name("catalogo-produtos.csv"))); ap.add_argument("--lado", type=int, default=1200, help="lado maior da foto grande, em pixels (padrão 1200)"); ap.add_argument("--qualidade", type=int, default=82, help="qualidade JPEG da foto grande, 40 a 95 (padrão 82)"); ap.add_argument("--mb-por-arquivo", type=float, default=2.2, help="tamanho máximo de cada arquivo SQL em MB (padrão 2,2, bom para o editor do navegador; com psql pode usar 20)")
    a = ap.parse_args(); global GRANDE, QUALIDADE_G, MAX_ARQ; MAX_ARQ = int(max(0.5, a.mb_por_arquivo) * 1_000_000); GRANDE, QUALIDADE_G = max(600, min(2400, a.lado)), max(40, min(95, a.qualidade)); catalogo = carregar_catalogo(a.catalogo); Path(a.saida).mkdir(parents=True, exist_ok=True)
    mapa = {}
    if a.mapa:
        with open(a.mapa, encoding="utf-8-sig", newline="") as f:
            for r in csv.reader(f):
                if len(r) >= 2 and r[1].strip().isdigit(): mapa[r[0].strip().lower()] = (int(r[1].strip()), int(r[2]) if len(r) > 2 and r[2].strip().isdigit() else None)
    arquivos = sorted(p for p in Path(a.fotos).rglob("*") if p.is_file() and not p.name.startswith("."))
    rel = {"ok": [], "sem_casar": [], "ignorados": [], "avisos": []}; por_produto = {}
    for p in arquivos:
        if p.suffix.lower() not in FORMATOS: rel["ignorados"].append(f"{p.name}: formato não suportado"); continue
        try: imgs, (w, h) = processar(p)
        except Exception as e: rel["ignorados"].append(f"{p.name}: não abriu como imagem ({str(e)[:60]})"); continue
        if p.name.lower() in mapa: pid, ordem = mapa[p.name.lower()]; ordem = ordem or 1; aviso = None
        else: pid, ordem, aviso = casar(p.stem, catalogo)
        if pid is None: rel["sem_casar"].append(f"{p.name}: {aviso}"); continue
        if min(w, h) < 600: rel["avisos"].append(f"{p.name}: resolução baixa ({w}x{h}); vai ficar sem nitidez")
        por_produto.setdefault(pid, []).append((ordem, p.name, imgs))
    blocos = []; vistos = set()
    for pid in sorted(por_produto):
        fotos = sorted(por_produto[pid], key=lambda x: (x[0], x[1])); linhas = []; urls = []; mini = None
        for k, (ordem, nome, imgs) in enumerate(fotos):
            for tipo, pref in (("grande", "f"), ("mini", "m")):
                if tipo == "mini" and k != 0: continue
                dados = imgs[tipo]; h = hashlib.sha256(dados).hexdigest(); mid = pref + h[:20]
                url = f"/midias/{mid}"
                if tipo == "grande": urls.append(url)
                else: mini = url
                if mid in vistos: continue
                vistos.add(mid); limpo = re.sub(r"[^\w .-]", "", nome)[:80] or "foto.jpg"
                linhas.append(f"insert into midias (id, nome, tipo, tamanho, sha256, dados) values ({sql_txt(mid)}, {sql_txt(limpo)}, 'image/jpeg', {len(dados)}, {sql_txt(h)}, decode('{base64.b64encode(dados).decode()}', 'base64')) on conflict (id) do nothing;")
        nome_p = next(p for p in catalogo if p["id"] == pid)
        linhas.append(f"update produtos set imagens = {sql_txt(json.dumps(urls))}::jsonb, atributos = atributos || {sql_txt(json.dumps({'mini': mini}))}::jsonb, atualizado = now() where id = {pid};   -- {nome_p['nome']} · {nome_p['sub']}")
        blocos.append(("\n".join(linhas) + "\n", pid, len(fotos), sum(len(i[2]['grande']) + len(i[2]['mini']) for i in fotos[:1]) + sum(len(i[2]['grande']) for i in fotos[1:])))
        rel["ok"].append(f"{pid}: {nome_p['nome']} · {nome_p['sub']}  <-  " + ", ".join(f[1] for f in fotos))
    cab = "-- MjStore: fotos das camisas. Rode no SQL Editor do Supabase (como postgres). Seguro para rodar de novo.\n-- Gerado por fotos_para_sql.py. Cada arquivo é independente; rode todos, em qualquer ordem.\n"
    arqs, atual, tam = [], [], 0
    for txt, pid, nf, nb in blocos:
        if atual and tam + len(txt) > MAX_ARQ: arqs.append(atual); atual, tam = [], 0
        atual.append(txt); tam += len(txt)
    if atual: arqs.append(atual)
    for velho in Path(a.saida).glob("fotos-[0-9]*.sql"): velho.unlink()   # não deixa sobras de uma execução anterior
    escritos = []
    for i, partes in enumerate(arqs, 1):
        escritos.append(Path(a.saida, f"fotos-{i:02d}.sql")); escritos[-1].write_text(cab + f"-- parte {i} de {len(arqs)}\nbegin;\n" + "".join(partes) + "commit;\n", encoding="utf-8")
    Path(a.saida, "fotos-conferir.sql").write_text("-- Depois de rodar tudo: quantas camisas têm foto e quanto espaço as fotos ocupam.\nselect (select count(*) from produtos where jsonb_array_length(imagens) > 0) as camisas_com_foto, (select count(*) from midias) as fotos, (select pg_size_pretty(coalesce(sum(tamanho),0)) from midias) as espaco;\n", encoding="utf-8")
    total = sum(f.stat().st_size for f in escritos)
    linhas = [f"Fotos lidas: {len(arquivos)} | camisas com foto: {len(rel['ok'])} | sem casar: {len(rel['sem_casar'])} | ignoradas: {len(rel['ignorados'])} | arquivos SQL: {len(arqs)} ({total/1e6:.1f} MB no total)", "Rode TODOS os arquivos fotos-NN.sql, depois fotos-conferir.sql.", ""]
    for t, k in (("CADASTRADAS", "ok"), ("NÃO CASARAM COM NENHUM PRODUTO (nada foi feito com elas)", "sem_casar"), ("IGNORADAS", "ignorados"), ("AVISOS", "avisos")):
        if rel[k]: linhas += [f"== {t} ==", *rel[k], ""]
    Path(a.saida, "relatorio-fotos.txt").write_text("\n".join(linhas), encoding="utf-8"); print("\n".join(linhas))

if __name__ == "__main__": main()
