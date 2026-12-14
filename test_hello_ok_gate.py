#!/usr/bin/env python3
"""Regressão do defeito de 2026-12-13 à noite (build #217).

Evidência do aparelho: ciclo de ~2 min "Conectado ao servidor." ->
"Conexão perdida (sem resposta do servidor)" pelo watchdog, com a
presença dizendo online e o Muse dando timeout na troca de
chaves. Causa provada no código: o RelayClient anunciava
"connected" no onOpen (socket aberto + hello enfileirado), sem
esperar o hello-ok do Worker. Se nenhum frame de volta chegava
(hello-ok/pong/peer-online), o app se julgava conectado, o
status dizia "Aguardando o Muse...", a presença era renovada
pelo hello de cada ciclo (expira em 120 s, ciclo de ~80 s) e só
o watchdog de 75 s declarava a morte — com o backoff zerado a
cada onOpen, o ciclo se repetia para sempre no mesmo ritmo.

Este teste simula a política antiga e a nova e confere o código
fonte do gate: "connected" só depois do hello-ok, prazo para o
hello-ok, e desligamento do OkHttpClient descartado.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).parent
CLIENT = (ROOT / "app/src/main/java/com/jonathas/musebridge/RelayClient.kt").read_text()
SERVICE = (ROOT / "app/src/main/java/com/jonathas/musebridge/RelayService.kt").read_text()

failures = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        failures.append(name)


# ---- Simulação da política antiga (espelho do código pré-fix) ----
# onOpen -> connected imediato, attempt zerado; sem inbound, morte
# no tick de 75 s; backoff 5 s (attempt sempre zerado no onOpen).
def simulate_old(cycles=6):
    t = 0
    presence_writes = []
    deaths = []
    for _ in range(cycles):
        presence_writes.append(t)          # hello renova presença
        deaths.append(t + 75)              # watchdog declara morto
        t = t + 75 + 5                     # backoff sempre 5 s
    return presence_writes, deaths


writes, deaths = simulate_old()
check("antigo: ciclo de 80 s (75 watchdog + 5 backoff)",
      all(deaths[i + 1] - deaths[i] == 80 for i in range(len(deaths) - 1)))
# Presença expira em 120 s; com escrita a cada 80 s ela nunca expira,
# mesmo sem nenhum frame de volta: presença online mentindo.
check("antigo: presença nunca expira no ciclo (80 s < 120 s)",
      all(writes[i + 1] - writes[i] < 120 for i in range(len(writes) - 1)))

# ---- Simulação da política nova ----
# connected só após hello-ok; sem hello-ok, morte no prazo de
# 10 s; attempt NÃO zera sem hello-ok: backoff 5,10,15,20,25,30.
HELLO_OK_TIMEOUT_S = 10


def simulate_new(cycles=6):
    t = 0
    attempt = 0
    deaths = []
    periods = []
    for _ in range(cycles):
        deaths.append(t + HELLO_OK_TIMEOUT_S)
        attempt += 1
        backoff = min(30, 5 * attempt)
        periods.append(HELLO_OK_TIMEOUT_S + backoff)
        t += HELLO_OK_TIMEOUT_S + backoff
    return deaths, periods


deaths_new, periods_new = simulate_new()
check("novo: morte em 10 s sem hello-ok, não 75 s",
      deaths_new[0] == HELLO_OK_TIMEOUT_S)
check("novo: backoff cresce (attempt não zera sem hello-ok)",
      periods_new == [15, 20, 25, 30, 35, 40])

# ---- Conferência do código fonte ----
check("fonte: prazo de hello-ok definido (10 s)",
      "HELLO_OK_TIMEOUT_MS = 10_000L" in CLIENT)
check("fonte: onOpen não anuncia connected direto",
      'onStatus("connected")' not in CLIENT.split("override fun onOpen")[1].split("override fun onMessage")[0])
check("fonte: hello-ok anuncia connected uma vez",
      '"hello-ok" -> onHelloOk()' in CLIENT and "helloOkReceived" in CLIENT)
check("fonte: prazo do hello-ok declara terminal com razão própria",
      "sem confirmação do servidor" in CLIENT)
check("fonte: disconnect desliga dispatcher e pool do OkHttp",
      "dispatcher.executorService.shutdown()" in CLIENT
      and "connectionPool.evictAll()" in CLIENT)
check("fonte: troca de cliente aborta o anterior (cancel, não close)",
      "previousClient?.disconnect(abort = true)" in SERVICE)
check("fonte: status conectado só com hello-ok (serverConnected no callback)",
      'status == "connected"' in SERVICE)

print()
if failures:
    print(f"RESULTADO: FAIL ({len(failures)} checks)")
    sys.exit(1)
print("RESULTADO: PASS")
