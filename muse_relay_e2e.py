#!/usr/bin/env python3
"""End-to-end encryption for the Muse Bridge relay (protocol v3).

Every command/result between Muse and the phone is encrypted, so the
relay (Cloudflare Workers) only ever sees opaque blobs. The design
follows docs/V3_IOT_CHANNEL.md, adapted to the pairing flow that
actually exists (token pasted in chat, not QR):

- The pairing token is a 256-bit secret shared out-of-band. It is the
  AUTHENTICATION root, never the encryption key: the relay sees the
  token in the WSS URL, so anything derived from it alone would be
  readable by the relay.
- Each connection generates a fresh ephemeral EC P-256 keypair AND a
  fresh 32-byte epoch nonce on both sides. The key-exchange message
  (v3) carries role, public key, epoch nonce and the supported
  versions [3, 2], authenticated by hmac_v3 (key derived from the
  token-derived authKey with its own domain). It ALSO carries the
  legacy field hmac = HMAC(authKey, pub), which is the only field a
  v2 peer (app build #194 / old scripts) checks — that is the whole
  transition mechanism, see "Compatibilidade" below.
- F-03 (replay por re-handshake): accepting a key-exchange NEVER
  resets the counters with the same keys. Each channel remembers the
  fingerprint of every peer epoch it accepted in its lifetime:
  re-sending the CURRENT epoch (legitimate retry, P1-3) is an
  idempotent no-op that changes no key and no counter; re-sending an
  OLD epoch is refused. A new epoch must bring a new public key or a
  new epoch nonce, which changes the HKDF transcript and therefore
  every session key, so envelopes from old epochs never decrypt
  again. Counters only reset together with genuinely new keys.
- F-04 (direção/papel): session keys, GCM AAD, envelope HMAC and the
  key-exchange HMAC are all bound to direction/role
  (phone-to-muse != muse-to-phone). The peer role is checked, our
  own public key reflected back is refused, and an envelope we sent
  reflected back at us is refused by hash (this last check also
  protects legacy v2 sessions, where the keys are shared).
- F-13 (higiene): HKDF-SHA256 with the transcript (both public keys,
  both roles, both epoch nonces) as salt and in every info string,
  instead of a one-hash KDF; deterministic GCM nonce derived from a
  per-direction nonce base XOR the seq counter (unique per key by
  construction, no RNG reuse risk), with a hard per-epoch message
  cap; session keys live in bytearrays and are zeroed when the epoch
  changes or the channel closes; reconnecting a RelayConnection
  rotates the ephemeral keypair and epoch nonce instead of reusing
  them.
- Envelope v3: seq_be8 || AES-256-GCM(encKey_dir, nonce_dir(seq),
  outer, aad="muse-bridge-e2e-v3:<dir>"). The outer JSON is
  {"v": 3, "seq": N, "hmac": "...", "msg": "<inner JSON string>"},
  with the HMAC over a framed (domain, direction, seq, msg) input.
  Anti-replay: monotonic seq per direction, rejects seq <= last
  seen, HMAC verified BEFORE the seq check so a forged seq cannot
  lock the counter.
- Blob size limit: 1 MB decoded (V-J). Larger blobs are dropped.

Compatibilidade (transição da build #194, ADR-05): a v2 peer only
reads pub/hmac from the key-exchange and ignores the extra v3 fields
(verified in the #194 CryptoChannel.kt / old muse_relay_e2e.py), so
the dual-HMAC message above lets all four combinations converge:
novo x novo negotiates v3; novo x #194 and #194 x novo negotiate
legacy v2 explicitly (logged, never silent, never plaintext); #194 x
atual stays v2. Downgrade rules: a v3 message whose hmac_v3 fails is
refused outright (no fallback inside the message), and once a peer
has announced v3 in this channel, a later v2 key-exchange from it is
refused. The residual risk is a legacy peer's inbound direction,
which only the app update fixes, and an attacker stripping the v3
fields from the very first exchange of a fresh channel, which lands
in legacy mode but still faces the unilateral F-03/F-04 mitigations
above (epoch fingerprints, role/own-key checks, sent-envelope
hashes) on the new side. There is no plaintext fallback anywhere.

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
import functools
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

PROTOCOL_VERSION = 3
LEGACY_PROTOCOL_VERSION = 2
# AAD do envelope legado v2 (só para falar com a build #194/scripts
# antigos na transição). O v3 usa AAD por direção, ver _aad().
AAD = b"muse-bridge-e2e-v1"
MAX_BLOB_BYTES = 1_048_576
# Teto do campo data em caracteres base64 (1 MiB decodificado são
# ~1,4M de caracteres; mesmo teto do onRelayBlob no app). Conferido
# ANTES de decodificar, para um frame hostil não forçar a alocação
# do blob decodificado gigante só para ser descartado depois.
MAX_BLOB_B64_CHARS = 1_400_000
# Razões de erro/fechamento que o Worker realmente manda e que
# podem ser ecoadas na RelayClosedError. Qualquer outro texto do
# relay é omitido: o relay conhece o token (vai na URL) e ecoar a
# razão verbatim deixaria um relay hostil embutir o token (ou
# quebra de linha) na exceção que os chamadores registram.
# "muse replaced" é o despejo newest-wins atual (2026-12-23);
# as duas razões antigas ficam para falar com um Worker anterior
# ao deploy, que recusava o segundo muse.
_KNOWN_RELAY_REASONS = frozenset({
    "muse replaced", "muse already connected", "stale muse evicted",
    "unknown type",
})
# Tetos por época (F-13): o nonce GCM determinístico é único enquanto
# o seq não repete sob a mesma chave; o teto fica muito abaixo do
# limite de invocações do GCM determinístico (2^32) e do seq de 64
# bits. Atingir o teto exige época nova (re-handshake com par/nonce
# novos ou reconexão) — falhar fechado, nunca reusar nonce/seq.
MAX_MESSAGES_PER_EPOCH = 2 ** 31 - 1
# Memória de épocas aceitas e de envelopes enviados (F-03/F-04):
# só quem tem o token cria época nova, então o crescimento é o ritmo
# legítimo de reconexão do par; os tetos são fail-closed (recusar
# época nova / envio) em vez de esquecer uma época antiga, porque
# esquecer reabriria o replay dela sob o mesmo par efêmero local.
MAX_SEEN_EPOCHS = 100_000
MAX_SENT_ENVELOPE_HASHES = 262_144
EPOCH_NONCE_BYTES = 32
# Prefixo canônico SPKI (DER) de uma chave pública EC P-256:
# SEQUENCE { SEQUENCE { OID ecPublicKey, OID prime256v1 },
# BIT STRING 0x04 || X(32) || Y(32) } = 91 bytes. Exigir a forma
# canônica fecha o bypass de re-codificar o mesmo ponto de outro
# jeito para fugir do fingerprint de época já vista.
_P256_SPKI_PREFIX = bytes.fromhex(
    "3059301306072a8648ce3d020106082a8648ce3d03010703420004")
_P256_SPKI_BYTES = 91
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
# Tempestade de re-handshake (2026-12-23): época nova do telefone
# só nasce quando o app reconecta (CryptoChannel novo a cada
# connect()). Uma reconexão legítima no meio da sessão é rara;
# dezenas em sequência é o telefone em loop de reconexão (socket
# conectando e caindo), e aceitar+reenviar sem limite mascarava o
# loop por minutos, com comandos se perdendo a cada troca de
# época. Acima do teto na janela, falhar rápido com a causa dita:
# o chamador reconecta uma vez, limpo, em vez de girar no loop.
# Retry da MESMA época (duplicate) não conta: é convergência
# legítima do P1-3, não época nova.
REHANDSHAKE_STORM_MAX = 6
REHANDSHAKE_STORM_WINDOW_S = 60.0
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
    """Chaves do protocolo legado v2 (build #194): uma encKey e uma
    macKey compartilhadas pelos dois sentidos — é justamente a falta
    de separação de direção do F-04, mantida só para a transição."""
    return (_kdf(b"muse-bridge-enc-v1", shared_secret),
            _kdf(b"muse-bridge-mac-v1", shared_secret))


def _frame(*fields: bytes) -> bytes:
    """Enquadramento sem ambiguidade: cada campo vai como
    comprimento u32 big-endian + bytes. Sem isso, concatenar campos
    de tamanho variável permitiria colisões de fronteira entre
    transcript/HMACs diferentes."""
    out = bytearray()
    for field in fields:
        out += struct.pack(">I", len(field))
        out += field
    return bytes(out)


def _hkdf_sha256(ikm: bytes, salt: bytes, info: bytes,
                 length: int) -> bytearray:
    """HKDF-SHA256 (RFC 5869) manual, espelho fiel do CryptoChannel.kt
    (o Android não expõe HKDF em todas as APIs suportadas). Devolve
    bytearray para o chamador poder zerar o material derivado."""
    if not salt:
        salt = b"\x00" * 32
    prk = bytearray(hmac_mod.new(salt, ikm, hashlib.sha256).digest())
    try:
        out = bytearray()
        block = b""
        counter = 1
        while len(out) < length:
            block = hmac_mod.new(
                bytes(prk), block + info + bytes([counter]),
                hashlib.sha256).digest()
            out += block
            counter += 1
        return out[:length]
    finally:
        _zero(prk)


def _zero(buf) -> None:
    if isinstance(buf, bytearray):
        for i in range(len(buf)):
            buf[i] = 0


def _direction(sender_role: str) -> bytes:
    return (b"phone-to-muse" if sender_role == "phone"
            else b"muse-to-phone")


def _aad(sender_role: str) -> bytes:
    return b"muse-bridge-e2e-v3:" + _direction(sender_role)


def _is_canonical_p256_pub(pub: bytes) -> bool:
    return (len(pub) == _P256_SPKI_BYTES
            and pub[:len(_P256_SPKI_PREFIX)] == _P256_SPKI_PREFIX)


def _synchronized(fn):
    @functools.wraps(fn)
    def wrapper(self, *args, **kwargs):
        with self._lock:
            return fn(self, *args, **kwargs)
    return wrapper


class E2EChannel:
    """One side of the encrypted channel (fresh ephemeral keypair and
    epoch nonce). `role` is OUR role ("muse" for the scripts,
    "phone" for the app mirror in tests); the peer must announce the
    opposite role, which is what makes reflection detectable."""

    def __init__(self, role: str = "muse"):
        if role not in ("muse", "phone"):
            raise ValueError("role deve ser 'muse' ou 'phone'")
        # Espelho do @Synchronized do CryptoChannel.kt: complete/
        # encrypt/decrypt/close nunca intercalam no meio de uma época.
        self._lock = threading.RLock()
        self.role = role
        self.peer_role = "phone" if role == "muse" else "muse"
        # Pin anti-downgrade: uma vez que o par anunciou v3 neste
        # objeto, troca v2 dele é recusada (inclusive após reconectar
        # o mesmo RelayConnection, que preserva este flag ao rotar).
        self.peer_announced_v3 = False
        self._new_epoch_identity()
        self._clear_session()

    # -- identidade da época local ------------------------------------

    def _new_epoch_identity(self):
        self._priv = ec.generate_private_key(ec.SECP256R1())
        self._epoch_nonce = os.urandom(EPOCH_NONCE_BYTES)
        self._seen_epochs = set()
        self._current_epoch = None
        self._discarded = False

    def _clear_session(self):
        for attr in ("_out_enc_key", "_in_enc_key", "_out_mac_key",
                     "_in_mac_key", "_out_nonce_base",
                     "_in_nonce_base"):
            _zero(getattr(self, attr, None))
            setattr(self, attr, None)
        self._sent_envelope_hashes = set()
        self._out_seq = 0
        self._last_in_seq = 0
        self.ready = False
        # 0 = ainda não negociado; 2 = legado (#194); 3 = atual.
        self.negotiated_version = 0
        self.last_reject_reason = None
        self.last_complete_was_duplicate = False

    @_synchronized
    def reset_for_new_connection(self):
        """Reconectar NESTE objeto: par efêmero e nonce de época
        novos, chaves antigas zeradas, memória de épocas limpa (as
        chaves mudam com o par novo, então época antiga do par não
        decifra mais nada). O pin anti-downgrade é preservado de
        propósito. Antes (F-13) o par era reusado entre conexões, e
        uma troca capturada voltava a valer na conexão seguinte."""
        self._clear_session()
        # A chave privada antiga não é zerável pela API da
        # cryptography; soltar a referência é o que dá para fazer.
        self._new_epoch_identity()

    @_synchronized
    def close(self):
        """Descarta a sessão: zera as chaves e recusa uso até um
        reset_for_new_connection(). Idempotente."""
        self._clear_session()
        self._discarded = True

    def public_bytes(self) -> bytes:
        return self._priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo)

    # -- troca de chaves ------------------------------------------------

    @_synchronized
    def key_exchange_message(self, auth: bytes, role: str = None) -> dict:
        """Mensagem de troca v3 com HMAC duplo (ver docstring do
        módulo): hmac_v3 autentica papel+pub+nonce+versões para o par
        novo; o campo hmac legado é o que a build #194 confere, e os
        campos extras são ignorados por ela."""
        if role is not None and role != self.role:
            raise ValueError(
                "role %r não é o papel deste canal (%r)"
                % (role, self.role))
        if self._discarded:
            raise RuntimeError("canal E2E descartado (close)")
        pub = self.public_bytes()
        legacy_mac = hmac_mod.new(auth, pub, hashlib.sha256).digest()
        mac_v3 = self._key_exchange_mac(auth, self.role, pub,
                                        self._epoch_nonce, "3,2")
        return {"v": PROTOCOL_VERSION, "type": "key-exchange",
                "role": self.role, "pub": b64e(pub),
                "nonce": b64e(self._epoch_nonce), "versions": [3, 2],
                "hmac": b64e(legacy_mac), "hmac_v3": b64e(mac_v3)}

    @staticmethod
    def _key_exchange_mac(auth: bytes, role: str, pub: bytes,
                          nonce: bytes, versions: str) -> bytes:
        # Chave própria para a troca v3, derivada da authKey com
        # domínio separado: a authKey também deriva a chave de sessão
        # da assistência, e os usos não podem se confundir. O token
        # continua sendo só raiz de autenticação, nunca chave de
        # cifra, e nunca é registrado.
        key = hmac_mod.new(
            auth, b"muse-bridge-key-exchange-auth-v3",
            hashlib.sha256).digest()
        return hmac_mod.new(
            key,
            _frame(b"muse-bridge-key-exchange-v3", role.encode(), pub,
                   nonce, versions.encode()),
            hashlib.sha256).digest()

    def _reject(self, reason: str) -> bool:
        self.last_reject_reason = reason
        self.last_complete_was_duplicate = False
        return False

    @_synchronized
    def complete_key_exchange(self, obj: dict, auth: bytes) -> bool:
        """Verifica a troca do par e deriva as chaves da época.

        Retorna True em dois casos: época nova aceita (chaves novas,
        contadores zerados JUNTO com as chaves) ou reenvio da época
        atual (retry legítimo: no-op idempotente, nada muda). Época
        antiga já vista, papel errado, a nossa própria chave
        refletida, HMAC inválido ou downgrade v2 após anúncio v3
        retornam False sem tocar na sessão vigente."""
        try:
            return self._complete_key_exchange(obj, auth)
        except Exception:
            return self._reject("malformed")

    def _complete_key_exchange(self, obj, auth) -> bool:
        if self._discarded or not isinstance(obj, dict):
            return self._reject("malformed")
        if obj.get("type") != "key-exchange":
            return self._reject("malformed")
        version = obj.get("v")
        if type(version) is not int or version not in (
                LEGACY_PROTOCOL_VERSION, PROTOCOL_VERSION):
            return self._reject("version")
        # Papel conferido sempre (F-04): no legado o HMAC não cobre o
        # papel, mas recusar papel errado e a nossa própria chave
        # fecha a reflexão da troca mesmo na sessão v2.
        if obj.get("role") != self.peer_role:
            return self._reject("role")
        pub = b64d(obj["pub"])
        if not _is_canonical_p256_pub(pub):
            return self._reject("pub")
        if pub == self.public_bytes():
            return self._reject("reflection")

        if version == PROTOCOL_VERSION:
            nonce = b64d(obj["nonce"])
            versions = obj["versions"]
            if len(nonce) != EPOCH_NONCE_BYTES:
                return self._reject("nonce")
            if (not isinstance(versions, list) or not versions
                    or any(type(v) is not int or v not in (2, 3)
                           for v in versions)
                    or 3 not in versions
                    or len(set(versions)) != len(versions)):
                return self._reject("versions")
            expect = self._key_exchange_mac(
                auth, self.peer_role, pub, nonce,
                ",".join(str(v) for v in versions))
            # hmac_v3 inválido recusa a mensagem inteira: nada de
            # cair para o hmac legado dentro da mesma mensagem.
            if not hmac_mod.compare_digest(expect,
                                           b64d(obj["hmac_v3"])):
                return self._reject("hmac")
            # O pin anti-downgrade só liga quando a época v3 é
            # ACEITA (instalação abaixo): troca autenticada mas
            # recusada (replay de época antiga, ponto inválido,
            # teto) não pode envenenar o pin e prender o canal
            # recusando o re-handshake legítimo seguinte.
            fingerprint = hashlib.sha256(_frame(
                b"muse-bridge-epoch-v3", self.peer_role.encode(), pub,
                nonce)).digest()[:16]
        else:
            # Legado v2: campos v3 presentes numa mensagem v2 são
            # ambiguidade, não compatibilidade — recusar.
            if "nonce" in obj or "hmac_v3" in obj:
                return self._reject("malformed")
            if self.peer_announced_v3 or \
                    self.negotiated_version == PROTOCOL_VERSION:
                return self._reject("downgrade")
            expect = hmac_mod.new(auth, pub, hashlib.sha256).digest()
            if not hmac_mod.compare_digest(expect, b64d(obj["hmac"])):
                return self._reject("hmac")
            nonce = None
            # Fingerprint legado sobre a coordenada X, não sobre a
            # pub inteira: o ponto negado -P tem o mesmo X, deriva
            # o mesmo segredo ECDH e as mesmas chaves legadas —
            # com fingerprint distinto ele zeraria os contadores
            # com as mesmas chaves e o envelope antigo reexecutaria
            # (F-03). P e -P são a mesma época legada (duplicate).
            # No v3 o transcript inclui a pub inteira e separa.
            x_coord = pub[len(_P256_SPKI_PREFIX):
                          len(_P256_SPKI_PREFIX) + 32]
            fingerprint = hashlib.sha256(_frame(
                b"muse-bridge-epoch-v2", self.peer_role.encode(),
                x_coord)).digest()[:16]

        if fingerprint == self._current_epoch:
            # Retry da época atual (P1-3): convergir sem zerar
            # contador nem trocar chave — é aqui que o F-03 morria
            # antes, quando o reenvio resetava o anti-replay.
            self.last_reject_reason = None
            self.last_complete_was_duplicate = True
            return True
        if fingerprint in self._seen_epochs:
            return self._reject("replay_epoch")
        if len(self._seen_epochs) >= MAX_SEEN_EPOCHS:
            return self._reject("epoch_limit")

        peer = serialization.load_der_public_key(pub)
        shared = self._priv.exchange(ec.ECDH(), peer)
        if len(shared) != 32 or not any(shared):
            return self._reject("pub")
        try:
            if version == PROTOCOL_VERSION:
                keys = self._derive_v3_keys(shared, pub, nonce)
            else:
                enc, mac = derive_session_keys(shared)
                keys = (bytearray(enc), bytearray(enc),
                        bytearray(mac), bytearray(mac), None, None)
        finally:
            del shared

        # Época nova: zera as chaves antigas antes de instalar as
        # novas e só então zera os contadores.
        self._clear_session()
        (self._out_enc_key, self._in_enc_key, self._out_mac_key,
         self._in_mac_key, self._out_nonce_base,
         self._in_nonce_base) = keys
        self._seen_epochs.add(fingerprint)
        self._current_epoch = fingerprint
        self.negotiated_version = version
        if version == PROTOCOL_VERSION:
            self.peer_announced_v3 = True
        self.ready = True
        self.last_reject_reason = None
        self.last_complete_was_duplicate = False
        return True

    def _derive_v3_keys(self, shared: bytes, peer_pub: bytes,
                        peer_nonce: bytes):
        """HKDF-SHA256 com transcript: papéis, chaves públicas e
        nonces de época dos dois lados, sempre na ordem
        phone-depois-muse para os dois lados derivarem igual."""
        if self.role == "phone":
            phone_pub, phone_nonce = self.public_bytes(), \
                self._epoch_nonce
            muse_pub, muse_nonce = peer_pub, peer_nonce
        else:
            phone_pub, phone_nonce = peer_pub, peer_nonce
            muse_pub, muse_nonce = self.public_bytes(), \
                self._epoch_nonce
        transcript = _frame(
            b"muse-bridge-transcript-v3", b"phone", phone_pub,
            phone_nonce, b"muse", muse_pub, muse_nonce)
        transcript_hash = hashlib.sha256(transcript).digest()

        def expand(label: bytes, length: int) -> bytearray:
            return _hkdf_sha256(
                shared, transcript_hash,
                _frame(b"muse-bridge-e2e-v3", label, transcript_hash),
                length)

        out_dir = _direction(self.role)
        in_dir = _direction(self.peer_role)
        return (expand(b"enc:" + out_dir, 32),
                expand(b"enc:" + in_dir, 32),
                expand(b"mac:" + out_dir, 32),
                expand(b"mac:" + in_dir, 32),
                expand(b"nonce:" + out_dir, 12),
                expand(b"nonce:" + in_dir, 12))

    # -- envelope ---------------------------------------------------------

    def _nonce_for(self, base: bytearray, seq: int) -> bytes:
        # Nonce determinístico: base da direção XOR seq nos últimos
        # 8 bytes. Único por (chave, seq); o seq nunca repete numa
        # época e as chaves nunca repetem entre épocas.
        nonce = bytearray(base)
        seq_bytes = struct.pack(">Q", seq)
        for i in range(8):
            nonce[4 + i] ^= seq_bytes[i]
        return bytes(nonce)

    def _envelope_mac(self, mac_key, sender_role: str, seq: int,
                      msg: bytes) -> bytes:
        return hmac_mod.new(
            bytes(mac_key),
            _frame(b"muse-bridge-envelope-v3",
                   _direction(sender_role), struct.pack(">Q", seq),
                   msg),
            hashlib.sha256).digest()

    @_synchronized
    def encrypt(self, plaintext: str) -> bytes:
        if not self.ready:
            raise RuntimeError("E2E channel not ready")
        if self._out_seq >= MAX_MESSAGES_PER_EPOCH:
            raise RuntimeError(
                "época E2E esgotada (teto de mensagens); "
                "reconecte para uma época nova")
        if len(self._sent_envelope_hashes) >= \
                MAX_SENT_ENVELOPE_HASHES:
            raise RuntimeError(
                "época E2E esgotada (teto de envelopes); "
                "reconecte para uma época nova")
        self._out_seq += 1
        seq = self._out_seq
        msg = plaintext.encode()
        if self.negotiated_version == PROTOCOL_VERSION:
            mac = self._envelope_mac(self._out_mac_key, self.role,
                                     seq, msg)
            outer = json.dumps(
                {"v": PROTOCOL_VERSION, "seq": seq,
                 "hmac": b64e(mac), "msg": plaintext},
                separators=(",", ":")).encode()
            nonce = self._nonce_for(self._out_nonce_base, seq)
            envelope = struct.pack(">Q", seq) + AESGCM(
                bytes(self._out_enc_key)).encrypt(
                    nonce, outer, _aad(self.role))
        else:
            # Legado v2, byte a byte como a build #194 espera.
            mac = hmac_mod.new(
                bytes(self._out_mac_key),
                struct.pack(">Q", seq) + msg, hashlib.sha256).digest()
            outer = json.dumps(
                {"v": LEGACY_PROTOCOL_VERSION, "seq": seq,
                 "hmac": b64e(mac), "msg": plaintext},
                separators=(",", ":")).encode()
            nonce = os.urandom(12)
            envelope = nonce + AESGCM(
                bytes(self._out_enc_key)).encrypt(nonce, outer, AAD)
        self._sent_envelope_hashes.add(
            hashlib.sha256(envelope).digest()[:16])
        return envelope

    @_synchronized
    def decrypt(self, envelope: bytes):
        """Returns the inner JSON string, or None if any check fails
        (not ready, too short, reflected own envelope, bad GCM tag,
        wrong version, bad HMAC, replayed seq). HMAC is verified
        BEFORE the seq check."""
        try:
            if not self.ready or len(envelope) < 12 + 16:
                return None
            # Reflexão: envelope idêntico a um que nós enviamos nunca
            # é mensagem do par. No v3 as chaves/AAD de direção já
            # barram; no legado v2 esta é a barreira do nosso lado.
            if hashlib.sha256(envelope).digest()[:16] in \
                    self._sent_envelope_hashes:
                return None
            if self.negotiated_version == PROTOCOL_VERSION:
                header_seq = struct.unpack(">Q", envelope[:8])[0]
                if header_seq < 1 or \
                        header_seq > MAX_MESSAGES_PER_EPOCH:
                    return None
                nonce = self._nonce_for(self._in_nonce_base,
                                        header_seq)
                outer = json.loads(AESGCM(
                    bytes(self._in_enc_key)).decrypt(
                        nonce, envelope[8:], _aad(self.peer_role)))
                if outer.get("v") != PROTOCOL_VERSION:
                    return None
                seq = outer["seq"]
                if type(seq) is not int or seq != header_seq:
                    return None
                msg = outer["msg"]
                if not isinstance(msg, str):
                    return None
                expect = self._envelope_mac(
                    self._in_mac_key, self.peer_role, seq,
                    msg.encode())
            else:
                nonce, ct = envelope[:12], envelope[12:]
                outer = json.loads(AESGCM(
                    bytes(self._in_enc_key)).decrypt(nonce, ct, AAD))
                if outer.get("v") != LEGACY_PROTOCOL_VERSION:
                    return None
                seq = outer["seq"]
                msg = outer["msg"]
                if type(seq) is not int or not isinstance(msg, str):
                    return None
                expect = hmac_mod.new(
                    bytes(self._in_mac_key),
                    struct.pack(">Q", seq) + msg.encode(),
                    hashlib.sha256).digest()
            if not hmac_mod.compare_digest(expect,
                                           b64d(outer["hmac"])):
                return None
            if seq < 1 or seq > MAX_MESSAGES_PER_EPOCH or \
                    seq <= self._last_in_seq:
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
        self.e2e = E2EChannel("muse")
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
        self._rehandshake_times = []  # épocas novas recentes (storm)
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
        deixar o socket velho segurando a sala (o hello novo o
        despejaria, mas o heartbeat velho seguiria brigando). O
        canal E2E também rota: par efêmero e nonce de época novos a cada connect(),
        chaves antigas zeradas (F-13) — reusar o par entre conexões
        fazia uma troca capturada voltar a valer."""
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
        self.e2e.reset_for_new_connection()

    def _abort_connect(self):
        # Connect falhou: nenhuma chave de sessão sobrevive.
        self.e2e.close()
        self._stop_heartbeat.set()
        self._join_heartbeat()
        self._force_close_socket()
        with self._state_lock:
            if self._dead_reason is None:
                self._dead_reason = ("conexão com o relay não "
                                     "estabelecida (connect falhou)")

    @staticmethod
    def _decode_blob(msg):
        """data de um frame blob -> bytes, ou None se malformado
        (ausente, não-string, base64 inválido, acima do teto).
        Blob hostil/malformado é pulado por quem chama, nunca uma
        exceção crua derrubando o cliente — mesmo comportamento do
        onRelayBlob no app."""
        data = msg.get("data")
        if not isinstance(data, str) or \
                len(data) > MAX_BLOB_B64_CHARS:
            return None
        try:
            raw = b64d(data)
        except Exception:
            return None
        return raw if len(raw) <= MAX_BLOB_BYTES else None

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

    # Reenvio da troca de chaves enquanto o celular está fora da
    # sala (2026-12-23): o app pode estar reconectando (backoff de
    # até 30 s, HyperOS suspendendo o processo) bem no instante em
    # que o Muse entra. Antes, o primeiro peer-offline (resposta
    # do Worker ao blob sem par) matava o handshake na hora —
    # "phone saiu da sala durante o handshake" — mesmo com o
    # celular voltando segundos depois e deadline de sobra. Agora
    # peer-offline é só um fato transitório: espera dentro do
    # deadline e reenvia a troca a cada poucos segundos (e na
    # hora, se o Worker avisar peer-online do celular). Só o
    # deadline vencido falha, dizendo se o celular nunca entrou.
    KEY_EXCHANGE_RESEND_S = 3.0

    def _wait_key_exchange(self, deadline, auth):
        saw_peer_offline = False
        while True:
            now = time.monotonic()
            if deadline is not None and now >= deadline:
                raise RuntimeError(
                    "timeout waiting for phone key-exchange"
                    + (" (celular fora da sala durante todo o "
                       "handshake; app fechado, suspenso ou "
                       "reconectando)" if saw_peer_offline else ""))
            slice_deadline = now + self.KEY_EXCHANGE_RESEND_S
            if deadline is not None:
                slice_deadline = min(slice_deadline, deadline)
            try:
                msg = self._recv_msg(slice_deadline)
            except websocket.WebSocketTimeoutException:
                # Fatia vencida sem blob: reenvia a troca (o
                # celular pode ter entrado na sala sem aviso —
                # Worker antigo não manda peer-online ao muse) e
                # segue esperando até o deadline total.
                self._send_plain(
                    self.e2e.key_exchange_message(auth, "muse"))
                continue
            if msg.get("type") == "peer-offline":
                saw_peer_offline = True
                continue
            if msg.get("type") == "peer-online":
                # Celular (re)entrou na sala: reenvia já, sem
                # esperar a próxima fatia.
                self._send_plain(
                    self.e2e.key_exchange_message(auth, "muse"))
                continue
            if msg.get("type") != "blob":
                continue
            raw = self._decode_blob(msg)
            if raw is None:
                continue
            try:
                obj = json.loads(raw.decode())
            except Exception:
                continue
            if isinstance(obj, dict) and obj.get("type") == "key-exchange":
                if self.e2e.complete_key_exchange(obj, auth):
                    self._log_negotiated()
                    return
                raise RuntimeError(
                    "phone key-exchange recusada (%s)"
                    % (self.e2e.last_reject_reason or "inválida",))

    def close(self):
        """Fecha a conexão e para o heartbeat. Idempotente.

        Sem recv concorrente, fecha gracioso (frame de close): o
        Worker tira o socket da sala na hora. Com um recv_obj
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
        # Chaves de sessão zeradas já no fechamento (F-13); um
        # connect() seguinte rota o canal com par novo.
        self.e2e.close()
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
                    # Ex.: erro do Worker — ele manda
                    # o erro e fecha 1008 em seguida. Falhar já, com
                    # a causa, em vez de esperar o fechamento. Só
                    # razões conhecidas são ecoadas (ver
                    # _KNOWN_RELAY_REASONS): texto livre do relay
                    # não entra na exceção/log.
                    detalhe = msg.get("error")
                    if not isinstance(detalhe, str) or \
                            detalhe not in _KNOWN_RELAY_REASONS:
                        detalhe = "erro do relay (detalhe omitido)"
                    reason = self._mark_dead(
                        "relay recusou/encerrou a conexão: %s"
                        % (detalhe,))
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
        (ex.: 1008 "muse replaced" quando uma conexão nova do
        Muse despeja esta, newest-wins)."""
        if payload and len(payload) >= 2:
            codigo = struct.unpack(">H", payload[:2])[0]
            detalhe = payload[2:].decode("utf-8", "replace").strip()
            # Só razões conhecidas do Worker são ecoadas; texto
            # livre do relay não entra na exceção/log (poderia
            # embutir o token, que o relay conhece da URL).
            if detalhe not in _KNOWN_RELAY_REASONS:
                detalhe = ""
            return ("relay fechou a conexão (código %d%s); socket "
                    "despejado ou encerrado pelo relay"
                    % (codigo, ": " + detalhe if detalhe else ""))
        return ("relay fechou a conexão sem código/razão; socket "
                "despejado ou encerrado pelo relay")

    def _log_negotiated(self):
        """Legado nunca é silencioso: sessão v2 com a build #194 é
        explícita no log, com o resíduo dito. Sem token, sem chave."""
        if self.e2e.negotiated_version == LEGACY_PROTOCOL_VERSION:
            print("aviso E2E: app em protocolo legado v2 (build #194 "
                  "ou anterior); proteções F-03/F-04 valem neste lado, "
                  "mas o lado do app só fecha com a atualização.",
                  flush=True)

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
            raw = self._decode_blob(msg)
            if raw is None:
                continue  # blob malformado/oversize: pula, não cai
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
                    # lados. Época nova do telefone = chaves novas e
                    # contadores zerados juntos; reenvio da mesma
                    # época (retry) é no-op no canal — nada zera — e
                    # o reenvio da nossa troca é o que deixa o
                    # telefone completar o lado dele.
                    if self.e2e.last_complete_was_duplicate:
                        print("re-handshake E2E: reenvio da mesma "
                              "época do telefone (retry); reenviando "
                              "a minha troca.", flush=True)
                    else:
                        # Tempestade de épocas novas = telefone em
                        # loop de reconexão (2026-12-23): falhar
                        # rápido com a causa, em vez de aceitar e
                        # reenviar dezenas de vezes mascarando o
                        # loop. Ver REHANDSHAKE_STORM_*.
                        agora = time.monotonic()
                        self._rehandshake_times = [
                            t for t in self._rehandshake_times
                            if agora - t < REHANDSHAKE_STORM_WINDOW_S]
                        self._rehandshake_times.append(agora)
                        if len(self._rehandshake_times) > \
                                REHANDSHAKE_STORM_MAX:
                            reason = self._mark_dead(
                                "telefone reconectando em loop "
                                "(%d trocas de chaves novas em "
                                "%d s); conexão encerrada para "
                                "não girar no loop — reconecte "
                                "uma vez, limpo"
                                % (len(self._rehandshake_times),
                                   int(REHANDSHAKE_STORM_WINDOW_S)))
                            raise RelayClosedError(reason)
                        print("re-handshake E2E: nova troca de chaves "
                              "do telefone; reenviando a minha.",
                              flush=True)
                    self._log_negotiated()
                    self._send_plain(self.e2e.key_exchange_message(
                        auth_key(self.token), "muse"))
                    continue
                raise RuntimeError(
                    "phone key-exchange recusada (%s)"
                    % (self.e2e.last_reject_reason or "inválida",))
            inner = self.e2e.decrypt(raw)
            if inner is None:
                continue
            try:
                obj = json.loads(inner)
            except Exception:
                continue  # inner autenticado mas não-JSON: pula
            if not isinstance(obj, dict):
                continue  # contrato é dict; outro tipo é malformado
            return obj
