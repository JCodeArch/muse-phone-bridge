#!/usr/bin/env python3
"""Limpeza ao encerrar + microfone centralizado (Jonathas,
2026-12-22): "faltou remover o historico depois que encerra a
sessao... quando termina de resolver alguma coisa tem que
limpar tudo pra que uma nova sessao ocorra. E o icone do
microfone no botao esta descentralizado, quebrando para o lado
direito".

Causas: (1) timeline_json/last_summary persistiam e a UI
mostrava a linha do tempo da ultima sessao para sempre;
(2) icone como drawable composto de MaterialButton, que
desloca o icone. Correcao: AssistSessionCleanupPolicy (resultado
breve por 8 s, timeline so durante a sessao), espelho apagado
no fim e no start, ImageButton com src+scaleType center.

Teste de fonte + espelho da politica pura (Kotlin nao compila
na VM; aparelho decide o visual — checklist)."""
import pathlib
import sys

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(path):
    return path.read_text() if path.exists() else ""


POLICY = read(PKG / "AssistSessionCleanupPolicy.kt")
SESSION = read(PKG / "AssistSession.kt")
MAIN = read(PKG / "MainActivity.kt")
LAYOUT = read(ROOT / "app/src/main/res/layout/activity_main.xml")
BG = read(ROOT / "app/src/main/res/drawable/bg_mic_button.xml")

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# Espelho da politica pura
RESULT_VISIBLE_MS = 8_000


def show_result(now, last_end, running):
    if running or last_end <= 0:
        return False
    return 0 <= now - last_end <= RESULT_VISIBLE_MS


def show_timeline(running, count):
    return running and count > 0


check("resultado breve: dentro da janela aparece",
      show_result(97_000, 90_000, False))
check("resultado breve: depois da janela some (dia seguinte)",
      not show_result(90_000 + 86_400_000, 90_000, False))
check("resultado breve: nunca durante sessao nova",
      not show_result(97_000, 90_000, True))
check("resultado breve: sem fim registrado nao aparece",
      not show_result(100_000, 0, False))
check("timeline: so durante a sessao",
      show_timeline(True, 3) and not show_timeline(False, 3)
      and not show_timeline(True, 0))
check("politica Kotlin com janela de 8 s (sem demora p/ nova sessao)",
      "RESULT_VISIBLE_MS = 8_000L" in POLICY
      and "fun showResult" in POLICY and "fun showTimeline" in POLICY)

# Limpeza no fim (todos os caminhos passam por endLocked)
end = SESSION[SESSION.index("private fun endLocked"):]
check("fim limpa timeline em memoria", "timeline.clear()" in end)
for key in ("timeline_json", "acked_at", "last_feedback_status",
            "last_feedback_message", "last_feedback_at",
            "last_feedback_session"):
    check("fim apaga espelho " + key, '.remove("%s")' % key in end)
check("fim mantem confirmacao breve + flag da caixa",
      '"last_summary"' in end and '"last_end_at"' in end
      and '"goal_box_clear_pending"' in end)
check("Historico geral/auditoria fora da limpeza",
      "ActivityLog" not in end and "audit" not in end.lower())

# Nova sessao comeca limpa
start = SESSION[SESSION.index("fun startLocked")
                if "fun startLocked" in SESSION else 0:
                SESSION.index("fun start(context")]
check("start apaga confirmacao e espelho anteriores",
      '.remove("last_summary")' in start
      and '.remove("timeline_json")' in start)

# UI: timeline so rodando, cartao so na janela, chip expira
check("UI timeline gated pela politica",
      "AssistSessionCleanupPolicy.showTimeline" in MAIN)
check("UI nao le espelho de timeline encerrada",
      'getString("timeline_json"' not in MAIN)
check("UI cartao gated pela janela do resultado",
      "AssistSessionCleanupPolicy.showResult" in MAIN
      and "assistLastSessionCard" in MAIN)
check("UI chip encerrada expira com a janela",
      MAIN.count("AssistSessionCleanupPolicy.showResult") >= 2)

# Microfone centralizado na raiz
mic = LAYOUT[LAYOUT.index("assistMicButton") - 400:
             LAYOUT.index("assistMicButton") + 700]
check("layout: ImageButton com src e scaleType center",
      "<ImageButton" in mic and 'android:src="@drawable/ic_mic"' in mic
      and 'android:scaleType="center"' in mic
      and 'android:padding="0dp"' in mic)
check("layout: sem drawable composto no botao de microfone",
      "drawableStart" not in mic and "drawablePadding" not in mic)
check("layout: fundo oval proprio do botao",
      'android:background="@drawable/bg_mic_button"' in mic
      and 'android:shape="oval"' in BG)
check("codigo: setImageResource nos dois estados",
      "setImageResource" in MAIN and "R.drawable.ic_stop" in MAIN
      and "R.drawable.ic_mic" in MAIN
      and "setCompoundDrawables" not in MAIN)
check("codigo: nenhum findViewById<Button> para o microfone",
      "findViewById<Button>(R.id.assistMicButton)" not in MAIN
      and MAIN.count("ImageButton") >= 3)

failed = [n for n, ok in checks if not ok]
print("\n%d/%d PASS" % (len(checks) - len(failed), len(checks)))
sys.exit(1 if failed else 0)
