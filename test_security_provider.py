#!/usr/bin/env python3
"""Regressão F-01 (revisão de segurança 2026-12-12): nenhum
ContentProvider exportado sem autenticação no app.

O MuseBridgeProvider antigo era exported=true, sem permissão,
sem conferir token/validade/chamador e sem auditoria: qualquer
app instalado podia listar e ler arquivos do armazenamento
compartilhado ao alcance do Bridge. Ele nunca foi usado (o
caminho real é o relay E2E) e foi removido. Este teste varre o
manifest e as fontes para a superfície não voltar em silêncio:
provider novo só entra com exported=false ou permissão de
assinatura declarada, e a classe removida não pode reaparecer.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).parent
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
SRC = ROOT / "app/src/main/java/com/jonathas/musebridge"

checks = []


def check(name, ok):
    checks.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name)


manifest = MANIFEST.read_text(encoding="utf-8")
# Comentários XML fora: o comentário do F-01 cita o provider removido.
manifest_code = re.sub(r"<!--.*?-->", "", manifest, flags=re.S)

providers = re.findall(r"<provider\b[^>]*>", manifest_code)
check("manifest sem nenhum <provider>", not providers)
check(
    "manifest sem authorities com.jonathas.musebridge",
    "android:authorities" not in manifest_code,
)
check(
    "classe MuseBridgeProvider removida",
    not (SRC / "MuseBridgeProvider.kt").exists(),
)
offenders = [
    p.name
    for p in SRC.glob("*.kt")
    if "ContentProvider" in p.read_text(encoding="utf-8")
]
check(
    "nenhuma fonte estende/usa ContentProvider: %s" % (offenders or "nenhuma"),
    not offenders,
)
# Componentes exportados restantes precisam ser intencionais e
# conhecidos: launcher, serviço de acessibilidade (protegido pela
# permissão do sistema) — qualquer exported=true novo reprova aqui
# até ser justificado e registrado neste teste.
exported = re.findall(
    r'android:name="\.(\w+)"[^>]*android:exported="true"'
    r'|android:exported="true"[^>]*android:name="\.(\w+)"',
    manifest_code,
)
names = sorted({a or b for a, b in exported})
check(
    "exported=true só nos componentes conhecidos: %s" % names,
    set(names) <= {"MainActivity", "MuseAssistService"},
)

failed = [n for n, ok in checks if not ok]
print(
    "\nRESULTADO: %s (%d/%d checks)"
    % ("PASS" if not failed else "FAIL", len(checks) - len(failed), len(checks))
)
sys.exit(1 if failed else 0)
