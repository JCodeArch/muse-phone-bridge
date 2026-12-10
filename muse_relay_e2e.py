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
"""
import base64
import hashlib
import hmac as hmac_mod
import json
import os
import struct
import time

import websocket
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

PROTOCOL_VERSION = 2
AAD = b"muse-bridge-e2e-v1"
MAX_BLOB_BYTES = 1_048_576
RELAY_URL = "wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id={token}"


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


class RelayConnection:
    """A relay WebSocket where every command/result is E2E-encrypted.
    Performs the ECDH handshake on connect; send()/recv_obj() deal in
    plaintext dicts. The phone only sends a key-exchange after it sees
    Muse join the room, and vice versa, so both sides send their
    public key right after hello and complete when the peer's arrives.
    """

    def __init__(self, token: str):
        self.token = token
        self.url = RELAY_URL.format(token=token)
        self.e2e = E2EChannel()
        self.ws = None

    def connect(self, timeout=30):
        self.ws = websocket.create_connection(self.url, timeout=timeout)
        self.ws.settimeout(timeout)
        self.ws.send(json.dumps({"type": "hello", "role": "muse",
                                 "device_id": self.token}))
        hello = json.loads(self.ws.recv())
        if hello.get("type") != "hello-ok":
            raise RuntimeError(f"relay hello failed: {hello}")
        auth = auth_key(self.token)
        self._send_plain(self.e2e.key_exchange_message(auth, "muse"))
        deadline = time.time() + timeout
        while time.time() < deadline:
            msg = json.loads(self.ws.recv())
            if msg.get("type") == "peer-offline":
                raise PeerOfflineError("phone saiu da sala durante o handshake")
            if msg.get("type") != "blob":
                continue
            raw = b64d(msg["data"])
            try:
                obj = json.loads(raw.decode())
            except Exception:
                continue
            if obj.get("type") == "key-exchange":
                if self.e2e.complete_key_exchange(obj, auth):
                    return
                raise RuntimeError(
                    "phone key-exchange failed HMAC verification")
        raise RuntimeError("timeout waiting for phone key-exchange")

    def _send_plain(self, obj: dict):
        self.ws.send(json.dumps({"type": "blob", "device_id": self.token,
                                 "data": b64e(json.dumps(
                                     obj, separators=(",", ":")).encode())}))

    def send(self, obj: dict):
        data = self.e2e.encrypt(json.dumps(obj, separators=(",", ":")))
        if len(data) > MAX_BLOB_BYTES:
            raise ValueError("blob too large (>1 MB)")
        self.ws.send(json.dumps({"type": "blob", "device_id": self.token,
                                 "data": b64e(data)}))

    def recv_obj(self):
        """Next decrypted command/result dict. Skips non-blob frames
        and undecryptable blobs. If the phone reconnected with a fresh
        keypair, its new key-exchange is handled here (re-handshake):
        the client completes its side AND re-sends its own
        key-exchange, so the phone can complete its side too — without
        the re-send the phone's channel stays down forever and every
        message is silently dropped. The wait then continues."""
        while True:
            msg = json.loads(self.ws.recv())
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

    def close(self):
        try:
            self.ws.close()
        except Exception:
            pass
