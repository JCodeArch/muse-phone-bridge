#!/usr/bin/env python3
"""Abrir app por nome/pacote (2026-12-23): open com.shopee.br
falhou no_launch_intent com a Shopee instalada — visibilidade
de pacotes Android 11+ sem <queries> MAIN/LAUNCHER. Jonathas:
"vc consegue procurar o app no celular, abrir e mexer na tela".

Correcao: queries no manifest, resolucao por rotulo/pacote
(AppLaunchPolicy), componente exato, confirmacao de primeiro
plano, fallback launcher (HOME + icone pelo rotulo + toque com
indicador), erro amigavel falado. Espelho da politica pura +
checagens de fonte (Kotlin nao compila na VM)."""
import pathlib, re, unicodedata

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"
POLICY = (PKG / "AppLaunchPolicy.kt").read_text()
SERVICE = (PKG / "MuseAssistService.kt").read_text()
RELAY = (PKG / "RelayService.kt").read_text()
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
CLIENT = (ROOT / "muse_relay_assist.py").read_text()

passed = failed = 0
def check(name, cond):
    global passed, failed
    if cond: passed += 1
    else:
        failed += 1
        print("FAIL", name)

# --- espelho da politica ---
def normalize(t):
    d = unicodedata.normalize("NFD", t.strip().lower())
    d = "".join(c for c in d if unicodedata.category(c) != "Mn")
    return re.sub(r"\s+", " ", d).strip()

def score(q, label, pkg):
    q, label, pkg = normalize(q), normalize(label), pkg.lower()
    if not q: return 0
    if pkg == q: return 100
    if label == q: return 90
    if label.startswith(q): return 70
    if q in label: return 50
    if q.replace(" ", "") in pkg: return 30
    return 0

def resolve(q, cands):
    scored = sorted(((score(q, l, p), l, p) for l, p in cands),
                    reverse=True)
    scored = [s for s in scored if s[0] > 0]
    if not scored: return ("notfound", None)
    top = scored[0][0]
    winners = {p: l for s, l, p in scored if s == top}
    if len(winners) > 1: return ("ambiguous", list(winners.values()))
    return ("found", scored[0][2])

APPS = [("Shopee", "com.shopee.br"), ("ShopeeFood", "com.shopee.food"),
        ("WhatsApp", "com.whatsapp"), ("Configurações", "com.android.settings"),
        ("Mercado Livre", "com.mercadolibre")]
check("nome exato Shopee", resolve("Shopee", APPS) == ("found", "com.shopee.br"))
check("pacote exato", resolve("com.shopee.br", APPS)[1] == "com.shopee.br")
check("sem acento/caixa", resolve("configuracoes", APPS)[1] == "com.android.settings")
check("prefixo", resolve("Whats", APPS)[1] == "com.whatsapp")
check("nome composto", resolve("Mercado Livre", APPS)[1] == "com.mercadolibre")
check("inexistente", resolve("NaoExiste", APPS)[0] == "notfound")
check("ambiguo prefixo", resolve("Shop", APPS)[0] == "ambiguous")
check("vazio", resolve("", APPS)[0] == "notfound")

# --- fonte ---
check("queries MAIN/LAUNCHER", "android.intent.category.LAUNCHER" in MANIFEST
      and MANIFEST.count("<queries>") == 1)
check("policy existe", "object AppLaunchPolicy" in POLICY)
check("queryIntentActivities", "queryIntentActivities" in SERVICE)
check("componente exato", "setClassName(c.packageName, c.activityName)" in SERVICE)
check("bloqueado apos resolver", "isPackageBlocked(c.packageName)" in SERVICE)
check("confirma primeiro plano", "verifyForeground" in SERVICE)
check("fallback launcher HOME", "GLOBAL_ACTION_HOME" in SERVICE
      and "launcherFallback" in SERVICE)
check("indicador antes do toque", "touchIndicator.show(bounds.centerX()" in SERVICE)
check("erro falado", "speakFriendly" in SERVICE and "assist_speak" in SERVICE)
check("friendly_message", "friendly_message" in SERVICE)
check("timeout open 12s", '"assist_open" -> 12_000L' in RELAY)
check("cliente nome composto", '" ".join(args[1:])' in CLIENT)
check("cliente erros novos", "app_not_found" in CLIENT and "app_ambiguous" in CLIENT)
check("sem erro cru no_launch_intent", chr(34)+"no_launch_intent"+chr(34) not in SERVICE)

print(f"{passed}/{passed+failed}")
raise SystemExit(1 if failed else 0)
