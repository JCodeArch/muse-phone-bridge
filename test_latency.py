#!/usr/bin/env python3
"""Latencia da sessao (pedido do Jonathas, 2026-12-24: "o tempo
de resposta tem que ser mais rapido").

Quick wins medidos: ritmo de acao 2 s -> 600 ms (app+cliente),
reenvio do assist-start 10 s -> 3 s com ticker de 500 ms e
primeiro ciclo imediato, dump sem nos vazios inertes, presenca
do Worker estrangulada (escrita so em mudanca de estado ou
1/min), watcher poll padrao 5 s -> 2 s e timestamps ponta a
ponta (pedido/sinal/Muse/ack/feedback) na timeline/Historico
e no cliente.

Espelho da politica pura + checagem de fiacao na fonte."""
import pathlib

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


LAT = read("LatencyPolicy.kt")
POLICY = read("AssistPolicy.kt")
TRANSP = read("AssistTransparencyPolicy.kt")
SESSION = read("AssistSession.kt")
RELAY = read("RelayService.kt")
DUMP = read("ScreenDump.kt")
WORKER = (ROOT / "cloudflare-worker/src/index.js").read_text()
CLIENT = (ROOT / "muse_relay_assist.py").read_text()
WATCH = (ROOT / "muse_relay_assist_watch.py").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# Espelho de LatencyPolicy.formatElapsed
def fmt(ms):
    if ms < 0:
        return "?"
    if ms < 1000:
        return "%dms" % ms
    if ms < 60000:
        t = ms // 100
        return "%d,%ds" % (t // 10, t % 10)
    s = ms // 1000
    return "%dmin%02ds" % (s // 60, s % 60)


check("format 850ms", fmt(850) == "850ms")
check("format 3,2s", fmt(3200) == "3,2s")
check("format 1min05s", fmt(65000) == "1min05s")
check("format negativo ?", fmt(-1) == "?")
check("policy tem formatElapsed e summary",
      "fun formatElapsed" in LAT and "fun summary" in LAT)
check("summary omite marcos ausentes (0)",
      "if (ackedAtMs > 0)" in LAT and "if (signalAtMs > 0)" in LAT)

# Ritmo de acao
check("app MIN_ACTION_INTERVAL 600ms",
      "MIN_ACTION_INTERVAL_MS = 600L" in POLICY)
check("cliente espacamento 0.65s", "wait = 0.65" in CLIENT)
check("teto de acoes mantido", "MAX_ACTIONS_PER_SESSION = 150" in POLICY)

# Reenvio/ticker
check("resend 3s", "RESEND_INTERVAL_MS = 3_000L" in TRANSP)
check("ticker 500ms", "handler.postDelayed(this, 500L)" in RELAY)
check("primeiro ciclo imediato",
      "handler.post(assistTransparencyTicker)" in RELAY)

# Timestamps
check("sessao marca sinal/muse/feedback",
      "recordSignalSent" in SESSION and "museConnectedAtMs" in SESSION
      and "firstFeedbackAtMs" in SESSION)
check("ack na timeline com decorrido",
      "após o pedido" in SESSION)
check("assist-start carrega requested_at_ms",
      '"requested_at_ms"' in RELAY)
check("historico registra latencia no ack",
      "latencySummary()" in RELAY)
check("cliente imprime latencia por comando",
      "[latencia]" in CLIENT and "pedido->assist-start" in CLIENT)

# Dump enxuto
check("dump pula no vazio inerte", "meaningful" in DUMP
      and "child.isClickable" in DUMP)

# Presenca estrangulada
check("worker throttle 60s",
      "PRESENCE_WRITE_THROTTLE_MS = 60_000" in WORKER)
check("worker max age 180s", "PRESENCE_MAX_AGE_MS = 180_000" in WORKER)
check("worker escreve em mudanca de estado",
      "last.online === online" in WORKER)

# Watcher
check("watcher poll padrao 2s", "wait_s, poll_s = 0.0, 2.0" in WATCH)
check("watcher documenta limite do hook",
      "platform hook" in WATCH)

failed = [n for n, ok in checks if not ok]
print("\n%d/%d" % (len(checks) - len(failed), len(checks)))
raise SystemExit(1 if failed else 0)
