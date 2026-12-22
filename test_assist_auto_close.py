#!/usr/bin/env python3
"""Encerramento automatico + nova sessao sem demora (Jonathas,
2026-12-22, apos o teste do modo guiado PASSAR): "poderia
encerrar a sessao automaticamente quando finalizar o processo
uma vez que eu confirmei que deu certo. Outra coisa. Acho que
nao deveria demorar tanto para eu poder iniciar outra sessao."

Causas provadas no codigo:
1. Guia concluido NAO encerrava a sessao: o evento completed so
   ia para timeline/notificacao/Muse; a sessao ficava aberta
   ate feedback done do Muse, idle de 3 min ou Parar.
2. Cooldown de 60 s entre sessoes (AssistPolicy) recusava o
   novo Iniciar com "Aguarde um pouco..." mesmo com a tela ja
   liberada; e a confirmacao de resultado ficava 30 s.

Correcao: completed = devolutiva de conclusao + notificacao +
evento ao Muse + end("guide_completed") automatico (limpeza e
liberacao imediatas); cooldown zerado; confirmacao breve de
8 s que nao bloqueia e some ao tocar na caixa de novo pedido;
cliente trata guia concluido/sessao ja encerrada como sucesso
(exit 0), sem mandar done/speak numa sessao morta; instrucoes
v14. needs_tap continua NAO encerrando (aguarda o toque).
"""
import io
import pathlib
import sys
from contextlib import redirect_stdout

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(path):
    return path.read_text() if path.exists() else ""


RELAY = read(PKG / "RelayService.kt")
SESSION = read(PKG / "AssistSession.kt")
POLICY = read(PKG / "AssistPolicy.kt")
CLEANUP = read(PKG / "AssistSessionCleanupPolicy.kt")
MAIN = read(PKG / "MainActivity.kt")
CLIENT = read(ROOT / "muse_relay_assist.py")
INSTR = read(ROOT / "app/src/main/assets/muse_instructions.txt")

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# --- 1. Guia concluido encerra sozinho (RelayService) ---
guide_listener = RELAY[RELAY.index("private val guideListener"):]
guide_listener = guide_listener[:guide_listener.index("override fun onCreate")]
check("completed registra devolutiva de conclusao",
      'recordFeedback("done"' in guide_listener)
check("completed notifica conclusao",
      'notifyFeedback("Muse concluiu"' in guide_listener)
check("completed encerra a sessao automaticamente",
      'AssistSession.end("guide_completed")' in guide_listener)
# Ordem: evento ao Muse ANTES do fim (cliente ve completed e
# depois assist-ended, nao um fim sem explicacao).
check("evento completed sai antes do encerramento",
      'AssistSession.end("guide_completed")' in guide_listener
      and guide_listener.index("assist_guide_event")
      < guide_listener.index('AssistSession.end("guide_completed")'))
check("cancelled NAO encerra a sessao (Muse pode oferecer outro caminho)",
      guide_listener.count("AssistSession.end(") == 1)
check("resumo nomeia o fim pelo guia confirmado",
      '"guide_completed" ->' in SESSION
      and "confirmou que deu certo" in SESSION)

# --- 2. Nova sessao sem demora ---
check("cooldown entre sessoes zerado",
      "COOLDOWN_BETWEEN_SESSIONS_MS = 0L" in POLICY)
check("start nao recusa por cooldown zerado",
      "COOLDOWN_BETWEEN_SESSIONS_MS > 0" in SESSION
      or "cooldown" not in SESSION.split("fun start(")[0].split(
          "startLocked")[1])
check("confirmacao de resultado breve (8 s, nao 30 s)",
      "RESULT_VISIBLE_MS = 8_000L" in CLEANUP)
check("tocar na caixa de novo pedido dispensa a confirmacao",
      "dismissResultConfirmation" in MAIN)
check("caixa e Iniciar liberados sem sessao (sem espera artificial)",
      "goalInput.isEnabled = goalInputState.inputEnabled" in MAIN
      and "assistStartButton).visibility" in MAIN)

# --- 3. needs_tap nao encerra cedo ---
feedback_block = RELAY[RELAY.index('if (action == "assist_feedback")'):]
feedback_block = feedback_block[:feedback_block.index(
    'if (action == "assist_guide")')]
check("feedback so encerra se terminal (needs_tap aguarda)",
      "if (decision.terminal)" in feedback_block)

# --- 4. Instrucoes v14 ---
check("instrucoes v14 no arquivo e no envio",
      "Muse Bridge v14" in INSTR
      and 'put("version", 14)' in RELAY)
check("instrucoes: guia concluido encerra sozinho, sem done depois",
      "encerra a sessão automaticamente" in INSTR
      and "NÃO envie assist_feedback done" in INSTR)

# --- 5. Cliente: guia concluido = sucesso limpo ---
sys.path.insert(0, str(ROOT))
import muse_relay_assist as client  # noqa: E402


class FakeConn:
    """Conexao falsa: entrega objetos enfileirados, grava envios."""

    def __init__(self, incoming):
        self.incoming = list(incoming)
        self.sent = []
        self._recv_timeout_s = 30.0

    def send(self, obj):
        self.sent.append(obj)

    def recv_obj(self):
        if self.incoming:
            return self.incoming.pop(0)
        raise TimeoutError("sem frame")


def make_session(incoming):
    conn = FakeConn(incoming)
    session = client.AssistSession(
        conn, "ab" * 16, "objetivo", 900, "token-de-teste",
        next_seq=1)
    return conn, session


# Evento completed durante a espera de uma resposta: marca a
# sessao como concluida e o assist-ended seguinte e sucesso.
conn, session = make_session([
    {"cmd": "assist_guide_event", "event": "completed",
     "index": 2, "total": 3},
    {"cmd": "assist-ended", "reason": "guide_completed"},
])
buf = io.StringIO()
with redirect_stdout(buf):
    rc = client._run_one(session, {"cmd": "assist_speak",
                                   "text": "Pronto!"})
check("cliente: completed + assist-ended = sucesso (exit 0)",
      rc == 0 and session.guide_completed)
check("cliente: imprime a conclusao do guia",
      "Guia conclu" in buf.getvalue())

# Depois de concluido, done/speak tardios nao sao enviados.
conn2, session2 = make_session([])
session2.guide_completed = True
buf = io.StringIO()
with redirect_stdout(buf):
    rc = client._run_one(
        session2, {"cmd": "assist_feedback", "status": "done",
                   "message": "Pronto"})
check("cliente: done tardio nao enviado, sucesso sem duplicar",
      rc == 0 and conn2.sent == [])

# Interativo: completed chega sem comando pendente (poll de
# eventos) e o cliente encerra limpo sem esperar stdin.
conn3, session3 = make_session([
    {"cmd": "assist_guide_event", "event": "advanced",
     "index": 1, "total": 3},
    {"cmd": "assist_guide_event", "event": "completed",
     "index": 2, "total": 3},
    {"cmd": "assist-ended", "reason": "guide_completed"},
])
old_stdin = sys.stdin


class BlockingStdin:
    """stdin aberto sem linhas (pipe do processo pai): o leitor
    fica esperando e quem fecha e o evento completed."""

    def __iter__(self):
        import time as _time
        while True:
            _time.sleep(60)
            yield ""


sys.stdin = BlockingStdin()
try:
    buf = io.StringIO()
    with redirect_stdout(buf):
        rc = client.run_interactive(session3)
finally:
    sys.stdin = old_stdin
check("cliente interativo: completed encerra limpo (exit 0)",
      rc == 0 and session3.guide_completed
      and "Guia conclu" in buf.getvalue())

failed = [n for n, ok in checks if not ok]
print("\n%d/%d PASS" % (len(checks) - len(failed), len(checks)))
sys.exit(1 if failed else 0)
