#!/usr/bin/env python3
"""Pilula PARAR dinamica (pedido do Jonathas, 2026-12-24, print
da Shopee: "Esse botao parar tem que ser dinamico e nao
estatico. Pois aqui por exemplo, ele atrapalha" — fixa no canto
inferior direito, cobria a aba Eu e bloqueava o toque).

Arrastavel p/ qualquer borda (gruda na mais proxima, posicao
lembrada na sessao), ociosa encolhe/translucida e volta ao
toque, desvia temporariamente do toque do Muse e volta.
Parar continua um toque, inclusive encolhida.

Teste de fonte + espelho da politica pura (Kotlin nao compila
na VM; aparelho decide o visual — checklist)."""
import pathlib

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


POLICY = read("StopPillPolicy.kt")
FRAME = read("AssistControlFrame.kt")
SERVICE = read("MuseAssistService.kt")

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# Espelho da geometria (StopPillPolicy.kt), tela do POCO
SW, SH = 1280, 2772
PW, PH = 300, 140
MARGIN = 48
CLEAR = 72


def clamp(pos):
    x, y = pos
    return (max(MARGIN, min(SW - PW - MARGIN, x)),
            max(MARGIN, min(SH - PH - MARGIN, y)))


def snap(pos):
    x, y = clamp(pos)
    dists = {
        "left": x - MARGIN,
        "right": (SW - PW - MARGIN) - x,
        "top": y - MARGIN,
        "bottom": (SH - PH - MARGIN) - y,
    }
    nearest = min(dists, key=dists.get)
    if nearest == "left":
        return (MARGIN, y)
    if nearest == "right":
        return (SW - PW - MARGIN, y)
    if nearest == "top":
        return (x, MARGIN)
    return (x, SH - PH - MARGIN)


def needs_dodge(tx, ty, pos):
    x, y = pos
    return (x - CLEAR <= tx <= x + PW + CLEAR
            and y - CLEAR <= ty <= y + PH + CLEAR)


def dodge(tx, ty, pos):
    if not needs_dodge(tx, ty, pos):
        return None
    x, y = pos
    cands = [
        (SW - PW - MARGIN, y), (MARGIN, y),
        (x, ty - PH - CLEAR - MARGIN), (x, ty + CLEAR + MARGIN),
        (MARGIN, MARGIN), (SW - PW - MARGIN, MARGIN),
        (MARGIN, SH - PH - MARGIN),
        (SW - PW - MARGIN, SH - PH - MARGIN),
    ]
    cands = list(dict.fromkeys(clamp(c) for c in cands))
    clearing = [c for c in cands if not needs_dodge(tx, ty, c)]
    pool = clearing or cands
    return max(pool, key=lambda p: (p[0] + PW // 2 - tx) ** 2
               + (p[1] + PH // 2 - ty) ** 2)


# Caso real: pilula no canto inferior direito sobre a aba Eu,
# Muse toca na aba (1150, 2620) -> pilula sai da frente.
pill_br = (SW - PW - MARGIN, SH - PH - MARGIN - 170)
target = dodge(1150, 2620, pill_br)
check("toque na aba Eu sob a pilula dispara desvio", target is not None)
check("desvio libera o toque (com folga)",
      target is not None and not needs_dodge(1150, 2620, target))
check("desvio fica dentro da tela",
      target is not None and clamp(target) == target)
check("toque longe nao mexe na pilula",
      dodge(200, 400, pill_br) is None)
check("toque na folga (perto, fora) tambem desvia",
      dodge(pill_br[0] - CLEAR + 1, pill_br[1] + PH // 2,
            pill_br) is not None)

# Snap: soltar perto de cada borda gruda nela, outro eixo fica
check("snap esquerda", snap((120, 1200)) == (MARGIN, 1200))
check("snap direita", snap((SW - PW - 120, 1200))
      == (SW - PW - MARGIN, 1200))
check("snap topo", snap((500, 110)) == (500, MARGIN))
check("snap base", snap((500, SH - PH - 110))
      == (500, SH - PH - MARGIN))
check("clamp fora da tela volta p/ dentro",
      clamp((-500, 99999)) == (MARGIN, SH - PH - MARGIN))
check("snap sempre dentro da tela",
      all(clamp(snap(p)) == snap(p)
          for p in [(0, 0), (640, 1386), (1280, 2772), (300, 2600)]))

# Fonte: politica + fiacao
for token in ["snapToEdge", "dodgeTarget", "needsDodge",
              "IDLE_SHRINK_MS", "DODGE_RETURN_MS", "DRAG_SLOP_DP"]:
    check(f"StopPillPolicy tem {token}", token in POLICY)
check("pilula arrastavel (touch listener + snap ao soltar)",
      "setOnTouchListener" in FRAME and "snapToEdge" in FRAME)
check("arrasto nao para a sessao (consome o UP)",
      "arrasto não para a sessão" in FRAME)
check("toque curto continua parando (clique intacto)",
      "setOnClickListener { onStop() }" in FRAME)
check("ociosa encolhe p/ ■ translucida",
      'if (idle) "■"' in FRAME and "IDLE_ALPHA" in FRAME)
check("alvo minimo 48dp mesmo encolhida",
      "48f" in FRAME and "minimumHeight" in FRAME)
check("posicao lembrada (userPos restaurada)",
      "userPos" in FRAME and "dodgeReturnRunnable" in FRAME)
check("desvio antes do gesto (dodgeForTap no frame)",
      "fun dodgeForTap" in FRAME)
check("servico avisa o desvio nos toques",
      SERVICE.count("dodgeForTap") >= 2)
check("contentDescription anuncia arrastar",
      "Arraste para mover" in FRAME)

failed = [n for n, ok in checks if not ok]
print(f"\n{len(checks) - len(failed)}/{len(checks)}")
raise SystemExit(1 if failed else 0)
