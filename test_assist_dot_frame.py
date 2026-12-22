#!/usr/bin/env python3
"""Bolinha piscante no alvo + moldura na borda do celular
(Jonathas, 2026-12-22): "quando voce estiver instruindo algo
na tela ficasse piscando ali em cima do menu ou em cima do
icone uma bolinha indicando onde eu tenho que tocar. Mas com
efeito, nada estatico, inclusive a borda que voce coloca, voce
coloca so ao redor do aplicativo, mas tem que colocar na borda
do celular da pessoa".

Causas: (1) destaque era so anel pulsante de alfa ao redor do
alvo, sem bolinha no ponto de toque; (2) moldura/destaque sem
FLAG_LAYOUT_NO_LIMITS nem cutout mode: a janela MATCH_PARENT
ficava dentro das barras do sistema (ao redor do app), nao na
borda fisica da tela, e coordenadas do alvo podiam deslocar.

Correcao: bolinha preenchida pulsante com anel expansivo
animado (ValueAnimator + invalidate) no centro do alvo, so
com alvo conhecido (texto/bounds), NOT_TOUCHABLE; rolagem
(typeViewScrolled) reposiciona pelo texto e some se o alvo
sumir (bounds velho nao vira posicao inventada). Moldura e
destaque edge-to-edge: FLAG_LAYOUT_NO_LIMITS +
layoutInDisplayCutoutMode ALWAYS (API 28+), nucleo flush na
borda fisica; moldura segue so pos-ack, pulso suave, PARAR
tocavel.
"""
import pathlib
import sys

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(path):
    return path.read_text() if path.exists() else ""


OVERLAY = read(PKG / "AssistGuideOverlay.kt")
FRAME = read(PKG / "AssistControlFrame.kt")
POLICY = read(PKG / "AssistGuidePolicy.kt")
SERVICE = read(PKG / "MuseAssistService.kt")
CONFIG = read(ROOT / "app/src/main/res/xml/assist_service_config.xml")

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# Espelho da politica da bolinha
def dot_center(left, top, right, bottom):
    if right <= left or bottom <= top:
        return None
    return ((left + right) / 2, (top + bottom) / 2)


check("bolinha: centro do alvo", dot_center(0, 100, 200, 300) == (100, 200))
check("bolinha: sem alvo valido nao inventa posicao",
      dot_center(0, 0, 0, 0) is None and dot_center(10, 10, 5, 50) is None)
check("politica Kotlin do circulo pulsante (centro + raios)",
      "fun dotCenter" in POLICY and "CIRCLE_MIN_DP" in POLICY
      and "CIRCLE_MAX_DP" in POLICY
      and "CENTER_DOT_DP" in POLICY)

# Bolinha animada no overlay, so com alvo, sem bloquear toque
check("overlay desenha circulo pulsante (contorno) no alvo",
      "drawCircle" in OVERLAY and "dotCenter" in OVERLAY
      and "CIRCLE_MIN_DP" in OVERLAY
      and "Style.STROKE" in OVERLAY)
check("circulo animado (ValueAnimator + invalidate, nada estatico)",
      "ValueAnimator" in OVERLAY and "invalidate()" in OVERLAY
      and "INFINITE" in OVERLAY)
check("destaque NOT_TOUCHABLE (toque passa)",
      "FLAG_NOT_TOUCHABLE" in OVERLAY)
check("sem alvo: destaque some, so cartao",
      "hideHighlight()" in OVERLAY and "target != null" in OVERLAY)

# Rolagem acompanha; bounds velho nao vira posicao inventada
check("config escuta rolagem", "typeViewScrolled" in CONFIG)
check("servico reposiciona guia na rolagem",
      "TYPE_VIEW_SCROLLED" in SERVICE and "refreshGuide()" in SERVICE)
refresh = SERVICE[SERVICE.index("fun refreshGuide"):]
refresh = refresh[:refresh.index("fun hideGuide")]
check("bounds so sem target_text (sem posicao velha/inventada)",
      "step.targetText.isEmpty()" in refresh)

# Moldura na borda fisica do celular
for nome, fonte in (("moldura", FRAME), ("destaque", OVERLAY)):
    check(nome + " edge-to-edge (NO_LIMITS + cutout ALWAYS)",
          "FLAG_LAYOUT_NO_LIMITS" in fonte
          and "LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS" in fonte
          and "layoutInDisplayCutoutMode" in fonte)
check("moldura flush na borda (inset <= metade do nucleo)",
      "centerInsetPx = dp(1.5f)" in FRAME)
check("moldura animada (pulso suave, nada estatico)",
      "ObjectAnimator.ofFloat(frameView, View.ALPHA" in FRAME
      and "INFINITE" in FRAME)
check("PARAR continua tocavel (sem NOT_TOUCHABLE na pilula)",
      FRAME.count("LayoutParams.FLAG_NOT_TOUCHABLE") == 1)
check("moldura so pos-ack (show via showControlFrame)",
      "fun showControlFrame" in SERVICE
      and "isAcked) controlFrame.show()" in SERVICE)

failed = [n for n, ok in checks if not ok]
print("\n%d/%d PASS" % (len(checks) - len(failed), len(checks)))
sys.exit(1 if failed else 0)
