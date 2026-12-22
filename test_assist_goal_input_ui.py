#!/usr/bin/env python3
"""Correcoes de UI pedidas em 2026-12-19 apos o teste real na #233:

1. Caixa de texto do objetivo limpa ao iniciar e DESABILITADA
   (com o microfone) enquanto o Muse trabalha.
2. Moldura roxa com efeito de fumaca/brilho (glow pulsante).
3. Ao finalizar, moldura some e caixa limpa/reabilitada para
   novo pedido.
4. Botao Falar vira so icone de microfone.

Teste de fonte + espelho da tabela-verdade da politica pura
(Kotlin nao compila na VM; aparelho decide o visual — checklist
de aparelho)."""
import pathlib
import re

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


POLICY = read("AssistGoalInputPolicy.kt")
MAIN = read("MainActivity.kt")
FRAME = read("AssistControlFrame.kt")
LAYOUT = (ROOT / "app/src/main/res/layout/activity_main.xml").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1+3. Politica pura: tabela-verdade espelhada
def resolve(session_running, was_running):
    return {
        "clear": session_running or was_running,
        "input": not session_running,
        "mic": not session_running,
    }


check("antes da sessao: nao limpa, caixa e mic habilitados",
      resolve(False, False) == {"clear": False, "input": True, "mic": True})
check("iniciando (transicao): limpa e desabilita os dois",
      resolve(True, False) == {"clear": True, "input": False, "mic": False})
check("durante: segue limpa e desabilitada (idempotente)",
      resolve(True, True) == {"clear": True, "input": False, "mic": False})
check("finalizou (transicao): limpa e reabilita p/ novo pedido",
      resolve(False, True) == {"clear": True, "input": True, "mic": True})
check("politica Kotlin espelha a tabela (clear/input/mic)",
      "clearText = sessionRunning || wasRunning" in POLICY
      and "inputEnabled = !sessionRunning" in POLICY
      and "micEnabled = !sessionRunning" in POLICY)
check("politica pura, sem Android",
      "import android" not in POLICY)

# Fiacao na MainActivity
check("refresh aplica a politica com wasRunning capturado antes",
      "val wasRunning = assistWasRunning" in MAIN
      and "AssistGoalInputPolicy.resolve(sessionRunning, wasRunning)"
      in MAIN)
check("caixa visivel durante a sessao (nao some mais)",
      re.search(r"assistGoalInputRow\)\.visibility =\s*\n?\s*"
                r"android\.view\.View\.VISIBLE", MAIN) is not None
      and "assistGoalInputRow).visibility =\n            if (sessionRunning)"
      not in MAIN)
check("limpeza so quando ha texto (sem setText a cada 500 ms)",
      "goalInputState.clearText && goalInput.text.isNotEmpty()" in MAIN)
check("caixa desabilitada com alfa e dica de trabalhando",
      "goalInput.isEnabled = goalInputState.inputEnabled" in MAIN
      and "Muse trabalhando" in MAIN
      and "O que o Muse vai fazer?" in MAIN)
check("microfone desabilitado durante a sessao",
      "micButton.isEnabled = goalInputState.micEnabled" in MAIN)
check("ditado cancelado antes de aplicar o estado desabilitado",
      MAIN.index("if (sessionRunning && dictationListening)")
      < MAIN.index("AssistGoalInputPolicy.resolve"))
check("inicio limpa a caixa na hora (objetivo consumido)",
      "StartResult.Started ->" in MAIN
      and "startedInput.setText(\"\")" in MAIN
      and "startedInput.clearFocus()" in MAIN
      and "hideSoftInputFromWindow" in MAIN)
check("espelho obsoleto (processo morto) nao ressuscita objetivo",
      "goalInputStaleChecked" in MAIN
      and 'getBoolean("active", false)' in MAIN
      and "!AssistSession.isActive" in MAIN)
check("objetivo em execucao continua no cartao OBJETIVO",
      "assistSessionGoal" in MAIN and "AssistSession.goal" in MAIN)
check("PARAR continua visivel durante a sessao",
      "assistStopButton).visibility =" in MAIN
      and "if (sessionRunning) android.view.View.VISIBLE" in MAIN)

# 4. Microfone so icone
mic_block = LAYOUT.split("@+id/assistMicButton", 1)[0][-200:] + \
    LAYOUT.split("@+id/assistMicButton", 1)[1].split("/>", 1)[0]
check("layout: ImageButton sem texto, icone centrado no src",
      "<ImageButton" in mic_block
      and 'android:src="@drawable/ic_mic"' in mic_block
      and 'android:scaleType="center"' in mic_block
      and "android:text" not in mic_block
      and "Falar" not in mic_block)
check("layout: alvo de toque 56x52dp e nome acessivel",
      'android:layout_width="56dp"' in mic_block
      and 'android:layout_height="52dp"' in mic_block
      and 'android:contentDescription="Ditar o objetivo por voz"'
      in mic_block)
check("codigo: sem texto Falar/Ouvindo no botao",
      '"Falar"' not in MAIN and "Ouvindo... parar" not in MAIN
      and "setImageResource" in MAIN
      and "setCompoundDrawables" not in MAIN)
check("ouvindo: icone vira parar, vermelho, descricao dita",
      "R.drawable.ic_stop" in MAIN and "R.drawable.ic_mic" in MAIN
      and "Ouvindo. Toque para parar de ditar" in MAIN
      and "Ditar o objetivo por voz" in MAIN)
check("mensagens apontam para o microfone, nao 'Falar'",
      "Toque em Falar" not in MAIN
      and "Toque no microfone" in MAIN)
check("ditado continua so no toque e confirmado antes de iniciar",
      "onMicButtonTapped" in MAIN
      and "Confira, edite se precisar" in MAIN
      and "AssistSession.isActive" in MAIN)

# 2+3. Moldura fumaca/brilho, some ao finalizar, nao bloqueia toque
# 2026-12-21: fumaca exagerada aposentada ("moldura ridicula"):
# borda fina discreta + halo suave, so apos ack (test_assist_guide).
check("moldura discreta: nucleo fino + halo suave",
      "BlurMaskFilter" in FRAME
      and "Layer(9f, 52, 6f" in FRAME
      and "Layer(3f, 235, 0f" in FRAME
      and "LAYER_TYPE_SOFTWARE" in FRAME)
check("pulso discreto de alfa, sem redesenho por frame",
      "ofFloat(frameView, View.ALPHA, 0.78f, 1f)" in FRAME
      and "duration = 2400" in FRAME
      and ".invalidate(" not in FRAME)
check("moldura nao intercepta toque (NOT_TOUCHABLE mantido)",
      "FLAG_NOT_TOUCHABLE" in FRAME
      and "TYPE_ACCESSIBILITY_OVERLAY" in FRAME)
check("pilula Parar discreta e tocavel",
      '"■ Parar"' in FRAME and "setOnClickListener { onStop() }" in FRAME)
check("hide cancela pulso e remove as duas janelas (some no fim)",
      "pulse?.cancel()" in FRAME
      and "removeView(frameView)" in FRAME
      and "removeView(stopPill)" in FRAME)
check("flash de acao direta continua existindo",
      "fun flash()" in FRAME)

failed = [n for n, ok in checks if not ok]
print("\n%d/%d PASS" % (len(checks) - len(failed), len(checks)))
raise SystemExit(1 if failed else 0)
