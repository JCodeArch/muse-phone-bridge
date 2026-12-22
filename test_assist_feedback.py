#!/usr/bin/env python3
"""Fechamento visivel da sessao (regras do Jonathas, 2026-12-20):

1. "Ao inves de deixar o usuario la esperando. Voce fazer uma
   devolutiva informando. E nao deixar la e nao fazer nada"
2. "Se o comando nao pode ser executado, devolva uma mensagem
   amigavel ao usuario"
3. "O app tem que receber uma notificacao e limpar o caixa
   de pedido"

Comando assist_feedback (info/needs_tap/done/failed) no envelope
assinado da sessao: notificacao + aba Ajuda; done/failed encerram
(moldura some, caixa limpa/reabilitada, inclusive via flag
persistente goal_box_clear_pending). Inclui a investigacao do
watch_id que mudava a cada instalacao: ID derivado do ANDROID_ID
(sobrevive a instalacao limpa) + epoca de rotacao.

Teste de fonte + espelho das politicas puras + cliente Python
(Kotlin nao compila na VM; aparelho decide notificacao/visual —
checklist de aparelho)."""
import hashlib
import pathlib
import re
import sys
import uuid

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"
sys.path.insert(0, str(ROOT))


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


POLICY = read("AssistFeedbackPolicy.kt")
SESSION = read("AssistSession.kt")
RELAY = read("RelayService.kt")
MAIN = read("MainActivity.kt")
WATCH = read("WatchId.kt")
CLIENT = (ROOT / "muse_relay_assist.py").read_text()
INSTR = (ROOT / "app/src/main/assets/muse_instructions.txt").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1. Politica pura: tabela-verdade espelhada
def resolve(status, message):
    status = status.strip().lower()
    if status not in ("info", "needs_tap", "done", "failed"):
        return None
    msg = re.sub(r"[\s\x00-\x1f\x7f]+", " ", message).strip()
    if len(msg) > 280:
        msg = msg[:279].rstrip() + "…"
    if not msg:
        return None
    return {"status": status, "message": msg,
            "terminal": status in ("done", "failed")}


check("info: progresso, sessao continua",
      resolve("info", "Recebi o pedido, vou abrir a tela.")
      == {"status": "info",
          "message": "Recebi o pedido, vou abrir a tela.",
          "terminal": False})
check("needs_tap: aguarda toque, sessao continua",
      resolve("needs_tap", "Toque no interruptor dos dados moveis.")
      ["terminal"] is False)
check("done: terminal (encerra, moldura some, caixa limpa)",
      resolve("done", "Lanterna acesa.")["terminal"] is True)
check("failed: terminal com motivo amigavel",
      resolve("failed", "Nao consegui: tela bloqueada.")["terminal"]
      is True)
check("status desconhecido recusado",
      resolve("ok", "oi") is None and resolve("", "oi") is None)
check("mensagem vazia/so espacos recusada",
      resolve("done", "   \n\t ") is None)
check("sanitiza controles e quebras de linha",
      resolve("info", "linha1\nlinha2\x00\x07  fim")["message"]
      == "linha1 linha2 fim")
longa = resolve("done", "a" * 400)["message"]
check("teto de 280 caracteres com reticencias",
      len(longa) == 280 and longa.endswith("…"))
check("politica Kotlin espelha statuses/terminal/teto",
      'setOf("info", "needs_tap", "done", "failed")' in POLICY
      and 'status == "done" || status == "failed"' in POLICY
      and "MAX_MESSAGE_CHARS = 280" in POLICY)
check("politica pura, sem Android",
      "import android" not in POLICY)
check("titulos por status",
      all(s in POLICY for s in (
          "Muse concluiu", "Muse não conseguiu",
          "Muse precisa do seu toque", "Muse está trabalhando")))

# 2. Fiacao no RelayService: envelope validado, notificacao, fim
check("assist_feedback conhecido (nao cai em unknown_action)",
      '"assist_feedback", "assist_ack", "assist_end"' in RELAY)
branch = RELAY.split('if (action == "assist_feedback")', 1)[1] \
    .split("// 2. Tela desbloqueada", 1)[0]
check("devolutiva depois do validate (sessao+HMAC+seq)",
      RELAY.index("AssistSession.validate(cmd)")
      < RELAY.index('if (action == "assist_feedback")'))
check("devolutiva antes da checagem de tela (tela travada avisa)",
      RELAY.index('if (action == "assist_feedback")')
      < RELAY.index("AssistSession.isUnlocked(this)"))
check("invalida recusa sem tocar na sessao",
      'refuse("action_blocked", "invalid_feedback")' in branch)
check("registra, audita, historico e notifica",
      "AssistSession.recordFeedback" in branch
      and "AssistAuditLog.log" in branch
      and "notifyFeedback(decision.title, decision.message)" in branch)
check("resposta ok/status/terminal/next_seq",
      'put("terminal", decision.terminal)' in branch
      and 'put("next_seq", AssistSession.nextSeq())' in branch)
check("terminal encerra depois da resposta (muse_done/muse_failed)",
      branch.index("sendBlobJson") < branch.index("AssistSession.end(")
      and '"muse_done"' in branch and '"muse_failed"' in branch)
check("notificacao: canal alerts, ID proprio, BigText, autoCancel",
      'museNotification("bridge_alerts")' in RELAY
      and "Notification.BigTextStyle()" in RELAY
      and "notifyFeedback" in RELAY)
check("toque na notificacao abre aba Ajuda (open_tab)",
      'putExtra("open_tab", "ajuda")' in RELAY
      and 'handleOpenTabIntent' in MAIN
      and "onNewIntent" in MAIN and "showSection(4)" in MAIN)
check("rotulo no historico sem texto cru do peer",
      '"assist_feedback" -> "devolutiva da sessão (assistência)"'
      in RELAY)

# 3. Sessao: registro, resumo com devolutiva, limpeza pendente
check("recordFeedback grava no espelho da aba Ajuda",
      "fun recordFeedback" in SESSION
      and "last_feedback_message" in SESSION
      and "last_feedback_session" in SESSION)
check("start limpa devolutiva anterior e flag de limpeza",
      SESSION.count('remove("last_feedback_message")') >= 1
      and 'remove("goal_box_clear_pending")' in SESSION)
check("fim grava goal_box_clear_pending (limpar caixa sempre)",
      'putBoolean("goal_box_clear_pending", true)' in SESSION)
check("resumo da ultima sessao inclui a devolutiva",
      "summary +=" in SESSION and "titleFor" in SESSION)
check("motivos muse_done/muse_failed em pt-BR",
      '"muse_done" -> "concluída pelo Muse"' in SESSION
      and '"muse_failed" -> "o Muse não conseguiu concluir"'
      in SESSION)
check("UI consome a limpeza pendente uma vez, fora da sessao",
      "goal_box_clear_pending" in MAIN
      and 'remove("goal_box_clear_pending")' in MAIN)
check("UI mostra devolutiva da sessao atual no detalhe",
      "last_feedback_session" in MAIN
      and "AssistSession.sessionId" in MAIN)
check("moldura some no fim (listener existente intacto)",
      "controlFrame.hide()" in read("MuseAssistService.kt"))

# 4. Cliente Python
import muse_relay_assist as client  # noqa: E402

check("cliente: feedback done monta assist_feedback",
      client.parse_command(["feedback", "done", "Lanterna", "acesa."])
      == {"cmd": "assist_feedback", "status": "done",
          "message": "Lanterna acesa."})
check("cliente: needs_tap aceito",
      client.parse_command(
          ["feedback", "needs_tap", "Toque", "no", "interruptor."])
      ["status"] == "needs_tap")
for bad in (["feedback"], ["feedback", "done"],
            ["feedback", "ok", "oi"],
            ["feedback", "done", "a" * 281]):
    try:
        client.parse_command(bad)
        ok = False
    except ValueError:
        ok = True
    check("cliente recusa %r" % (bad[:2],), ok)
check("cliente: teto espelha o app (280)",
      client.MAX_FEEDBACK_CHARS == 280)
check("cliente: resposta terminal explica fechamento",
      "caixa de pedido fica limpa" in CLIENT)
check("cliente: terminal nao diz 'sessao continua'",
      "terminal_feedback" in CLIENT)

# 5. Instrucoes v11 com as tres regras
check("instrucoes v12 (arquivo e versao enviada)",
      "Muse Bridge v12" in INSTR and 'put("version", 12)' in RELAY)
check("regra 1: devolutiva, nunca silencio",
      "NUNCA DEIXE O JONATHAS ESPERANDO EM SILÊNCIO" in INSTR)
check("regra 2: impossivel = mensagem amigavel + needs_tap",
      "MENSAGEM AMIGÁVEL" in INSTR and "needs_tap" in INSTR)
check("regra 3: done/failed notifica, encerra e limpa a caixa",
      "assist_feedback status done ou failed" in INSTR
      and "caixa de" in INSTR and "limpa para um novo pedido" in INSTR)

# 6. watch_id estavel entre instalacoes limpas
def derive(android_id, epoch):
    h = hashlib.sha256(
        ("muse-bridge-watch-v1:%d:%s" % (epoch, android_id)).encode()
    ).digest()
    b = bytearray(h[:16])
    b[6] = (b[6] & 0x0F) | 0x40
    b[8] = (b[8] & 0x3F) | 0x80
    return str(uuid.UUID(bytes=bytes(b)))


check("derivacao deterministica (mesmo aparelho, mesmo ID)",
      derive("abc123", 0) == derive("abc123", 0))
check("rotacao (epoca+1) muda o ID",
      derive("abc123", 0) != derive("abc123", 1))
check("aparelhos diferentes, IDs diferentes",
      derive("abc123", 0) != derive("def456", 0))
check("formato UUID v4",
      uuid.UUID(derive("abc123", 0)).version == 4)
check("Kotlin deriva do ANDROID_ID com dominio e epoca",
      "Settings.Secure.ANDROID_ID" in WATCH
      and '"muse-bridge-watch-v1"' in WATCH
      and "EPOCH_KEY" in WATCH)
check("ANDROID_ID defeituoso conhecido recusado (fallback)",
      "9774d56d682e549c" in WATCH and "storedRandomId" in WATCH)
check("epoca e fallback com commit() (sobrevive a kill)",
      WATCH.count(".commit()") >= 3 and ".apply()" not in WATCH)
check("causa documentada: dados apagados, nao instalacao por cima",
      "desinstalar antes de instalar" in WATCH)
check("limite declarado: instalacao limpa pos-rotacao volta epoca 0",
      "volta à época 0" in WATCH)
check("pareamento intacto (watch nao e credencial)",
      "nunca foi credencial" in WATCH)

failed = [n for n, ok in checks if not ok]
print("\nRESULTADO: %s (%d/%d checks)" % (
    "PASS" if not failed else "FAIL " + ", ".join(failed),
    len(checks) - len(failed), len(checks)))
sys.exit(1 if failed else 0)
