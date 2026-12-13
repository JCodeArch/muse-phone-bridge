#!/usr/bin/env python3
"""Organização de qualquer pasta por tema/categoria (P2-5), com plano
e aprovação obrigatória — generalização do fluxo que organizou a
pasta SNES, seguindo as regras das instruções do app: organizar por
gênero/tema, mostrar o plano, esperar a aprovação, deixar o
inclassificável em "A revisar" e sinalizar duplicados e arquivos
muito grandes. NUNCA move nada sem aprovação explícita do plano
exato, e nunca sobrescreve destino existente.

Fluxo (três passos separados de propósito):

1. Gerar o plano (não move nada):
     python3 muse_relay_organize.py plano --pasta <pasta> \
         --regras regras.json --saida plano.json [--local]
   Sem --local, a pasta é do celular: a chave de pareamento é lida
   da primeira linha do stdin (nunca gravada nem impressa; não a
   digite como argumento nem em comando com eco no histórico).
   Com --local, a pasta é um diretório desta máquina.

2. Aprovar o plano exato (depois de o Jonathas aprovar no chat):
     python3 muse_relay_organize.py aprovar plano.json
   Grava no plano um carimbo com o hash (SHA-256) dos movimentos.
   Se o plano for editado depois, o hash não bate e a execução
   recusa — aprovação vale para aquele plano, não para outro.

3. Executar (retomável, com progresso):
     python3 muse_relay_organize.py executar plano.json \
         [--progresso progresso.jsonl] [--local]
   Cria as pastas de categoria e move arquivo a arquivo, gravando
   cada resultado no progresso (JSONL). Numa nova execução, pula o
   que já foi movido com sucesso. Destino já existente nunca é
   sobrescrito: o item falha registrado e os demais continuam.

Regras (JSON): categorias por tema, casadas nesta ordem — primeira
que casar vence:
  {"categorias": [
     {"nome": "RPG", "palavras_chave": ["final fantasy", "chrono"],
      "padroes": ["(?i)dragon quest"], "extensoes": [".sfc"]},
     {"nome": "Documentos", "extensoes": [".pdf", ".docx"],
      "conteudo_contem": ["nota fiscal"]}],
   "tamanho_grande_bytes": 1073741824,
   "pasta_revisao": "A revisar"}
- palavras_chave/padroes casam no nome; extensoes, no sufixo;
  conteudo_contem, numa amostra de texto do arquivo (só --local lê
  conteúdo; no celular a classificação é por nome/extensão).
- Arquivos companheiros (mesmo nome-base, ex.: jogo + .srm/.frz)
  acompanham a categoria do arquivo principal classificado.
- Sem categoria: vai para "A revisar" no plano (não é chute).
- Duplicados (mesmo nome e tamanho em caminhos diferentes) e
  arquivos grandes são SINALIZADOS no plano; nada é apagado.
- Subpastas não são organizadas por dentro (no celular a listagem
  é de um nível só; --local --recursivo inclui): elas aparecem em
  "subpastas_ignoradas" no plano, para a aprovação saber disso.

Compatibilidade SNES: o formato antigo de plano
([{"arquivo": ..., "categoria": ...}]) ainda é aceito em
`executar`, convertido para a pasta SNES — QUEBRA DECLARADA de
segurança: antes ele movia direto; agora exige o passo `aprovar`
antes, como qualquer plano. A conversão preserva arquivo/categoria.
"""
import argparse
import hashlib
import json
import os
import re
import sys
import time

SNES_BASE = "/storage/emulated/0/Emulador /Roms/SNES"
DEFAULT_LARGE_BYTES = 1 << 30  # 1 GiB
DEFAULT_REVIEW_FOLDER = "A revisar"
PLAN_VERSION = 1


# ---------------------------------------------------------------- plano

def _entry_name(entry):
    return os.path.basename(entry["caminho"])


def _stem(name):
    return os.path.splitext(name)[0].lower()


def _validate_segment(value, what):
    """Nome de pasta/arquivo de um segmento só: sem separador nem
    "..", para categoria/legado nunca escaparem da pasta base."""
    if not isinstance(value, str) or not value.strip() \
            or value in (".", "..") or "/" in value or "\\" in value:
        raise ValueError("%s inválido: %r (um nome só, sem caminho)"
                         % (what, value))
    return value


def _validate_rules(rules):
    _validate_segment(rules.get("pasta_revisao", DEFAULT_REVIEW_FOLDER),
                      "pasta_revisao")
    for cat in rules.get("categorias", []):
        _validate_segment(cat.get("nome"), "nome de categoria")
        for field in ("palavras_chave", "conteudo_contem"):
            for kw in cat.get(field, []):
                if not isinstance(kw, str) or not kw.strip():
                    raise ValueError(
                        "%s vazio na categoria %r casaria com tudo"
                        % (field, cat.get("nome")))
        for pat in cat.get("padroes", []):
            try:
                re.compile(pat)
            except re.error as e:
                raise ValueError("padrão inválido %r na categoria %r: %s"
                                 % (pat, cat.get("nome"), e))


def classify(entry, rules):
    """(categoria, motivo) da primeira regra que casar, ou (None, motivo)."""
    name = _entry_name(entry)
    lower = name.lower()
    ext = os.path.splitext(lower)[1]
    sample = (entry.get("amostra_texto") or "").lower()
    for cat in rules.get("categorias", []):
        for kw in cat.get("palavras_chave", []):
            if kw.lower() in lower:
                return cat["nome"], "palavra-chave %r no nome" % kw
        for pat in cat.get("padroes", []):
            if re.search(pat, name):
                return cat["nome"], "padrão %r no nome" % pat
        if ext and ext in [(e if e.startswith(".") else "." + e).lower()
                           for e in cat.get("extensoes", [])]:
            return cat["nome"], "extensão %s" % ext
        for kw in cat.get("conteudo_contem", []):
            if sample and kw.lower() in sample:
                return cat["nome"], "conteúdo contém %r" % kw
    return None, "nenhuma regra casou"


def build_plan(entries, base, rules, existing_paths=()):
    """Monta o plano (puro: não move nada, não lê disco/rede).

    entries: [{"caminho": relativo à base, "tamanho": int,
               "amostra_texto": opcional}]
    existing_paths: caminhos relativos que já existem na base
    (para nunca planejar por cima de algo existente).
    """
    _validate_rules(rules)
    base = base.rstrip("/")
    review = rules.get("pasta_revisao", DEFAULT_REVIEW_FOLDER)
    large_limit = int(rules.get("tamanho_grande_bytes", DEFAULT_LARGE_BYTES))
    files = [e for e in entries if not e.get("pasta")]
    # Subpastas não são organizadas por dentro (no celular a listagem
    # é de um nível só): sinalizadas no plano, nunca silêncio.
    subfolders = sorted(e["caminho"] for e in entries if e.get("pasta"))
    for e in files:
        if e["caminho"].startswith("/") or ".." in e["caminho"].split("/"):
            raise ValueError("caminho fora da pasta base: %r" % e["caminho"])

    classified = {e["caminho"]: classify(e, rules) for e in files}
    # Companheiros: mesmo nome-base de um arquivo classificado herda
    # a categoria (jogo + saves). Só herda se houver UMA categoria
    # entre os homônimos classificados; ambíguo fica para revisão.
    by_stem = {}
    for e in files:
        cat, _ = classified[e["caminho"]]
        if cat:
            # Companheiro é do MESMO diretório (jogo + save lado a
            # lado); homônimo em outra pasta não herda nada.
            key = (os.path.dirname(e["caminho"]), _stem(_entry_name(e)))
            by_stem.setdefault(key, set()).add(cat)
    for e in files:
        cat, _ = classified[e["caminho"]]
        if not cat:
            key = (os.path.dirname(e["caminho"]), _stem(_entry_name(e)))
            cats = by_stem.get(key, set())
            if len(cats) == 1:
                classified[e["caminho"]] = (
                    next(iter(cats)), "companheiro de arquivo classificado")

    existing = set(existing_paths)
    planned_dests = set()
    moves, review_moves, duplicates, large = [], [], [], []
    seen_name_size = {}
    for e in sorted(files, key=lambda x: x["caminho"].lower()):
        name = _entry_name(e)
        size = int(e.get("tamanho") or 0)
        key = (name.lower(), size)
        if key in seen_name_size:
            duplicates.append({
                "nome": name, "tamanho": size,
                "arquivos": [seen_name_size[key], e["caminho"]]})
        else:
            seen_name_size[key] = e["caminho"]
        if size >= large_limit:
            large.append({"caminho": e["caminho"], "tamanho": size})

        cat, reason = classified[e["caminho"]]
        target_folder = cat or review
        dest_rel = target_folder + "/" + name
        if e["caminho"] == dest_rel:
            continue  # já está no lugar certo
        item = {
            "origem": base + "/" + e["caminho"],
            "destino": base + "/" + dest_rel,
            "categoria": target_folder,
            "motivo": reason,
            "tamanho": size,
        }
        if dest_rel in existing or dest_rel in planned_dests:
            # Nunca sobrescrever: colisão vai para revisão sinalizada
            # em vez de virar movimento por cima do existente.
            review_rel = review + "/" + name
            item = dict(item, categoria=review,
                        destino=base + "/" + review_rel,
                        motivo="destino já existe (%s); não sobrescreve"
                               % dest_rel)
            if review_rel in existing or review_rel in planned_dests:
                item["motivo"] += \
                    "; também colide em %s — fica onde está" % review
                item["destino"] = item["origem"]
                review_moves.append(item)
                continue
            planned_dests.add(review_rel)
            review_moves.append(item)
            continue
        planned_dests.add(dest_rel)
        (moves if cat else review_moves).append(item)

    plan = {
        "versao": PLAN_VERSION,
        "base": base,
        "gerado_em": int(time.time()),
        "movimentos": moves + review_moves,
        "a_revisar": [m["origem"] for m in review_moves],
        "duplicados": duplicates,
        "arquivos_grandes": large,
        "subpastas_ignoradas": subfolders,
        "resumo": {
            "total": len(moves) + len(review_moves),
            "classificados": len(moves),
            "a_revisar": len(review_moves),
            "duplicados_sinalizados": len(duplicates),
            "grandes_sinalizados": len(large),
            "subpastas_ignoradas": len(subfolders),
        },
        "aprovacao": None,
    }
    plan["hash"] = plan_hash(plan)
    return plan


def plan_hash(plan):
    """Hash do conteúdo executável do plano (base + movimentos)."""
    payload = json.dumps(
        {"base": plan["base"],
         "movimentos": [[m["origem"], m["destino"]]
                        for m in plan["movimentos"]]},
        ensure_ascii=False, sort_keys=True).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def approve_plan(plan, when=None):
    plan["hash"] = plan_hash(plan)
    plan["aprovacao"] = {"aprovado": True, "hash": plan["hash"],
                         "em": int(when if when is not None else time.time())}
    return plan


def check_approval(plan):
    """Erro (str) se o plano não pode executar; None se aprovado."""
    approval = plan.get("aprovacao")
    if not approval or not approval.get("aprovado"):
        return ("plano sem aprovação: mostre o plano, espere a "
                "aprovação e rode `aprovar` antes de executar")
    if approval.get("hash") != plan_hash(plan):
        return ("o plano mudou depois da aprovação (hash não bate): "
                "mostre o plano novo e aprove de novo")
    return None


def legacy_snes_plan(rows, base=SNES_BASE):
    """Converte o plano antigo do SNES ([{arquivo, categoria}])."""
    for row in rows:
        _validate_segment(row.get("arquivo"), "arquivo do plano legado")
        _validate_segment(row.get("categoria"), "categoria do plano legado")
    moves = [{
        "origem": base + "/" + row["arquivo"],
        "destino": base + "/" + row["categoria"] + "/" + row["arquivo"],
        "categoria": row["categoria"],
        "motivo": "plano legado SNES",
        "tamanho": int(row.get("tamanho") or 0),
    } for row in rows]
    plan = {"versao": PLAN_VERSION, "base": base,
            "gerado_em": int(time.time()), "movimentos": moves,
            "a_revisar": [], "duplicados": [], "arquivos_grandes": [],
            "resumo": {"total": len(moves)}, "aprovacao": None}
    plan["hash"] = plan_hash(plan)
    return plan


def load_plan(path):
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    if isinstance(data, list):  # formato legado SNES
        return legacy_snes_plan(data)
    return data


# ------------------------------------------------------------- executores

class LocalExecutor:
    """Executa numa pasta desta máquina (testes e uso local)."""

    pacing = 0

    def mkdir(self, path):
        try:
            os.makedirs(path, exist_ok=True)
        except OSError as e:
            # Ex.: já existe um ARQUIVO com o nome da categoria.
            # Falha registrada, não crash da execução inteira.
            return False, str(e)
        return True, None

    def exists(self, path):
        return os.path.exists(path)

    def move(self, src, dest):
        if os.path.lexists(dest):
            return False, "destination exists"
        if not os.path.lexists(src):
            return False, "source does not exist"
        try:
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            os.rename(src, dest)
        except OSError as e:
            return False, str(e)
        return True, None


class RelayExecutor:
    """Executa no celular pelos comandos mkdir/move/exists/list do app.

    Reusa a resiliência do script SNES original: reconecta e repete
    o comando (até 3 tentativas), fecha o socket antigo antes de
    abrir o novo, e um move com "source does not exist" cujo destino
    existe conta como já movido (resultado perdido no caminho).
    O move do app nunca sobrescreve destino existente.
    """

    # Intervalo mínimo entre COMANDOS (não entre itens): o limite
    # do app é 20 comandos/10 s e cada item emite 2–3 comandos
    # (exists + move), então espaçar só por item estourava o limite
    # e os moves voltavam "rate_limited" a partir do ~10º arquivo.
    pacing = 0.55

    def __init__(self, token):
        from muse_relay_e2e import RelayConnection  # import preguiçoso
        self._conn_cls = RelayConnection
        self._token = token
        self.conn = None
        self._last_cmd_at = 0.0

    def _connect(self):
        for attempt in range(1, 4):
            try:
                conn = self._conn_cls(self._token)
                conn.connect()
                self.conn = conn
                return True
            except Exception as e:
                print("conexão %d falhou: %s" % (attempt, type(e).__name__),
                      flush=True)
                time.sleep(5 * attempt)
        return False

    def _wait(self, cmd, key=None, timeout=30):
        from muse_relay_e2e import PeerOfflineError
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                obj = self.conn.recv_obj()
            except PeerOfflineError:
                raise
            except Exception as e:
                return None, "recv error: %s" % type(e).__name__
            if obj.get("cmd") in ("muse-instructions", "device-info"):
                continue
            if obj.get("cmd") == cmd and \
                    (key is None or obj.get(key[0]) == key[1]):
                return obj, None
        return None, "timeout %ss sem resposta" % timeout

    def _run(self, obj, cmd, key=None):
        from muse_relay_e2e import PeerOfflineError
        if self.conn is None and not self._connect():
            return None, "celular offline"
        err = None
        for attempt in range(1, 4):
            wait = self.pacing - (time.time() - self._last_cmd_at)
            if wait > 0:
                time.sleep(wait)
            try:
                self._last_cmd_at = time.time()
                self.conn.send(obj)
                res, err = self._wait(cmd, key)
            except PeerOfflineError:
                res, err = None, "peer-offline"
            if res is not None:
                return res, None
            print("  sem resposta (%s), tentativa %d/3" % (err, attempt),
                  flush=True)
            if attempt < 3:
                try:
                    self.conn.close()
                except Exception:
                    pass
                self.conn = None
                time.sleep(2)
                if not self._connect():
                    return None, "celular offline"
        return None, err

    def mkdir(self, path):
        res, err = self._run({"cmd": "mkdir", "path": path}, "mkdir")
        if res is None:
            return False, err
        return bool(res.get("ok")), res.get("error")

    def exists(self, path):
        res, _err = self._run({"cmd": "exists", "path": path}, "exists")
        return bool(res and res.get("exists"))

    def move(self, src, dest):
        res, err = self._run({"cmd": "move", "src": src, "dest": dest},
                             "move", key=("src", src))
        if res is None:
            return False, err
        if res.get("ok"):
            return True, None
        if res.get("error") == "source does not exist" and self.exists(dest):
            return True, None  # já estava no destino
        return False, res.get("error")

    def list_folder(self, base):
        """Lista a pasta inteira (páginas de 100, ordem de nome)."""
        res, err = self._run({"cmd": "count", "path": base}, "count")
        if res is None:
            raise RuntimeError(err or "sem resposta no count")
        if res.get("error"):
            # Erro do app (rate_limited, caminho recusado...) não é
            # "pasta vazia": plano gerado de listagem incompleta
            # seria aprovado como se fosse a pasta inteira.
            raise RuntimeError("count recusado pelo app: %s" % res["error"])
        total = int(res.get("count") or 0)
        entries, offset = [], 0
        while offset < total:
            res, err = self._run(
                {"cmd": "list", "path": base, "offset": offset}, "list")
            if res is None:
                raise RuntimeError(err or "sem resposta no list")
            if res.get("error"):
                raise RuntimeError(
                    "list recusado pelo app: %s" % res["error"])
            # Contrato do app: {"files": [{"name","isFolder","size"}],
            # "count": total, "offset": n} (RelayService, cmd list).
            page = res.get("files") or []
            if not page:
                raise RuntimeError(
                    "listagem incompleta: %d de %d itens"
                    % (offset, total))
            for item in page:
                entries.append({
                    "caminho": item["name"],
                    "tamanho": int(item.get("size") or 0),
                    "pasta": bool(item.get("isFolder")),
                })
            offset += len(page)
        return entries

    def close(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = None


# --------------------------------------------------------------- execução

def execute_plan(plan, executor, progress_path=None, log=print):
    """Executa um plano APROVADO. Devolve (movidos, falhados, falhas).

    Recusa (ValueError) sem aprovação válida — não é um aviso, é a
    trava: nenhum executor é chamado antes dessa checagem.
    """
    error = check_approval(plan)
    if error:
        raise ValueError(error)

    # Progresso vale só para ESTE plano (hash): reusar o arquivo de
    # progresso de outro plano não pode pular movimentos. Registros
    # antigos sem hash são ignorados — o "já estava no destino"
    # abaixo cobre o resume deles conferindo o estado real.
    this_hash = plan_hash(plan)
    done = set()
    if progress_path and os.path.exists(progress_path):
        with open(progress_path, encoding="utf-8") as f:
            for line in f:
                try:
                    e = json.loads(line)
                except ValueError:
                    continue
                if e.get("ok") and e.get("op") == "move" \
                        and e.get("plano_hash") == this_hash:
                    done.add((e.get("origem"), e.get("destino")))

    def record(op, origem, destino, ok, error=None):
        if progress_path:
            with open(progress_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(
                    {"op": op, "origem": origem, "destino": destino,
                     "ok": ok, "error": error, "ts": int(time.time()),
                     "plano_hash": this_hash},
                    ensure_ascii=False) + "\n")

    folders = []
    for m in plan["movimentos"]:
        folder = os.path.dirname(m["destino"])
        if folder not in folders:
            folders.append(folder)
    for folder in folders:
        ok, err = executor.mkdir(folder)
        record("mkdir", None, folder, ok, err)
        if not ok:
            log("mkdir %s FALHOU: %s" % (folder, err))

    moved = failed = 0
    failures = []
    total = len(plan["movimentos"])
    for i, m in enumerate(plan["movimentos"], 1):
        src, dest = m["origem"], m["destino"]
        if src == dest:
            continue  # colisão sinalizada no plano: fica onde está
        if (src, dest) in done and not executor.exists(src):
            moved += 1
            continue
        # Se a origem existe de novo (arquivo recriado depois da
        # execução anterior), o progresso não pula: cai no fluxo
        # normal e o resultado é o real (move ou falha registrada).
        if executor.exists(dest) and not executor.exists(src):
            # Já movido numa execução anterior (resultado perdido).
            record("move", src, dest, True, "já estava no destino")
            moved += 1
            continue
        ok, err = executor.move(src, dest)
        record("move", src, dest, ok, err)
        if ok:
            moved += 1
        else:
            failed += 1
            failures.append((src, dest, err))
            log("FALHOU move %s: %s" % (src, err))
        if i % 25 == 0 or i == total:
            log("... %d/%d processados" % (i, total))
    return moved, failed, failures


# ------------------------------------------------------------------ CLI

def _read_token():
    token = sys.stdin.readline().strip()
    if not token:
        print("ERRO: chave vazia (passe a chave de pareamento no stdin)")
        sys.exit(1)
    return token


def _text_sample(path, limit=65536):
    try:
        with open(path, "rb") as f:
            return f.read(limit).decode("utf-8", "ignore")
    except OSError:
        return ""


def _local_entries(base, recursive):
    entries = []
    if recursive:
        for root, _dirs, files in os.walk(base):
            for name in files:
                full = os.path.join(root, name)
                entries.append({
                    "caminho": os.path.relpath(full, base),
                    "tamanho": os.path.getsize(full),
                    "amostra_texto": _text_sample(full),
                })
    else:
        for name in sorted(os.listdir(base)):
            full = os.path.join(base, name)
            if os.path.isdir(full):
                entries.append({"caminho": name, "tamanho": 0, "pasta": True})
            else:
                entries.append({
                    "caminho": name, "tamanho": os.path.getsize(full),
                    "amostra_texto": _text_sample(full)})
    return entries


def _existing_rel_paths(base, entries):
    paths = [e["caminho"] for e in entries]
    # Destinos dentro de pastas de categoria já existentes também
    # contam como existentes (nunca planejar por cima).
    if os.path.isdir(base):
        for root, _dirs, files in os.walk(base):
            for name in files:
                paths.append(os.path.relpath(os.path.join(root, name), base))
    return paths


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Organiza uma pasta por tema, com plano e aprovação.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_plan = sub.add_parser("plano", help="gera o plano (não move nada)")
    p_plan.add_argument("--pasta", required=True)
    p_plan.add_argument("--regras", required=True)
    p_plan.add_argument("--saida", required=True)
    p_plan.add_argument("--local", action="store_true",
                        help="pasta desta máquina (senão, pasta do celular)")
    p_plan.add_argument("--recursivo", action="store_true",
                        help="só --local: inclui subpastas")

    p_ok = sub.add_parser("aprovar", help="carimba a aprovação do plano")
    p_ok.add_argument("plano")

    p_run = sub.add_parser("executar", help="executa um plano aprovado")
    p_run.add_argument("plano")
    p_run.add_argument("--progresso", default=None)
    p_run.add_argument("--local", action="store_true")

    args = parser.parse_args(argv)

    if args.cmd == "plano":
        with open(args.regras, encoding="utf-8") as f:
            rules = json.load(f)
        if args.local:
            if not os.path.isdir(args.pasta):
                print("ERRO: pasta local não existe: %s" % args.pasta)
                return 2
            entries = _local_entries(args.pasta, args.recursivo)
            existing = _existing_rel_paths(args.pasta, entries)
        else:
            executor = RelayExecutor(_read_token())
            try:
                entries = executor.list_folder(args.pasta)
            finally:
                executor.close()
            existing = [e["caminho"] for e in entries]
        try:
            plan = build_plan(entries, args.pasta, rules, existing)
        except ValueError as e:
            print("ERRO nas regras/plano: %s" % e)
            return 2
        with open(args.saida, "w", encoding="utf-8") as f:
            json.dump(plan, f, ensure_ascii=False, indent=2)
        print("Plano gravado em %s: %s" % (args.saida, plan["resumo"]))
        if plan["duplicados"]:
            print("Duplicados sinalizados: %d" % len(plan["duplicados"]))
        if plan["arquivos_grandes"]:
            print("Arquivos grandes sinalizados: %d"
                  % len(plan["arquivos_grandes"]))
        if plan["subpastas_ignoradas"]:
            print("Subpastas NÃO organizadas por dentro: %s"
                  % ", ".join(plan["subpastas_ignoradas"]))
        print("Nada foi movido. Mostre o plano, espere a aprovação e "
              "rode: aprovar %s" % args.saida)
        return 0

    if args.cmd == "aprovar":
        try:
            plan = load_plan(args.plano)
        except ValueError as e:
            print("ERRO no plano: %s" % e)
            return 2
        approve_plan(plan)
        with open(args.plano, "w", encoding="utf-8") as f:
            json.dump(plan, f, ensure_ascii=False, indent=2)
        print("Plano aprovado (hash %s...). Execute com: executar %s"
              % (plan["hash"][:12], args.plano))
        return 0

    if args.cmd == "executar":
        try:
            plan = load_plan(args.plano)
        except ValueError as e:
            print("ERRO no plano: %s" % e)
            return 2
        error = check_approval(plan)
        if error:
            print("RECUSADO: %s" % error)
            return 4
        # Plano do celular executado --local (ou o contrário) só
        # produziria falhas/caminhos errados nesta máquina.
        phone_plan = plan["base"].startswith("/storage/")
        if args.local and phone_plan:
            print("RECUSADO: plano é de pasta do celular (%s); "
                  "execute sem --local." % plan["base"])
            return 4
        if not args.local and not phone_plan:
            print("RECUSADO: plano é de pasta local (%s); "
                  "execute com --local." % plan["base"])
            return 4
        progress = args.progresso or (args.plano + ".progresso.jsonl")
        executor = LocalExecutor() if args.local \
            else RelayExecutor(_read_token())
        try:
            moved, failed, failures = execute_plan(plan, executor, progress)
        finally:
            if isinstance(executor, RelayExecutor):
                executor.close()
        print("RESUMO: movidos=%d falhados=%d" % (moved, failed))
        for src, _dest, err in failures[:20]:
            print("  FALHA %s: %s" % (src, err))
        return 0 if not failed else 3

    return 2


if __name__ == "__main__":
    sys.exit(main())
