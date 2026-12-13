#!/usr/bin/env python3
"""Teste do protocolo E2E v3 (Fase B: F-03, F-04, F-13).

Prova, sem rede e sem token real:
- handshake v3 novo x novo e mensagens nos dois sentidos;
- F-03: reenvio da troca capturada da época atual é no-op (não zera
  contador) e o comando antigo não reexecuta; troca de época antiga
  é recusada e envelope antigo não decifra;
- F-04: reflexão de envelope e da própria troca recusadas nos dois
  sentidos; papel adulterado recusado;
- retry legítimo da mesma época converge;
- matriz de compatibilidade com um espelho fiel do protocolo v2 da
  build #194 (LegacyChannel abaixo, copiado do comportamento do
  CryptoChannel/muse_relay_e2e antigos): novo x novo = v3,
  novo x #194 = v2 legado com mitigações unilaterais,
  #194 x novo = v2 legado idem, #194 x atual = v2;
- downgrade: v2 após anúncio v3 recusado (inclusive após reconectar
  o mesmo objeto Python); remoção dos campos v3 na primeira troca
  cai em legado, mas replay/reflexão seguem barrados no lado novo;
- F-13: HKDF contra vetor RFC 5869, nonce determinístico por seq,
  tetos por época fail-closed, zeramento de chaves ao trocar de
  época/fechar, par+nonce novos ao reconectar no mesmo objeto;
- espelho Kotlin: strings de domínio e prefixo SPKI idênticos
  caractere a caractere entre muse_relay_e2e.py e CryptoChannel.kt
  (o Kotlin não compila na VM; isto + revisão de contratos é a
  compensação, a prova final é CI + aparelho).

Uso: venv/bin/python test_f03_f04_protocol.py (saída 0 = passou).
"""
import hashlib
import hmac as hmac_mod
import json
import os
import re
import struct
import sys

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import muse_relay_e2e as e2e_mod
from muse_relay_e2e import (E2EChannel, RelayConnection, auth_key, b64d,
                            b64e)

TOKEN = "token-de-teste-f03-f04"
AUTH = auth_key(TOKEN)

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append(bool(cond))
    print(("PASS" if cond else "FAIL"), name,
          ("— " + detail) if detail and not cond else "")
    return cond


class LegacyChannel:
    """Espelho fiel do protocolo v2 da build #194: HMAC só sobre a
    chave pública, KDF de um hash, chaves compartilhadas nos dois
    sentidos, nonce aleatório, contadores zerando a cada troca
    aceita, papel não conferido. Existe só para provar a matriz de
    compatibilidade e o resíduo do lado legado."""

    def __init__(self):
        self._priv = ec.generate_private_key(ec.SECP256R1())
        self._enc = None
        self._mac = None
        self._out_seq = 0
        self._last_in_seq = 0
        self.ready = False

    def public_bytes(self):
        return self._priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo)

    def key_exchange_message(self, auth, role):
        pub = self.public_bytes()
        mac = hmac_mod.new(auth, pub, hashlib.sha256).digest()
        return {"v": 2, "type": "key-exchange", "role": role,
                "pub": b64e(pub), "hmac": b64e(mac)}

    def complete_key_exchange(self, obj, auth):
        try:
            pub = b64d(obj["pub"])
            expect = hmac_mod.new(auth, pub, hashlib.sha256).digest()
            if not hmac_mod.compare_digest(expect, b64d(obj["hmac"])):
                return False
            peer = serialization.load_der_public_key(pub)
            shared = self._priv.exchange(ec.ECDH(), peer)
            self._enc = hashlib.sha256(
                b"muse-bridge-enc-v1" + shared).digest()
            self._mac = hashlib.sha256(
                b"muse-bridge-mac-v1" + shared).digest()
            self._out_seq = 0
            self._last_in_seq = 0
            self.ready = True
            return True
        except Exception:
            return False

    def encrypt(self, plaintext):
        self._out_seq += 1
        msg = plaintext.encode()
        mac = hmac_mod.new(
            self._mac, struct.pack(">Q", self._out_seq) + msg,
            hashlib.sha256).digest()
        outer = json.dumps(
            {"v": 2, "seq": self._out_seq, "hmac": b64e(mac),
             "msg": plaintext}, separators=(",", ":")).encode()
        nonce = os.urandom(12)
        return nonce + AESGCM(self._enc).encrypt(
            nonce, outer, b"muse-bridge-e2e-v1")

    def decrypt(self, envelope):
        try:
            nonce, ct = envelope[:12], envelope[12:]
            outer = json.loads(AESGCM(self._enc).decrypt(
                nonce, ct, b"muse-bridge-e2e-v1"))
            if outer.get("v") != 2:
                return None
            seq, msg = outer["seq"], outer["msg"]
            expect = hmac_mod.new(
                self._mac, struct.pack(">Q", seq) + msg.encode(),
                hashlib.sha256).digest()
            if not hmac_mod.compare_digest(expect, b64d(outer["hmac"])):
                return None
            if seq <= self._last_in_seq:
                return None
            self._last_in_seq = seq
            return msg
        except Exception:
            return None


def handshake(phone, muse):
    """Troca completa entre dois canais novos (ou legado, conforme o
    tipo). Devolve (ke_phone, ke_muse)."""
    ke_phone = phone.key_exchange_message(AUTH, "phone") \
        if isinstance(phone, LegacyChannel) else \
        phone.key_exchange_message(AUTH)
    ke_muse = muse.key_exchange_message(AUTH, "muse") \
        if isinstance(muse, LegacyChannel) else \
        muse.key_exchange_message(AUTH)
    assert phone.complete_key_exchange(ke_muse, AUTH), "phone não completou"
    assert muse.complete_key_exchange(ke_phone, AUTH), "muse não completou"
    return ke_phone, ke_muse


def strip_to_v2(ke):
    """O que um atacante que remove os campos v3 consegue montar a
    partir de uma troca v3 capturada."""
    return {"v": 2, "type": "key-exchange", "role": ke["role"],
            "pub": ke["pub"], "hmac": ke["hmac"]}


def main():
    # ---------- F-13: HKDF contra vetor conhecido (RFC 5869) ----------
    okm = e2e_mod._hkdf_sha256(
        bytes.fromhex("0b" * 22),
        bytes.fromhex("000102030405060708090a0b0c"),
        bytes.fromhex("f0f1f2f3f4f5f6f7f8f9"), 42)
    check("F-13 HKDF-SHA256 bate com o vetor RFC 5869 caso 1",
          bytes(okm).hex() ==
          "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4"
          "c5bf34007208d5b887185865")

    # ---------- novo x novo: handshake v3 + mensagens ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone, ke_muse = handshake(phone, muse)
    check("v3: novo x novo negocia v3 nos dois lados",
          phone.negotiated_version == 3 and muse.negotiated_version == 3)
    cmd = muse.encrypt(json.dumps({"cmd": "delete", "path": "x"}))
    check("v3: comando muse->phone decifra",
          phone.decrypt(cmd) == '{"cmd": "delete", "path": "x"}')
    resp = phone.encrypt(json.dumps({"ok": True}))
    check("v3: resposta phone->muse decifra",
          muse.decrypt(resp) == '{"ok": true}')

    # ---------- F-03: replay da época atual / antiga ----------
    check("F-03: reenvio da troca capturada (época atual) é no-op",
          phone.complete_key_exchange(ke_muse, AUTH)
          and phone.last_complete_was_duplicate)
    check("F-03: comando antigo NÃO reexecuta após o reenvio",
          phone.decrypt(cmd) is None)
    cmd2 = muse.encrypt(json.dumps({"cmd": "list"}))
    check("F-03: próximo comando legítimo (seq seguinte) chega",
          phone.decrypt(cmd2) == '{"cmd": "list"}')

    old_muse_ke, old_cmd = ke_muse, cmd2
    muse2 = E2EChannel("muse")  # muse reconectou: par+nonce novos
    ke_muse2 = muse2.key_exchange_message(AUTH)
    check("F-03: época nova do muse é aceita no phone",
          phone.complete_key_exchange(ke_muse2, AUTH)
          and not phone.last_complete_was_duplicate)
    assert muse2.complete_key_exchange(ke_phone, AUTH)
    check("F-03: troca capturada de época ANTIGA é recusada",
          not phone.complete_key_exchange(old_muse_ke, AUTH)
          and phone.last_reject_reason == "replay_epoch",
          "motivo=%r" % phone.last_reject_reason)
    check("F-03: envelope de época antiga não decifra na época nova",
          phone.decrypt(old_cmd) is None)
    cmd3 = muse2.encrypt(json.dumps({"cmd": "count"}))
    check("F-03: canal segue vivo na época nova",
          phone.decrypt(cmd3) == '{"cmd": "count"}')

    # ---------- F-04: reflexão ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone, ke_muse = handshake(phone, muse)
    env_m2p = muse.encrypt(json.dumps({"cmd": "move", "src": "a"}))
    env_p2m = phone.encrypt(json.dumps({"cmd": "move", "src": "a"}))
    check("F-04: envelope muse->phone refletido ao muse é recusado",
          muse.decrypt(env_m2p) is None)
    check("F-04: envelope phone->muse refletido ao phone é recusado",
          phone.decrypt(env_p2m) is None)
    check("F-04: envelopes legítimos seguem decifrando",
          phone.decrypt(env_m2p) is not None
          and muse.decrypt(env_p2m) is not None)
    check("F-04: própria troca refletida ao phone é recusada",
          not phone.complete_key_exchange(ke_phone, AUTH)
          and phone.last_reject_reason == "role")
    check("F-04: própria troca refletida ao muse é recusada",
          not muse.complete_key_exchange(ke_muse, AUTH)
          and muse.last_reject_reason == "role")
    tampered = dict(ke_muse, role="phone")
    check("F-04: papel adulterado na troca é recusado",
          not phone.complete_key_exchange(tampered, AUTH))
    tampered = dict(ke_muse, versions=[3])
    check("F-04: versões adulteradas quebram o hmac_v3 e são recusadas",
          not phone.complete_key_exchange(tampered, AUTH)
          and phone.last_reject_reason == "hmac")
    tampered = dict(ke_muse, hmac_v3=b64e(b"\x00" * 32))
    check("downgrade: v3 com hmac_v3 inválido não cai para o legado",
          not phone.complete_key_exchange(tampered, AUTH)
          and phone.negotiated_version == 3)

    # ---------- retry legítimo converge ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone = phone.key_exchange_message(AUTH)
    ke_muse = muse.key_exchange_message(AUTH)
    # Retry P1-3: a mesma troca chega duas vezes de cada lado.
    ok_retry = (muse.complete_key_exchange(ke_phone, AUTH)
                and muse.complete_key_exchange(ke_phone, AUTH)
                and muse.last_complete_was_duplicate
                and phone.complete_key_exchange(ke_muse, AUTH)
                and phone.complete_key_exchange(ke_muse, AUTH)
                and phone.last_complete_was_duplicate)
    env = muse.encrypt(json.dumps({"cmd": "hello"}))
    check("retry: mesma época reenviada converge e o canal funciona",
          ok_retry and phone.decrypt(env) == '{"cmd": "hello"}')

    # ---------- matriz de compatibilidade ----------
    # novo (app) x atual (cliente legado)
    phone, old_muse = E2EChannel("phone"), LegacyChannel()
    ke_phone, ke_old_muse = handshake(phone, old_muse)
    check("matriz novo x atual: negocia legado v2 no lado novo",
          phone.negotiated_version == 2 and old_muse.ready)
    cmd = old_muse.encrypt(json.dumps({"cmd": "delete", "path": "y"}))
    check("matriz novo x atual: comando legado decifra no app novo",
          phone.decrypt(cmd) == '{"cmd": "delete", "path": "y"}')
    resp = phone.encrypt(json.dumps({"ok": True}))
    check("matriz novo x atual: resposta v2 do app novo decifra no "
          "cliente atual", old_muse.decrypt(resp) == '{"ok": true}')
    check("matriz novo x atual: replay da troca legada é no-op no "
          "app novo (F-03 unilateral)",
          phone.complete_key_exchange(ke_old_muse, AUTH)
          and phone.last_complete_was_duplicate
          and phone.decrypt(cmd) is None)
    check("matriz novo x atual: reflexão da resposta ao app novo é "
          "recusada (F-04 unilateral)", phone.decrypt(resp) is None)

    # #194 (app legado) x novo (cliente)
    old_phone, muse = LegacyChannel(), E2EChannel("muse")
    ke_old_phone, ke_muse = handshake(old_phone, muse)
    check("matriz #194 x novo: negocia legado v2 no cliente novo",
          muse.negotiated_version == 2 and old_phone.ready)
    cmd = muse.encrypt(json.dumps({"cmd": "list"}))
    check("matriz #194 x novo: comando v2 do cliente novo decifra na "
          "#194", old_phone.decrypt(cmd) == '{"cmd": "list"}')
    resp = old_phone.encrypt(json.dumps({"ok": True}))
    check("matriz #194 x novo: resposta da #194 decifra no cliente novo",
          muse.decrypt(resp) == '{"ok": true}')
    check("matriz #194 x novo: replay da troca da #194 é no-op no "
          "cliente novo (F-03 unilateral)",
          muse.complete_key_exchange(ke_old_phone, AUTH)
          and muse.last_complete_was_duplicate
          and muse.decrypt(resp) is None)
    # Resíduo honesto: a direção de entrada da #194 continua furada
    # até o app atualizar — o cliente novo não consegue fechar isso
    # pelo outro lado. Este check documenta o resíduo, não um sucesso.
    check("RESIDUAL #194 (esperado até atualizar o app): replay da "
          "troca ainda zera contadores na #194 e o comando reexecuta",
          old_phone.complete_key_exchange(ke_muse, AUTH)
          and old_phone.decrypt(cmd) == '{"cmd": "list"}')

    # #194 x atual: v2 puro, inalterado
    old_phone, old_muse = LegacyChannel(), LegacyChannel()
    handshake(old_phone, old_muse)
    env = old_muse.encrypt(json.dumps({"cmd": "hello"}))
    check("matriz #194 x atual: v2 continua funcionando",
          old_phone.decrypt(env) == '{"cmd": "hello"}')

    # ---------- downgrade ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone, ke_muse = handshake(phone, muse)
    check("downgrade: troca v2 após anúncio v3 é recusada",
          not phone.complete_key_exchange(strip_to_v2(ke_muse), AUTH)
          and phone.last_reject_reason == "downgrade")
    check("downgrade: idem no sentido contrário",
          not muse.complete_key_exchange(strip_to_v2(ke_phone), AUTH)
          and muse.last_reject_reason == "downgrade")

    # Strip na primeira troca de canal novo: cai em legado, mas as
    # mitigações unilaterais seguram replay/reflexão nos dois lados.
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone = phone.key_exchange_message(AUTH)
    ke_muse = muse.key_exchange_message(AUTH)
    assert phone.complete_key_exchange(strip_to_v2(ke_muse), AUTH)
    assert muse.complete_key_exchange(strip_to_v2(ke_phone), AUTH)
    check("downgrade strip inicial: negocia legado v2 (explícito)",
          phone.negotiated_version == 2
          and muse.negotiated_version == 2)
    cmd = muse.encrypt(json.dumps({"cmd": "delete", "path": "z"}))
    assert phone.decrypt(cmd) is not None
    check("downgrade strip inicial: replay de troca+comando barrado",
          phone.complete_key_exchange(strip_to_v2(ke_muse), AUTH)
          and phone.last_complete_was_duplicate
          and phone.decrypt(cmd) is None)
    resp = phone.encrypt(json.dumps({"ok": True}))
    check("downgrade strip inicial: reflexão barrada nos dois lados",
          phone.decrypt(resp) is None and muse.decrypt(cmd) is None)
    # E se a troca v3 íntegra chegar depois, o canal sobe para v3.
    check("downgrade strip inicial: troca v3 íntegra depois faz upgrade",
          phone.complete_key_exchange(ke_muse, AUTH)
          and phone.negotiated_version == 3)

    # Pin anti-downgrade sobrevive à reconexão do mesmo objeto.
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    handshake(phone, muse)
    muse.reset_for_new_connection()
    legacy_phone = LegacyChannel()
    check("downgrade: após reconectar o mesmo objeto, v2 segue recusado",
          not muse.complete_key_exchange(
              legacy_phone.key_exchange_message(AUTH, "phone"), AUTH)
          and muse.last_reject_reason == "downgrade")

    # ---------- F-13: nonce determinístico, tetos, zeramento ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    handshake(phone, muse)
    e1 = muse.encrypt('{"n":1}')
    e2 = muse.encrypt('{"n":1}')
    check("F-13: envelope v3 carrega seq no cabeçalho e o mesmo texto "
          "com seq novo gera envelope diferente (nonce por contador)",
          struct.unpack(">Q", e1[:8])[0] == 1
          and struct.unpack(">Q", e2[:8])[0] == 2 and e1 != e2)
    check("F-13: nonce derivado é único por seq",
          muse._nonce_for(muse._out_nonce_base, 1)
          != muse._nonce_for(muse._out_nonce_base, 2))
    assert phone.decrypt(e1) is not None
    assert phone.decrypt(e2) is not None

    saved = e2e_mod.MAX_MESSAGES_PER_EPOCH
    try:
        e2e_mod.MAX_MESSAGES_PER_EPOCH = 2
        muse.encrypt('{"n":3}')
        check("F-13: teto de mensagens por época é fail-closed", False,
              "não levantou")
    except RuntimeError:
        check("F-13: teto de mensagens por época é fail-closed", True)
    finally:
        e2e_mod.MAX_MESSAGES_PER_EPOCH = saved

    saved = e2e_mod.MAX_SEEN_EPOCHS
    try:
        e2e_mod.MAX_SEEN_EPOCHS = 1
        other = E2EChannel("muse")
        check("F-03: teto de épocas lembradas recusa época nova em vez "
              "de esquecer a antiga",
              not phone.complete_key_exchange(
                  other.key_exchange_message(AUTH), AUTH)
              and phone.last_reject_reason == "epoch_limit")
    finally:
        e2e_mod.MAX_SEEN_EPOCHS = saved

    # Zeramento ao trocar de época e ao fechar.
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone, _ = handshake(phone, muse)
    old_key_ref = phone._out_enc_key
    muse_new = E2EChannel("muse")
    assert phone.complete_key_exchange(
        muse_new.key_exchange_message(AUTH), AUTH)
    check("F-13: chave da época antiga é zerada ao trocar de época",
          not any(old_key_ref)
          and phone._out_enc_key is not old_key_ref)
    key_ref = phone._in_mac_key
    phone.close()
    check("F-13: close() zera as chaves e o canal recusa uso",
          not any(key_ref) and not phone.ready
          and phone.decrypt(e1) is None)
    try:
        phone.encrypt('{"n":1}')
        check("F-13: encrypt após close levanta erro", False)
    except RuntimeError:
        check("F-13: encrypt após close levanta erro", True)

    # ---------- F-13: reconectar no mesmo objeto rota o par ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_phone, ke_muse = handshake(phone, muse)
    old_pub, old_nonce = ke_muse["pub"], ke_muse["nonce"]
    old_env = muse.encrypt(json.dumps({"cmd": "antes"}))
    assert phone.decrypt(old_env) is not None
    muse.reset_for_new_connection()
    ke_muse_new = muse.key_exchange_message(AUTH)
    check("F-13: reconectar no mesmo objeto gera par e nonce novos",
          ke_muse_new["pub"] != old_pub
          and ke_muse_new["nonce"] != old_nonce and not muse.ready)
    assert phone.complete_key_exchange(ke_muse_new, AUTH)
    assert muse.complete_key_exchange(ke_phone, AUTH)
    env = muse.encrypt(json.dumps({"cmd": "depois"}))
    check("F-13: canal reconectado funciona e envelope pré-reconexão "
          "não reexecuta",
          phone.decrypt(env) == '{"cmd": "depois"}'
          and phone.decrypt(old_env) is None)

    # RelayConnection: _reset_for_connect rota o canal; close zera.
    conn = RelayConnection(TOKEN)
    ke_before = conn.e2e.key_exchange_message(AUTH)
    phone = E2EChannel("phone")
    assert conn.e2e.complete_key_exchange(
        phone.key_exchange_message(AUTH), AUTH)
    conn._reset_for_connect()
    ke_after = conn.e2e.key_exchange_message(AUTH)
    check("F-13: RelayConnection reconectando no mesmo objeto rota "
          "par+nonce do canal",
          ke_after["pub"] != ke_before["pub"]
          and ke_after["nonce"] != ke_before["nonce"]
          and not conn.e2e.ready)

    class FakeWs:
        def send(self, data):
            pass

        def recv(self):
            raise TimeoutError("sem frames")

        def close(self, timeout=None):
            pass

    conn.ws = FakeWs()
    assert conn.e2e.complete_key_exchange(
        E2EChannel("phone").key_exchange_message(AUTH), AUTH)
    key_ref = conn.e2e._out_enc_key
    conn.close()
    check("F-13: RelayConnection.close() zera as chaves do canal",
          not any(key_ref) and not conn.e2e.ready)

    # ---------- forma canônica da chave pública ----------
    phone, muse = E2EChannel("phone"), E2EChannel("muse")
    ke_muse = muse.key_exchange_message(AUTH)
    bad_pub = bytearray(b64d(ke_muse["pub"]))
    bad_pub[0] ^= 0xFF  # quebra o prefixo SPKI canônico
    forged = dict(ke_muse, pub=b64e(bytes(bad_pub)))
    forged["hmac_v3"] = b64e(E2EChannel._key_exchange_mac(
        AUTH, "muse", bytes(bad_pub), b64d(ke_muse["nonce"]), "3,2"))
    check("pub não canônica é recusada mesmo com HMAC válido",
          not phone.complete_key_exchange(forged, AUTH)
          and phone.last_reject_reason == "pub")

    # ---------- espelho Kotlin ----------
    here = os.path.dirname(os.path.abspath(__file__))
    py_src = open(os.path.join(here, "muse_relay_e2e.py")).read()
    kt_src = open(os.path.join(
        here, "app/src/main/java/com/jonathas/musebridge",
        "CryptoChannel.kt")).read()
    fragments = [
        "muse-bridge-key-exchange-auth-v3",
        "muse-bridge-key-exchange-v3",
        "muse-bridge-transcript-v3",
        "muse-bridge-e2e-v3",
        "muse-bridge-envelope-v3",
        "muse-bridge-epoch-v3",
        "muse-bridge-epoch-v2",
        "phone-to-muse",
        "muse-to-phone",
        "muse-bridge-auth-v1",
        "muse-bridge-enc-v1",
        "muse-bridge-mac-v1",
        "muse-bridge-e2e-v1",
        "enc:",
        "mac:",
        "nonce:",
    ]
    missing = [f for f in fragments
               if f not in py_src or f not in kt_src]
    check("espelho Kotlin: strings de domínio idênticas nos dois lados",
          not missing, "faltando: %r" % missing)
    match = re.search(r"P256_SPKI_PREFIX = intArrayOf\((.*?)\)",
                      kt_src, re.S)
    kt_prefix = bytes(int(x, 16) for x in
                      re.findall(r"0x[0-9a-fA-F]+", match.group(1)))
    check("espelho Kotlin: prefixo SPKI P-256 idêntico byte a byte",
          kt_prefix == e2e_mod._P256_SPKI_PREFIX)
    signatures = [
        "fun keyExchangeMessage(token: String): JSONObject",
        "fun completeKeyExchange(",
        "fun encrypt(plaintextJson: String): ByteArray?",
        "fun decrypt(envelope: ByteArray): String?",
        "fun authKey(token: String): ByteArray",
        "const val PROTOCOL_VERSION = 3",
        "const val MAX_BLOB_BYTES = 1_048_576",
    ]
    missing = [s for s in signatures if s not in kt_src]
    check("espelho Kotlin: assinaturas usadas pelo RelayService "
          "preservadas", not missing, "faltando: %r" % missing)

    print("RESULTADO: %s (%d/%d)" % (
        "PASS" if all(RESULTS) else "FAIL",
        sum(RESULTS), len(RESULTS)))
    return 0 if all(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
