#!/usr/bin/env python3
"""Organiza a pasta SNES do celular por categoria, em lote, numa so conexao.

Uso: echo TOKEN | python3 muse_relay_organize.py [plano.json] [progresso.jsonl]
- Token vem do stdin (nunca armazenado).
- Plano: JSON com [{"arquivo": nome, "categoria": nome, "tamanho": n}].
- Cria uma pasta por categoria dentro de SNES/ e move cada arquivo
  (jogo + saves .srm/.frz/.config do mesmo nome) para a sua pasta.
- Grava o progresso em JSONL (uma linha por comando concluido); numa
  nova execucao, pula o que ja foi movido com sucesso (retomavel).
- Ritmo de ~0,6 s por comando (limite do app: 20 comandos / 10 s).

Resiliencia minima (replay):
- Se o celular sair da sala (peer-offline) ou um comando ficar sem
  resposta, o script reconecta (ate 3 tentativas, com espera) e repete
  o mesmo comando (ate 3 tentativas por comando), em vez de falar
  com um socket morto ate o fim da lista.
- Se um `move` falhar com "source does not exist", verifica se o
  destino ja existe: se existir, o arquivo ja foi movido (o resultado
  da primeira tentativa e que se perdeu) e conta como movido.
- Se o celular continuar offline, aborta com o progresso salvo.
"""
import json, os, sys, time
from muse_relay_e2e import RelayConnection, PeerOfflineError

BASE = "/storage/emulated/0/Emulador /Roms/SNES/"
PLAN = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser(
    "~/workspace/goals/eden-emulator-backup-to-drive/hidden_files/snes_plan.json")
PROGRESS = sys.argv[2] if len(sys.argv) > 2 else os.path.expanduser(
    "~/workspace/goals/eden-emulator-backup-to-drive/hidden_files/snes_organize_progress.jsonl")

TOKEN = sys.stdin.readline().strip()
if not TOKEN:
    print("ERRO: token vazio (passe o codigo de pareamento no stdin)")
    sys.exit(1)

plan = json.load(open(PLAN))
cats = []
for row in plan:
    if row["categoria"] not in cats:
        cats.append(row["categoria"])

done = set()
if os.path.exists(PROGRESS):
    with open(PROGRESS) as f:
        for line in f:
            try:
                e = json.loads(line)
            except ValueError:
                continue
            if e.get("ok"):
                done.add((e["op"], e["name"]))

def log(op, name, ok, error=None):
    with open(PROGRESS, "a") as f:
        f.write(json.dumps({"op": op, "name": name, "ok": ok,
                            "error": error, "ts": int(time.time())},
                           ensure_ascii=False) + "\n")

def wait_result(conn, cmd, key=None, timeout=30):
    """Espera o resultado do comando; ignora instructions/device-info.
    Devolve (obj, None) ou (None, erro). peer-offline vira excecao."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            obj = conn.recv_obj()
        except PeerOfflineError:
            raise
        except Exception as e:
            return None, "recv error: %s" % e
        if obj.get("cmd") in ("muse-instructions", "device-info"):
            continue
        if obj.get("cmd") == cmd:
            if key is None or obj.get(key[0]) == key[1]:
                return obj, None
    return None, "timeout %ss sem resposta" % timeout

def connect_fresh():
    """Nova conexao E2E, ate 3 tentativas com espera. Devolve a conexao
    ou None se o celular continuar offline."""
    for attempt in range(1, 4):
        try:
            c = RelayConnection(TOKEN)
            c.connect()
            print("reconectado (tentativa %d)" % attempt, flush=True)
            return c
        except Exception as e:
            print("reconexao %d falhou: %s" % (attempt, e), flush=True)
            time.sleep(5 * attempt)
    return None

def run_command(conn, obj, cmd, key=None):
    """Envia um comando com replay: ate 3 tentativas; entre elas,
    reconecta se a conexao morreu. Devolve (conn, obj_resultado, erro)
    — conn pode ser uma conexao nova apos reconectar."""
    for attempt in range(1, 4):
        try:
            conn.send(obj)
            res, err = wait_result(conn, cmd, key)
        except PeerOfflineError:
            res, err = None, "peer-offline"
        if res is not None:
            return conn, res, None
        print("  sem resposta (%s), tentativa %d/3" % (err, attempt), flush=True)
        if attempt < 3:
            # Fecha a conexao antiga ANTES de abrir a nova: o relay
            # recusa um segundo hello do Muse enquanto o primeiro
            # socket ainda esta na sala ("muse already connected").
            try:
                conn.close()
            except Exception:
                pass
            time.sleep(2)
            new = connect_fresh()
            if new is None:
                return conn, None, "celular offline"
            conn = new
    return conn, None, err

def main():
    conn = connect_fresh()
    if conn is None:
        print("ERRO: nao conectou — celular offline?")
        return 2
    print("hello -> hello-ok (E2E v2)", flush=True)
    moved = failed = 0
    failures = []
    t0 = time.time()
    try:
        for cat in cats:
            if ("mkdir", cat) in done:
                print("mkdir %s (ja feito)" % cat, flush=True)
                continue
            conn, res, err = run_command(
                conn, {"cmd": "mkdir", "path": BASE + cat}, "mkdir")
            if res is None:
                print("ABORTADO: %s" % err, flush=True)
                return 2
            ok = bool(res.get("ok"))
            log("mkdir", cat, ok, None if ok else res.get("error"))
            print("mkdir %-28s %s" % (cat, "ok" if ok else "FALHOU: %s" % res.get("error")), flush=True)
            if not ok:
                failures.append(("mkdir", cat, res.get("error")))
            time.sleep(0.6)
        for row in plan:
            name, cat = row["arquivo"], row["categoria"]
            if ("move", name) in done:
                moved += 1
                continue
            src = BASE + name
            dest = BASE + cat + "/" + name
            conn, res, err = run_command(
                conn, {"cmd": "move", "src": src, "dest": dest},
                "move", key=("src", src))
            if res is None:
                print("ABORTADO: %s" % err, flush=True)
                return 2
            ok = bool(res.get("ok"))
            if not ok and res.get("error") == "source does not exist":
                # Pode ter movido e o resultado se perdido: verifica.
                conn, chk, chk_err = run_command(
                    conn, {"cmd": "exists", "path": dest}, "exists")
                if chk is not None and chk.get("exists"):
                    ok = True
                    print("move %s: ja estava no destino" % name, flush=True)
            log("move", name, ok, None if ok else res.get("error"))
            if ok:
                moved += 1
            else:
                failed += 1
                failures.append(("move", name, res.get("error")))
                print("FALHOU move %s: %s" % (name, res.get("error")), flush=True)
            if (moved + failed) % 25 == 0:
                print("... %d/%d concluidos" % (moved + failed, len(plan)), flush=True)
            time.sleep(0.6)
    finally:
        try:
            conn.close()
        except Exception:
            pass
    print("RESUMO: movidos=%d falhados=%d tempo=%.0fs" % (moved, failed, time.time() - t0))
    if failures:
        print("FALHAS (%d):" % len(failures))
        for op, name, err in failures[:20]:
            print("  %s %s: %s" % (op, name, err))
    return 0 if not failures else 3

if __name__ == "__main__":
    sys.exit(main())
