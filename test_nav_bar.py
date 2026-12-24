#!/usr/bin/env python3
"""Barra de navegacao animada (referencia do Jonathas, 2026-12-23):
barra escura arredondada, item ativo em circulo elevado que
desliza, recorte/curva (notch) acompanhando o circulo, icones
inativos em cinza claro. Adaptada as 5 abas e a paleta roxa
(circulo #7E57C2, barra roxo bem escuro #241A33).

Teste de fonte + espelho da geometria pura (Kotlin nao compila
na VM; aparelho decide o visual — checklist)."""
import pathlib

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


GEO = read("NavBarGeometry.kt")
VIEW = read("AnimatedNavBarView.kt")
MAIN = read("MainActivity.kt")
LAYOUT = (ROOT / "app/src/main/res/layout/activity_main.xml").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1. Espelho da geometria pura
TAB_COUNT = 5
CIRCLE_R = 24.0
NOTCH_HALF = CIRCLE_R + 10.0


def clamp_pos(p, count=TAB_COUNT):
    return max(0.0, min(float(count - 1), p))


def center_x(i, w, count=TAB_COUNT):
    return w * (max(0, min(count - 1, i)) + 0.5) / count


def circle_x(p, w, count=TAB_COUNT):
    return w * (clamp_pos(p, count) + 0.5) / count


def notch_half(cx, w):
    return max(0.0, min(NOTCH_HALF, min(cx, w - cx)))


def elevation(p, i):
    return max(0.0, min(1.0, 1.0 - abs(p - i)))


def lerp(a, b, f):
    return a + (b - a) * max(0.0, min(1.0, f))


BAR_TOP = 30.0
ICON_REST_Y = BAR_TOP + 16.0


def icon_x(p, i, w):
    return lerp(center_x(i, w), circle_x(p, w), elevation(p, i))


def icon_y(p, i):
    return lerp(ICON_REST_Y, BAR_TOP, elevation(p, i))


W = 360.0
check("centros das 5 abas equidistantes",
      [center_x(i, W) for i in range(5)] == [36, 108, 180, 252, 324])
check("circulo na aba 0 = centro da aba 0", circle_x(0, W) == 36)
check("circulo na aba 4 = centro da aba 4", circle_x(4, W) == 324)
check("meio do deslize 0->1 fica entre os centros",
      circle_x(0.5, W) == 72)
check("posicao fora do intervalo e limitada",
      clamp_pos(-2) == 0 and clamp_pos(9) == 4)
check("notch nao sai da barra na primeira aba",
      notch_half(center_x(0, 320), 320) == 32)
check("notch inteiro no meio", notch_half(center_x(2, W), W) == NOTCH_HALF)
check("notch nao sai da barra na ultima aba",
      notch_half(center_x(4, 320), 320) == 32)
check("elevacao: ativo 1, vizinho 0",
      elevation(2, 2) == 1 and elevation(2, 1) == 0
      and elevation(2, 4) == 0)
check("elevacao no meio do deslize: os dois a meio caminho",
      elevation(0.5, 0) == 0.5 and elevation(0.5, 1) == 0.5)
check("lerp limita a fracao", lerp(0, 10, 2) == 10 and lerp(0, 10, -1) == 0)
check("circulo cabe sem encostar no vizinho (72dp entre centros)",
      2 * CIRCLE_R < W / TAB_COUNT)
# Icone acompanhando o circulo (defeito do aparelho 2026-12-23:
# sobrava so um traco no circulo — clipToPadding cortava o
# icone elevado; e o icone nao acompanhava o deslize)
check("icone ativo em repouso = centro do circulo (x)",
      all(icon_x(i, i, W) == circle_x(i, W) for i in range(5)))
check("icone ativo em repouso = centro do circulo (y)",
      all(icon_y(i, i) == BAR_TOP for i in range(5)))
check("icone inativo em repouso na barra",
      icon_x(2, 0, W) == center_x(0, W) and icon_y(2, 0) == ICON_REST_Y)
check("meio do deslize: icones convergem para o circulo",
      icon_x(2.5, 2, W) == 198 and icon_x(2.5, 3, W) == 234
      and circle_x(2.5, W) == 216)
check("meio do deslize: os dois a meia altura",
      icon_y(2.5, 2) == icon_y(2.5, 3) == (ICON_REST_Y + BAR_TOP) / 2)
check("icone inteiro dentro do circulo (24dp < 48dp, centrado)",
      24.0 / 2 < CIRCLE_R and icon_y(2, 2) - 12 >= BAR_TOP - CIRCLE_R)

# 2. Politica pura
check("geometria pura sem Android", "import android" not in GEO)
check("5 abas na geometria", "TAB_COUNT = 5" in GEO)
check("raio do circulo 24dp", "CIRCLE_RADIUS_DP = 24f" in GEO)
check("animacao 350ms", "ANIMATION_MS = 350L" in GEO)
check("lerpColor canal a canal", "fun lerpColor" in GEO)

# 3. View: desenho da referencia
check("barra roxo bem escuro", "#241A33" in VIEW)
check("circulo roxo da paleta", "#7E57C2" in VIEW)
check("notch com curvas cubicas", VIEW.count("cubicTo") >= 2)
check("circulo desenhado", "drawCircle" in VIEW)
check("view nao rouba acessibilidade",
      "IMPORTANT_FOR_ACCESSIBILITY_NO" in VIEW)
check("posicao limitada na view", "clampPosition" in VIEW)

# 4. Layout: 5 abas reais por cima do desenho
for tid, label in [("tabStatus", "Início"), ("tabKey", "Chave"),
                   ("tabFiles", "Arquivos"), ("tabDrive", "Drive"),
                   ("tabHelp", "Ajuda")]:
    check(f"aba {label} com contentDescription",
          f'android:id="@+id/{tid}"' in LAYOUT
          and f'android:contentDescription="{label}"' in LAYOUT)
check("fundo animado no layout",
      "AnimatedNavBarView" in LAYOUT and 'android:id="@+id/navBar"' in LAYOUT)
check("altura do conteiner 88dp", 'android:layout_height="88dp"' in LAYOUT)
check("alvo de toque altura total (>=48dp)",
      LAYOUT.count('android:layout_height="match_parent"') >= 5)

# 5. Fiacao MainActivity
check("showSection anima a barra", "animateNavBarTo(index)" in MAIN)
check("estado selecionado acessivel", "isSelected = i == index" in MAIN)
check("icone sobe e acompanha o circulo (x e y)",
      "iconCenterX" in MAIN and "iconCenterY" in MAIN
      and "translationX" in MAIN and "translationY" in MAIN)
check("geometria do centro do icone",
      "fun iconCenterX" in GEO and "fun iconCenterY" in GEO
      and "ICON_REST_CENTER_Y_DP" in GEO
      and "CIRCLE_CENTER_Y_DP" in GEO)
check("sem clip cortando o icone elevado (abas+conteineres)",
      LAYOUT.count('android:clipToPadding="false"') >= 7
      and LAYOUT.count('android:clipChildren="false"') >= 7)
check("icone inativo cinza claro -> branco",
      "#B8B2C4" in MAIN and "Color.WHITE" in MAIN)
check("animador cancelavel (toque rapido nao trava)",
      "navAnimator?.cancel()" in MAIN)
check("sem bounce antigo conflitando", "bounceTab" not in MAIN)

failed = [n for n, ok in checks if not ok]
print(f"\n{len(checks) - len(failed)}/{len(checks)} checks")
raise SystemExit(1 if failed else 0)
