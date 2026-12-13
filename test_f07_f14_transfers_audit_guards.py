#!/usr/bin/env python3
"""Teste das políticas da Fase B — transferências/audit/guardas
(F-07, F-08 parte app, F-09, F-10, F-12, F-14).

ESPELHO fiel, em Python, das políticas implementadas em
RelayService.kt (send em fluxo, prazos, guarda de transferência),
SessionAuditLog.kt (AuditChain + InvalidBlobAggregator),
AssistAuditLog.kt, ActivityLog.kt (redação/nome reduzido),
BridgeCommandExecutor.kt (blocklist/TOCTOU) e DriveUpload.kt
(destino, rede, stream guardado), mais checagens de fonte para o
espelho não divergir do Kotlin (constantes e pontos de chamada).

Prova o DESENHO: memória limitada à janela, prazos que destravam
a fila, cancelamento por expiração/revogação/Wi-Fi, cadeia que
detecta adulteração/truncamento, agregação sem esconder contador,
guardas de caminho. NÃO prova o Kotlin/Android: compilação,
threads reais, MediaHttpUploader e Keystore só CI/aparelho provam.

Uso: python3 test_f07_f14_transfers_audit_guards.py (0 = passou).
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


relay = source("RelayService.kt")
session_audit = source("SessionAuditLog.kt")
assist_audit = source("AssistAuditLog.kt")
activity = source("ActivityLog.kt")
executor = source("BridgeCommandExecutor.kt")
drive_upload = source("DriveUpload.kt")
drive_account = source("DriveAccount.kt")

# --- constantes conferidas contra o Kotlin (anti-divergência) ---
def const(src, name):
    m = re.search(name + r"\s*=\s*([0-9_]+)", src)
    return int(m.group(1).replace("_", "")) if m else None

CHUNK = 320 * 1024
WINDOW = 5
ACK_TIMEOUT = const(relay, "SEND_ACK_TIMEOUT_MS")
TOTAL_BASE = const(relay, "SEND_TOTAL_BASE_MS")
TOTAL_PER_CHUNK = const(relay, "SEND_TOTAL_PER_CHUNK_MS")
check("fonte: janela/bloco do send conferem",
      "SEND_CHUNK_BYTES = 320 * 1024" in relay
      and const(relay, "SEND_WINDOW") == WINDOW)
check("fonte: prazos do send presentes",
      ACK_TIMEOUT == 30_000 and TOTAL_BASE == 90_000
      and TOTAL_PER_CHUNK == 1_000)
check("fonte: janela de agregação 60 s",
      const(session_audit, "WINDOW_MS") == 60_000)

# ---------------------------------------------------------------------------
# F-09/F-10 — send em fluxo (espelho do laço de RelayService.sendFile)
# ---------------------------------------------------------------------------

class ShortReader:
    """Leitor que devolve no máximo `step` bytes por read (read
    parcial é legal na API File; o laço precisa preencher)."""
    def __init__(self, data, step=1000):
        self.data, self.pos, self.step = data, 0, step
        self.max_pos = 0

    def read_into(self, buf, off, length):
        n = min(length, self.step, len(self.data) - self.pos)
        if n <= 0:
            return 0
        buf[off:off + n] = self.data[self.pos:self.pos + n]
        self.pos += n
        self.max_pos = max(self.max_pos, self.pos)
        return n


def simulate_send(data, ack_plan, abort_at_round=None,
                  channel_dies_at_round=None, clock_step_ms=500):
    """ack_plan(round, sent_indices) -> índices confirmados na
    rodada. Devolve dict com resultado, pico de blocos em memória,
    pico de leitura adiantada e blocos recebidos remontados."""
    size = len(data)
    total = (size + CHUNK - 1) // CHUNK if size else 0
    reader = ShortReader(data)
    acked, buffered, received = set(), {}, {}
    next_to_read = 0
    now = last_progress = 0
    last_acked = 0
    peak_buffered = 0
    peak_readahead_chunks = 0
    total_timeout = TOTAL_BASE + total * TOTAL_PER_CHUNK
    rnd = 0
    while True:
        if len(acked) >= total:
            return dict(result="ok", received=received,
                        peak_buffered=peak_buffered,
                        peak_readahead=peak_readahead_chunks,
                        rounds=rnd)
        if len(acked) > last_acked:
            last_acked, last_progress = len(acked), now
        if abort_at_round is not None and rnd >= abort_at_round:
            return dict(result="key_expired", received=received,
                        peak_buffered=peak_buffered,
                        peak_readahead=peak_readahead_chunks,
                        rounds=rnd)
        if now - last_progress > ACK_TIMEOUT:
            return dict(result="ack_timeout", received=received,
                        peak_buffered=peak_buffered,
                        peak_readahead=peak_readahead_chunks,
                        rounds=rnd)
        if now > total_timeout:
            return dict(result="total_timeout", received=received,
                        peak_buffered=peak_buffered,
                        peak_readahead=peak_readahead_chunks,
                        rounds=rnd)
        base = next(i for i in range(total) if i not in acked)
        buffered = {i: b for i, b in buffered.items() if i >= base}
        while next_to_read < total and next_to_read < base + WINDOW:
            buf = bytearray(CHUNK)
            filled = 0
            while filled < CHUNK:
                n = reader.read_into(buf, filled, CHUNK - filled)
                if n <= 0:
                    break
                filled += n
            if filled == 0:
                return dict(result="file_changed", received=received,
                            peak_buffered=peak_buffered,
                            peak_readahead=peak_readahead_chunks,
                            rounds=rnd)
            buffered[next_to_read] = bytes(buf[:filled])
            next_to_read += 1
        peak_buffered = max(peak_buffered, len(buffered))
        peak_readahead_chunks = max(
            peak_readahead_chunks, next_to_read - base)
        if channel_dies_at_round is not None \
                and rnd >= channel_dies_at_round:
            return dict(result="channel_lost", received=received,
                        peak_buffered=peak_buffered,
                        peak_readahead=peak_readahead_chunks,
                        rounds=rnd)
        sent = [i for i in range(base, min(base + WINDOW, total))
                if i not in acked and i in buffered]
        for i in sent:
            received[i] = buffered[i]
        acked |= set(ack_plan(rnd, sent))
        now += clock_step_ms
        rnd += 1
        if rnd > 100000:
            raise AssertionError("laço não terminou")


def reassemble(received, size):
    out = bytearray(size)
    for i, chunk in received.items():
        out[i * CHUNK:i * CHUNK + len(chunk)] = chunk
    return bytes(out)


data = bytes((i * 7) % 251 for i in range(CHUNK * 23 + 12345))
r = simulate_send(data, lambda rnd, sent: sent)
check("F-09 arquivo grande chega íntegro com leitura parcial",
      r["result"] == "ok" and reassemble(r["received"], len(data)) == data)
check("F-09 memória limitada à janela (pico <= 5 blocos)",
      r["peak_buffered"] <= WINDOW, str(r["peak_buffered"]))
check("F-09 leitura adiantada limitada à janela",
      r["peak_readahead"] <= WINDOW, str(r["peak_readahead"]))

r = simulate_send(b"", lambda rnd, sent: sent)
check("F-09 arquivo vazio conclui sem blocos",
      r["result"] == "ok" and r["received"] == {})

# ack lento: confirma 1 bloco por rodada de 500 ms — completa.
r = simulate_send(data, lambda rnd, sent: sent[:1])
check("F-09 ack lento mas constante completa", r["result"] == "ok")

# ack nunca vem: destrava por ack_timeout, não trava para sempre.
r = simulate_send(data, lambda rnd, sent: [])
check("F-09 sem ack aborta por prazo de ack",
      r["result"] == "ack_timeout"
      and r["rounds"] * 500 > ACK_TIMEOUT)

# gotejamento: 1 ack a cada 29 s (abaixo do prazo de ack) estoura
# o prazo total proporcional.
small = bytes(CHUNK * 10)
state = {"t": 0}
def drip(rnd, sent):
    state["t"] += 1
    return sent[:1] if state["t"] % 58 == 0 else []
r = simulate_send(small, drip)
check("F-09 gotejamento aborta pelo prazo total proporcional",
      r["result"] == "total_timeout")

# expiração/revogação no meio: para de enviar blocos novos.
r = simulate_send(data, lambda rnd, sent: sent[:2],
                  abort_at_round=3)
sent_before = len(r["received"])
check("F-10 expiração no meio interrompe o envio",
      r["result"] == "key_expired" and sent_before < 24)

r = simulate_send(data, lambda rnd, sent: sent,
                  channel_dies_at_round=1)
check("F-09 canal caído aborta com channel_lost",
      r["result"] == "channel_lost")

check("fonte: send não carrega o arquivo inteiro",
      "val chunks = mutableListOf<String>()" not in relay
      and "chunks.add" not in relay
      and "nextToRead < base + SEND_WINDOW" in relay)
check("fonte: send/upload operam no canonicalizado",
      "sendFile(file, path)" in relay
      and "uploadToDrive(file, path, driveFolderId)" in relay
      and "java.io.File(path)" not in relay.split("sendFile")[1][:4000])

# ---------------------------------------------------------------------------
# F-10 — guarda de transferência: pontos de cancelamento
# ---------------------------------------------------------------------------
for site in ["cancelActiveTransfers(\"key_expired\")",
             "cancelActiveTransfers(\"pairing_revoked\")",
             "cancelActiveTransfers(\"user_shutdown\")",
             "cancelActiveTransfers(\"service_restarted\")",
             "transferAbortReason(startGeneration)"]:
    check("fonte: cancelamento presente: " + site, site in relay)
check("fonte: Desligar registra transferência de forma síncrona",
      "logSync" in relay and "activeTransferLabel" in relay)

# ---------------------------------------------------------------------------
# F-07 — cadeia de auditoria com segredo e âncora (espelho)
# ---------------------------------------------------------------------------

SECRET = b"s" * 32

def mac(payload, secret=SECRET):
    return hmac.new(secret, payload.encode(), hashlib.sha256).hexdigest()

def legacy_hash(prev, ts, event, detail):
    return hashlib.sha256(
        ("%s|%s|%s|%s" % (prev, ts, event, detail)).encode()
    ).hexdigest()

class AuditMirror:
    def __init__(self, max_entries=1000):
        self.entries, self.anchor, self.max = [], None, max_entries

    def log(self, event, detail="", ts=1000):
        prev = self.entries[-1]["hash"] if self.entries else "GENESIS"
        last_seq = self.entries[-1]["seq"] if self.entries else 0
        seq = max(self.anchor[0] if self.anchor else 0, last_seq) + 1
        h = mac("%s|%s|%s|%s|%s" % (prev, ts, seq, event, detail))
        self.entries.append(dict(ts=ts, event=event, detail=detail,
                                 prev=prev, hash=h, seq=seq))
        while len(self.entries) > self.max:
            self.entries.pop(0)
        self.anchor = (seq, h)

    def log_legacy(self, event, detail="", ts=900):
        prev = self.entries[-1]["hash"] if self.entries else "GENESIS"
        h = legacy_hash(prev, ts, event, detail)
        self.entries.append(dict(ts=ts, event=event, detail=detail,
                                 prev=prev, hash=h, seq=0))

    def verify(self):
        for i, e in enumerate(self.entries):
            if e["seq"] > 0:
                recomputed = mac("%s|%s|%s|%s|%s" % (
                    e["prev"], e["ts"], e["seq"], e["event"],
                    e["detail"]))
            else:
                recomputed = legacy_hash(e["prev"], e["ts"],
                                         e["event"], e["detail"])
            if recomputed != e["hash"]:
                return False
            if i > 0 and e["prev"] != self.entries[i - 1]["hash"]:
                return False
        if self.anchor is None:
            return True
        if not self.entries:
            return False
        seqs = [e["seq"] for e in self.entries]
        if seqs[-1] < self.anchor[0]:
            return False
        if self.anchor[0] in seqs:
            idx = seqs.index(self.anchor[0])
            if self.entries[idx]["hash"] != self.anchor[1]:
                return False
        expected = -1
        for seq in seqs:
            if seq == 0:
                continue
            if expected >= 0 and seq != expected:
                return False
            expected = seq + 1
        return True


a = AuditMirror()
for i in range(5):
    a.log("file_cmd", "cmd=delete result=ok size=10 name=x.zip",
          ts=1000 + i)
check("F-07 cadeia íntegra verifica", a.verify())

b = AuditMirror(); b.entries = [dict(e) for e in a.entries]
b.anchor = a.anchor
b.entries[2]["detail"] = "cmd=delete result=ok size=0 name=y.zip"
check("F-07 edição no meio detectada", not b.verify())

b = AuditMirror(); b.entries = [dict(e) for e in a.entries]
b.anchor = a.anchor; b.entries.pop()
check("F-07 truncamento do rabo detectado pela âncora",
      not b.verify())

b = AuditMirror(); b.entries = []; b.anchor = a.anchor
check("F-07 log apagado inteiro detectado", not b.verify())

b = AuditMirror(); b.entries = [dict(e) for e in a.entries]
b.anchor = a.anchor; del b.entries[2]
check("F-07 remoção do meio detectada", not b.verify())

# reescrita completa sem o segredo (só SHA, como antes)
b = AuditMirror(); prev = "GENESIS"; b.anchor = a.anchor
for i in range(5):
    h = legacy_hash(prev, 1000 + i, "file_cmd", "cmd=list result=ok")
    b.entries.append(dict(ts=1000 + i, event="file_cmd",
                          detail="cmd=list result=ok", prev=prev,
                          hash=h, seq=i + 1))
    prev = h
check("F-07 reescrita sem o segredo detectada", not b.verify())

# migração: trecho antigo + entradas novas
a = AuditMirror()
a.log_legacy("e2e_established"); a.log_legacy("rate_limited")
a.log("file_cmd", "cmd=send result=ok size=5 name=a.zip")
check("F-07 migração do formato antigo verifica", a.verify())
b = AuditMirror(); b.entries = [dict(e) for e in a.entries]
b.anchor = a.anchor; b.entries.pop()
check("F-07 truncamento pós-migração detectado", not b.verify())

# teto de 1000: cabeça sai, seq denuncia, verificação passa
a = AuditMirror(max_entries=10)
for i in range(25):
    a.log("file_cmd", "cmd=list result=ok count=1", ts=2000 + i)
check("F-07 teto mantém verificação e seq denuncia a cabeça",
      a.verify() and a.entries[0]["seq"] == 16
      and len(a.entries) == 10)

check("fonte: segredo+âncora em cofre cifrado",
      "EncryptedSharedPreferences" in session_audit
      and "HmacSHA256" in session_audit
      and "anchorOk" in session_audit)
check("fonte: comandos de arquivo entram na auditoria",
      'audit("file_cmd"' in relay
      and relay.count("auditFileCommand(") >= 8)
check("fonte: verifyChain na abertura do serviço",
      "SessionAuditLog.verifyChain(this)" in relay
      and "audit_chain_broken" in relay)
check("fonte: assist usa a mesma cadeia assinada",
      "AuditChain.mac" in assist_audit
      and "AuditChain.anchorOk" in assist_audit)
check("fonte: rate_limited saneado",
      'audit("rate_limited", "cmd=${safeCmd(action)}")' in relay)

# nome reduzido + redação do Histórico
def reduced(path):
    base = path.strip().rstrip("/").split("/")[-1]
    base = re.sub(r"[\r\n|]", " ", base).strip()
    if not base:
        return "(sem nome)"
    return base[:59] + "…" if len(base) > 60 else base

check("F-07 nome reduzido sem caminho",
      reduced("/storage/emulated/0/Emulador /Roms/SNES/FFV.zip")
      == "FFV.zip" and "/" not in reduced("/a/b/c.txt"))

def redact(msg):
    text = re.sub(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}",
                  "[e-mail oculto]", msg)
    def sub_storage(m):
        t = m.group(0).rstrip("/")
        return ("armazenamento do celular"
                if t == "/storage/emulated/0"
                else "…/" + reduced(t))
    text = re.sub(r"/storage/emulated/0(?:/[^\s(),;\"'/]+ ?)*",
                  sub_storage, text)
    text = re.sub(r"/(?:data|sdcard|mnt)/[^\s(),;\"']+",
                  lambda m: "…/" + reduced(m.group(0)), text)
    text = re.sub(r"(?:[^\s(),;\"'/]+/){2,}[^\s(),;\"']*",
                  lambda m: "…/" + reduced(m.group(0)), text)
    return text

check("F-07 Histórico sem caminho completo (com espaço na pasta)",
      redact("Comando recebido: enviar "
             "(/storage/emulated/0/Emulador /Roms/SNES/FFV.zip).")
      == "Comando recebido: enviar (…/FFV.zip).")
check("F-07 Histórico sem e-mail",
      "fulano@exemplo.com" not in redact(
          "Google Drive conectado (fulano@exemplo.com)."))
check("F-07 data do Histórico sobrevive à redação",
      redact("12/12 23:04 — Muse conectou.")
      == "12/12 23:04 — Muse conectou.")
check("fonte: redação central no ActivityLog",
      "fun redact" in activity and "redact(message)" in activity)

# ---------------------------------------------------------------------------
# F-08 — agregação de inundação (espelho)
# ---------------------------------------------------------------------------

class Aggregator:
    WINDOW = 60_000
    def __init__(self):
        self.windows = {}
    def offer(self, cat, now):
        cur = self.windows.get(cat)
        if cur is None or now - cur[0] >= self.WINDOW:
            self.windows[cat] = [now, 0]
            return "LOG_FIRST"
        cur[1] += 1
        return "SUPPRESSED"
    def poll(self, now):
        due = [(c, w[1]) for c, w in self.windows.items()
               if now - w[0] >= self.WINDOW]
        for c, _ in due:
            del self.windows[c]
        return [(c, n) for c, n in due if n > 0]

agg = Aggregator()
decisions = [agg.offer("decrypt_failed", t * 100) for t in range(500)]
check("F-08 inundação: 1 registro + 499 suprimidos contados",
      decisions[0] == "LOG_FIRST"
      and decisions.count("SUPPRESSED") == 499)
check("F-08 resumo ao fim da janela com o contador",
      agg.poll(60_000) == [("decrypt_failed", 499)])
check("F-08 depois do resumo, próximo é primeiro de novo",
      agg.offer("decrypt_failed", 60_100) == "LOG_FIRST")
agg2 = Aggregator()
agg2.offer("blob_oversize", 0); agg2.offer("decrypt_failed", 0)
agg2.offer("blob_oversize", 10)
check("F-08 categorias independentes",
      agg2.poll(60_000) == [("blob_oversize", 1)])
check("fonte: blobs inválidos agregados no RelayService",
      relay.count("reportRepeatedEvent(") >= 6
      and 'audit("decrypt_failed")' not in relay
      and 'audit("blob_oversize"' not in relay)
check("fonte: contador da inundação persistido",
      "flood_${summary.category}_total" in relay)

# ---------------------------------------------------------------------------
# F-12 — guardas de caminho (espelho)
# ---------------------------------------------------------------------------

ROOT_PATH = "/storage/emulated/0"
BLOCKED = [["android", "data"], ["android", "obb"],
           [".android_secure"]]

def is_blocked(canonical):
    if canonical == ROOT_PATH:
        return False
    if not canonical.startswith(ROOT_PATH + "/"):
        return False
    segs = [s.lower() for s in
            canonical[len(ROOT_PATH) + 1:].split("/")]
    return any(segs[:len(p)] == p for p in BLOCKED)

def safe(canonical):
    inside = canonical == ROOT_PATH or \
        canonical.startswith(ROOT_PATH + "/")
    return canonical if inside and not is_blocked(canonical) else None

check("F-12 Android/data bloqueado",
      safe(ROOT_PATH + "/Android/data/com.banco/files/token") is None)
check("F-12 Android/obb bloqueado (maiúsculas também)",
      safe(ROOT_PATH + "/ANDROID/OBB/jogo/main.obb") is None)
check("F-12 a própria pasta Android/data bloqueada",
      safe(ROOT_PATH + "/Android/data") is None)
check("F-12 Android/media permitido (mídia do usuário)",
      safe(ROOT_PATH + "/Android/media/com.whatsapp/foto.jpg")
      is not None)
check("F-12 ROMs em pasta própria permitidas",
      safe(ROOT_PATH + "/Emulador /Roms/SNES/FFV.zip") is not None)
check("F-12 fora da raiz recusado",
      safe("/data/data/com.banco/segredo") is None
      and safe("/storage/emulated/1/foto.jpg") is None)
check("F-12 raiz permitida para leitura",
      safe(ROOT_PATH) == ROOT_PATH)

# TOCTOU: link trocado entre conferência e operação
def still_valid(canonical_validado, canonical_agora):
    return safe(canonical_agora) == canonical_validado

check("F-12 troca de link para fora é recusada",
      not still_valid(ROOT_PATH + "/Download/a.zip",
                      "/data/data/outro/a.zip"))
check("F-12 troca de link para área bloqueada é recusada",
      not still_valid(ROOT_PATH + "/Download/a.zip",
                      ROOT_PATH + "/Android/data/x/a.zip"))
check("F-12 caminho estável passa",
      still_valid(ROOT_PATH + "/Download/a.zip",
                  ROOT_PATH + "/Download/a.zip"))
check("fonte: reconferência antes de mover/apagar/criar",
      executor.count("stillValid(") >= 4
      and "BLOCKED_PREFIXES" in executor)

# ---------------------------------------------------------------------------
# F-14/F-10 — Drive: destino, rede durante, aborto
# ---------------------------------------------------------------------------

FOLDER_RE = re.compile(r"^[A-Za-z0-9_\-]{10,128}$")
def valid_folder_id(i):
    return i == "root" or bool(FOLDER_RE.match(i))

check("F-14 ID de pasta válido aceito",
      valid_folder_id("1AbC_dEfGhIjKlMnOpQrStUvWxYz0123")
      and valid_folder_id("root"))
check("F-14 ID inválido recusado (caminho/URL/vazio/curto)",
      not valid_folder_id("/storage/emulated/0/Download")
      and not valid_folder_id("https://drive.google.com/x")
      and not valid_folder_id("") and not valid_folder_id("abc")
      and not valid_folder_id("pasta com espaco aqui"))

def network_block(allow_mobile, transports):
    if not transports:
        return "no_network"
    if "wifi" in transports or "ethernet" in transports:
        return None
    if "cellular" in transports:
        return None if allow_mobile else "mobile_data_not_allowed"
    return None

check("F-14 rede: Wi-Fi pode, celular sem permissão bloqueia",
      network_block(False, {"wifi"}) is None
      and network_block(False, {"cellular"})
      == "mobile_data_not_allowed"
      and network_block(True, {"cellular"}) is None)
check("F-14 rede: sem rede bloqueia sempre",
      network_block(False, set()) == "no_network"
      and network_block(True, set()) == "no_network")
check("F-14 rede: Wi-Fi+celular pode; VPN sozinha pode",
      network_block(False, {"wifi", "cellular"}) is None
      and network_block(False, {"vpn"}) is None)

# upload simulado com stream guardado: rede cai no meio
def simulate_upload(chunks, guard):
    sent = 0
    for i in range(chunks):
        reason = guard(i)
        if reason:
            return ("aborted:" + reason, sent)
        sent += 1
    return ("done", sent)

r = simulate_upload(10, lambda i: None if i < 4
                    else network_block(False, {"cellular"}))
check("F-14 Wi-Fi cai para dados móveis no meio: aborta",
      r == ("aborted:mobile_data_not_allowed", 4))
r = simulate_upload(10, lambda i: None if i < 7 else "key_expired")
check("F-10 expiração no meio do upload: aborta",
      r == ("aborted:key_expired", 7))
r = simulate_upload(10, lambda i: None)
check("F-14 upload estável conclui", r == ("done", 10))

check("fonte: aborto do upload não é IOException (sem retry)",
      "class UploadAbortedException" in drive_upload
      and "RuntimeException" in drive_upload
      and "GuardedInputStream" in drive_upload)
check("fonte: destino verificado quando verificável",
      "verifyDestination" in drive_upload
      and "NOT_A_FOLDER" in relay
      and "drive_destination_unverifiable" in relay)
check("fonte: corte tardio apaga o arquivo criado",
      "deleteFile(drive, driveFileId)" in relay
      and "_after_upload" in relay)
check("fonte: desconectar revoga a concessão",
      "revokeAccess()" in drive_account
      and "drive_access_revoked" in drive_account
      and "drive_access_revoke_failed" in drive_account)
check("fonte: timeouts HTTP explícitos",
      "connectTimeout = 30_000" in drive_account
      and "readTimeout = 120_000" in drive_account)
check("fonte: rede conferida durante o upload",
      "uploadNetworkBlockReason()" in relay
      and "UPLOAD_GUARD_CHECK_MS" in relay)

print()
print("RESULTADO: %s (%d/%d checks)" % (
    "PASS" if all(RESULTS) else "FAIL",
    sum(RESULTS), len(RESULTS)))
sys.exit(0 if all(RESULTS) else 1)
