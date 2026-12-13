#!/usr/bin/env python3
"""Revisão adversarial pré-build (frente UI/manifest/instruções/
organização): regressões dos defeitos achados no teste de mesa.

Organização: pacing por comando vs rate limit do app (20/10 s),
progresso vinculado ao plano e à origem recriada, listagem do
celular com erro nunca vira plano incompleto silencioso, nomes/
regras validados (traversal, palavra-chave vazia, regex inválida),
companheiro só do mesmo diretório, subpastas sinalizadas, mkdir
local sobre arquivo vira falha registrada, CLI recusa plano
local/celular trocado.
UI/manifest/instruções: varredura de fontes (Kotlin não compila na
VM; comportamento no aparelho é CI + checklist §13).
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


# ---------------------------------------------------------- organização

def test_pacing_per_command():
    """RelayExecutor espaça COMANDOS: com o rate limit do app
    (20/10 s) simulado, 15 itens (exists+move) não tomam
    rate_limited. Relógio virtual: time.sleep/time.time do módulo
    são substituídos e restaurados."""
    clock = [1000.0]
    real_sleep, real_time = org.time.sleep, org.time.time
    org.time.sleep = lambda s: clock.__setitem__(0, clock[0] + s)
    org.time.time = lambda: clock[0]
    try:
        ex = org.RelayExecutor.__new__(org.RelayExecutor)
        ex.conn = object()
        ex._last_cmd_at = 0.0
        sent_at = []

        class FakeConn:
            def send(self, obj):
                sent_at.append(clock[0])

            def close(self):
                pass
        ex.conn = FakeConn()
        ex._connect = lambda: True
        # Respostas do app, já com o rate limit aplicado na chegada.
        arrivals = []

        def fake_wait(cmd, key=None, timeout=30):
            arrivals.append(clock[0])
            recent = [t for t in arrivals if clock[0] - t <= 10.0]
            if len(recent) > 20:
                return {"cmd": cmd, "error": "rate_limited"}, None
            if cmd == "exists":
                return {"cmd": cmd, "exists": False}, None
            if cmd == "mkdir":
                return {"cmd": cmd, "ok": True}, None
            return {"cmd": cmd, "ok": True, "src": key[1]}, None
        ex._wait = fake_wait
        plan = {"base": "/b", "movimentos": [
            {"origem": "/b/f%02d" % i, "destino": "/b/Cat/f%02d" % i}
            for i in range(15)], "aprovacao": None}
        org.approve_plan(plan)
        moved, failed, failures = org.execute_plan(
            plan, ex, None, log=lambda *_: None)
        gaps = [b - a for a, b in zip(sent_at, sent_at[1:])]
        check("pacing por comando respeita 20/10s (15 itens)",
              failed == 0 and moved == 15
              and all(g >= 0.55 - 1e-9 for g in gaps),
              "moved=%d failed=%d gaps=%s" % (moved, failed, gaps[:5]))
    finally:
        org.time.sleep, org.time.time = real_sleep, real_time


def test_progress_bound_to_plan_and_source():
    rules = {"categorias": [{"nome": "Fotos", "extensoes": [".jpg"]}]}
    with tempfile.TemporaryDirectory() as base:
        with open(os.path.join(base, "foto.jpg"), "wb") as f:
            f.write(b"1")
        entries = org._local_entries(base, False)
        plan = org.build_plan(entries, base, rules,
                              org._existing_rel_paths(base, entries))
        org.approve_plan(plan)
        prog = os.path.join(base, "p.jsonl")
        moved, failed, _ = org.execute_plan(
            plan, org.LocalExecutor(), prog, log=lambda *_: None)
        check("progresso: primeira execução move",
              (moved, failed) == (1, 0))
        # Arquivo novo com o mesmo nome: progresso não pode pular
        # nem contar como movido; destino existe -> falha honesta.
        with open(os.path.join(base, "foto.jpg"), "wb") as f:
            f.write(b"novo")
        moved, failed, _ = org.execute_plan(
            plan, org.LocalExecutor(), prog, log=lambda *_: None)
        check("progresso não pula origem recriada",
              failed == 1 and moved == 0
              and os.path.exists(os.path.join(base, "foto.jpg")),
              "moved=%d failed=%d" % (moved, failed))
        # Progresso de outro plano (hash diferente) é ignorado:
        # sem a origem e sem o destino, não conta como movido.
        os.remove(os.path.join(base, "foto.jpg"))
        os.remove(os.path.join(base, "Fotos", "foto.jpg"))
        other = dict(plan, movimentos=[
            {"origem": base + "/foto.jpg",
             "destino": base + "/Outra/foto.jpg"}])
        org.approve_plan(other)
        moved, failed, _ = org.execute_plan(
            other, org.LocalExecutor(), prog, log=lambda *_: None)
        check("progresso de outro plano não conta movimento",
              moved == 0 and failed == 1,
              "moved=%d failed=%d" % (moved, failed))


def test_list_folder_errors():
    ex = org.RelayExecutor.__new__(org.RelayExecutor)
    ex._run = lambda obj, cmd, key=None: (
        {"cmd": cmd, "error": "rate_limited"}, None)
    try:
        ex.list_folder("/storage/emulated/0/X")
        check("list_folder com erro do app levanta", False)
    except RuntimeError:
        check("list_folder com erro do app levanta", True)
    # Página vazia antes de cobrir o total: incompleta, não plano.
    answers = iter([({"cmd": "count", "count": 150}, None),
                    ({"cmd": "list", "files": [], "count": 150}, None)])
    ex._run = lambda obj, cmd, key=None: next(answers)
    try:
        ex.list_folder("/storage/emulated/0/X")
        check("list_folder incompleta levanta", False)
    except RuntimeError:
        check("list_folder incompleta levanta", True)
    # Paginação completa: 150 itens em 2 páginas.
    page1 = [{"name": "f%03d" % i, "isFolder": False, "size": 1}
             for i in range(100)]
    page2 = [{"name": "f%03d" % i, "isFolder": i == 149, "size": 1}
             for i in range(100, 150)]
    answers = iter([({"cmd": "count", "count": 150}, None),
                    ({"cmd": "list", "files": page1, "count": 150}, None),
                    ({"cmd": "list", "files": page2, "count": 150}, None)])
    ex._run = lambda obj, cmd, key=None: next(answers)
    entries = ex.list_folder("/storage/emulated/0/X")
    check("list_folder pagina 100+50", len(entries) == 150
          and entries[-1]["pasta"] is True)


def test_validation():
    def raises(fn):
        try:
            fn()
            return False
        except ValueError:
            return True
    entry = [{"caminho": "a.txt", "tamanho": 1}]
    check("categoria com traversal recusada", raises(lambda: org.build_plan(
        entry, "/base",
        {"categorias": [{"nome": "../fora", "extensoes": [".txt"]}]}, [])))
    check("pasta_revisao com caminho recusada", raises(lambda: org.build_plan(
        entry, "/base", {"categorias": [], "pasta_revisao": "a/b"}, [])))
    check("palavra-chave vazia recusada", raises(lambda: org.build_plan(
        entry, "/base",
        {"categorias": [{"nome": "Tudo", "palavras_chave": [""]}]}, [])))
    check("regex inválida vira ValueError claro", raises(
        lambda: org.build_plan(
            entry, "/base",
            {"categorias": [{"nome": "X", "padroes": ["("]}]}, [])))
    check("legado SNES com traversal recusado", raises(
        lambda: org.legacy_snes_plan(
            [{"arquivo": "../../x.txt", "categoria": "RPG"}])))
    check("caminho de entrada fora da base recusado", raises(
        lambda: org.build_plan(
            [{"caminho": "../a.txt", "tamanho": 1}], "/base",
            {"categorias": []}, [])))
    plan = org.build_plan(
        [{"caminho": "a.pdf", "tamanho": 1}], "/base",
        {"categorias": [{"nome": "Docs", "extensoes": ["pdf"]}]}, [])
    check("extensão sem ponto casa mesmo assim",
          plan["movimentos"][0]["categoria"] == "Docs")


def test_companion_and_subfolders():
    entries = [{"caminho": "a/jogo.sfc", "tamanho": 1},
               {"caminho": "b/jogo.srm", "tamanho": 1},
               {"caminho": "a/jogo.srm", "tamanho": 1},
               {"caminho": "Sub", "tamanho": 0, "pasta": True}]
    plan = org.build_plan(
        entries, "/base",
        {"categorias": [{"nome": "RPG", "palavras_chave": ["jogo.sfc"]}]},
        [])
    by_origin = {m["origem"]: m["categoria"] for m in plan["movimentos"]}
    check("companheiro só do mesmo diretório",
          by_origin.get("/base/a/jogo.srm") == "RPG"
          and by_origin.get("/base/b/jogo.srm") == "A revisar",
          str(by_origin))
    check("subpasta sinalizada no plano",
          plan["subpastas_ignoradas"] == ["Sub"]
          and plan["resumo"]["subpastas_ignoradas"] == 1)


def test_local_mkdir_collision():
    with tempfile.TemporaryDirectory() as base:
        with open(os.path.join(base, "RPG"), "wb") as f:
            f.write(b"x")
        ok, err = org.LocalExecutor().mkdir(os.path.join(base, "RPG"))
        check("mkdir local sobre arquivo falha registrada, sem crash",
              not ok and bool(err))


def test_cli_local_phone_mismatch():
    with tempfile.TemporaryDirectory() as base:
        plan = org.legacy_snes_plan(
            [{"arquivo": "Jogo.sfc", "categoria": "RPG"}])
        org.approve_plan(plan)
        path = os.path.join(base, "plano.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(plan, f)
        rc = org.main(["executar", path, "--local"])
        check("CLI recusa plano do celular com --local", rc == 4)


# ------------------------------------------------------- varredura fontes

MAIN = "app/src/main/java/com/jonathas/musebridge/MainActivity.kt"
LAYOUT = "app/src/main/res/layout/activity_main.xml"
INSTR = "app/src/main/assets/muse_instructions.txt"


def test_ui_honesty():
    main, layout, instr = read(MAIN), read(LAYOUT), read(INSTR)
    check("watch_id não é mais 'não é segredo' na UI/instruções",
          "Não é segredo" not in layout and "não é segredo" not in instr
          and "sondar" in layout and "sondar" in instr)
    check("instruções dizem protocolo v3 (não v2)",
          "protocolo v3" in instr and "(protocolo v2" not in instr)
    check("instruções não negam a galeria que o alcance inclui",
          "nem a galeria" not in instr and "DCIM" in instr)
    check("validade na UI inclui 6 horas (igual ao spinner)",
          "1 hora, 6 horas, 1 dia" in main)
    check("chave não selecionável (cópia só pelo botão sensível)",
          "textIsSelectable" not in layout)
    check("status não mente após auto-ocultar chave/QR",
          "Chave e QR code ocultos." in main)
    check("texto de cópia sensível só promete no Android 13+",
          main.count("VERSION_CODES.TIRAMISU") >= 2
          and "apague da área de transferência" in main)
    check("permissão de notificações pedida uma vez só",
          "notif_permission_requested" in main)


def test_manifest():
    manifest = read("app/src/main/AndroidManifest.xml")
    check("manifest sem READ_MEDIA_* mortas",
          "READ_MEDIA" not in manifest.replace(
              "<!-- Sem READ_MEDIA_*:", ""))
    exported = re.findall(
        r'android:name="\.(\w+)"[^>]*android:exported="true"', manifest)
    check("exported=true só MainActivity", exported == ["MainActivity"],
          str(exported))
    check("manifest sem provider (F-01)", "<provider" not in manifest)


def test_f17_no_refs():
    check("F-17 arquivos removidos ausentes",
          not os.path.exists(os.path.join(ROOT, "server"))
          and not os.path.exists(os.path.join(
              ROOT, "app/src/main/java/com/jonathas/musebridge/"
                    "BridgeCommand.kt"))
          and not os.path.exists(os.path.join(
              ROOT, "app/src/main/java/com/jonathas/musebridge/"
                    "FileListing.kt")))
    refs = []
    for dirpath, _dirs, files in os.walk(os.path.join(ROOT, "app/src/main")):
        for name in files:
            if name.endswith((".kt", ".xml")):
                text = read(os.path.relpath(
                    os.path.join(dirpath, name), ROOT))
                for line in text.splitlines():
                    if line.strip().startswith(("*", "//", "<!--")):
                        continue
                    if re.search(r"\bBridgeService\b|\bBridgeCommand\b"
                                 r"|\bFileListing\b", line):
                        refs.append("%s: %s" % (name, line.strip()))
    check("F-17 sem referências de código ao removido "
          "(BridgeCommandExecutor não conta)", not refs, "; ".join(refs))


if __name__ == "__main__":
    test_pacing_per_command()
    test_progress_bound_to_plan_and_source()
    test_list_folder_errors()
    test_validation()
    test_companion_and_subfolders()
    test_local_mkdir_collision()
    test_cli_local_phone_mismatch()
    test_ui_honesty()
    test_manifest()
    test_f17_no_refs()
    print("\n%d/%d PASS" % (PASS, PASS + FAIL))
    sys.exit(1 if FAIL else 0)
