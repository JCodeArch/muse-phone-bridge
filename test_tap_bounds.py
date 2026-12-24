#!/usr/bin/env python3
"""Toque na barra inferior do app alvo (Shopee, 2026-12-24).

Sintoma real (#247): dump da HomeActivity até y=2545 numa tela
física 1280x2772; tap 1150 2620/2650 (aba "Eu") voltava
action_blocked/out_of_bounds e tap 1150 2500 acertava o produto.
Causa: screenSize() usava resources.displayMetrics do serviço de
acessibilidade, que devolve a área útil SEM as system bars.

Correção: TapBoundsPolicy (tela física menos insets das barras do
sistema) alimentada por maximumWindowMetrics/getRealMetrics.

Teste de fonte + espelho da política pura (Kotlin não compila na
VM; aparelho decide — checklist)."""
import pathlib

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


POLICY = read("TapBoundsPolicy.kt")
SERVICE = read("MuseAssistService.kt")

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1. Espelho da política pura
def tappable_bounds(w, h, status_inset, nav_inset):
    w = max(0, w)
    h = max(0, h)
    top = max(0, min(h, status_inset))
    bottom = max(top, min(h, h - max(0, nav_inset)))
    return (0, top, w, bottom)


def contains(bounds, x, y):
    left, top, right, bottom = bounds
    return left <= x < right and top <= y < bottom


# Aparelho do Jonathas: tela física 1280x2772; barra de gestos
# ~65px (conteúdo do app até y=2707 no dump da página de produto);
# status bar ~110px. Aba "Eu" da Shopee: centro ~ (1150, 2620).
B = tappable_bounds(1280, 2772, 110, 65)
check("limites = tela fisica menos system bars", B == (0, 110, 1280, 2707))
check("aba Eu da Shopee (1150,2620) aceita", contains(B, 1150, 2620))
check("tap 1150 2650 aceito", contains(B, 1150, 2650))
check("produto acima da barra (1150,2500) continua aceito",
      contains(B, 1150, 2500))
check("status bar recusada (640,50)", not contains(B, 640, 50))
check("barra de gestos recusada (640,2740)", not contains(B, 640, 2740))
check("fora da tela recusado a direita", not contains(B, 1280, 1400))
check("fora da tela recusado embaixo", not contains(B, 640, 2772))
check("negativo recusado", not contains(B, -1, 1400)
      and not contains(B, 640, -1))
check("ultimo pixel util aceito", contains(B, 1279, 2706))
check("primeiro pixel util aceito", contains(B, 0, 110))

# Insets degenerados nunca invertem o retângulo
check("inset negativo vira 0",
      tappable_bounds(1280, 2772, -5, -5) == (0, 0, 1280, 2772))
check("insets maiores que a tela nao invertem",
      tappable_bounds(1280, 2772, 9999, 9999) == (0, 2772, 1280, 2772))
check("tela zero nao aceita nada",
      not contains(tappable_bounds(0, 0, 0, 0), 0, 0))
# Sem barra de navegação (gestos com inset 0): barra inferior do
# app continua alcançável até a borda física.
check("sem nav bar, fundo fisico alcancavel",
      contains(tappable_bounds(1280, 2772, 110, 0), 1150, 2771))

# 2. Fiação no serviço
check("politica existe", "object TapBoundsPolicy" in POLICY)
check("servico nao usa mais screenSize/displayMetrics p/ limites",
      "screenSize()" not in SERVICE)
check("servico usa maximumWindowMetrics",
      "maximumWindowMetrics" in SERVICE)
check("servico le insets das system bars",
      "getInsetsIgnoringVisibility" in SERVICE
      and "WindowInsets.Type.systemBars()" in SERVICE)
check("fallback getRealMetrics p/ API < 30",
      "getRealMetrics" in SERVICE)
check("tap valida pela politica",
      "tappableBounds().contains(x, y)" in SERVICE)
check("swipe valida pela politica",
      "bounds.contains(x1, y1)" in SERVICE
      and "bounds.contains(x2, y2)" in SERVICE)
check("nodeCheck valida pela politica",
      "tappableBounds().contains(rect.centerX(), rect.centerY())"
      in SERVICE)
check("out_of_bounds preservado nos dois gestos",
      SERVICE.count('"out_of_bounds"') == 2)

failed = [n for n, ok in checks if not ok]
print(f"\n{len(checks) - len(failed)}/{len(checks)} checks")
raise SystemExit(1 if failed else 0)
