#!/usr/bin/env python3
"""Provas da frente UI/TOKEN/CÓDIGO MORTO/ORGANIZAÇÃO (Fase B):
F-05 honestidade, F-11 token, F-15 watch_id, F-17 código morto e
P2-5 organização generalizada.

Organização: testes de comportamento com diretórios temporários e
executor local/falso (plano não move, aprovação obrigatória, plano
editado após aprovação recusado, "A revisar", duplicados, grandes,
companheiros, resume, nunca sobrescreve, legado SNES).
UI/Kotlin: varredura de fontes (Kotlin não compila na VM; o que se
prova aqui é o texto/estrutura, o comportamento no aparelho é CI +
teste no POCO).
"""
import json
import os
import re
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import muse_relay_organize as org

ROOT = os.path.dirname(os.path.abspath(__file__))
PASS = FAIL = 0


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print("PASS %s" % name)
    else:
        FAIL += 1
        print("FAIL %s %s" % (name, detail))


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


RULES = {
    "categorias": [
        {"nome": "RPG", "palavras_chave": ["final fantasy", "chrono"]},
        {"nome": "Documentos", "extensoes": [".pdf"],
         "conteudo_contem": ["nota fiscal"]},
        {"nome": "Fotos", "extensoes": [".jpg"]},
    ],
    "tamanho_grande_bytes": 1000,
}


def make_files(base, spec):
    for rel, content in spec.items():
        path = os.path.join(base, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(content if isinstance(content, bytes)
                    else content.encode())


# ---------------------------------------------------------- organização

def test_plan_and_execute():
    with tempfile.TemporaryDirectory() as base:
        make_files(base, {
            "Final Fantasy VI.sfc": b"rom",
            "Final Fantasy VI.srm": b"save",          # companheiro
            "contrato.pdf": b"%PDF",
            "recibo.txt": "nota fiscal numero 1",     # por conteúdo
            "foto.jpg": b"\xff\xd8",
            "misterio.xyz": b"?",                     # A revisar
            "grande.bin": b"x" * 2000,                # grande sinalizado
        })
        entries = org._local_entries(base, recursive=False)
        existing = org._existing_rel_paths(base, entries)
        plan = org.build_plan(entries, base, RULES, existing)
        dests = {os.path.basename(m["origem"]): m["categoria"]
                 for m in plan["movimentos"]}
        check("plano classifica por tema/extensão/conteúdo",
              dests.get("Final Fantasy VI.sfc") == "RPG"
              and dests.get("contrato.pdf") == "Documentos"
              and dests.get("recibo.txt") == "Documentos"
              and dests.get("foto.jpg") == "Fotos", str(dests))
        check("companheiro acompanha o principal",
              dests.get("Final Fantasy VI.srm") == "RPG", str(dests))
        check("inclassificável vai para A revisar",
              dests.get("misterio.xyz") == "A revisar", str(dests))
        check("arquivo grande sinalizado",
              any(g["caminho"] == "grande.bin"
                  for g in plan["arquivos_grandes"]))
        check("plano não move nada",
              os.path.exists(os.path.join(base, "Final Fantasy VI.sfc"))
              and not os.path.exists(os.path.join(base, "RPG")))

        # Sem aprovação: recusa e executor nem é chamado.
        class ExplodingExecutor(org.LocalExecutor):
            def move(self, src, dest):
                raise AssertionError("move chamado sem aprovação")
        try:
            org.execute_plan(plan, ExplodingExecutor())
            check("sem aprovação recusa", False)
        except ValueError:
            check("sem aprovação recusa", True)
        check("recusa não moveu nada",
              os.path.exists(os.path.join(base, "contrato.pdf")))

        # Aprovado e depois editado: hash não bate, recusa.
        org.approve_plan(plan)
        plan["movimentos"][0]["destino"] += ".editado"
        try:
            org.execute_plan(plan, ExplodingExecutor())
            check("plano editado após aprovação recusa", False)
        except ValueError:
            check("plano editado após aprovação recusa", True)
        plan["movimentos"][0]["destino"] = \
            plan["movimentos"][0]["destino"][:-len(".editado")]

        progress = os.path.join(base, "progresso.jsonl")
        moved, failed, _ = org.execute_plan(
            plan, org.LocalExecutor(), progress, log=lambda *_: None)
        check("executa aprovado", failed == 0 and moved == len(
            plan["movimentos"]), "moved=%d failed=%d" % (moved, failed))
        check("arquivos nos destinos",
              os.path.exists(os.path.join(base, "RPG", "Final Fantasy VI.sfc"))
              and os.path.exists(os.path.join(base, "A revisar", "misterio.xyz")))

        # Resume: segunda execução é no-op (progresso + destino existe).
        moved2, failed2, _ = org.execute_plan(
            plan, org.LocalExecutor(), progress, log=lambda *_: None)
        check("resume não refaz nem falha", failed2 == 0
              and moved2 == moved, "moved2=%d failed2=%d" % (moved2, failed2))


def test_duplicates_and_collision():
    with tempfile.TemporaryDirectory() as base:
        make_files(base, {
            "a/foto.jpg": b"12345",
            "b/foto.jpg": b"12345",       # duplicado (nome+tamanho)
            "Documentos/contrato.pdf": b"antigo",
            "contrato.pdf": b"novo",      # destino já existe
        })
        entries = org._local_entries(base, recursive=True)
        existing = org._existing_rel_paths(base, entries)
        plan = org.build_plan(entries, base, RULES, existing)
        check("duplicado sinalizado",
              len(plan["duplicados"]) == 1
              and plan["duplicados"][0]["nome"] == "foto.jpg",
              str(plan["duplicados"]))
        contrato = [m for m in plan["movimentos"]
                    if m["origem"].endswith("/contrato.pdf")
                    and "/Documentos/" not in m["origem"]]
        check("colisão de destino não planeja sobrescrever",
              contrato and contrato[0]["categoria"] == "A revisar"
              and "não sobrescreve" in contrato[0]["motivo"],
              str(contrato))
        org.approve_plan(plan)
        moved, failed, _ = org.execute_plan(
            plan, org.LocalExecutor(), None, log=lambda *_: None)
        with open(os.path.join(base, "Documentos", "contrato.pdf"), "rb") as f:
            check("nunca sobrescreve destino existente",
                  f.read() == b"antigo")
        # Um dos foto.jpg colide no destino e fica sinalizado; o outro move.
        check("duplicado não é apagado",
              os.path.exists(os.path.join(base, "Fotos", "foto.jpg"))
              and (os.path.exists(os.path.join(base, "a", "foto.jpg"))
                   or os.path.exists(os.path.join(base, "b", "foto.jpg"))
                   or os.path.exists(
                       os.path.join(base, "A revisar", "foto.jpg"))),
              "moved=%d failed=%d" % (moved, failed))


def test_never_overwrite_executor():
    with tempfile.TemporaryDirectory() as base:
        make_files(base, {"origem.txt": b"novo", "destino.txt": b"velho"})
        ok, err = org.LocalExecutor().move(
            os.path.join(base, "origem.txt"),
            os.path.join(base, "destino.txt"))
        with open(os.path.join(base, "destino.txt"), "rb") as f:
            content = f.read()
        check("executor local recusa sobrescrever",
              not ok and content == b"velho", err or "")


def test_legacy_snes():
    plan = org.legacy_snes_plan(
        [{"arquivo": "Jogo.sfc", "categoria": "RPG", "tamanho": 10}])
    m = plan["movimentos"][0]
    check("legado SNES converte origem/destino",
          m["origem"] == org.SNES_BASE + "/Jogo.sfc"
          and m["destino"] == org.SNES_BASE + "/RPG/Jogo.sfc", str(m))
    check("legado SNES exige aprovação (quebra declarada)",
          org.check_approval(plan) is not None)
    org.approve_plan(plan)
    check("legado SNES aprovado pode executar",
          org.check_approval(plan) is None)


def test_cli_local_roundtrip():
    with tempfile.TemporaryDirectory() as base:
        make_files(base, {"foto.jpg": b"123", "outro.xyz": b"?"})
        rules_path = os.path.join(base, "regras.json")
        plan_path = os.path.join(base, "plano.json")
        with open(rules_path, "w", encoding="utf-8") as f:
            json.dump(RULES, f)
        rc = org.main(["plano", "--pasta", base, "--regras", rules_path,
                       "--saida", plan_path, "--local"])
        check("CLI plano gera sem mover",
              rc == 0 and os.path.exists(os.path.join(base, "foto.jpg")))
        rc = org.main(["executar", plan_path, "--local"])
        check("CLI executar sem aprovação recusa (rc=4)",
              rc == 4 and os.path.exists(os.path.join(base, "foto.jpg")))
        rc = org.main(["aprovar", plan_path])
        check("CLI aprovar carimba", rc == 0)
        rc = org.main(["executar", plan_path, "--local"])
        check("CLI executar aprovado move",
              rc == 0 and os.path.exists(os.path.join(base, "Fotos", "foto.jpg"))
              and os.path.exists(os.path.join(base, "A revisar", "outro.xyz")))


# ------------------------------------------------------- varredura fontes

MAIN = "app/src/main/java/com/jonathas/musebridge/MainActivity.kt"


def test_f05_honesty():
    main = read(MAIN)
    check("F-05 some a promessa falsa de restrição por pasta",
          "só age nos diretórios que você liberou" not in main
          and "só dentro do que você liberou" not in main)
    for trecho in ("armazenamento \" +\n                \"compartilhado inteiro",
                   "NÃO limitam o que o Muse alcança",
                   "não pede confirmação a cada comando",
                   "atalhos e organização, não um limite",
                   "Apagar um arquivo ou uma pasta vazia",
                   "mover/renomear arquivos e pastas"):
        check("F-05 texto honesto presente: %s" % trecho[:40],
              trecho in main)
    manifest = read("app/src/main/AndroidManifest.xml")
    check("F-05 manifest sem o comentário falso SAF-only",
          "never from a storage permission" not in manifest
          and "não uma" in manifest)
    instr = read("app/src/main/assets/muse_instructions.txt")
    check("F-05 instruções dizem o alcance real",
          "ALCANCE REAL" in instr
          and "não uma fronteira" in instr
          and "muse_relay_organize.py" in instr)


def test_f11_token():
    main = read(MAIN)
    check("F-11 clipboard sensível API 33 com fallback",
          "EXTRA_IS_SENSITIVE" in main
          and "VERSION_CODES.TIRAMISU" in main
          and "copySensitive(\"Muse Bridge chave\"" in main)
    check("F-11 QR oculto por padrão",
          "qrImage.visibility = android.view.View.GONE" in main
          and '"Mostrar QR code"' in main
          and '"Ocultar QR code"' in main)
    # O desenho do QR só é gerado dentro de setQrVisible (ação explícita),
    # não mais no onCreate.
    oncreate = main[main.index("override fun onCreate"):]
    check("F-11 QR não é gerado no onCreate",
          "QRCodeWriter" not in oncreate
          and main.count("QRCodeWriter") == 1
          and "private fun setQrVisible" in main)
    check("F-11 ocultar apaga o desenho e auto-oculta",
          "image.setImageBitmap(null)" in main
          and "private fun hideSecrets()" in main
          and main.count("hideSecrets()") >= 3)  # aba, onPause, def


def test_f15_watch():
    main = read(MAIN)
    watch = read("app/src/main/java/com/jonathas/musebridge/WatchId.kt")
    check("F-15 watch_id oculto por padrão na Início",
          "setWatchIdVisible(false)" in main
          and "(oculto)" in main
          and "watchIdText).text = WatchId.get(this)" not in main)
    # 2026-12-20: ID derivado do ANDROID_ID (estavel em instalacao
    # limpa); prefs criptografadas guardam a epoca de rotacao e o
    # fallback aleatorio com migracao do legado.
    check("F-15 ID derivado + época/fallback em prefs criptografadas",
          "EncryptedSharedPreferences" in watch
          and "muse_bridge_watch" in watch
          and "Settings.Secure.ANDROID_ID" in watch
          and "EPOCH_KEY" in watch
          and "storedRandomId" in watch)
    check("F-15 rotação manual existe e avisa do monitoramento",
          "fun rotate" in watch and "WatchId.rotate(this@MainActivity)" in main
          and "atualizar o \" +" in main or "monitoramento" in main)
    check("F-15 contrato do watcher intacto (mesmo UUID no hello)",
          "GET /presence/<id>" in watch
          and "watch_id" in watch)


def test_f17_dead_code():
    check("F-17 BridgeService removido",
          not os.path.exists(os.path.join(
              ROOT, "app/src/main/java/com/jonathas/musebridge/BridgeService.kt")))
    check("F-17 server/ legado removido",
          not os.path.exists(os.path.join(ROOT, "server")))
    manifest = read("app/src/main/AndroidManifest.xml")
    check("F-17 manifest sem BridgeService",
          'android:name=".BridgeService"' not in manifest)
    pairing = read("app/src/main/java/com/jonathas/musebridge/PairingMethods.kt")
    check("F-17 shortCode/newToken removidos, pairingLink fica",
          "fun shortCode" not in pairing and "fun newToken" not in pairing
          and "fun pairingLink" in pairing)
    # Nenhuma referência de código (fora comentários) ao removido.
    refs = []
    for dirpath, _dirs, files in os.walk(os.path.join(ROOT, "app/src/main")):
        for name in files:
            if name.endswith((".kt", ".xml")):
                text = read(os.path.relpath(
                    os.path.join(dirpath, name), ROOT))
                for line in text.splitlines():
                    stripped = line.strip()
                    if stripped.startswith(("*", "//", "<!--")):
                        continue
                    if re.search(r"\bBridgeService\b|shortCode|newToken",
                                 line):
                        refs.append("%s: %s" % (name, stripped))
    check("F-17 sem referências de código ao removido", not refs,
          "; ".join(refs))
    main = read(MAIN)
    check("F-17 FolderGrantStore fica com papel declarado (só UI)",
          "FolderGrantStore(this)" in main
          and "FolderGrantStore só alimenta esta tela" in main)


def test_no_relay_jargon_in_ui_strings():
    main = read(MAIN)
    strings = re.findall(r'"([^"\\]*(?:\\.[^"\\]*)*)"', main)
    bad = [s for s in strings if re.search(r"\brelay\b", s, re.I)]
    check("UI sem jargão 'relay' nos textos", not bad, str(bad))


if __name__ == "__main__":
    test_plan_and_execute()
    test_duplicates_and_collision()
    test_never_overwrite_executor()
    test_legacy_snes()
    test_cli_local_roundtrip()
    test_f05_honesty()
    test_f11_token()
    test_f15_watch()
    test_f17_dead_code()
    test_no_relay_jargon_in_ui_strings()
    print("\n%d/%d PASS" % (PASS, PASS + FAIL))
    sys.exit(1 if FAIL else 0)
