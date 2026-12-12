#!/usr/bin/env python3
"""End-to-end encryption for the Muse Bridge relay (protocol v2, Fase 0).

Every command/result between Muse and the phone is encrypted, so the
relay (Cloudflare Workers) only ever sees opaque blobs. The design
follows docs/V3_IOT_CHANNEL.md, adapted to the pairing flow that
actually exists (token pasted in chat, not QR):

- The pairing token is a 256-bit secret shared out-of-band. It is the
  AUTHENTICATION root, never the encryption key: the relay sees the
  token in the WSS URL, so anything derived from it alone would be
  readable by the relay.
- Each connection generates a fresh ephemeral EC P-256 keypair on both
  sides. The public keys are exchanged in plaintext blobs, each with
  an HMAC-SHA256 computed with a key derived from the token
  (authKey), so a peer that does not hold the token cannot inject a
  key. Both sides then derive the same shared secret with ECDH and
  derive the session keys from it (the relay sees the public keys
  but cannot compute the shared secret).
- Session keys: encKey = SHA-256("muse-bridge-enc-v1" || secret),
  macKey = SHA-256("muse-bridge-mac-v1" || secret).
- Envelope: nonce (12 random bytes) || AES-256-GCM(encKey, nonce,
  outer, aad="muse-bridge-e2e-v1"). The outer JSON is
  {"v": 2, "seq": N, "hmac": "...", "msg": "<inner JSON string>"},
  with hmac = HMAC-SHA256(macKey, seq_be8 || msg_bytes). The HMAC
  authenticates the peer per message; the GCM tag authenticates the
  ciphertext. Anti-replay: each direction keeps a monotonic seq and
  rejects seq <= last seen (verified AFTER the HMAC, so a forged seq
  cannot lock the counter). Counters reset on every (re-)handshake,
  because the keys are fresh each time.
- Blob size limit: 1 MB decoded (V-J). Larger blobs are dropped.

This module is the Muse-side mirror of CryptoChannel.kt (same
constants, same byte layouts). Both sides must stay in sync.

Transport liveness (P0-3, 2026-12-12): the Worker already answered
{"type": "ping"} with {"type": "pong"} and evicts a muse socket
silent for over 60 s when a new muse hello arrives — but this client
never pinged, so a long wait (e.g. assist-start, up to 120 s) could
be evicted and only notice at the socket timeout, or never. The
client now heartbeats, detects inbound silence and closed/evicted
sockets fast, and fails with RelayClosedError instead of hanging.
No Worker or app change was needed: ping/pong already existed, so
old and new clients both work against the current Worker (no flag
day).
"""
import base64
import hashlib
import hmac as hmac_mod
import json
import os
import socket
import struct
import threading
import time

import websocket
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

PROTOCOL_VERSION = 2
AAD = b"muse-bridge-e2e-v1"
MAX_BLOB_BYTES = 1_048_576
RELAY_URL = "wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id={token}"

# Heartbeat/falha rápida (P0-3). O Worker despeja um socket muse
# silencioso há mais de 60 s (STALE_MUSE_MS) quando chega um novo
# hello; pingar a cada 25 s mantém o lastSeen do Worker fresco com
# margem de mais de um ping perdido, igual ao app no celular.
PING_INTERVAL_S = 25.0
# Silêncio de entrada além disto = conexão morta (half-open, relay
# despejou, rede caiu sem FIN): 3 pings sem pong. Só é detectado
# enquanto alguém espera em recv_obj()/connect() — é quem lê os
# frames que atualiza o relógio de entrada; o heartbeat, sozinho,
# mantém a presença no Worker mesmo sem ninguém lendo.
INBOUND_TIMEOUT_S = 75.0
# Fatia máxima de cada recv bloqueante: curta o bastante para checar
# silêncio/deadline sem depender do timeout do socket inteiro.
RECV_SLICE_S = 5.0
# Espera máxima pelo fim da thread de heartbeat no close().
HEARTBEAT_JOIN_TIMEOUT_S = 2.0


def b64e(data: bytes) -> str:
    """base64url without padding (same format as the Kotlin side)."""
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def b64d(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def _kdf(domain: bytes, secret: bytes) -> bytes:
    return hashlib.sha256(domain + secret).digest()


def auth_key(token: str) -> bytes:
    """Key that authenticates the ECDH public keys. Derived from the
    pairing token; the relay sees the token, so this key is used ONLY
    for authentication, never for encryption."""
    return _kdf(b"muse-bridge-auth-v1", token.encode())


def derive_session_keys(shared_secret: bytes):
    return (_kdf(b"muse-bridge-enc-v1", shared_secret),
            _kdf(b"muse-bridge-mac-v1", shared_secret))


class E2EChannel:
    """One side of the encrypted channel (fresh ephemeral keypair)."""

    def __init__(self):
        self._priv = ec.generate_private_key(ec.SECP256R1())
        self._enc_key = None
        self._mac_key = None
        self._out_seq = 0
        self._last_in_seq = 0
        self.ready = False

    def public_bytes(self) -> bytes:
        return self._priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo)

    def key_exchange_message(self, auth: bytes, role: str) -> dict:
        pub = self.public_bytes()
        mac = hmac_mod.new(auth, pub, hashlib.sha256).digest()
        return {"v": PROTOCOL_VERSION, "type": "key-exchange", "role": role,
                "pub": b64e(pub), "hmac": b64e(mac)}

    def complete_key_exchange(self, obj: dict, auth: bytes) -> bool:
        """Verify the peer's public key (HMAC with the token-derived
        key) and derive the session keys. Counters reset: new keys
        mean a new epoch, so old seq values must not apply."""
        try:
            pub = b64d(obj["pub"])
            expect = hmac_mod.new(auth, pub, hashlib.sha256).digest()
            if not hmac_mod.compare_digest(expect, b64d(obj["hmac"])):
                return False
            peer = serialization.load_der_public_key(pub)
            shared = self._priv.exchange(ec.ECDH(), peer)
            self._enc_key, self._mac_key = derive_session_keys(shared)
            self._out_seq = 0
            self._last_in_seq = 0
            self.ready = True
            return True
        except Exception:
            return False

    def encrypt(self, plaintext: str) -> bytes:
        if not self.ready:
            raise RuntimeError("E2E channel not ready")
        self._out_seq += 1
        msg = plaintext.encode()
        mac = hmac_mod.new(self._mac_key,
                           struct.pack(">Q", self._out_seq) + msg,
                           hashlib.sha256).digest()
        outer = json.dumps({"v": PROTOCOL_VERSION, "seq": self._out_seq,
                            "hmac": b64e(mac), "msg": plaintext},
                           separators=(",", ":")).encode()
        nonce = os.urandom(12)
        return nonce + AESGCM(self._enc_key).encrypt(nonce, outer, AAD)

    def decrypt(self, envelope: bytes):
        """Returns the inner JSON string, or None if any check fails
        (not ready, too short, bad GCM tag, wrong version, bad HMAC,
        replayed seq). HMAC is verified BEFORE the seq check."""
        try:
            if not self.ready or len(envelope) < 12 + 16:
                return None
            nonce, ct = envelope[:12], envelope[12:]
            outer = json.loads(
                AESGCM(self._enc_key).decrypt(nonce, ct, AAD))
            if outer.get("v") != PROTOCOL_VERSION:
                return None
            seq = outer["seq"]
            msg = outer["msg"]
            expect = hmac_mod.new(self._mac_key,
                                  struct.pack(">Q", seq) + msg.encode(),
                                  hashlib.sha256).digest()
            if not hmac_mod.compare_digest(expect, b64d(outer["hmac"])):
                return None
            if not isinstance(seq, int) or seq <= self._last_in_seq:
                return None
            self._last_in_seq = seq
            return msg
        except Exception:
            return None


class PeerOfflineError(RuntimeError):
    """O Worker avisou que o celular saiu da sala (peer-offline).
    Antes esse aviso era ignorado e a espera so acabava no timeout
    do socket (30 s por comando); agora quem espera pode falhar
    rapido, reconectar e tentar de novo, em vez de falar com um
    socket morto."""

    pass


class RelayClosedError(PeerOfflineError, websocket.WebSocketException):
    """A conexão com o relay morreu: socket fechado/despejado pelo
    Worker, frame de erro do Worker, silêncio de entrada além do
    limite, ou falha ao enviar. A mensagem diz a causa (código/razão
    do fechamento quando o relay os manda) e nunca contém o token.

    Herança dupla de propósito, pelos chamadores que já existem:
    - PeerOfflineError: assist (send_command/wait_for_assist_start)
      e organize capturam PeerOfflineError ANTES do `except
      Exception: continue` e re-levantam — ou seja, esta falha
      propaga na hora em vez de ser engolida até o deadline deles,
      e o organize trata como reconectável.
    - websocket.WebSocketException: o batch upload só captura
      WebSocketException para reconectar. Antes do P0-3 um socket
      fechado levantava WebSocketConnectionClosedException (capturada
      lá) e o peer-offline levantava PeerOfflineError (NÃO capturada
      lá: derrubava o script). Se RelayClosedError fosse só
      PeerOfflineError, o batch regrediria de "reconecta" para
      "crasha" justamente no caso que ele já tratava.
    """

    pass


class RelayConnection:
    """A relay WebSocket where every command/result is E2E-encrypted.
    Performs the ECDH handshake on connect; send()/recv_obj() deal in
    plaintext dicts. The phone only sends a key-exchange after it sees
    Muse join the room, and vice versa, so both sides send their
    public key right after hello and complete when the peer's arrives.

    Liveness (P0-3): after hello-ok a daemon thread sends the
    transport frame {"type": "ping"} every ping_interval_s. The
    Worker answers {"type": "pong"} and refreshes this socket's
    lastSeen, so a waiting client is never evicted as stale (>60 s
    of silence) and inbound silence over inbound_timeout_s is
    detected as a dead connection. Ping/pong are transport frames:
    they never reach the phone, do not touch the E2E channel
    (seq/HMAC) and do not count against the app's rate limit.

    recv_obj() keeps the legacy contract callers rely on: if no
    returnable blob arrives within the connect() timeout window it
    raises websocket.WebSocketTimeoutException — even while pongs
    keep flowing — so caller deadlines (assist 120 s, organize,
    batch) are re-checked instead of the wait blocking forever.
    Non-returnable frames (pong, peer-online, undecryptable blob,
    re-handshake) do not extend that window; before the P0-3 each
    frame restarted a full socket timeout, which is exactly how a
    wait could outlive its caller's deadline unnoticed.
    """

    def __init__(self, token: str, *, ping_interval_s=PING_INTERVAL_S,
                 inbound_timeout_s=INBOUND_TIMEOUT_S, url=None):
        """ping_interval_s/inbound_timeout_s: segundos; None desliga
        (sem heartbeat / sem detecção de silêncio — só para teste ou
        diagnóstico; sem ping o Worker despeja o cliente silencioso
        após 60 s quando outro hello chega). url: sobrescreve a URL
        do relay (teste local); contém o token, nunca registre."""
        for nome, valor in (("ping_interval_s", ping_interval_s),
                            ("inbound_timeout_s", inbound_timeout_s)):
            if valor is not None and valor <= 0:
                raise ValueError("%s deve ser > 0 ou None" % nome)
        self.token = token
        self.url = url if url is not None else RELAY_URL.format(token=token)
        self.e2e = E2EChannel()
        self.ws = None
        self.ping_interval_s = ping_interval_s
        self.inbound_timeout_s = inbound_timeout_s
        # Janela legada do recv_obj; connect() sobrescreve com o
        # timeout dele. O default cobre quem injeta um ws já aberto
        # (test_e2e_rehandshake.py) sem chamar connect().
        self._recv_timeout_s = 30.0
        self._send_lock = threading.Lock()
        self._state_lock = threading.Lock()
        self._stop_heartbeat = threading.Event()
        self._heartbeat_thread = None
        self._dead_reason = None  # primeira causa de morte vence
        self._closed = False
        self._recv_active = 0
        self._last_inbound = time.monotonic()

    # -- ciclo de vida ------------------------------------------------

    def connect(self, timeout=30):
        """Conecta, faz hello + troca de chaves E2E. `timeout` é o
        deadline TOTAL do handshake (hello + key-exchange) e vira a
        janela legada do recv_obj. Se falhar, heartbeat parado e
        socket fechado: nada vaza para a próxima tentativa."""
        self._reset_for_connect()
        deadline = (None if timeout is None
                    else time.monotonic() + timeout)
        self._recv_timeout_s = timeout
        try:
            self.ws = websocket.create_connection(self.url,
                                                  timeout=timeout)
            self._last_inbound = time.monotonic()
            self._send_raw({"type": "hello", "role": "muse",
                            "device_id": self.token},
                           "enviar o hello ao relay")
            self._wait_hello_ok(deadline)
            # Heartbeat já na espera da troca de chaves: o celular
            # pode demorar a responder e o silêncio não pode custar
            # o despejo por stale nem esconder um half-open.
            self._start_heartbeat()
            auth = auth_key(self.token)
            self._send_plain(self.e2e.key_exchange_message(auth, "muse"))
            self._wait_key_exchange(deadline, auth)
        except BaseException:
            self._abort_connect()
            raise

    def _reset_for_connect(self):
        """Estado limpo para (re)conectar neste objeto. Os scripts
        criam um RelayConnection novo por reconexão, mas reconectar
        no mesmo objeto não pode herdar morte/heartbeat antigos nem
        deixar o socket velho segurando a sala (o hello novo seria
        recusado com "muse already connected")."""
        if self.ws is not None or self._heartbeat_thread is not None:
            self.close()
        # Garante a parada mesmo se o close() acima já tinha rodado
        # (retorno imediato por idempotência) e o join expirou.
        self._stop_heartbeat.set()
        self._join_heartbeat()
        self.ws = None
        with self._state_lock:
            self._dead_reason = None
            self._closed = False
        self._stop_heartbeat = threading.Event()
        self._last_inbound = time.monotonic()

    def _abort_connect(self):
        self._stop_heartbeat.set()
        self._join_heartbeat()
        self._force_close_socket()
        with self._state_lock:
            if self._dead_reason is None:
                self._dead_reason = ("conexão com o relay não "
                                     "estabelecida (connect falhou)")

    def _wait_hello_ok(self, deadline):
        while True:
            try:
                msg = self._recv_msg(deadline)
            except websocket.WebSocketTimeoutException:
                raise RuntimeError(
                    "timeout aguardando hello-ok do relay") from None
            tipo = msg.get("type")
            if tipo == "hello-ok":
                return
            if tipo in ("peer-online", "peer-offline"):
                continue  # aviso de presença; o hello-ok vem a seguir
            # Frame de erro já virou RelayClosedError em _recv_msg.
            raise RuntimeError("relay hello failed: type=%r" % (tipo,))

    def _wait_key_exchange(self, deadline, auth):
        while True:
            try:
                msg = self._recv_msg(deadline)
            except websocket.WebSocketTimeoutException:
                raise RuntimeError(
                    "timeout waiting for phone key-exchange") from None
            if msg.get("type") == "peer-offline":
                raise PeerOfflineError(
                    "phone saiu da sala durante o handshake")
            if msg.get("type") != "blob":
                continue
            try:
                obj = json.loads(b64d(msg["data"]).decode())
            except Exception:
                continue
            if isinstance(obj, dict) and obj.get("type") == "key-exchange":
                if self.e2e.complete_key_exchange(obj, auth):
                    return
                raise RuntimeError(
                    "phone key-exchange failed HMAC verification")

    def close(self):
        """Fecha a conexão e para o heartbeat. Idempotente.

        Sem recv concorrente, fecha gracioso (frame de close): o
        Worker tira o socket da sala na hora e a reconexão seguinte
        não é recusada com "muse already connected". Com um recv_obj
        bloqueado em outra thread, força o shutdown do socket para
        acordá-lo (ele levanta RelayClosedError) — o ws.close() da
        lib leria frames concorrendo com esse recv, e dois leitores
        no mesmo socket corrompem o parser da lib. Nos scripts
        atuais close() nunca concorre com recv (thread única +
        heartbeat que só envia)."""
        with self._state_lock:
            if self._closed:
                return
            self._closed = True
            if self._dead_reason is None:
                self._dead_reason = ("conexão com o relay fechada "
                                     "localmente")
        self._stop_heartbeat.set()
        self._join_heartbeat()
        ws = self.ws
        if ws is None:
            return
        with self._state_lock:
            recv_active = self._recv_active > 0
        if not recv_active:
            try:
                ws.close(timeout=1)
            except Exception:
                pass
        self._force_close_socket()

    # -- heartbeat / morte --------------------------------------------

    def _start_heartbeat(self):
        if self.ping_interval_s is None:
            return
        thread = threading.Thread(target=self._heartbeat_loop,
                                  name="muse-relay-heartbeat",
                                  daemon=True)
        self._heartbeat_thread = thread
        thread.start()

    def _heartbeat_loop(self):
        # Event.wait: o close()/morte interrompe a espera na hora,
        # sem dormir o intervalo inteiro. O evento é capturado: um
        # connect() seguinte troca self._stop_heartbeat, e esta
        # thread antiga não pode passar a obedecer ao evento novo.
        stop = self._stop_heartbeat
        while not stop.wait(self.ping_interval_s):
            try:
                self._send_raw({"type": "ping"},
                               "enviar o ping de heartbeat ao relay")
            except RelayClosedError:
                # _send_raw já marcou a morte e forçou o fechamento
                # do socket, acordando um recv bloqueado, que levanta
                # RelayClosedError com esta causa.
                return

    def _join_heartbeat(self):
        thread = self._heartbeat_thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout=HEARTBEAT_JOIN_TIMEOUT_S)

    def _mark_dead(self, reason):
        """Registra a causa (a primeira vence), para o heartbeat e
        força o fechamento do socket. Não faz join: quem chama pode
        ser a própria thread de heartbeat ou um recv; o join com
        timeout acontece no close()."""
        with self._state_lock:
            if self._dead_reason is None:
                self._dead_reason = reason
            reason = self._dead_reason
        self._stop_heartbeat.set()
        self._force_close_socket()
        return reason

    def _force_close_socket(self):
        """Shutdown imediato do socket: acorda um recv bloqueado em
        outra thread (close() do fd, sozinho, não acorda recv no
        Linux). Não envia frame de close — é para conexão já morta
        ou fechamento forçado."""
        ws = self.ws
        if ws is None:
            return
        sock = getattr(ws, "sock", None)
        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        shutdown = getattr(ws, "shutdown", None)
        if callable(shutdown):
            try:
                shutdown()  # fecha o socket e marca disconnected
                return
            except Exception:
                pass
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass

    def _raise_if_dead(self):
        with self._state_lock:
            reason = self._dead_reason
        if reason is not None:
            raise RelayClosedError(reason)
        if self.ws is None:
            raise RelayClosedError(
                "conexão com o relay não estabelecida (sem socket)")

    # -- envio ----------------------------------------------------------

    def _send_raw(self, obj: dict, contexto: str):
        """Único caminho de escrita no socket (hello, blob, ping),
        sob lock: o ping do heartbeat nunca intercala bytes com um
        blob da thread principal. Falha de envio = conexão morta:
        marca, força o fechamento (acorda recv bloqueado) e levanta
        RelayClosedError, nunca a exceção crua da lib."""
        payload = json.dumps(obj)
        with self._send_lock:
            self._raise_if_dead()
            try:
                self.ws.send(payload)
            except Exception as exc:
                # Só o tipo da exceção na mensagem: texto de erro da
                # lib/rede não pode vazar URL/token para log.
                reason = self._mark_dead(
                    "falha ao %s (%s); conexão com o relay encerrada"
                    % (contexto, type(exc).__name__))
                raise RelayClosedError(reason) from exc

    def _send_plain(self, obj: dict):
        self._send_raw(
            {"type": "blob", "device_id": self.token,
             "data": b64e(json.dumps(obj,
                                     separators=(",", ":")).encode())},
            "enviar mensagem ao relay")

    def send(self, obj: dict):
        # Checa a morte antes de cifrar: não queima seq do canal E2E
        # num envio que já se sabe impossível, e o erro é claro.
        self._raise_if_dead()
        data = self.e2e.encrypt(json.dumps(obj, separators=(",", ":")))
        if len(data) > MAX_BLOB_BYTES:
            raise ValueError("blob too large (>1 MB)")
        self._send_raw({"type": "blob", "device_id": self.token,
                        "data": b64e(data)},
                       "enviar mensagem ao relay")

    # -- recebimento ----------------------------------------------------

    def _recv_frame(self):
        """Um frame cru -> (opcode, payload). recv_data_frame expõe o
        frame de fechamento (código/razão do despejo); ws.recv()
        descarta esse frame e retorna "" — era assim que um despejo
        virava um erro de JSON genérico, engolido pelos chamadores
        até o deadline. Dublês de teste sem recv_data_frame caem no
        recv() clássico ("" = fechado)."""
        recv_data_frame = getattr(self.ws, "recv_data_frame", None)
        if recv_data_frame is not None:
            opcode, frame = recv_data_frame(True)
            return opcode, frame.data
        data = self.ws.recv()
        if not data:
            return websocket.ABNF.OPCODE_CLOSE, b""
        return websocket.ABNF.OPCODE_TEXT, data

    def _recv_msg(self, legacy_deadline):
        """Próximo frame JSON do relay que não é pong, lendo em
        fatias curtas. Levanta:
        - RelayClosedError: socket fechado/despejado, frame de erro
          do Worker, ou silêncio de entrada > inbound_timeout_s;
        - WebSocketTimeoutException: janela legada (deadline)
          estourou sem frame retornável, mesmo com pongs fluindo.
        JSON inválido propaga ValueError, como antes do P0-3 (o
        Worker só manda JSON; quem chamava já tratava)."""
        with self._state_lock:
            self._recv_active += 1
        try:
            pendente = None
            while True:
                self._raise_if_dead()
                now = time.monotonic()
                if (pendente is None
                        and self.inbound_timeout_s is not None
                        and now - self._last_inbound
                        > self.inbound_timeout_s):
                    # Antes de declarar morte, drena um frame que já
                    # esteja enfileirado no socket: se a thread
                    # principal ficou ocupada localmente por mais que
                    # o limite, os pongs do heartbeat estão na fila e
                    # a conexão está viva — o relógio de entrada só
                    # anda quando alguém lê. Sem frame na fila, é
                    # silêncio de verdade.
                    pendente = self._drain_queued_frame()
                    if pendente is None:
                        silencio = now - self._last_inbound
                        reason = self._mark_dead(
                            "sem nenhum frame do relay há %.0f s "
                            "(limite %.0f s): conexão morta ou "
                            "despejada pelo relay"
                            % (silencio, self.inbound_timeout_s))
                        raise RelayClosedError(reason)
                    self._last_inbound = time.monotonic()
                    now = self._last_inbound
                if (pendente is None and legacy_deadline is not None
                        and now >= legacy_deadline):
                    raise websocket.WebSocketTimeoutException(
                        "nenhum blob do celular dentro da janela de "
                        "espera (pongs do relay não contam)")
                if pendente is not None:
                    opcode, payload = pendente
                    pendente = None
                else:
                    fatia = RECV_SLICE_S
                    if legacy_deadline is not None:
                        fatia = min(fatia, legacy_deadline - now)
                    if self.inbound_timeout_s is not None:
                        fatia = min(fatia, self._last_inbound
                                    + self.inbound_timeout_s - now)
                    settimeout = getattr(self.ws, "settimeout", None)
                    if settimeout is not None:
                        settimeout(max(fatia, 0.001))
                    inicio = time.monotonic()
                    try:
                        opcode, payload = self._recv_frame()
                    except (websocket.WebSocketTimeoutException,
                            TimeoutError):
                        # Fatia estourou: volta e re-checa silêncio e
                        # deadline. O sleep curto evita busy-loop com
                        # dublê que levanta timeout instantaneamente.
                        if time.monotonic() - inicio < 0.01:
                            time.sleep(0.01)
                        continue
                    except (websocket.WebSocketException, OSError) as exc:
                        with self._state_lock:
                            known = self._dead_reason
                        reason = self._mark_dead(
                            known or "socket com o relay caiu (%s); "
                            "conexão encerrada" % type(exc).__name__)
                        raise RelayClosedError(reason) from exc
                    self._last_inbound = time.monotonic()
                if opcode == websocket.ABNF.OPCODE_CLOSE:
                    reason = self._mark_dead(self._close_reason(payload))
                    raise RelayClosedError(reason)
                if opcode in (websocket.ABNF.OPCODE_PING,
                              websocket.ABNF.OPCODE_PONG):
                    continue  # controle do protocolo; a lib já responde
                if not payload:
                    reason = self._mark_dead(
                        "relay enviou frame vazio; conexão encerrada")
                    raise RelayClosedError(reason)
                msg = json.loads(payload)
                if not isinstance(msg, dict):
                    continue  # frame desconhecido: ignora, como presença
                tipo = msg.get("type")
                if tipo == "pong":
                    continue  # heartbeat ok; não é blob retornável
                if tipo == "error":
                    # Ex.: "muse already connected" — o Worker manda
                    # o erro e fecha 1008 em seguida. Falhar já, com
                    # a causa, em vez de esperar o fechamento.
                    reason = self._mark_dead(
                        "relay recusou/encerrou a conexão: %s"
                        % (msg.get("error") or "erro sem detalhe",))
                    raise RelayClosedError(reason)
                return msg
        finally:
            with self._state_lock:
                self._recv_active -= 1

    def _drain_queued_frame(self):
        """Tenta ler um frame já enfileirado no socket (espera curta).
        Retorna (opcode, payload) ou None se a fila estiver vazia."""
        settimeout = getattr(self.ws, "settimeout", None)
        if settimeout is not None:
            settimeout(0.25)
        try:
            return self._recv_frame()
        except (websocket.WebSocketTimeoutException, TimeoutError):
            return None
        except (websocket.WebSocketException, OSError):
            return websocket.ABNF.OPCODE_CLOSE, b""

    @staticmethod
    def _close_reason(payload) -> str:
        """Mensagem de fechamento com código/razão do frame de close
        (ex.: 1008 "stale muse evicted" no despejo por silêncio)."""
        if payload and len(payload) >= 2:
            codigo = struct.unpack(">H", payload[:2])[0]
            detalhe = payload[2:].decode("utf-8", "replace").strip()
            return ("relay fechou a conexão (código %d%s); socket "
                    "despejado ou encerrado pelo relay"
                    % (codigo, ": " + detalhe if detalhe else ""))
        return ("relay fechou a conexão sem código/razão; socket "
                "despejado ou encerrado pelo relay")

    def recv_obj(self):
        """Next decrypted command/result dict. Skips non-blob frames
        and undecryptable blobs. If the phone reconnected with a fresh
        keypair, its new key-exchange is handled here (re-handshake):
        the client completes its side AND re-sends its own
        key-exchange, so the phone can complete its side too — without
        the re-send the phone's channel stays down forever and every
        message is silently dropped. The wait then continues.

        Raises RelayClosedError fast if the relay connection died
        (evicted/closed/silent), PeerOfflineError if the phone left
        the room, and WebSocketTimeoutException if no returnable
        blob arrives within the connect() timeout window (legacy
        contract; pongs do not extend it)."""
        legacy_deadline = (None if self._recv_timeout_s is None
                           else time.monotonic() + self._recv_timeout_s)
        while True:
            msg = self._recv_msg(legacy_deadline)
            if msg.get("type") == "peer-offline":
                raise PeerOfflineError("phone saiu da sala")
            if msg.get("type") != "blob":
                continue
            raw = b64d(msg["data"])
            if len(raw) > MAX_BLOB_BYTES:
                continue
            try:
                plain = json.loads(raw.decode())
            except Exception:
                plain = None
            if isinstance(plain, dict) and plain.get("type") == "key-exchange":
                if self.e2e.complete_key_exchange(
                        plain, auth_key(self.token)):
                    # Re-handshake bilateral (2026-12-09): o telefone
                    # trocou de canal (novo par de chaves efêmero) e
                    # espera a nossa troca de chaves para completar o
                    # lado dele. Sem este reenvio, o telefone fica com
                    # ready=false para sempre e descarta tudo em
                    # silêncio — foi assim que o assist-start da sessão
                    # das 20:19 se perdeu. A chave pública reenviada é
                    # a do par atual do cliente (o par não muda por
                    # conexão); o segredo derivado é o mesmo dos dois
                    # lados, e os contadores zeram juntos.
                    print("re-handshake E2E: nova troca de chaves do "
                          "telefone; reenviando a minha.",
                          flush=True)
                    self._send_plain(self.e2e.key_exchange_message(
                        auth_key(self.token), "muse"))
                    continue
                raise RuntimeError(
                    "phone key-exchange failed HMAC verification")
            inner = self.e2e.decrypt(raw)
            if inner is None:
                continue
            return json.loads(inner)
