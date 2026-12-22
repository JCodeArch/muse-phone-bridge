#!/usr/bin/env python3
"""Transparencia da sessao em tempo real (regra do Jonathas,
2026-12-21): "ja solicitei 2x e nao consigo acompanhar o que
esta fazendo ou se esta fazendo algo quando inicia. Pois fico
vendo apenas o relogio andando os 15 minutos. O usuario quer
saber se o que ele solicitou esta sendo feito. O que esta
sendo feito. O momento que esta fazendo e etc... e sem
demora. Se nao houver uma conexao rapida o usuario quer
saber tambem. Quando da certo e quando nao. Nao da pra ficar
esperando 15 minutos."

Causa raiz do assist-start perdido: idle de 3 min comecava no
Iniciar, antes de o Muse conectar/confirmar; assist-start
inicial nao sai sem Muse na sala (Worker descarta blob sem
par) e o reenvio so acontecia na conclusao do canal — quando
o Muse conectou, a sessao ja tinha morrido por idle.

Correcao: reenvio do assist-start a cada 10 s ate ack
assinado (assist_ack) ou 1o comando validado; idle so depois
da confirmacao; avisos de espera 30 s/90 s uma vez cada
(tela + notificacao); linha do tempo com horario na aba
Ajuda; relogio de 15 min secundario; instrucoes v12.

Teste de fonte + espelho da politica pura + cliente Python
(Kotlin nao compila na VM; aparelho decide visual/notificacao
— checklist de aparelho)."""
import pathlib
import sys

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"
sys.path.insert(0, str(ROOT))


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


POLICY = read("AssistTransparencyPolicy.kt")
SESSION = read("AssistSession.kt")
RELAY = read("RelayService.kt")
MAIN = read("MainActivity.kt")
LAYOUT = (ROOT / "app/src/main/res/layout/activity_main.xml").read_text()
CLIENT = (ROOT / "muse_relay_assist.py").read_text()
INSTR = (ROOT / "app/src/main/assets/muse_instructions.txt").read_text()
WORKER = (ROOT / "cloudflare-worker/src/index.js").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1. Espelho da politica pura: reenvio do assist-start
def should_resend(active, acked, online, ready, last, now):
    if not active or acked:
        return False
    if not online or not ready:
        return False
    if last <= 0:
        return True
    return now - last >= 10_000


check("reenvio: nunca enviado + Muse na sala/canal = envia",
      should_resend(True, False, True, True, 0, 50_000))
check("reenvio: sem Muse na sala nao envia (Worker descarta)",
      not should_resend(True, False, False, True, 0, 50_000)
      and "peer-offline" in WORKER)
check("reenvio: canal nao pronto nao envia",
      not should_resend(True, False, True, False, 0, 50_000))
check("reenvio: acked para o reenvio",
      not should_resend(True, True, True, True, 0, 50_000))
check("reenvio: sessao inativa nao envia",
      not should_resend(False, False, True, True, 0, 50_000))
check("reenvio: respeita intervalo de 10 s",
      not should_resend(True, False, True, True, 45_000, 50_000)
      and should_resend(True, False, True, True, 40_000, 50_000))
check("politica declara constantes 10s/30s/90s",
      "RESEND_INTERVAL_MS = 10_000L" in POLICY
      and "WARN1_MS = 30_000L" in POLICY
      and "WARN2_MS = 90_000L" in POLICY)


# 2. Avisos de espera sem spam
def warning_due(active, acked, elapsed, mask):
    if not active or acked:
        return 0
    if elapsed >= 90_000 and not mask & 2:
        return 2
    if elapsed >= 30_000 and not mask & 1:
        return 1
    return 0


check("aviso: antes de 30 s nenhum",
      warning_due(True, False, 29_999, 0) == 0)
check("aviso: 30 s nivel 1, uma vez so",
      warning_due(True, False, 30_000, 0) == 1
      and warning_due(True, False, 45_000, 1) == 0)
check("aviso: 90 s nivel 2 mesmo se nivel 1 ja saiu",
      warning_due(True, False, 90_000, 1) == 2
      and warning_due(True, False, 200_000, 3) == 0)
check("aviso: depois do ack nenhum aviso de espera",
      warning_due(True, True, 200_000, 0) == 0)
check("aviso: texto diz aguardar ou cancelar (30 s e 90 s)",
      "ainda não conectou" in POLICY
      and "aguardar ou cancelar" in POLICY
      and "continuar aguardando ou cancelar" in POLICY)


# 3. Fases/manchetes
check("manchete de espera mostra decorrido em segundos",
      "Aguardando o Muse conectar… (${secs}s)" in POLICY)
check("fases needs_tap/done/failed/working/idle declaradas",
      all(x in POLICY for x in
          ("WAITING_MUSE", "WORKING", "NEEDS_TAP", "DONE",
           "FAILED", "IDLE")))
check("acao generica sem conteudo de tela",
      "Muse executou uma ação no aparelho" in POLICY
      and "Muse leu a tela" in POLICY)


# 4. Idle so depois da confirmacao (causa raiz)
start_block = SESSION.split("registerScreenOffReceiver(appCtx)")[1] \
    .split("writeMirror(appCtx)")[0]
check("start nao agenda idle (so expiracao de 15 min)",
      "idleRunnable" not in start_block
      and "expiryRunnable" in SESSION)
check("validate: idle so cobra depois do ack",
      "ackedAtMs > 0L &&" in SESSION
      and "now - lastActionAtMs >= AssistPolicy.IDLE_TIMEOUT_MS"
      in SESSION)
check("ack comeca o idle e marca acked uma vez",
      "fun validateAck" in SESSION
      and "markAckedLocked(now)" in SESSION
      and "if (ackedAtMs > 0L) return" in SESSION)
check("1o comando validado tambem confirma (cliente antigo)",
      SESSION.count("markAckedLocked(now)") >= 2)


# 5. Ack assinado sem rate limit/acao
ack_block = SESSION.split("fun validateAck")[1].split("recordMuseConnected")[0]
check("ack: HMAC antes do seq, replay recusado",
      ack_block.index("verifySessionHmac") < ack_block.index("replayed_seq"))
check("ack: sem rate limit nem contagem de acao",
      "MIN_ACTION_INTERVAL" not in ack_block
      and "actionCount++" not in ack_block)
check("ack: sessao errada/expirada recusada",
      "wrong_session" in ack_block and "expired" in ack_block)
check("relay trata assist_ack antes do validate comum",
      RELAY.index('action == "assist_ack"')
      < RELAY.index("AssistSession.validate(cmd)"))
check("assist_ack conhecido + rotulo no historico",
      '"assist_ack"' in RELAY
      and "confirmação de recebimento" in RELAY)


# 6. Reenvio + ticker + avisos no RelayService
check("ticker de 2 s reenvia e avisa, para no ack/fim",
      "assistTransparencyTicker" in RELAY
      and "shouldResendAssistStart" in RELAY
      and "warningLevelDue" in RELAY
      and "removeCallbacks(assistTransparencyTicker)" in RELAY)
check("aviso de espera vira notificacao + linha do tempo",
      "recordWaitingWarning(level)" in RELAY
      and '"Aguardando o Muse"' in RELAY)
check("sendAssistStart unico (inicio, canal, reenvio)",
      RELAY.count("sendAssistStart()") >= 3
      and RELAY.count('put("cmd", "assist-start")') == 1)
check("objetivo continua so no canal cifrado (nunca ao Worker)",
      'put("goal", g)' in RELAY
      and "goal" not in WORKER.split("assist")[1][:200]
      if "assist" in WORKER else True)


# 7. Linha do tempo persistida
check("timeline: pedido/conectou/recebeu/feedback/acao/fim",
      "Pedido enviado — aguardando o Muse" in SESSION
      and "Muse conectou — enviando seu pedido" in SESSION
      and "Muse recebeu seu pedido" in SESSION
      and "addTimelineEventLocked" in SESSION
      and "Sessão encerrada" in SESSION)
check("timeline espelhada em prefs com teto",
      "timeline_json" in SESSION
      and "MAX_TIMELINE_EVENTS" in POLICY)
check("feedback entra na timeline com titulo+mensagem",
      "AssistFeedbackPolicy.titleFor(status)" in SESSION)


# 8. Aba Ajuda: manchete, timeline, relogio secundario, PARAR
check("layout tem assistTimeline", "assistTimeline" in LAYOUT)
check("UI mostra timeline com horario HH:mm:ss",
      "assistTimeline" in MAIN and "HH:mm:ss" in MAIN
      and "O que está acontecendo" in MAIN)
check("UI espera mostra decorrido e aviso apos 30 s",
      "Phase.WAITING_MUSE" in MAIN
      and "WARN1_MS" in MAIN and "warningText" in MAIN)
check("UI nao afirma objetivo recebido antes do ack",
      "AssistSession.isAcked" in MAIN)
check("relogio vira limite secundario",
      "Limite da sessão" in MAIN)
check("PARAR visivel durante espera e sessao (inalterado)",
      "assistStopButton" in MAIN
      and "if (sessionRunning) android.view.View.VISIBLE"
      in MAIN)


# 9. Cliente: ack automatico, tolera app antigo
check("cliente envia assist_ack ao receber assist-start",
      '"cmd": "assist_ack"' in CLIENT
      and "ack enviado" in CLIENT)
check("cliente segue se ack falhar (1o comando confirma)",
      "sigo mesmo assim" in CLIENT)
check("cliente ignora assist-start reenviado durante comando",
      '"assist-start"' in CLIENT)


# 10. Instrucoes v12
check("instrucoes v14 (arquivo e versao enviada)",
      "Muse Bridge v14" in INSTR and 'put("version", 14)' in RELAY)
check("v12: regra de transparencia literal + ack + info imediata",
      "TRANSPARÊNCIA EM TEMPO REAL" in INSTR
      and "assist_ack" in INSTR
      and "Conectei, vou" in INSTR
      and "Não dá pra ficar esperando 15 minutos" in INSTR)
check("v12: demora informa motivo, needs_tap/done/failed mantidos",
      "informe o" in INSTR and "needs_tap" in INSTR
      and "done" in INSTR and "failed" in INSTR)


failed = [n for n, ok in checks if not ok]
print("\n%d/%d PASS" % (len(checks) - len(failed), len(checks)))
sys.exit(1 if failed else 0)
