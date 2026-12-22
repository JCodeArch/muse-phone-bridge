#!/usr/bin/env python3
"""Sinal "sessão de assistência ativa" sem conteúdo (2026-12-14).

Problema: Jonathas escreve o objetivo no app, inicia a sessão e
precisava vir ao chat avisar o Muse. Correção: o app inclui um
booleano `assist_active` no hello e nos pings do RelayClient (e
manda um ping imediato ao iniciar/encerrar a sessão); o Worker
grava só esse booleano no registro de presença e
GET /presence/<watch_id> devolve {"online": bool, "assist": bool};
o watcher irmão muse_relay_assist_watch.py espera (poll curto)
pela transição e imprime TRANSITION_ASSIST. Objetivo, session_id
e qualquer conteúdo NUNCA vão ao Worker: continuam só no canal
E2E (assist-start), que o Muse lê ao conectar.

Este teste prova, sem rede externa e sem aparelho:
- por fonte: hello/ping carregam assist_active lido de
  AssistSession.isActive (via supplier injetado pelo RelayService,
  sem ciclo RelayClient<->AssistSession), o ping imediato é
  disparado pelo listener que já existia no RelayService e é
  guardado para nunca sair antes do hello (o Worker recusa ping
  sem hello com 1008) nem depois de fechamento terminal;
- por fonte: RelayClient/Worker/watcher não carregam objetivo nem
  session_id no caminho do sinal;
- comportamento do watcher contra um endpoint falso local
  (127.0.0.1, porta efêmera): transição durante a espera, já
  ativo, primeira execução, offline a espera inteira, Worker
  antigo sem o campo "assist", assist sem online, erro com state
  intocado, erro transitório seguido de sucesso, argumentos
  inválidos;
- compatibilidade com o cron de presença existente:
  muse_relay_watch.py continua imprimindo TRANSITION_ONLINE e
  gravando {"online": bool} no state dele, e os dois state files
  não se corrompem se um for lido pelo outro script (degrada para
  "desconhecido", nunca quebra).

O comportamento do Worker em si (phone sinaliza, muse não forja,
superseded não, expiração, app antigo) é provado executando o
index.js de verdade em test_worker_hardening.mjs, seção
"assist signal".

Uso: python3 test_assist_signal.py  (saída 0 = passou)
"""
import contextlib
import importlib.util
import io
import json
import pathlib
import re
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = pathlib.Path(__file__).parent
CLIENT = (ROOT / "app/src/main/java/com/jonathas/musebridge/RelayClient.kt").read_text()
SERVICE = (ROOT / "app/src/main/java/com/jonathas/musebridge/RelayService.kt").read_text()
WORKER = (ROOT / "cloudflare-worker/src/index.js").read_text()
WATCHER_PATH = ROOT / "muse_relay_assist_watch.py"

failures = []


def check(name, cond, extra=""):
    print(("PASS " if cond else "FAIL ") + name + ((" — " + extra) if extra and not cond else ""))
    if not cond:
        failures.append(name)


# ---------- fonte: app ----------
def code_lines(src):
    """Fonte sem linhas de comentário // (prosa pode citar nomes;
    o que importa é o código não depender deles)."""
    return "\n".join(l for l in src.splitlines()
                     if not l.strip().startswith("//"))


check("app: RelayClient recebe supplier assistActive (sem depender de AssistSession)",
      "assistActive: () -> Boolean" in CLIENT
      and "AssistSession" not in code_lines(CLIENT))
check("app: hello carrega assist_active booleano",
      '"assist_active":${assistActive()}' in CLIENT
      and '"type":"hello"' in CLIENT)
check("app: ping periódico carrega assist_active",
      CLIENT.count('"assist_active":${assistActive()}') >= 2
      and '"type":"ping","assist_active":${assistActive()}' in CLIENT)
check("app: ping imediato signalAssistState existe",
      "fun signalAssistState(): Boolean" in CLIENT)
# O ping imediato nunca pode sair antes do hello enfileirado (o
# Worker fecha ping sem hello com 1008) nem de cliente morto/fechado.
sig = CLIENT.split("fun signalAssistState()", 1)[1].split("\n    fun ", 1)[0] \
    if "fun signalAssistState()" in CLIENT else ""
check("app: signalAssistState guardado por helloSent/intentionallyClosed/terminal",
      "helloSent" in sig and "intentionallyClosed" in sig
      and "terminalNotified" in sig)
check("app: helloSent só é marcado depois do hello enfileirado",
      CLIENT.find('webSocket.send("""{"type":"hello"') >= 0
      and CLIENT.find("helloSent = true") > CLIENT.find('webSocket.send("""{"type":"hello"'))
# RelayService: supplier ligado ao estado real e listener dispara o
# sinal nos dois sentidos. start()/end() do AssistSession mudam
# `active` ANTES de notificar, então o supplier lê o estado novo.
check("app: RelayService injeta AssistSession.isActive no RelayClient",
      "assistActive = { AssistSession.isActive }" in SERVICE)
listener = SERVICE.split("private val assistListener", 1)[1].split("override fun onCreate", 1)[0]
check("app: onSessionStarted dispara o sinal imediato",
      listener.count("signalAssistState()") >= 1
      and listener.find("signalAssistState()") < listener.find("sendAssistStart()"))
check("app: onSessionEnded dispara o sinal imediato",
      listener.count("signalAssistState()") >= 2)
# Sem conteúdo no caminho do sinal.
check("sem conteúdo: RelayClient não conhece goal/session_id",
      '"goal"' not in CLIENT and "session_id" not in CLIENT)
check("sem conteúdo: Worker não conhece goal/session_id",
      "goal" not in code_lines(WORKER)
      and "session_id" not in code_lines(WORKER))
check("worker: assist só de phone, booleano estrito",
      'msg.assist_active === true' in WORKER
      and WORKER.count("assist") >= 5)

# ---------- watcher contra endpoint falso local ----------
check("watcher: muse_relay_assist_watch.py existe", WATCHER_PATH.exists())
if not WATCHER_PATH.exists():
    print("\nRESULTADO: FAIL (%d falhas)" % len(failures))
    sys.exit(1)
WATCHER_SRC = WATCHER_PATH.read_text()
watcher_code = WATCHER_SRC.split('"""', 2)[-1]  # depois do docstring
check("sem conteúdo: watcher não usa chave de pareamento",
      "device_id" not in watcher_code and "pairing" not in watcher_code)

spec = importlib.util.spec_from_file_location("assist_watch", WATCHER_PATH)
assist_watch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(assist_watch)
spec2 = importlib.util.spec_from_file_location(
    "presence_watch", ROOT / "muse_relay_watch.py")
presence_watch = importlib.util.module_from_spec(spec2)
spec2.loader.exec_module(presence_watch)

WATCH_ID = "257e0c5e-ec7b-4d0d-8cee-849e89f65fcf"


class FakePresence:
    """Endpoint falso: resposta mutável + contador de pedidos."""

    def __init__(self):
        self.body = {"online": True, "assist": False}
        self.status = 200
        self.raw = None          # se setado, responde isto cru
        self.requests = 0
        self.fail_first = 0      # N primeiros pedidos dão 500
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                outer.requests += 1
                if outer.fail_first > 0:
                    outer.fail_first -= 1
                    self.send_response(500)
                    self.end_headers()
                    return
                payload = outer.raw if outer.raw is not None else json.dumps(outer.body)
                data = payload.encode()
                self.send_response(outer.status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *a):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def reset(self, body):
        self.body, self.status, self.raw = body, 200, None
        self.requests, self.fail_first = 0, 0


fake = FakePresence()
assist_watch.RELAY_BASE = "http://127.0.0.1:%d/presence/" % fake.port
presence_watch.RELAY_BASE = assist_watch.RELAY_BASE

tmp = tempfile.TemporaryDirectory()
state = str(pathlib.Path(tmp.name) / "assist_state.json")
presence_state = str(pathlib.Path(tmp.name) / "presence_state.json")


def run_assist(*extra, state_file=None):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = assist_watch.main([WATCH_ID, state_file or state, *extra])
    return code, out.getvalue().strip(), err.getvalue().strip()


def write_state(path, obj):
    pathlib.Path(path).write_text(json.dumps(obj))


def read_state(path):
    return json.loads(pathlib.Path(path).read_text())


# transição durante a espera: false -> true no meio do --wait
fake.reset({"online": True, "assist": False})
write_state(state, {"assist": False})
threading.Timer(0.35, lambda: setattr(fake, "body",
                                      {"online": True, "assist": True})).start()
t0 = time.monotonic()
code, out, _ = run_assist("--wait", "5", "--poll", "0.1")
elapsed = time.monotonic() - t0
check("watcher: TRANSITION_ASSIST quando vira true durante a espera",
      code == 0 and out == "TRANSITION_ASSIST", out)
check("watcher: sai na transição, sem esperar o --wait inteiro",
      elapsed < 2.0, "%.2fs" % elapsed)
check("watcher: state próprio gravado {assist:true}",
      read_state(state) == {"assist": True})

# já ativo e já conhecido: ASSIST_ACTIVE imediato, sem re-notificar
fake.reset({"online": True, "assist": True})
t0 = time.monotonic()
code, out, _ = run_assist("--wait", "5", "--poll", "0.1")
check("watcher: ASSIST_ACTIVE quando já era true",
      out == "ASSIST_ACTIVE" and time.monotonic() - t0 < 1.0, out)

# primeira execução (sem state) com sessão ativa: avisa (sessão é
# curta; perder o sinal é pior que um aviso a mais, e o Muse
# confirma a sessão pelo canal E2E antes de agir)
pathlib.Path(state).unlink()
code, out, _ = run_assist()
check("watcher: primeira execução com assist true = TRANSITION_ASSIST",
      out == "TRANSITION_ASSIST", out)

# offline a espera inteira: vários polls, ASSIST_OFFLINE no fim
fake.reset({"online": True, "assist": False})
write_state(state, {"assist": True})
t0 = time.monotonic()
code, out, _ = run_assist("--wait", "0.55", "--poll", "0.1")
elapsed = time.monotonic() - t0
check("watcher: ASSIST_OFFLINE após esperar sem transição",
      out == "ASSIST_OFFLINE" and read_state(state) == {"assist": False}, out)
check("watcher: poll repetido durante a espera",
      fake.requests >= 4 and elapsed >= 0.5,
      "req=%d elapsed=%.2f" % (fake.requests, elapsed))

# Worker antigo: resposta sem "assist" = false, sem quebrar
fake.reset({"online": True})
write_state(state, {"assist": False})
code, out, err = run_assist()
check("watcher: Worker antigo sem campo assist = ASSIST_OFFLINE",
      code == 0 and out == "ASSIST_OFFLINE", out)

# assist true sem online (registro inconsistente): não acredita
fake.reset({"online": False, "assist": True})
code, out, _ = run_assist()
check("watcher: assist sem online = ASSIST_OFFLINE (defensivo)",
      out == "ASSIST_OFFLINE", out)

# erro persistente: ERROR, state intocado
fake.reset({"online": True, "assist": True})
fake.status = 500
write_state(state, {"assist": False})
code, out, err = run_assist("--wait", "0.35", "--poll", "0.1")
check("watcher: ERROR com endpoint falhando, state intocado",
      code == 0 and out == "ERROR" and err.startswith("ERROR:")
      and read_state(state) == {"assist": False}, out + "/" + err)

# erro transitório dentro da espera, depois sucesso com transição
fake.reset({"online": True, "assist": True})
fake.fail_first = 2
write_state(state, {"assist": False})
code, out, _ = run_assist("--wait", "5", "--poll", "0.1")
check("watcher: erro transitório não perde a transição",
      out == "TRANSITION_ASSIST", out)

# JSON inválido: ERROR
fake.reset({})
fake.raw = "not json"
write_state(state, {"assist": False})
code, out, _ = run_assist("--wait", "0.25", "--poll", "0.1")
check("watcher: JSON inválido = ERROR, state intocado",
      out == "ERROR" and read_state(state) == {"assist": False}, out)

# argumentos inválidos: saída 2
check("watcher: watch_id inválido = saída 2",
      assist_watch.main(["x", state]) == 2)
check("watcher: --wait negativo = saída 2",
      assist_watch.main([WATCH_ID, state, "--wait", "-1"]) == 2)
check("watcher: --poll zero = saída 2",
      assist_watch.main([WATCH_ID, state, "--poll", "0"]) == 2)
check("watcher: argumento desconhecido = saída 2",
      assist_watch.main([WATCH_ID, state, "--bogus"]) == 2)

# ---------- compatibilidade com o cron de presença ----------
fake.reset({"online": False, "assist": False})
write_state(presence_state, {"online": False})
sys.argv = ["muse_relay_watch.py", WATCH_ID, presence_state]
out = io.StringIO()
with contextlib.redirect_stdout(out):
    presence_watch.main()
check("presença: OFFLINE intacto", out.getvalue().strip() == "OFFLINE")
fake.reset({"online": True, "assist": True})
out = io.StringIO()
with contextlib.redirect_stdout(out):
    presence_watch.main()
check("presença: TRANSITION_ONLINE intacto (campo assist ignorado)",
      out.getvalue().strip() == "TRANSITION_ONLINE"
      and read_state(presence_state) == {"online": True})
# state de um lido pelo outro: degrada para desconhecido, não quebra
fake.reset({"online": True, "assist": True})
code, out, _ = run_assist(state_file=presence_state)
check("compat: watcher de assist lê state de presença sem quebrar",
      code == 0 and out == "TRANSITION_ASSIST", out)
write_state(state, {"assist": True})
sys.argv = ["muse_relay_watch.py", WATCH_ID, state]
out = io.StringIO()
with contextlib.redirect_stdout(out):
    presence_watch.main()
check("compat: watcher de presença lê state de assist sem quebrar",
      out.getvalue().strip() in ("ONLINE", "TRANSITION_ONLINE"))

fake.server.shutdown()
tmp.cleanup()
print("\nRESULTADO: %s (%d falhas)" % ("PASS" if not failures else "FAIL", len(failures)))
sys.exit(0 if not failures else 1)
