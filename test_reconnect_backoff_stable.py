#!/usr/bin/env python3
"""Loop de re-handshake E2E de 2026-12-23 (app): o backoff de
reconexão era zerado no hello-ok, então um socket que conectava e
caía em seguida reconectava a cada 5 s para sempre — cada ciclo um
CryptoChannel novo, uma época E2E nova e um re-handshake no Muse
(dezenas em sequência, comandos se perdendo a cada troca).

Correção: o reset do backoff só acontece após 60 s de conexão
estável (scheduleReconnectBackoffReset), cancelado se o socket
cair antes. Reconectar manual e volta de rede continuam zerando
na hora. O lado do cliente (tempestade de épocas) é coberto por
test_e2e_rehandshake.py caso 5.

Teste de fonte (Kotlin não compila na VM).
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).parent
RELAY = (ROOT / "app/src/main/java/com/jonathas/musebridge/"
         "RelayService.kt").read_text()

checks = []


def check(name, ok):
    checks.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name)


check("constante de estabilidade de 60 s existe",
      "RECONNECT_STABLE_RESET_MS = 60_000L" in RELAY)
connected = re.search(
    r'status == "connected" -> \{(.*?)\n                    \}',
    RELAY, re.S)
check("hello-ok NÃO zera o backoff",
      bool(connected)
      and "resetAttempt = true" not in connected.group(1))
check("hello-ok agenda o reset após estabilidade",
      bool(connected)
      and "scheduleReconnectBackoffReset(clientRef)"
      in connected.group(1))
check("reset agendado confere identidade e conexão viva",
      bool(re.search(
          r"scheduleReconnectBackoffReset.*?relayClient === client"
          r" && serverConnected.*?reconnectAttempt = 0",
          RELAY, re.S)))
disconnected = re.search(
    r'status\.startsWith\("disconnected"\).*?\n                    \}',
    RELAY, re.S)
check("queda cancela o reset agendado",
      bool(disconnected)
      and "cancelReconnectBackoffReset()" in disconnected.group(0))
# Manual/rede: os dois resets imediatos legítimos continuam.
check("Reconectar manual e volta de rede ainda zeram na hora",
      RELAY.count("cancelScheduledReconnect(resetAttempt = true)") == 2)
check("backoff continua 5 s x tentativa, teto 30 s",
      "minOf(30_000L, 5_000L * reconnectAttempt)" in RELAY)

ok = all(c for _, c in checks)
print("RESULTADO:", "PASS" if ok else "FAIL")
sys.exit(0 if ok else 1)
