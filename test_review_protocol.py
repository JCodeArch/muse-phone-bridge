#!/usr/bin/env python3
"""Regressões da revisão adversarial protocolo/cripto/cliente
(2026-12-13, antes da build da Fase B). Cada caso foi reproduzido
contra o código anterior à correção:

1. recv_obj() derrubava o cliente com exceção crua (KeyError/
   TypeError/binascii.Error/JSONDecodeError) diante de blob
   malformado do relay (sem data, data não-string, base64 inválido)
   ou de inner autenticado não-JSON/não-dict, em vez de pular o
   blob como faz com blob indecifrável (contrato do docstring) e
   como o app faz em onRelayBlob. O próximo blob válido tem que
   chegar.
2. O pin anti-downgrade (peer_announced_v3) era ligado ANTES de a
   época v3 ser aceita: uma troca v3 autenticada mas recusada
   (ponto EC inválido, replay de época antiga, teto de épocas)
   envenenava o pin e o re-handshake legado legítimo seguinte era
   recusado como "downgrade" — canal preso. Estado só muda em
   troca aceita.
3. Legado v2: época nova com a chave pública negada (-P, mesmo X)
   deriva o MESMO segredo ECDH e as mesmas chaves legadas, mas o
   fingerprint era outro — contadores zeravam com as mesmas chaves
   e envelope antigo reexecutava (F-03). O fingerprint legado é
   sobre a coordenada X (P e -P são a mesma época legada); no v3 o
   transcript já separa. Forjar a troca -P exige a authKey, mas o
   invariante "contador só zera com chave genuinamente nova" não
   pode depender disso.
4. Frame de erro/fechamento do relay era ecoado verbatim na
   RelayClosedError: um relay hostil (que conhece o token da URL)
   podia embutir o token na razão e ele vazava para o log de quem
   registra a exceção, contra o invariante "nunca contém o
   token". Só razões conhecidas do Worker são ecoadas.
5. versions da troca v3 aceitava valores absurdos ([3,0], [3,-1])
   autenticados; negociação só conhece {2,3} (teto >3 já existia).

Uso: venv/bin/python test_review_protocol.py (saída 0 = passou).
"""
import hashlib
import hmac as hmac_mod
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from muse_relay_e2e import (E2EChannel, RelayConnection, auth_key,
                            b64d, b64e)

TOKEN = "token-de-teste-review-protocol"
AUTH = auth_key(TOKEN)
RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append(bool(cond))
    print(("PASS" if cond else "FAIL"), name,
          ("— " + detail) if detail and not cond else "")
    return cond


class FakeWS:
    def __init__(self, frames):
        self.frames = list(frames)

    def recv(self):
        if self.frames:
            return self.frames.pop(0)
        raise TimeoutError("sem frames")

    def settimeout(self, _t):
        pass

    def send(self, _data):
        pass

    def close(self, timeout=None):
        pass


def connected_conn():
    conn = RelayConnection(TOKEN, ping_interval_s=None,
                           inbound_timeout_s=None)
    phone = E2EChannel("phone")
    assert conn.e2e.complete_key_exchange(
        phone.key_exchange_message(AUTH), AUTH)
    assert phone.complete_key_exchange(
        conn.e2e.key_exchange_message(AUTH), AUTH)
    conn._recv_timeout_s = 5
    return conn, phone


def blob_frame(data):
    return json.dumps({"type": "blob", "data": data})


def strip_to_v2(ke):
    return {"v": 2, "type": "key-exchange", "role": ke["role"],
            "pub": ke["pub"], "hmac": ke["hmac"]}


def main():
    # ---- 1. blob malformado não derruba recv_obj ----
    bad_frames = [
        ("sem data", json.dumps({"type": "blob"})),
        ("data int", blob_frame(123)),
        ("data base64 inválido", blob_frame("A")),
        ("data gigante", blob_frame("A" * 3_000_000)),
    ]
    for label, bad in bad_frames:
        conn, phone = connected_conn()
        good = b64e(phone.encrypt(json.dumps({"ok": 1})))
        conn.ws = FakeWS([bad, blob_frame(good)])
        try:
            got = conn.recv_obj()
            check("recv_obj pula blob malformado (%s) e entrega o "
                  "válido" % label, got == {"ok": 1}, repr(got))
        except Exception as exc:
            check("recv_obj pula blob malformado (%s) e entrega o "
                  "válido" % label, False,
                  "%s: %s" % (type(exc).__name__, exc))
    for label, plain in (("inner não-JSON", "hello"),
                         ("inner lista", "[1,2]")):
        conn, phone = connected_conn()
        conn.ws = FakeWS([
            blob_frame(b64e(phone.encrypt(plain))),
            blob_frame(b64e(phone.encrypt(json.dumps({"ok": 2}))))])
        try:
            got = conn.recv_obj()
            check("recv_obj pula %s e entrega o válido" % label,
                  got == {"ok": 2}, repr(got))
        except Exception as exc:
            check("recv_obj pula %s e entrega o válido" % label,
                  False, "%s: %s" % (type(exc).__name__, exc))

    # ---- 2. pin anti-downgrade só em troca aceita ----
    muse, phone = E2EChannel("muse"), E2EChannel("phone")
    ke_phone = phone.key_exchange_message(AUTH)
    assert muse.complete_key_exchange(strip_to_v2(ke_phone), AUTH)
    bad_pub = bytearray(b64d(ke_phone["pub"]))
    bad_pub[-1] ^= 0xFF  # ponto fora da curva
    nonce = b"\x01" * 32
    forged = {"v": 3, "type": "key-exchange", "role": "phone",
              "pub": b64e(bytes(bad_pub)), "nonce": b64e(nonce),
              "versions": [3, 2], "hmac": b64e(b"\x00" * 32),
              "hmac_v3": b64e(E2EChannel._key_exchange_mac(
                  AUTH, "phone", bytes(bad_pub), nonce, "3,2"))}
    refused = not muse.complete_key_exchange(forged, AUTH)
    phone2 = E2EChannel("phone")
    ke2 = phone2.key_exchange_message(AUTH)
    check("troca v3 recusada não envenena o pin: re-handshake v2 "
          "legítimo segue aceito",
          refused and not muse.peer_announced_v3
          and muse.complete_key_exchange(strip_to_v2(ke2), AUTH),
          "motivo=%r pin=%r" % (muse.last_reject_reason,
                                muse.peer_announced_v3))

    # ---- 3. legado: -P é a mesma época (mesmas chaves) ----
    muse, phone = E2EChannel("muse"), E2EChannel("phone")
    ke_phone = phone.key_exchange_message(AUTH)
    assert muse.complete_key_exchange(strip_to_v2(ke_phone), AUTH)
    ke_muse = muse.key_exchange_message(AUTH)
    assert phone.complete_key_exchange(strip_to_v2(ke_muse), AUTH)
    resp = phone.encrypt(json.dumps({"cmd": "delete"}))
    assert muse.decrypt(resp) is not None
    pub = b64d(ke_phone["pub"])
    p = 2 ** 256 - 2 ** 224 + 2 ** 192 + 2 ** 96 - 1
    y = int.from_bytes(pub[59:91], "big")
    neg = pub[:59] + (p - y).to_bytes(32, "big")
    forged = {"v": 2, "type": "key-exchange", "role": "phone",
              "pub": b64e(neg),
              "hmac": b64e(hmac_mod.new(
                  AUTH, neg, hashlib.sha256).digest())}
    accepted = muse.complete_key_exchange(forged, AUTH)
    check("legado: troca -P não zera contadores (duplicate) e o "
          "envelope antigo não reexecuta",
          accepted and muse.last_complete_was_duplicate
          and muse.decrypt(resp) is None,
          "aceita=%r dup=%r" % (accepted,
                                muse.last_complete_was_duplicate))

    # ---- 4. razão do relay não ecoa texto hostil/token ----
    conn, _phone = connected_conn()
    conn.ws = FakeWS([json.dumps(
        {"type": "error", "error": "x\n" + TOKEN})])
    try:
        conn.recv_obj()
        check("frame de erro hostil levanta RelayClosedError sem "
              "token", False, "não levantou")
    except Exception as exc:
        check("frame de erro hostil levanta RelayClosedError sem "
              "token", TOKEN not in str(exc), str(exc))
    conn, _phone = connected_conn()
    conn.ws = FakeWS([json.dumps(
        {"type": "error", "error": {"x": TOKEN}})])
    try:
        conn.recv_obj()
        check("frame de erro não-string não quebra o cliente",
              False, "não levantou")
    except Exception as exc:
        check("frame de erro não-string não quebra o cliente",
              TOKEN not in str(exc)
              and "detalhe omitido" in str(exc), str(exc))
    conn, _phone = connected_conn()
    conn.ws = FakeWS([json.dumps(
        {"type": "error", "error": "muse already connected"})])
    try:
        conn.recv_obj()
        check("erro conhecido do Worker continua diagnosticável",
              False, "não levantou")
    except Exception as exc:
        check("erro conhecido do Worker continua diagnosticável",
              "muse already connected" in str(exc), str(exc))

    # ---- 5. versions só {2,3} ----
    for versions in ([3, 0], [3, -1], [3, 1]):
        muse, phone = E2EChannel("muse"), E2EChannel("phone")
        ke = phone.key_exchange_message(AUTH)
        ke = dict(ke, versions=versions, hmac_v3=b64e(
            E2EChannel._key_exchange_mac(
                AUTH, "phone", b64d(ke["pub"]), b64d(ke["nonce"]),
                ",".join(str(v) for v in versions))))
        check("versions %r recusadas" % (versions,),
              not muse.complete_key_exchange(ke, AUTH)
              and muse.last_reject_reason == "versions",
              "motivo=%r" % muse.last_reject_reason)

    # ---- espelho Kotlin das correções 2/3/5 ----
    here = os.path.dirname(os.path.abspath(__file__))
    kt = open(os.path.join(
        here, "app/src/main/java/com/jonathas/musebridge",
        "CryptoChannel.kt")).read()
    # Pin ligado uma única vez, na instalação da época aceita.
    check("espelho Kotlin: peerAnnouncedV3 ligado só na época "
          "aceita",
          kt.count("peerAnnouncedV3 = true") == 1
          and kt.index("peerAnnouncedV3 = true")
          > kt.index("negotiatedVersion = version"))
    kt_flat = " ".join(kt.split())
    check("espelho Kotlin: fingerprint legado sobre a coordenada X",
          "pub.copyOfRange( P256_SPKI_PREFIX.size, "
          "P256_SPKI_PREFIX.size + 32 )" in kt_flat)
    check("espelho Kotlin: versions restritas a {2,3}",
          "versionList.any { it != 2 && it != 3 }" in kt)

    print("RESULTADO: %s (%d/%d)" % (
        "PASS" if all(RESULTS) else "FAIL",
        sum(RESULTS), len(RESULTS)))
    return 0 if all(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
