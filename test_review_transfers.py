#!/usr/bin/env python3
"""Regressões da revisão adversarial (transferências/Drive/guardas/
audit) sobre a stack cd3c58e+a00d7c2.

Cada check prova um defeito encontrado na revisão: espelho Python
da política corrigida + checagem de fonte amarrando o espelho ao
Kotlin (o espelho sozinho não prova o app; compilação/Android só
CI/aparelho). Antes das correções este arquivo FALHA; depois, passa.

Uso: python3 test_review_transfers.py (0 = passou).
"""
import hashlib
import hmac
import os
import re
import sys

RESULTS = []
ROOT = os.path.dirname(os.path.abspath(__file__))
KT = os.path.join(ROOT, "app/src/main/java/com/jonathas/musebridge")


def check(name, cond, detail=""):
    RESULTS.append(bool(cond))
    print("%s %s%s" % ("PASS" if cond else "FAIL", name,
                       (" — " + detail) if detail and not cond else ""),
          flush=True)


def source(fname):
    with open(os.path.join(KT, fname), encoding="utf-8") as f:
        return f.read()


session_audit = source("SessionAuditLog.kt")
assist_audit = source("AssistAuditLog.kt")
drive_upload = source("DriveUpload.kt")
drive_account = source("DriveAccount.kt")
folder_store = source("FolderGrantStore.kt")

# ---------------------------------------------------------------------------
# B1 — Agregador F-08: janela vencida sem poll não pode perder o
# contador. Cenário real: categoria A abre janela em t=0 (flush
# agendado p/ 60 s), B abre em t=50 s; flush em 60 s colhe A e
# reagenda +60 s; B vence em 110 s e um evento B chega em 115 s,
# ANTES do flush de 120 s. Antes da correção, offer() substituía a
# janela vencida e os suprimidos de B sumiam sem resumo.
# ---------------------------------------------------------------------------

class AggregatorFixed:
    WINDOW = 60_000

    def __init__(self):
        self.windows = {}          # cat -> [start, suppressed]
        self.pending = []          # resumos vencidos aguardando poll

    def offer(self, cat, now):
        cur = self.windows.get(cat)
        if cur is None or now - cur[0] >= self.WINDOW:
            if cur is not None and cur[1] > 0:
                self.pending.append((cat, cur[1]))
            self.windows[cat] = [now, 0]
            return "LOG_FIRST"
        cur[1] += 1
        return "SUPPRESSED"

    def poll(self, now):
        out, self.pending = self.pending, []
        due = [(c, w[1]) for c, w in self.windows.items()
               if now - w[0] >= self.WINDOW]
        for c, _ in due:
            del self.windows[c]
        return out + [(c, n) for c, n in due if n > 0]

    def has_open(self):
        return bool(self.windows) or bool(self.pending)


agg = AggregatorFixed()
agg.offer("a", 0)
for t in range(1, 10):
    agg.offer("a", t * 100)
agg.offer("b", 50_000)
for t in range(1, 8):
    agg.offer("b", 50_000 + t * 100)
check("B1 flush colhe A e mantém B aberta",
      agg.poll(60_000) == [("a", 9)] and agg.has_open())
# B vence em 110 s; evento novo em 115 s, antes do flush (120 s).
check("B1 evento após vencimento é primeiro de janela nova",
      agg.offer("b", 115_000) == "LOG_FIRST")
check("B1 contador da janela vencida não se perde",
      agg.poll(120_000) == [("b", 7)])
check("B1 fonte: agregador guarda resumos pendentes",
      "pendingSummaries" in session_audit)

# ---------------------------------------------------------------------------
# B2 — Audit: entries corrompido/adulterado não pode ser apagado
# em silêncio pelo próximo log(). Antes: parse falho -> JSONArray
# vazio -> cadeia nova a partir de GENESIS com seq da âncora+1 ->
# verifyChain passava e a evidência sumia. Correção: raw preservado
# (chave separada, teto), entrada audit_chain_corrupt encadeada no
# hash do raw, e só então o evento pedido.
# ---------------------------------------------------------------------------

SECRET = b"s" * 32

def mac(payload):
    return hmac.new(SECRET, payload.encode(),
                    hashlib.sha256).hexdigest()

class AuditFixed:
    def __init__(self):
        self.entries, self.anchor, self.corrupt_raw = [], None, None

    def _append(self, event, detail, prev, ts):
        last_seq = self.entries[-1]["seq"] if self.entries else 0
        seq = max(self.anchor[0] if self.anchor else 0, last_seq) + 1
        h = mac("%s|%s|%s|%s|%s" % (prev, ts, seq, event, detail))
        self.entries.append(dict(ts=ts, event=event, detail=detail,
                                 prev=prev, hash=h, seq=seq))
        self.anchor = (seq, h)
        return h

    def log(self, event, detail="", ts=1000, raw_override=None):
        # raw_override simula o conteúdo das prefs (corrompido).
        if raw_override is not None:
            self.corrupt_raw = raw_override[:65536]
            digest = hashlib.sha256(
                raw_override.encode()).hexdigest()
            prev = self._append(
                "audit_chain_corrupt",
                "prev_log_unparseable sha256=" + digest[:16],
                "CORRUPT", ts)
            self._append(event, detail, prev, ts)
            return
        prev = self.entries[-1]["hash"] if self.entries else "GENESIS"
        self._append(event, detail, prev, ts)

a = AuditFixed()
a.log("file_cmd", "cmd=delete result=ok")
a.log("file_cmd", "cmd=send result=ok",
      raw_override="{lixo adulterado")
check("B2 corrupção vira entrada visível na cadeia",
      [e["event"] for e in a.entries][-2:] ==
      ["audit_chain_corrupt", "file_cmd"])
check("B2 raw corrompido preservado p/ perícia",
      a.corrupt_raw == "{lixo adulterado")
check("B2 seq continua da âncora (sem reuso)",
      [e["seq"] for e in a.entries] == [1, 2, 3])
check("B2 fonte: SessionAuditLog preserva e marca corrupção",
      "audit_chain_corrupt" in session_audit
      and "corrupt" in session_audit.lower())
check("B2 fonte: AssistAuditLog idem",
      "audit_chain_corrupt" in assist_audit)
check("B2 fonte: entries=[] com âncora também marca (wipe)",
      "entries_empty_with_anchor" in session_audit
      and "entries_empty_with_anchor" in assist_audit)

# ---------------------------------------------------------------------------
# B3 — commit() ignorado: se a escrita das entradas falha (disco
# cheio) e a âncora avança mesmo assim, verifyChain acusa
# adulteração falsa para sempre. Correção: âncora só após commit
# das entradas confirmado (nos dois logs + segredo).
# ---------------------------------------------------------------------------
for name, src in [("SessionAuditLog", session_audit),
                  ("AssistAuditLog", assist_audit)]:
    check("B3 fonte: %s confere commit antes da âncora" % name,
          re.search(r"val committed\s*=.*?commit\(\)", src, re.S) is not None
          and "if (committed)" in src)

# ---------------------------------------------------------------------------
# B4 — DriveUpload: stream de leitura nunca fechado (uploadFile e
# upload). O MediaHttpUploader não garante fechar em aborto/erro;
# cada upload vazava um descritor até o GC. Correção: use{}.
# ---------------------------------------------------------------------------
check("B4 fonte: uploadFile fecha o stream (use)",
      "GuardedInputStream(it, abortReason)" in drive_upload
      and ".use {" in drive_upload)
check("B4 fonte: upload(Uri) fecha o stream (use)",
      drive_upload.count(".use {") >= 2)
check("B4 fonte: tamanho lido uma vez só no uploadFile",
      "val fileLength = file.length()" in drive_upload)

# ---------------------------------------------------------------------------
# B5 — FolderGrantStore.remove: releasePersistableUriPermission
# lança SecurityException se a permissão não estiver mais retida;
# antes lançava ANTES de atualizar as prefs -> pasta presa para
# sempre e crash a cada tentativa. Correção: prefs sempre
# atualizadas, release em try/catch.
# ---------------------------------------------------------------------------
check("B5 fonte: remove tolera permissão já liberada",
      "SecurityException" in folder_store
      and folder_store.index("putStringSet")
      < folder_store.index("releasePersistableUriPermission"))

# ---------------------------------------------------------------------------
# B6 — DriveAccount.signOut: listener roda na main thread e
# SessionAuditLog.log faz parse de até 1000 entradas + 2 commit()
# síncronos + cofre cifrado -> jank/ANR. Correção: registro fora
# da main thread.
# ---------------------------------------------------------------------------
check("B6 fonte: registro do signOut fora da main thread",
      "addOnCompleteListener" in drive_account
      and ("Thread {" in drive_account))

# ---------------------------------------------------------------------------
# B7 — AuditChain recriava EncryptedSharedPreferences + MasterKey
# (Keystore) a cada anchor()/setAnchor() — 2x por entrada de
# auditoria, sob @Synchronized. Correção: instância em cache com
# applicationContext.
# ---------------------------------------------------------------------------
check("B7 fonte: cofre da âncora em cache",
      "cachedPrefs" in session_audit
      and "applicationContext" in session_audit)

print()
print("RESULTADO: %s (%d/%d checks)" % (
    "PASS" if all(RESULTS) else "FAIL",
    sum(RESULTS), len(RESULTS)))
sys.exit(0 if all(RESULTS) else 1)
