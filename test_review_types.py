#!/usr/bin/env python3
"""Regressão CI build #211: F-17 deletou FileListing.kt como código
morto, mas a data class ListedFile vivia lá e é usada de verdade —
compilação Kotlin quebrou (Unresolved reference 'ListedFile').

Check de fonte: ListedFile definido exatamente uma vez no pacote,
com os campos do contrato; classes mortas removidas na F-17 sem
referência de código; toda referência a ListedFile resolve.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).parent
SRC = ROOT / "app/src/main/java/com/jonathas/musebridge"
files = {p.name: p.read_text(encoding="utf-8") for p in SRC.glob("*.kt")}
checks = []


def check(name, ok):
    checks.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name)


defs = [(name, m) for name, text in files.items()
        for m in re.finditer(r"\bdata\s+class\s+ListedFile\s*\((.*?)\)", text, re.S)]
check("ListedFile definido exatamente uma vez", len(defs) == 1)
if defs:
    body = defs[0][1].group(1)
    for field, typ in [("name", "String"), ("sizeBytes", "Long"),
                       ("lastModifiedMs", "Long"), ("uri", "String"),
                       ("isFolder", "Boolean")]:
        check(f"campo {field}: {typ}",
              re.search(rf"\bval\s+{field}\s*:\s*{typ}\b", body) is not None)
    check("definição mora em arquivo vivo (AnyDirectoryAccess.kt)",
          defs[0][0] == "AnyDirectoryAccess.kt")

refs = [name for name, text in files.items()
        if re.search(r"\bListedFile\b", text)]
check("referências a ListedFile existem (uso real)", len(refs) >= 2)

for dead in ["FileListing", "BridgeService", "BridgeCommand"]:
    # BridgeCommandExecutor não conta; comentários também não.
    hits = []
    for name, text in files.items():
        code = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
        code = re.sub(r"//.*", "", code)
        if re.search(rf"\b{dead}\b", code):
            hits.append(name)
    check(f"{dead} (morto F-17) sem referência de código", not hits)

failed = [n for n, ok in checks if not ok]
print(f"\nRESULTADO: {'PASS' if not failed else 'FAIL'} "
      f"({len(checks) - len(failed)}/{len(checks)} checks)")
sys.exit(1 if failed else 0)
