#!/usr/bin/env python3
"""Teste da política da fila de saída e do status honesto (P0-4).

IMPORTANTE — o que este teste prova e o que não prova: ele é um
ESPELHO fiel, em Python, da política implementada em
ConnectionState.kt e OutboundQueue.kt, mais uma simulação do
comportamento do RelayService (classificação no envio, descarga
com guarda única, limpeza com registro, varredura) com relógio
falso e transporte falso. Ele prova o DESENHO: classificação,
limites, TTLs, supersessão, ordem, exatamente-uma-vez, registro de
toda falha e a regra "Conectado ao Muse só com canal pronto". Ele
NÃO prova o Kotlin: sintaxe, threads reais, lifecycle do Android e
o socket de verdade só o CI e o aparelho provam. Se a política
mudar no Kotlin, este espelho precisa mudar junto — as constantes
e os textos de registro são os mesmos dos dois lados de propósito.

Nenhum dado sai da máquina; não há token nem rede aqui.

Uso: venv/bin/python test_outbound_queue.py (saída 0 = passou).
"""
import json
import pathlib
import sys
from dataclasses import dataclass, field
from enum import Enum

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append(bool(cond))
    print("%s %s%s" % ("PASS" if cond else "FAIL", name,
                       (" — " + detail) if detail and not cond else ""),
          flush=True)


# ---------------------------------------------------------------------------
# Espelho de ConnectionState.kt
# ---------------------------------------------------------------------------

class BridgeConnectionState(Enum):
    DISCONNECTED = ("disconnected", "Desconectado do Muse",
                    "Tentando reconectar ao servidor...")
    WAITING_PEER = ("waiting", "Aguardando o Muse...",
                    "Conectado ao servidor. Aguardando o Muse conectar.")
    CHANNEL_PENDING = ("channel_pending", "Preparando canal seguro...",
                       "Muse na sala, mas o canal criptografado ainda "
                       "não está pronto.")
    READY = ("connected", "Conectado ao Muse", "Conectado ao Muse")

    def __init__(self, status_key, big_label, detail_base):
        self.status_key = status_key
        self.big_label = big_label
        self.detail_base = detail_base

    @staticmethod
    def derive(server_connected, muse_online, channel_ready):
        if not server_connected:
            return BridgeConnectionState.DISCONNECTED
        if not muse_online:
            return BridgeConnectionState.WAITING_PEER
        if not channel_ready:
            return BridgeConnectionState.CHANNEL_PENDING
        return BridgeConnectionState.READY

    @staticmethod
    def detail_with_queue(state, queued_count):
        if queued_count <= 0:
            return state.detail_base
        noun = "mensagem" if queued_count == 1 else "mensagens"
        return "%s • %d %s aguardando envio" % (
            state.detail_base, queued_count, noun)


# ---------------------------------------------------------------------------
# Espelho de OutboundQueue.kt
# ---------------------------------------------------------------------------

class OutboundKind(Enum):
    REGENERABLE = "regenerable"
    DEFERRED_RESEND = "deferred_resend"
    NEVER_QUEUE = "never_queue"
    SUPERSEDE = "supersede"
    QUEUE = "queue"


@dataclass
class Entry:
    text: str
    cmd: str
    enqueued_at_ms: int
    ttl_ms: int
    supersede_key: object  # str ou None
    size_bytes: int

    def is_expired(self, now_ms):
        return now_ms - self.enqueued_at_ms >= self.ttl_ms


@dataclass
class OfferResult:
    accepted: bool
    expired: list = field(default_factory=list)
    superseded: list = field(default_factory=list)
    reject_reason: object = None


class OutboundQueue:
    MAX_ENTRIES = 64
    MAX_BYTES = 2 * 1024 * 1024
    MAX_ENTRY_BYTES = 700_000
    TTL_QUEUE_MS = 120_000
    TTL_SHORT_MS = 30_000

    def __init__(self):
        self._entries = []

    @staticmethod
    def classify(cmd):
        if cmd in ("muse-instructions", "device-info"):
            return OutboundKind.REGENERABLE
        if cmd == "assist-start":
            return OutboundKind.DEFERRED_RESEND
        if cmd == "send-chunk":
            return OutboundKind.NEVER_QUEUE
        if cmd == "upload-progress":
            return OutboundKind.SUPERSEDE
        return OutboundKind.QUEUE

    @staticmethod
    def ttl_for(cmd, kind):
        if kind == OutboundKind.SUPERSEDE:
            return OutboundQueue.TTL_SHORT_MS
        if cmd.startswith("assist_"):
            return OutboundQueue.TTL_SHORT_MS
        return OutboundQueue.TTL_QUEUE_MS

    @staticmethod
    def supersede_key_for(cmd, name):
        if cmd == "upload-progress":
            return "upload-progress:%s" % (name or "")
        return None

    def offer(self, text, cmd, name, now_ms):
        expired = self._expire_locked(now_ms)
        kind = self.classify(cmd)
        if kind not in (OutboundKind.QUEUE, OutboundKind.SUPERSEDE):
            return OfferResult(False, expired, [], "not_queueable")
        size_bytes = len(text.encode("utf-8"))
        if size_bytes > self.MAX_ENTRY_BYTES:
            return OfferResult(False, expired, [], "entry_too_large")
        key = self.supersede_key_for(cmd, name)
        replaced = ([e for e in self._entries if e.supersede_key == key]
                    if key is not None else [])
        size_after = len(self._entries) - len(replaced) + 1
        bytes_after = (self.total_bytes
                       - sum(e.size_bytes for e in replaced) + size_bytes)
        if size_after > self.MAX_ENTRIES:
            return OfferResult(False, expired, [], "queue_full_entries")
        if bytes_after > self.MAX_BYTES:
            return OfferResult(False, expired, [], "queue_full_bytes")
        for e in replaced:
            self._entries.remove(e)
        self._entries.append(Entry(
            text=text, cmd=cmd, enqueued_at_ms=now_ms,
            ttl_ms=self.ttl_for(cmd, kind), supersede_key=key,
            size_bytes=size_bytes))
        return OfferResult(True, expired, replaced, None)

    def poll(self):
        return self._entries.pop(0) if self._entries else None

    def requeue_head(self, entry):
        key = entry.supersede_key
        if key is not None and any(e.supersede_key == key
                                   for e in self._entries):
            return entry  # substituída por uma mais nova já na fila
        self._entries.insert(0, entry)
        return None

    def expire(self, now_ms):
        return self._expire_locked(now_ms)

    def _expire_locked(self, now_ms):
        expired = [e for e in self._entries if e.is_expired(now_ms)]
        for e in expired:
            self._entries.remove(e)
        return expired

    def clear(self):
        cleared = list(self._entries)
        self._entries.clear()
        return cleared

    @property
    def size(self):
        return len(self._entries)

    @property
    def total_bytes(self):
        return sum(e.size_bytes for e in self._entries)

    def cmds(self):
        """Só para as asserções do teste: cmds na ordem da fila."""
        return [e.cmd for e in self._entries]


# ---------------------------------------------------------------------------
# Simulação do RelayService (envio, descarga, limpeza, varredura)
# ---------------------------------------------------------------------------

OUTBOUND_FLUSH_LOG_MIN_WAIT_MS = 2_000


def cmds_summary(entries):
    counts = {}
    for e in entries:
        safe = "".join(c for c in e.cmd if c.isalnum() or c in "_-") or "outro"
        counts[safe] = counts.get(safe, 0) + 1
    return ",".join("%s=%d" % kv for kv in counts.items())


class FakeTransport:
    """Socket falso: registra envelopes entregues, falha nas
    tentativas marcadas e pode rodar um gancho no meio do send
    (para simular enqueue concorrente durante a descarga)."""

    def __init__(self):
        self.delivered = []       # envelopes aceitos, na ordem
        self.attempts = 0
        self.fail_attempts = set()  # números de tentativa (1-based)
        self.on_send = None       # callable(envelope, attempt)

    def send(self, envelope):
        self.attempts += 1
        if self.on_send is not None:
            self.on_send(envelope, self.attempts)
        if self.attempts in self.fail_attempts:
            return False
        self.delivered.append(envelope)
        return True

    def delivered_cmds(self):
        return [e["cmd"] for e in self.delivered]


class PhoneSim:
    """Espelho comportamental dos caminhos do RelayService que o
    P0-4 toca. O canal é um contador de época/seq: cifrar só
    funciona com ready, e cada época nova zera o seq — é o que
    permite provar que a entrada guardada é cifrada com o seq da
    época da descarga, não da época do enqueue."""

    def __init__(self):
        self.now_ms = 0
        self.server_connected = True
        self.muse_online = True
        self.client_present = True
        self.channel_ready = False
        self.epoch = 1
        self.out_seq = 0
        self.queue = OutboundQueue()
        self.transport = FakeTransport()
        self.historico = []
        self.audit = []           # (event, detail)
        self.flushing = False
        self.superseded_count = 0
        self.flush_failure_logged = False
        self.sweep_scheduled = False
        self.status = None        # (status_key, detail)
        # Fila estática + hash do token (P0-4): sobrevivem à troca
        # de instância do serviço; revogação troca o hash e limpa.
        self.queue_token_hash = "hash-token-1"
        self.current_token_hash = "hash-token-1"
        self.instance_token_hash = "hash-token-1"
        # Geração de limpeza (revisão 2026-12-13): clear incrementa;
        # descarga em voo confere antes de enviar/devolver à cabeça.
        self.clear_generation = 0
        self.undelivered = []
        self.update_status()

    def check_queue_token(self):
        if self.queue_token_hash is None:
            self.queue_token_hash = self.current_token_hash
            return True
        if self.queue_token_hash == self.current_token_hash:
            return True
        self.queue_token_hash = self.current_token_hash
        self.clear_queue("pairing_revoked", "pareamento revogado")
        return False

    def service_restart(self, new_token_hash=None):
        """stop+start do serviço (Reconectar ou revogação): nova
        instância, mesma fila estática, mesmo relógio/transporte/
        registros. Com new_token_hash, simula a revogação."""
        novo = PhoneSim()
        novo.now_ms = self.now_ms
        novo.queue = self.queue
        novo.transport = self.transport
        novo.historico = self.historico
        novo.audit = self.audit
        novo.queue_token_hash = self.queue_token_hash
        novo.current_token_hash = new_token_hash or self.current_token_hash
        novo.epoch = self.epoch
        novo.check_queue_token()
        novo.instance_token_hash = novo.queue_token_hash
        # Estático de verdade: a instância antiga enxerga o hash novo.
        self.queue_token_hash = novo.queue_token_hash
        if novo.queue.size > 0:
            novo.schedule_sweep()
        novo.update_status()
        return novo

    # -- relógio ------------------------------------------------------
    def advance(self, ms):
        self.now_ms += ms

    # -- status -------------------------------------------------------
    def update_status(self):
        state = BridgeConnectionState.derive(
            self.server_connected, self.muse_online, self.channel_ready)
        self.status = (state.status_key,
                       BridgeConnectionState.detail_with_queue(
                           state, self.queue.size))

    # -- cifra simulada ----------------------------------------------
    def encrypt(self, text):
        if not self.channel_ready:
            return None
        self.out_seq += 1
        return {"epoch": self.epoch, "seq": self.out_seq,
                "cmd": json.loads(text).get("cmd", ""), "text": text}

    def try_send_direct(self, text):
        if (not self.client_present or not self.channel_ready
                or not self.server_connected or not self.muse_online):
            return False
        envelope = self.encrypt(text)
        if envelope is None:
            return False
        return self.transport.send(envelope)

    # -- envio (espelho de sendBlobJson) ------------------------------
    def send_blob_json(self, obj):
        cmd = obj.get("cmd", "")
        text = json.dumps(obj, ensure_ascii=False, separators=(",", ":"))
        kind = OutboundQueue.classify(cmd)
        if kind in (OutboundKind.QUEUE, OutboundKind.SUPERSEDE):
            self.check_queue_token()
            if self.instance_token_hash != self.queue_token_hash:
                self.audit.append(("send_queue_rejected",
                                   "cmd=%s reason=pairing_changed" % cmd))
                self.historico.append(
                    "Mensagem não entregue: o pareamento foi "
                    "revogado (%s)." % cmd)
                return False
            result = self.queue.offer(
                text, cmd, obj.get("name") or None, self.now_ms)
            if result.expired:
                self.register_expired(result.expired)
            self.superseded_count += len(result.superseded)
            if not result.accepted:
                self.audit.append(("send_queue_rejected",
                                   "cmd=%s reason=%s"
                                   % (cmd, result.reject_reason)))
                if result.reject_reason == "entry_too_large":
                    self.historico.append(
                        "Mensagem não entregue: grande demais para a "
                        "fila de saída (%s)." % cmd)
                else:
                    self.historico.append(
                        "Mensagem não entregue: fila de saída cheia "
                        "(%s)." % cmd)
                self.update_status()
                return False
            self.schedule_sweep()
            self.update_status()
            self.try_flush()
            return True
        if self.try_send_direct(text):
            return True
        event = {OutboundKind.REGENERABLE: "send_dropped_regenerable",
                 OutboundKind.DEFERRED_RESEND: "send_deferred"}.get(
                     kind, "send_failed_no_queue")
        self.audit.append((event, "cmd=%s" % cmd))
        if kind == OutboundKind.REGENERABLE:
            self.historico.append(
                "Mensagem não enviada agora (%s): ela é regenerada "
                "quando o canal completar." % cmd)
        elif kind == OutboundKind.DEFERRED_RESEND:
            self.historico.append(
                "Assistência iniciada com o canal ainda não pronto; "
                "o aviso ao Muse sai quando o canal completar.")
        else:
            self.historico.append(
                "Parte do arquivo não enviada: conexão indisponível; "
                "a transferência será interrompida.")
        return False

    # -- descarga (espelho de tryFlushOutbound) ------------------------
    def try_flush(self):
        delivered = 0
        longest_wait = 0
        expired = []
        failure_reason = None
        while True:
            if self.flushing:
                return  # guarda única: quem perdeu o CAS não faz nada
            self.flushing = True
            drained = False
            try:
                while True:
                    if (not self.channel_ready or not self.client_present
                            or not self.server_connected
                            or not self.muse_online):
                        break
                    generation = self.clear_generation
                    entry = self.queue.poll()
                    if entry is None:
                        drained = True
                        break
                    if generation != self.clear_generation:
                        # Limpeza (peer-offline/expiração/revogação)
                        # venceu a corrida: a entrada em voo não é
                        # entregue nem devolvida; conta não entregue.
                        self.undelivered.append("queue_cleared_inflight")
                        continue
                    if entry.is_expired(self.now_ms):
                        expired.append(entry)
                        continue
                    envelope = self.encrypt(entry.text)
                    if envelope is None:
                        if generation != self.clear_generation:
                            self.undelivered.append(
                                "queue_cleared_inflight")
                        elif self.queue.requeue_head(entry) is not None:
                            self.superseded_count += 1
                        break
                    if not self.transport.send(envelope):
                        if generation != self.clear_generation:
                            # Não ressuscita na fila limpa.
                            self.undelivered.append(
                                "queue_cleared_inflight")
                        elif self.queue.requeue_head(entry) is not None:
                            self.superseded_count += 1
                        failure_reason = "transport"
                        break
                    delivered += 1
                    longest_wait = max(
                        longest_wait, self.now_ms - entry.enqueued_at_ms)
            finally:
                self.flushing = False
            if not drained:
                break
            if (self.queue.size == 0 or not self.channel_ready
                    or not self.client_present):
                break
        self.register_flush_outcome(delivered, longest_wait, expired,
                                    failure_reason)
        if self.queue.size > 0:
            self.schedule_sweep()
        self.update_status()

    def register_flush_outcome(self, delivered, longest_wait, expired,
                               failure_reason):
        if expired:
            self.register_expired(expired)
        if delivered > 0:
            if longest_wait >= OUTBOUND_FLUSH_LOG_MIN_WAIT_MS:
                noun = ("mensagem entregue" if delivered == 1
                        else "mensagens entregues")
                self.historico.append("Fila de saída: %d %s ao Muse."
                                      % (delivered, noun))
                self.audit.append(("send_queue_flushed",
                                   "count=%d" % delivered))
            self.flush_failure_logged = False
            self.audit_superseded()
        elif self.queue.size == 0:
            self.flush_failure_logged = False
            self.audit_superseded()
        if failure_reason is not None and not self.flush_failure_logged:
            self.flush_failure_logged = True
            self.audit.append(("send_flush_failed",
                               "reason=%s" % failure_reason))
            self.historico.append(
                "Falha ao enviar mensagem da fila de saída; ela "
                "continua aguardando a próxima tentativa.")

    def register_expired(self, expired):
        self.audit.append(("send_queue_expired",
                           "count=%d cmds=%s"
                           % (len(expired), cmds_summary(expired))))
        if len(expired) == 1:
            self.historico.append(
                "Fila de saída: 1 mensagem expirou sem ser entregue "
                "(%s)." % cmds_summary(expired))
        else:
            self.historico.append(
                "Fila de saída: %d mensagens expiraram sem ser "
                "entregues (%s)." % (len(expired), cmds_summary(expired)))

    def audit_superseded(self):
        if self.superseded_count > 0:
            self.audit.append(("send_queue_superseded",
                               "count=%d" % self.superseded_count))
            self.superseded_count = 0

    # -- varredura e limpeza -------------------------------------------
    def schedule_sweep(self):
        if self.queue.size > 0:
            self.sweep_scheduled = True

    def sweep(self):
        self.sweep_scheduled = False
        expired = self.queue.expire(self.now_ms)
        if expired:
            self.register_expired(expired)
        if self.queue.size > 0:
            self.try_flush()
            self.schedule_sweep()
        else:
            self.flush_failure_logged = False
            self.audit_superseded()
        self.update_status()

    def clear_queue(self, audit_reason, human_reason):
        self.clear_generation += 1
        cleared = self.queue.clear()
        self.sweep_scheduled = False
        self.flush_failure_logged = False
        self.audit_superseded()
        if not cleared:
            return
        self.audit.append(("send_queue_cleared",
                           "reason=%s count=%d cmds=%s"
                           % (audit_reason, len(cleared),
                              cmds_summary(cleared))))
        noun = ("mensagem não entregue" if len(cleared) == 1
                else "mensagens não entregues")
        self.historico.append("Fila de saída limpa (%s): %d %s."
                              % (human_reason, len(cleared), noun))
        self.update_status()

    # -- eventos de conexão ---------------------------------------------
    def channel_complete(self, new_epoch=True, send_instructions=False,
                         session_active=False):
        """Conclusão do canal em onRelayBlob: descarga ANTES das
        instruções; instructions/device-info regenerados; assist-
        start reenviado se a sessão estiver ativa."""
        if new_epoch:
            self.epoch += 1
            self.out_seq = 0
        self.server_connected = True
        self.muse_online = True
        self.client_present = True
        self.channel_ready = True
        self.try_flush()
        self.update_status()
        if send_instructions:
            self.send_blob_json({"cmd": "muse-instructions"})
            self.send_blob_json({"cmd": "device-info"})
            if session_active:
                self.send_blob_json({"cmd": "assist-start"})

    def peer_offline(self):
        self.muse_online = False
        self.clear_queue("peer_offline", "Muse desconectou")
        self.historico.append("Muse desconectou.")
        self.update_status()

    def socket_drop(self):
        """Queda do socket: NÃO limpa a fila."""
        self.server_connected = False
        self.muse_online = False
        self.client_present = False
        self.update_status()

    def audit_events(self):
        return [e for e, _ in self.audit]


def big_obj(cmd, total_bytes):
    """Objeto cujo JSON tem exatamente total_bytes em UTF-8."""
    base = json.dumps({"cmd": cmd, "pad": ""},
                      ensure_ascii=False, separators=(",", ":"))
    pad = total_bytes - len(base.encode("utf-8"))
    assert pad >= 0
    return {"cmd": cmd, "pad": "x" * pad}


# ---------------------------------------------------------------------------
# Cenários
# ---------------------------------------------------------------------------

def cenario_i_derive():
    print("\n== i) derive: tabela de 8 combinações e a regra do "
          "'Conectado ao Muse' ==", flush=True)
    D = BridgeConnectionState
    tabela = {
        (False, False, False): D.DISCONNECTED,
        (False, False, True): D.DISCONNECTED,
        (False, True, False): D.DISCONNECTED,
        (False, True, True): D.DISCONNECTED,
        (True, False, False): D.WAITING_PEER,
        (True, False, True): D.WAITING_PEER,
        (True, True, False): D.CHANNEL_PENDING,
        (True, True, True): D.READY,
    }
    ok = all(D.derive(*k) == v for k, v in tabela.items())
    check("i. 8 combinações derivam o estado certo", ok)
    check("i. 'Conectado ao Muse' só em READY",
          [s for s in D if s.big_label == "Conectado ao Muse"] == [D.READY])
    check("i. statusKeys: connected só em READY, channel_pending novo",
          D.READY.status_key == "connected"
          and D.CHANNEL_PENDING.status_key == "channel_pending"
          and D.WAITING_PEER.status_key == "waiting"
          and D.DISCONNECTED.status_key == "disconnected")
    check("i. detailWithQueue: vazio, singular e plural",
          D.detail_with_queue(D.READY, 0) == "Conectado ao Muse"
          and D.detail_with_queue(D.READY, 1)
          == "Conectado ao Muse • 1 mensagem aguardando envio"
          and D.detail_with_queue(D.CHANNEL_PENDING, 2).endswith(
              "• 2 mensagens aguardando envio"))


def cenario_classificacao():
    print("\n== classificação por cmd, TTLs e chave de supersessão ==",
          flush=True)
    C = OutboundQueue.classify
    check("classificação: regeneráveis, adiado, chunk, progresso, resto",
          C("muse-instructions") == OutboundKind.REGENERABLE
          and C("device-info") == OutboundKind.REGENERABLE
          and C("assist-start") == OutboundKind.DEFERRED_RESEND
          and C("send-chunk") == OutboundKind.NEVER_QUEUE
          and C("upload-progress") == OutboundKind.SUPERSEDE
          and C("count") == OutboundKind.QUEUE
          and C("upload-done") == OutboundKind.QUEUE
          and C("send-error") == OutboundKind.QUEUE
          and C("assist-ended") == OutboundKind.QUEUE
          and C("assist_screen") == OutboundKind.QUEUE
          and C("comando-novo-desconhecido") == OutboundKind.QUEUE)
    T = OutboundQueue.ttl_for
    check("TTLs: 120 s comum, 30 s assist_*/progresso, assist-ended 120 s",
          T("count", OutboundKind.QUEUE) == 120_000
          and T("assist-ended", OutboundKind.QUEUE) == 120_000
          and T("assist_screen", OutboundKind.QUEUE) == 30_000
          and T("assist_tap", OutboundKind.QUEUE) == 30_000
          and T("upload-progress", OutboundKind.SUPERSEDE) == 30_000)
    K = OutboundQueue.supersede_key_for
    check("chave de supersessão só do upload-progress, por arquivo",
          K("upload-progress", "a.bin") == "upload-progress:a.bin"
          and K("upload-progress", None) == "upload-progress:"
          and K("count", "a.bin") is None)


def cenario_a_enqueue_e_descarga():
    print("\n== a) enfileira com canal caído, descarrega 1x na "
          "conclusão ==", flush=True)
    sim = PhoneSim()  # Muse na sala, canal não pronto
    ok = sim.send_blob_json({"cmd": "count", "count": 306})
    check("a. resultado com canal caído é aceito na fila (true)",
          ok and sim.queue.size == 1 and not sim.transport.delivered)
    check("a. status honesto: channel_pending + fila no detalhe",
          sim.status[0] == "channel_pending"
          and sim.status[1].endswith("• 1 mensagem aguardando envio"),
          repr(sim.status))
    sim.advance(10_000)
    sim.channel_complete()
    check("a. conclusão do canal entrega exatamente uma vez",
          sim.transport.delivered_cmds() == ["count"]
          and sim.queue.size == 0)
    check("a. descarga registrada (esperou de verdade) e status READY",
          any("1 mensagem entregue ao Muse" in h for h in sim.historico)
          and ("send_queue_flushed", "count=1") in sim.audit
          and sim.status == ("connected", "Conectado ao Muse"),
          repr((sim.historico, sim.audit, sim.status)))
    sim.try_flush()
    check("a. descarga extra não duplica", len(sim.transport.delivered) == 1)
    # Canal pronto: QUEUE entrega na hora, sem registro de descarga.
    sim.send_blob_json({"cmd": "exists", "exists": True})
    check("a. com canal pronto entrega imediato, sem log de fila",
          sim.transport.delivered_cmds() == ["count", "exists"]
          and sim.audit_events().count("send_queue_flushed") == 1)


def cenario_b_conclusao_duplicada():
    print("\n== b) conclusão duplicada e enqueue durante a descarga "
          "não duplicam ==", flush=True)
    sim = PhoneSim()
    sim.send_blob_json({"cmd": "count", "count": 1})
    sim.advance(5_000)
    sim.channel_complete()                 # conclusão
    sim.channel_complete()                 # re-handshake logo depois
    sim.try_flush()                        # e uma descarga a mais
    check("b. retry + re-handshake entregam uma vez só",
          sim.transport.delivered_cmds() == ["count"])

    sim2 = PhoneSim()
    sim2.send_blob_json({"cmd": "count", "count": 1})
    sim2.advance(5_000)
    fired = []

    def enqueue_durante(env, attempt):
        if fired:
            return
        fired.append(True)
        # Outra thread enfileira e pede descarga no meio desta:
        # a guarda única recusa a segunda descarga, e a primeira
        # drena a entrada nova na reverificação.
        sim2.send_blob_json({"cmd": "exists", "exists": True})
    sim2.transport.on_send = enqueue_durante
    sim2.channel_complete()
    check("b. enqueue durante a descarga sai na mesma descarga, 1x, "
          "na ordem",
          sim2.transport.delivered_cmds() == ["count", "exists"]
          and sim2.queue.size == 0,
          repr(sim2.transport.delivered_cmds()))


def cenario_c_ttl_e_limites():
    print("\n== c) TTL, fila cheia e limites: falha registrada, "
          "nunca descarte silencioso ==", flush=True)
    # TTL comum e TTL curto de assist_*.
    sim = PhoneSim()
    sim.send_blob_json({"cmd": "assist_screen", "screen": "..."})
    sim.send_blob_json({"cmd": "count", "count": 1})
    sim.advance(31_000)
    sim.sweep()
    check("c. dump de tela vence em 30 s, resultado comum sobrevive",
          sim.queue.cmds() == ["count"]
          and any(e == "send_queue_expired" and "assist_screen=1" in d
                  for e, d in sim.audit)
          and any("expirou sem ser entregue" in h for h in sim.historico),
          repr((sim.queue.cmds(), sim.audit, sim.historico)))
    sim.advance(90_000)  # total 121 s
    sim.sweep()
    check("c. resultado comum vence em 120 s, com registro agrupado",
          sim.queue.size == 0
          and any("expirou sem ser entregue" in h for h in sim.historico))
    sim.channel_complete()
    check("c. vencida não é entregue depois", not sim.transport.delivered)

    # Fila cheia por entradas: rejeita a nova, preserva as antigas.
    sim = PhoneSim()
    for i in range(OutboundQueue.MAX_ENTRIES):
        assert sim.send_blob_json({"cmd": "count", "n": i})
    ok = sim.send_blob_json({"cmd": "count", "n": 999})
    check("c. 65ª mensagem rejeitada com registro, 64 antigas intactas",
          not ok and sim.queue.size == OutboundQueue.MAX_ENTRIES
          and any(e == "send_queue_rejected"
                  and "queue_full_entries" in d for e, d in sim.audit)
          and any("fila de saída cheia (count)" in h
                  for h in sim.historico))
    # Offer expira as vencidas antes de conferir capacidade.
    sim.advance(121_000)
    ok = sim.send_blob_json({"cmd": "exists", "exists": True})
    check("c. vencidas saem antes da capacidade: nova entra, "
          "expiradas registradas",
          ok and sim.queue.cmds() == ["exists"]
          and any(e == "send_queue_expired" and "count=64" in d
                  for e, d in sim.audit))

    # Limite de bytes e de entrada única.
    sim = PhoneSim()
    assert sim.send_blob_json(big_obj("count", 700_000))
    assert sim.send_blob_json(big_obj("count", 700_000))
    ok = sim.send_blob_json(big_obj("count", 700_000))
    check("c. 2 MiB de texto puro: terceira rejeitada por bytes",
          not ok and sim.queue.size == 2
          and any("queue_full_bytes" in d for _, d in sim.audit))
    sim2 = PhoneSim()
    ok_max = sim2.send_blob_json(big_obj("count", 700_000))
    ok_over = sim2.send_blob_json(big_obj("count", 700_001))
    check("c. entrada de 700.000 entra; 700.001 é rejeitada "
          "com registro próprio",
          ok_max and not ok_over and sim2.queue.size == 1
          and any("entry_too_large" in d for _, d in sim2.audit)
          and any("grande demais" in h for h in sim2.historico))
    # Offer direto de tipo não enfileirável é rejeitado.
    r = OutboundQueue().offer("{}", "send-chunk", None, 0)
    check("c. offer de send-chunk rejeitado como not_queueable",
          not r.accepted and r.reject_reason == "not_queueable")


def cenario_d_limpezas():
    print("\n== d) limpeza por peer-offline/revogação/shutdown/"
          "chave expirada registra e não entrega depois ==", flush=True)
    casos = [
        ("peer_offline", "Muse desconectou", lambda s: s.peer_offline()),
        ("pairing_revoked", "pareamento revogado",
         lambda s: s.service_restart(new_token_hash="hash-token-2")),
        ("shutdown", "Bridge desligado",
         lambda s: s.clear_queue("shutdown", "Bridge desligado")),
        ("key_expired", "chave expirada",
         lambda s: s.clear_queue("key_expired", "chave expirada")),
    ]
    for reason, human, act in casos:
        sim = PhoneSim()
        sim.send_blob_json({"cmd": "count", "count": 1})
        sim.send_blob_json({"cmd": "assist-ended", "reason": "x"})
        act(sim)
        registrado = (
            any(e == "send_queue_cleared" and reason in d
                and "count=2" in d and "assist-ended=1" in d
                for e, d in sim.audit)
            and any(("Fila de saída limpa (%s): 2 mensagens não "
                     "entregues." % human) in h for h in sim.historico))
        sim.channel_complete()
        check("d. %s: limpa com registro e nada sai depois" % reason,
              registrado and sim.queue.size == 0
              and not sim.transport.delivered,
              repr((sim.audit, sim.historico)))
    sim = PhoneSim()
    sim.clear_queue("peer_offline", "Muse desconectou")
    check("d. limpar fila vazia não registra evento",
          not sim.audit and not sim.historico)
    # Queda do socket NÃO limpa: sai na reconexão dentro do TTL.
    sim = PhoneSim()
    sim.send_blob_json({"cmd": "count", "count": 1})
    sim.socket_drop()
    check("d. queda do socket mantém a fila e status disconnected",
          sim.queue.size == 1 and sim.status[0] == "disconnected")
    sim.advance(20_000)
    sim.channel_complete()
    check("d. reconexão dentro do TTL entrega o guardado",
          sim.transport.delivered_cmds() == ["count"])


def cenario_e_epoca_da_descarga():
    print("\n== e) cifrada com seq da época da descarga, não do "
          "enqueue ==", flush=True)
    sim = PhoneSim()
    sim.channel_complete(new_epoch=False)  # época 1 pronta, seq 0
    sim.send_blob_json({"cmd": "count", "count": 1})   # época 1, seq 1
    sim.channel_ready = False              # canal cai
    sim.send_blob_json({"cmd": "exists", "exists": True})  # guardado
    sim.advance(10_000)
    sim.channel_complete(send_instructions=True)  # época 2, seq zera
    env = sim.transport.delivered
    check("e. guardada sai na época 2 com seq 1 (não época 1 seq 2)",
          [(e["epoch"], e["seq"], e["cmd"]) for e in env]
          == [(1, 1, "count"), (2, 1, "exists"),
              (2, 2, "muse-instructions"), (2, 3, "device-info")],
          repr([(e["epoch"], e["seq"], e["cmd"]) for e in env]))
    check("e. fila descarrega ANTES das instruções regeneradas",
          [e["cmd"] for e in env].index("exists")
          < [e["cmd"] for e in env].index("muse-instructions"))


def cenario_f_supersessao():
    print("\n== f) upload-progress: só o mais novo de cada arquivo "
          "===", flush=True)
    sim = PhoneSim()
    for name, pct in [("a.bin", 10), ("a.bin", 20), ("b.bin", 10),
                      ("a.bin", 30)]:
        sim.send_blob_json({"cmd": "upload-progress", "name": name,
                            "uploaded": pct, "total": 100})
    check("f. fila guarda só b=10 e a=30 (a=10/20 substituídos)",
          sim.queue.size == 2
          and [json.loads(e.text)["uploaded"]
               for e in sim.queue._entries] == [10, 30])
    sim.advance(5_000)
    sim.channel_complete()
    entregues = [(json.loads(e["text"])["name"],
                  json.loads(e["text"])["uploaded"])
                 for e in sim.transport.delivered]
    check("f. entrega só os mais novos, na ordem da fila",
          entregues == [("b.bin", 10), ("a.bin", 30)], repr(entregues))
    check("f. substituição auditada agregada (count=2), sem linha "
          "no Histórico por substituição",
          ("send_queue_superseded", "count=2") in sim.audit
          and not any("substitu" in h for h in sim.historico))


def cenario_g_nunca_enfileira():
    print("\n== g) send-chunk/instructions/assist-start nunca "
          "enfileiram ==", flush=True)
    sim = PhoneSim()  # canal caído
    resultados = [
        sim.send_blob_json({"cmd": "send-chunk", "index": 0, "data": "x"}),
        sim.send_blob_json({"cmd": "muse-instructions", "text": "..."}),
        sim.send_blob_json({"cmd": "device-info", "battery_pct": 50}),
        sim.send_blob_json({"cmd": "assist-start", "session_id": "s"}),
    ]
    check("g. os quatro falham (false) e a fila continua vazia",
          resultados == [False] * 4 and sim.queue.size == 0)
    check("g. cada falha registrada com audit próprio",
          sim.audit_events() == ["send_failed_no_queue",
                                 "send_dropped_regenerable",
                                 "send_dropped_regenerable",
                                 "send_deferred"],
          repr(sim.audit))
    check("g. assist-start adiado com a mensagem clara no Histórico",
          any("Assistência iniciada com o canal ainda não pronto" in h
              for h in sim.historico))
    sim.advance(5_000)
    sim.channel_complete(send_instructions=True, session_active=True)
    check("g. na conclusão: instruções regeneradas + assist-start "
          "reenviado, chunk não ressuscita",
          sim.transport.delivered_cmds()
          == ["muse-instructions", "device-info", "assist-start"],
          repr(sim.transport.delivered_cmds()))
    # Com canal pronto, os diretos saem na hora.
    check("g. com canal pronto, chunk e instruções saem direto",
          sim.send_blob_json({"cmd": "send-chunk", "index": 0})
          and sim.send_blob_json({"cmd": "muse-instructions"}))


def cenario_h_falha_no_meio():
    print("\n== h) falha de transporte no meio da descarga: volta "
          "para a cabeça, ordem preservada, 1x no fim ==", flush=True)
    sim = PhoneSim()
    for n in (1, 2, 3):
        sim.send_blob_json({"cmd": "count", "n": n})
    sim.advance(10_000)
    sim.transport.fail_attempts = {2}  # segunda entrega falha
    sim.channel_complete()
    check("h. primeira entregue, resto volta para a fila na ordem",
          [json.loads(e["text"])["n"] for e in sim.transport.delivered]
          == [1]
          and [json.loads(e.text)["n"] for e in sim.queue._entries]
          == [2, 3])
    check("h. falha registrada uma vez (episódio)",
          sim.audit_events().count("send_flush_failed") == 1
          and sum("Falha ao enviar mensagem da fila" in h
                  for h in sim.historico) == 1)
    sim.transport.fail_attempts = {3}  # varredura tenta e falha de novo
    sim.advance(15_000)
    sim.sweep()
    check("h. nova falha do mesmo episódio não duplica o registro",
          sim.audit_events().count("send_flush_failed") == 1
          and sim.queue.size == 2)
    sim.transport.fail_attempts = set()
    sim.advance(15_000)
    sim.sweep()  # varredura é a rede de segurança da descarga
    check("h. varredura entrega o resto: 1,2,3 exatamente uma vez",
          [json.loads(e["text"])["n"] for e in sim.transport.delivered]
          == [1, 2, 3] and sim.queue.size == 0)

    # Progresso devolvido à cabeça não passa na frente do mais novo.
    sim = PhoneSim()
    sim.send_blob_json({"cmd": "upload-progress", "name": "a.bin",
                        "uploaded": 10, "total": 100})
    sim.advance(5_000)
    fired = []

    def progresso_novo_durante(env, attempt):
        if fired:
            return
        fired.append(True)
        sim.send_blob_json({"cmd": "upload-progress", "name": "a.bin",
                            "uploaded": 20, "total": 100})
    sim.transport.on_send = progresso_novo_durante
    sim.transport.fail_attempts = {1}  # o a=10 falha ao sair
    sim.channel_complete()
    check("h. progresso velho devolvido é substituído pelo novo "
          "que entrou durante a descarga",
          sim.queue.size == 1
          and json.loads(sim.queue._entries[0].text)["uploaded"] == 20
          and not sim.transport.delivered)
    sim.transport.on_send = None
    sim.transport.fail_attempts = set()
    sim.try_flush()
    check("h. só o progresso novo é entregue",
          [json.loads(e["text"])["uploaded"]
           for e in sim.transport.delivered] == [20])


def cenario_j_restart_e_revogacao():
    print("\n== j) fila atravessa o Reconectar (stop+start) e "
          "morre na revogação (token trocado) ==", flush=True)
    sim = PhoneSim()
    assert sim.send_blob_json({"cmd": "count", "n": 1})
    assert sim.queue.size == 1
    # Reconectar: mesma chave, fila herdada, entrega na conclusão.
    sim2 = sim.service_restart()
    check("j. Reconectar preserva a fila sem registro de limpeza",
          sim2.queue.size == 1
          and not any(e == "send_queue_cleared" for e, _ in sim2.audit))
    sim2.advance(10_000)
    sim2.channel_complete()
    check("j. mensagem herdada é entregue exatamente uma vez",
          sim2.transport.delivered_cmds() == ["count"]
          and sim2.queue.size == 0)
    # Revogação: token novo, fila limpa com registro, nada entrega.
    sim = PhoneSim()
    assert sim.send_blob_json({"cmd": "count", "n": 2})
    sim3 = sim.service_restart(new_token_hash="hash-token-2")
    check("j. revogação limpa a fila com registro",
          sim3.queue.size == 0
          and any(e == "send_queue_cleared"
                  and "pairing_revoked" in d for e, d in sim3.audit)
          and any("pareamento revogado" in h for h in sim3.historico))
    sim3.channel_complete()
    check("j. nada do pareamento velho é entregue sob a chave nova",
          not sim3.transport.delivered)
    # Instância antiga enfileirando depois da revogação é recusada.
    sim.current_token_hash = "hash-token-2"
    ok = sim.send_blob_json({"cmd": "count", "n": 3})
    check("j. enqueue de instância antiga após revogação é recusado",
          not ok and sim.queue.size == 0
          and any("pairing_changed" in d for _, d in sim.audit))
    # Sem Muse na sala, descarga não entrega ao vazio do relay.
    sim = PhoneSim()
    assert sim.send_blob_json({"cmd": "exists", "n": 4})
    sim.muse_online = False
    sim.channel_ready = True
    sim.try_flush()
    check("j. sem Muse na sala a fila espera (não some no relay)",
          sim.queue.size == 1 and not sim.transport.delivered)
    sim.muse_online = True
    sim.try_flush()
    check("j. Muse de volta na sala: entrega exatamente uma vez",
          sim.transport.delivered_cmds() == ["exists"]
          and sim.queue.size == 0)


def cenario_k_limpeza_durante_descarga():
    print("\n== k) limpeza durante a descarga não ressuscita nem "
          "entrega a entrada em voo (revisão 2026-12-13) ==",
          flush=True)
    sim = PhoneSim()
    assert sim.send_blob_json({"cmd": "count", "n": 1})
    assert sim.send_blob_json({"cmd": "count", "n": 2})
    # Muse sai da sala no meio do send da primeira entrada e o
    # transporte recusa: sem geração, o requeueHead ressuscitava a
    # entrada na fila já limpa e ela saía para o próximo Muse.
    sim.transport.fail_attempts = {1}
    sim.transport.on_send = lambda env, att: sim.peer_offline()
    sim.channel_complete()
    check("k. entrada em voo não volta para a fila limpa",
          sim.queue.size == 0 and not sim.transport.delivered)
    check("k. entrada em voo conta como não entregue",
          sim.undelivered == ["queue_cleared_inflight"])
    sim.transport.on_send = None
    sim.transport.fail_attempts = set()
    sim.muse_online = True
    sim.try_flush()
    check("k. nada é entregue ao Muse seguinte",
          not sim.transport.delivered and sim.queue.size == 0)
    # Contratos na fonte Kotlin (o espelho sozinho não prova).
    relay = (pathlib.Path(__file__).parent
             / "app/src/main/java/com/jonathas/musebridge"
             / "RelayService.kt").read_text(encoding="utf-8")
    check("k. fonte: geração de limpeza existe e clear incrementa",
          "outboundClearGeneration" in relay
          and "outboundClearGeneration.incrementAndGet()" in relay)
    check("k. fonte: descarga confere a geração antes de devolver",
          relay.count("outboundClearGeneration.get()") >= 2)
    check("k. fonte: comando captura o hash na recepção e confere "
          "na execução (revogação mata comando enfileirado)",
          "capturedQueueTokenHash" in relay
          and "capturedQueueTokenHash != queueTokenHash" in relay)
    # Ack espúrio/atrasado e bloco curto (outras frentes).
    check("k. fonte: ack só conta dentro da faixa e já enviado",
          "index in 0 until activeSendTotalChunks" in relay
          and "index in activeSentIndices" in relay
          and "ackTransferId == activeSendId" in relay)
    check("k. fonte: bloco curto é file_changed, não send-done",
          "filled != expectedBytes" in relay)
    # Espelho da validação de ack: sucesso exige todos os índices.
    total, sent_idx, acked = 3, {0, 1}, set()
    for idx, tid in [(2, None), (99, None), (0, "velha"), (0, None),
                     (1, None)]:
        if (0 <= idx < total and idx in sent_idx
                and tid in (None, "atual")):
            acked.add(idx)
    check("k. ack espúrio/atrasado não declara sucesso",
          acked == {0, 1} and len(acked) < total)


def main():
    for cenario in (cenario_i_derive, cenario_classificacao,
                    cenario_a_enqueue_e_descarga,
                    cenario_b_conclusao_duplicada,
                    cenario_c_ttl_e_limites, cenario_d_limpezas,
                    cenario_e_epoca_da_descarga, cenario_f_supersessao,
                    cenario_g_nunca_enfileira, cenario_h_falha_no_meio,
                    cenario_j_restart_e_revogacao,
                    cenario_k_limpeza_durante_descarga):
        try:
            cenario()
        except BaseException as exc:  # noqa: BLE001 - teste
            check("%s sem exceção inesperada" % cenario.__name__, False,
                  "%s: %s" % (type(exc).__name__, exc))
    ok = all(RESULTS) and bool(RESULTS)
    print("\nRESULTADO: %s (%d/%d checks)"
          % ("PASS" if ok else "FAIL", sum(RESULTS), len(RESULTS)),
          flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
