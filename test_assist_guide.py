#!/usr/bin/env python3
"""Modo guiado + moldura so com Muse conectado + diagnostico do
action_blocked (2026-12-21 noite).

Evidencia: linha do tempo funcionou, objetivo "pode ativar o
modo desenvolvedor?", mas speak, settings about e o feedback
failed retornaram action_blocked; sessao ficou aberta em
needs_tap. Causa provada no codigo: rate limit de 1 acao/2 s
(AssistPolicy.MIN_ACTION_INTERVAL_MS) aplicado a TODOS os
comandos em AssistSession.validate, inclusive feedback/fala.
Sequencia info(ok) -> speak(<2s, rate_limited) ->
settings(<2s do info, rate_limited) -> needs_tap(ok, minutos
depois no relogio da sessao) -> failed(<2s, rate_limited).
Acessibilidade NAO era a causa: startLocked exigia
AssistBridge.isAlive() e a sessao comecou.

Correcoes: comunicacao (feedback/fala/guia/fim) isenta do rate
limit e do teto de acoes (teto proprio); cliente espacando
acoes; sessao pode comecar sem acessibilidade (guia/devolutiva/
fala funcionam, timeline avisa); device-info com modelo/
fabricante/Android/acessibilidade; assist_guide com cartao+
destaque (overlay de acessibilidade, sem permissao nova) e
degradacao notificacao+aba Ajuda; moldura fina discreta e SO
apos ack; instrucoes v14."""
import pathlib
import sys

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"
sys.path.insert(0, str(ROOT))


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


SESSION = read("AssistSession.kt")
RELAY = read("RelayService.kt")
SERVICE = read("MuseAssistService.kt")
FRAME = read("AssistControlFrame.kt")
GUIDE = read("AssistGuidePolicy.kt")
OVERLAY = read("AssistGuideOverlay.kt")
BRIDGE = read("AssistBridge.kt")
MAIN = read("MainActivity.kt")
LAYOUT = (ROOT / "app/src/main/res/layout/activity_main.xml").read_text()
CLIENT = (ROOT / "muse_relay_assist.py").read_text()
INSTR = (ROOT / "app/src/main/assets/muse_instructions.txt").read_text()

checks = []


def check(name, cond):
    checks.append((name, bool(cond)))


# --- Diagnostico: comunicacao isenta do rate limit ---
check("COMM_ACTIONS definido", "COMM_ACTIONS" in SESSION)
for a in ("assist_feedback", "assist_speak", "assist_guide",
          "assist_end"):
    check(f"{a} isento", f'"{a}"' in SESSION.split("COMM_ACTIONS")[1][:300])
check("rate limit so p/ nao-comunicacao",
      "val isComm = action0 in COMM_ACTIONS" in SESSION and
      SESSION.index("isComm") < SESSION.index('Err("action_blocked", "rate_limited")'))
check("comm nao atualiza lastActionExecutedAtMs",
      "commCount++" in SESSION and
      "lastActionExecutedAtMs = now" in SESSION.split("commCount++")[1][:200])
check("teto proprio de comunicacao", "MAX_COMM_PER_SESSION" in SESSION)
check("cliente espaca acoes 0.65s", "0.65 -" in CLIENT)
check("cliente mostra detail do erro", 'resp.get("detail")' in CLIENT)

# --- Sessao sem acessibilidade: guia, nao recusa ---
check("start nao recusa sem acessibilidade",
      'Failed("assist_service_not_enabled")' not in SESSION)
check("timeline avisa acessibilidade desligada",
      "Acessibilidade desligada: posso guiar, mas não" in SESSION)
check("aba Ajuda texto honesto",
      "posso guiar, mas não tocar por você" in MAIN)

# --- device-info identifica aparelho ---
for f in ("device_model", "device_manufacturer", "android_version",
          "accessibility_enabled"):
    check(f"device-info {f}", f'put("{f}"' in RELAY)

# --- Guia: politica/estado/overlay/degradacao ---
check("policy parse com tetos",
      "MAX_STEPS = 12" in GUIDE and "fun parse" in GUIDE)
check("passo com alvo/bounds/expect",
      "targetText" in GUIDE and "expectPackage" in GUIDE)
check("estado avanca/conclui/cancela",
      all(x in GUIDE for x in
          ('"completed"', '"cancelled"', '"advanced"')))
check("overlay cartao passo i de n",
      "Passo ${index + 1} de $total" in GUIDE and
      "Já fiz — próximo" in OVERLAY and "Cancelar guia" in OVERLAY)
check("destaque nao bloqueia toque",
      "FLAG_NOT_TOUCHABLE" in OVERLAY)
check("overlay sem permissao nova",
      "TYPE_ACCESSIBILITY_OVERLAY" in OVERLAY and
      "SYSTEM_ALERT_WINDOW" not in OVERLAY.replace(
          "SYSTEM_ALERT_WINDOW não é pedida", ""))
check("guia antes da checagem de tela no RelayService",
      RELAY.index('"assist_guide"') <
      RELAY.index("// 2. Tela desbloqueada"))
check("resposta declara overlay/acessibilidade",
      'put("overlay", overlay)' in RELAY)
check("evento do guia vai ao Muse",
      '"assist_guide_event"' in RELAY)
check("avanco automatico por pacote esperado",
      "AssistGuidePolicy.expects" in SERVICE)
check("alvo por texto na janela, sem senha",
      "findAccessibilityNodeInfosByText" in SERVICE and
      "node.isPassword" in SERVICE)
check("aba Ajuda botoes do guia (degradacao)",
      "assistGuideNextButton" in LAYOUT and
      "AssistGuideState.next()" in MAIN)
check("cliente guide + guide-json",
      '"assist_guide"' in CLIENT and "guide-json" in CLIENT)
check("cliente imprime eventos do guia",
      "assist_guide_event" in CLIENT)

# --- Moldura: so apos ack, discreta ---
check("moldura nao mostra no start",
      "controlFrame.show()" not in SERVICE.split(
          "onSessionStarted")[1].split("onSessionEnded")[0])
check("moldura no ack/1o comando",
      RELAY.count("AssistBridge.showControlFrame()") >= 2)
check("servico recriado so mostra se acked",
      "if (AssistSession.isAcked) controlFrame.show()" in SERVICE)
check("moldura fina sem fumaca exagerada",
      "Layer(3f, 235" in FRAME and "Layer(30f" not in FRAME)
check("moldura some no fim",
      "controlFrame.hide()" in SERVICE)

# --- Instrucoes v14 ---
check("instrucoes v14", "Muse Bridge v14" in INSTR)
check("relay envia versao 14", 'put("version", 14)' in RELAY)
check("regra do guia literal nas instrucoes",
      "guiar o caminho inteiro" in INSTR and
      "assist_guide" in INSTR and "device-info" in INSTR)

failed = [n for n, ok in checks if not ok]
for n, ok in checks:
    print(("PASS " if ok else "FAIL ") + n)
print(f"{len(checks) - len(failed)}/{len(checks)}")
sys.exit(1 if failed else 0)
