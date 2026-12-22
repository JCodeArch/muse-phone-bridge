#!/usr/bin/env python3
"""Posicao do cartao do guia a partir do indicador/alvo
(Jonathas, 2026-12-22, screenshot #240): "Sobrepondo o menu.
Nao da para ver. Tem que reajustar a posicao da mensagem. Use
o indicador como parametro". O cartao fixo no rodape cobria o
item alvo "Versao do OS (para POCO)" e a bolinha.

Correcao: AssistGuidePolicy.cardTop calcula o topo do cartao
pelo alvo — alvo na metade inferior -> cartao no topo; metade
superior -> abaixo do alvo; lado preferido sem espaco -> lado
com mais espaco; margem de seguranca ao redor dos bounds;
reserva inferior p/ pilula PARAR; sem alvo -> rodape acima do
PARAR. Overlay mede o cartao, usa janela edge-to-edge (y na
tela fisica) e reposiciona via updateViewLayout a cada show
(passo novo, rolagem, alvo movido).
"""
import pathlib

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"
OVERLAY = (PKG / "AssistGuideOverlay.kt").read_text()
POLICY = (PKG / "AssistGuidePolicy.kt").read_text()
SERVICE = (PKG / "MuseAssistService.kt").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# Espelho fiel de AssistGuidePolicy.cardTop
def card_top(screen_h, card_h, t_top, t_bottom, safety,
             top_margin, bottom_reserve):
    max_top = max(screen_h - bottom_reserve - card_h, top_margin)
    if t_top is None or t_bottom is None or t_bottom <= t_top:
        return max_top
    space_above = t_top - safety - top_margin
    space_below = screen_h - bottom_reserve - t_bottom - safety
    fits_above = card_h <= space_above
    fits_below = card_h <= space_below
    prefer_above = (t_top + t_bottom) // 2 > screen_h // 2
    if prefer_above and fits_above:
        y = top_margin
    elif not prefer_above and fits_below:
        y = t_bottom + safety
    elif fits_above and fits_below:
        y = top_margin if space_above >= space_below \
            else t_bottom + safety
    elif fits_above:
        y = top_margin
    elif fits_below:
        y = t_bottom + safety
    elif space_above >= space_below:
        y = top_margin
    else:
        y = max_top
    return min(max(y, top_margin), max_top)


# Tela do aparelho: 2772 px; cartao ~450 px; margens em px aprox.
H, CARD, SAFETY, TOP, RESERVE = 2772, 450, 84, 196, 308


def overlaps(y, t_top, t_bottom):
    return y < t_bottom + SAFETY and y + CARD > t_top - SAFETY


# Caso do screenshot: alvo embaixo (2042..2276) -> cartao no topo
y = card_top(H, CARD, 2042, 2276, SAFETY, TOP, RESERVE)
check("alvo embaixo: cartao no topo", y == TOP)
check("alvo embaixo: nao cobre alvo/bolinha",
      not overlaps(y, 2042, 2276))

# Alvo em cima -> cartao abaixo do alvo, com seguranca
y = card_top(H, CARD, 300, 500, SAFETY, TOP, RESERVE)
check("alvo em cima: cartao abaixo do alvo", y == 500 + SAFETY)
check("alvo em cima: nao cobre alvo", not overlaps(y, 300, 500))

# Alvo no meio -> lado com mais espaco, sem sobrepor
y = card_top(H, CARD, 1300, 1500, SAFETY, TOP, RESERVE)
check("alvo no meio: nao sobrepoe", not overlaps(y, 1300, 1500))

# Preferido sem espaco: alvo logo abaixo do meio, cartao alto
y = card_top(H, 1100, 1450, 1650, SAFETY, TOP, RESERVE)
check("sem espaco no preferido: usa outro lado sem sobrepor",
      y == 1650 + SAFETY or not overlaps(y, 1450, 1650))

# Sem alvo: rodape acima do PARAR, fora do centro
y = card_top(H, CARD, None, None, SAFETY, TOP, RESERVE)
check("sem alvo: rodape acima da reserva do PARAR",
      y == H - RESERVE - CARD and y > H // 2)

# Reposicao apos rolagem: mesmo alvo sobe na tela -> cartao desce
y1 = card_top(H, CARD, 2042, 2276, SAFETY, TOP, RESERVE)
y2 = card_top(H, CARD, 400, 634, SAFETY, TOP, RESERVE)
check("rolagem: cartao segue o indicador", y1 == TOP and y2 > y1)

# Varredura: nenhuma posicao de alvo comum gera sobreposicao
bad = [t for t in range(250, 2400, 50)
       if overlaps(card_top(H, CARD, t, t + 234, SAFETY, TOP,
                            RESERVE), t, t + 234)]
check("varredura: zero sobreposicoes", not bad)

# Contrato no codigo
check("politica cardTop existe", "fun cardTop(" in POLICY)
check("margem de seguranca declarada", "CARD_SAFETY_DP" in POLICY)
check("reserva do PARAR declarada",
      "CARD_BOTTOM_RESERVE_DP" in POLICY)
check("overlay mede o cartao", "card.measure(" in OVERLAY)
check("overlay reposiciona (updateViewLayout)",
      "updateViewLayout(card, cardParams)" in OVERLAY)
check("cartao nao e mais fixo no rodape",
      "Gravity.BOTTOM" not in OVERLAY)
check("cartao edge-to-edge (y fisico)",
      OVERLAY.count("FLAG_LAYOUT_NO_LIMITS") >= 2)
check("botoes intactos",
      "Já fiz — próximo" in OVERLAY and
      "Cancelar guia" in OVERLAY)
check("rolagem redesenha guia (reposiciona)",
      "TYPE_VIEW_SCROLLED" in SERVICE and
      "refreshGuide()" in SERVICE)

failed = [n for n, ok in checks if not ok]
print(f"\n{len(checks) - len(failed)}/{len(checks)} PASS")
raise SystemExit(1 if failed else 0)
