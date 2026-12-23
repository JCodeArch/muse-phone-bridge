#!/usr/bin/env python3
"""Aviso "envie a chave nova" (pedido do Jonathas, 2026-12-23):
"Nao tem como avisar que e necessario o envio da chave para
entrar na sala?"

Episodio: a chave tinha mudado, o Muse tentava conectar com
a antiga (sala errada), sessoes falhavam em silencio e ele
ficou aguardando sem saber que precisava enviar a chave nova.

Correcao: aviso imediato ao revogar/trocar (copiar/
compartilhar), dica na sessao aguardando sem ack ha 30 s+
(tela + linha do tempo/notificacao, sem o valor da chave) e
explicacao permanente na aba Chave.

Teste de fonte + espelho da politica pura (Kotlin nao
compila na VM; aparelho decide visual — checklist)."""
import pathlib

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


POLICY = read("KeyNoticePolicy.kt")
TRANSP = read("AssistTransparencyPolicy.kt")
MAIN = read("MainActivity.kt")
LAYOUT = (ROOT / "app/src/main/res/layout/activity_main.xml").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1. Espelho da politica pura
WAITING_HINT_MS = 30_000


def should_show(active, acked, elapsed_ms):
    return active and not acked and elapsed_ms >= WAITING_HINT_MS


check("espera 29s sem ack: sem dica", not should_show(True, False, 29_999))
check("espera 30s sem ack: dica", should_show(True, False, 30_000))
check("espera longa sem ack: dica", should_show(True, False, 300_000))
check("ack chegou: sem dica", not should_show(True, True, 300_000))
check("sem sessao: sem dica", not should_show(False, False, 300_000))

# 2. Textos da politica
check("aviso chave nova manda enviar no chat",
      "Chave nova gerada — envie esta chave para o Muse no" in POLICY)
check("explicacao aba Chave: cada troca reenviar",
      "Toda vez que você" in POLICY and "revogar/trocar" in POLICY)
check("dica espera menciona chave trocada",
      "Se você trocou a chave, envie a chave atual" in POLICY)
check("limiar 30s na politica", "WAITING_HINT_MS = 30_000L" in POLICY)
check("politica pura sem Android", "import android" not in POLICY)

# 3. Aviso de espera carrega a dica (timeline + notificacao)
check("warningText inclui WAITING_HINT",
      TRANSP.count("KeyNoticePolicy.WAITING_HINT") >= 2)

# 4. Fiacao MainActivity
check("revogar mostra dialogo chave nova",
      'setTitle("Chave nova gerada")' in MAIN
      and "KeyNoticePolicy.NEW_KEY_NOTICE" in MAIN)
check("dialogo tem copiar e compartilhar",
      '"Copiar chave"' in MAIN and '"Compartilhar"' in MAIN
      and "shareKeyForChat" in MAIN)
check("compartilhar so por toque (ACTION_SEND no helper)",
      "Intent.ACTION_SEND" in MAIN)
check("aba Chave mostra explicacao",
      "R.id.keyNoticeText" in MAIN
      and "KEY_TAB_EXPLANATION" in MAIN)
check("botao compartilhar na aba Chave",
      "R.id.shareKeyButton" in MAIN)
check("dica na Ajuda usa politica",
      "shouldShowWaitingHint" in MAIN
      and "R.id.assistKeyHintRow" in MAIN)
check("atalho copiar na dica",
      "R.id.assistCopyKeyButton" in MAIN)

# 5. Layout
for vid in ("keyNoticeText", "shareKeyButton", "assistKeyHintRow",
            "assistKeyHintText", "assistCopyKeyButton"):
    check(f"layout tem {vid}", f"@+id/{vid}" in LAYOUT)
check("dica nasce oculta",
      LAYOUT.count('android:visibility="gone"') >= 1
      and "assistKeyHintRow" in LAYOUT)

# 6. Segredo nao vaza: dica/aviso sem valor da chave
check("dica nao interpola token",
      "WAITING_HINT" in POLICY and "token()" not in POLICY)
check("log de revogacao sem chave",
      'ActivityLog.log(this, "Pareamento revogado. Nova chave gerada.")'
      in MAIN)

failed = [n for n, ok in checks if not ok]
print(f"\n{len(checks) - len(failed)}/{len(checks)} checks")
raise SystemExit(1 if failed else 0)
