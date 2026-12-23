#!/usr/bin/env python3
"""Teste focado no re-handshake E2E (defeito P0 de 2026-12-09).

Simula os dois lados do canal em processo, sem rede e sem token real:
o telefone é um E2EChannel com papel "phone" e o Muse é um
RelayConnection real com um WebSocket falso (fila de frames). Nenhum
dado sai da máquina; o "token" aqui é só uma string de teste.

Cenário que o teste cobre: o telefone reconecta no meio da sessão
(novo par de chaves efêmero) e manda uma nova troca de chaves. O
cliente Muse precisa completar o lado dele E reenviar a própria troca
de chaves, senão o telefone fica com ready=false para sempre e
descarta tudo em silêncio (foi assim que o assist-start da sessão
das 20:19 se perdeu). Antes do fix, este teste falha no caso 2: o
cliente completa mas não reenvia, e o telefone nunca completa.

Truque do teste (sem threads): a troca de chaves do Muse é
determinística para o par atual (mesma chave pública + HMAC), então
o teste a pré-calcula, faz o telefone completar com ela e enfileira
a mensagem cifrada junto com a troca de chaves do telefone — um só
recv_obj() processa o handshake e devolve a mensagem.

Uso: venv/bin/python test_e2e_rehandshake.py (saída 0 = passou).
"""
import hashlib
import hmac as hmac_mod
import io
import json
import sys
from contextlib import redirect_stdout

from muse_relay_e2e import (E2EChannel, RelayClosedError,
                             RelayConnection, auth_key, b64d, b64e)

TOKEN = "token-de-teste-re-handshake"


class FakeWs:
    """WebSocket falso: recv() tira frames de uma fila; send()
    registra o que o cliente mandou."""

    def __init__(self):
        self.incoming = []
        self.sent = []

    def send(self, data):
        self.sent.append(data)

    def recv(self):
        if not self.incoming:
            raise TimeoutError("fake ws: sem frames na fila")
        return self.incoming.pop(0)

    def close(self):
        pass


def blob_frame(payload_bytes):
    return json.dumps({"type": "blob", "data": b64e(payload_bytes)})


def phone_key_exchange_frame(phone_e2e):
    msg = phone_e2e.key_exchange_message(auth_key(TOKEN), "phone")
    return blob_frame(json.dumps(msg).encode())


def phone_encrypted_frame(phone_e2e, obj):
    return blob_frame(phone_e2e.encrypt(json.dumps(obj)))


def sent_key_exchanges(fake_ws):
    """Troca de chaves que o cliente Muse enviou (papel 'muse')."""
    out = []
    for raw in fake_ws.sent:
        try:
            frame = json.loads(raw)
            data = json.loads(b64d(frame["data"]))
            if data.get("type") == "key-exchange":
                out.append(data)
        except Exception:
            continue
    return out


def ke_hmac_valid(ke_obj):
    """Confere os HMACs da troca v3 sem tocar no canal: o hmac_v3
    (papel+pub+nonce+versões) e o campo hmac legado que a build
    #194 conferiria."""
    try:
        pub = b64d(ke_obj["pub"])
        legacy = hmac_mod.new(auth_key(TOKEN), pub,
                              hashlib.sha256).digest()
        expect_v3 = E2EChannel._key_exchange_mac(
            auth_key(TOKEN), ke_obj["role"], pub,
            b64d(ke_obj["nonce"]), "3,2")
        return (hmac_mod.compare_digest(legacy, b64d(ke_obj["hmac"]))
                and hmac_mod.compare_digest(
                    expect_v3, b64d(ke_obj["hmac_v3"])))
    except Exception:
        return False


def check(name, cond, detail=""):
    print(("PASS" if cond else "FAIL"), name,
          ("— " + detail) if detail and not cond else "")
    return cond


def main():
    ok = True
    fake = FakeWs()
    muse = RelayConnection(TOKEN)
    muse.ws = fake
    # A troca de chaves do Muse é determinística para o par atual.
    muse_ke = muse.e2e.key_exchange_message(auth_key(TOKEN), "muse")

    # --- Caso 1: handshake inicial normal + mensagem cifrada. ---
    phone = E2EChannel("phone")
    if not phone.complete_key_exchange(muse_ke, auth_key(TOKEN)):
        print("FAIL 1. telefone não completou o handshake inicial")
        return 1
    fake.incoming.append(phone_key_exchange_frame(phone))
    fake.incoming.append(phone_encrypted_frame(
        phone, {"cmd": "hello", "n": 1}))
    buf = io.StringIO()
    with redirect_stdout(buf):
        got = muse.recv_obj()
    ok &= check("1. mensagem cifrada chega após o handshake",
                got == {"cmd": "hello", "n": 1}, "recebido=%r" % (got,))
    kes = sent_key_exchanges(fake)
    ok &= check("1. cliente reenviou a própria troca de chaves",
                len(kes) == 1 and kes[0].get("role") == "muse",
                "enviadas=%d" % len(kes))
    ok &= check("1. troca de chaves reenviada tem HMAC válido",
                bool(kes) and ke_hmac_valid(kes[0]))
    ok &= check("1. a troca reenviada é a do par atual do cliente",
                bool(kes) and kes[0] == muse_ke)
    ok &= check("1. re-handshake é logado no cliente",
                "re-handshake E2E" in buf.getvalue(),
                "saída=%r" % buf.getvalue())

    # --- Caso 2: o telefone reconecta (novo par de chaves) no meio. ---
    old_phone = phone
    phone = E2EChannel("phone")
    if not phone.complete_key_exchange(muse_ke, auth_key(TOKEN)):
        print("FAIL 2. telefone não completou o re-handshake")
        return 1
    fake.incoming.append(phone_key_exchange_frame(phone))
    fake.incoming.append(phone_encrypted_frame(
        phone, {"cmd": "after-reconnect", "n": 2}))
    buf = io.StringIO()
    with redirect_stdout(buf):
        got = muse.recv_obj()
    ok &= check("2. canal volta: mensagem cifrada chega após o "
                "re-handshake",
                got == {"cmd": "after-reconnect", "n": 2},
                "recebido=%r" % (got,))
    kes2 = sent_key_exchanges(fake)
    ok &= check("2. cliente reenviou a troca de chaves no re-handshake",
                len(kes2) == 2 and kes2[1].get("role") == "muse",
                "enviadas=%d" % len(kes2))
    ok &= check("2. a troca reenviada é a do par atual do cliente",
                len(kes2) == 2 and kes2[1] == muse_ke)
    ok &= check("2. re-handshake é logado no cliente",
                "re-handshake E2E" in buf.getvalue(),
                "saída=%r" % buf.getvalue())

    # --- Caso 3: blob da época antiga é descartado, não trava o canal. ---
    stale = phone_encrypted_frame(old_phone, {"cmd": "stale", "n": 99})
    fake.incoming.append(stale)
    fake.incoming.append(phone_encrypted_frame(
        phone, {"cmd": "fresh", "n": 3}))
    with redirect_stdout(io.StringIO()):
        got = muse.recv_obj()
    ok &= check("3. blob da época antiga é ignorado e o próximo "
                "válido chega",
                got == {"cmd": "fresh", "n": 3}, "recebido=%r" % (got,))

    # --- Caso 4: troca v3 com hmac_v3 inválido continua recusada
    # (sem cair para o hmac legado dentro da mesma mensagem). ---
    ke_frame = json.loads(phone_key_exchange_frame(E2EChannel("phone")))
    raw = json.loads(b64d(ke_frame["data"]))
    raw["hmac_v3"] = b64e(b"\x00" * 32)
    fake.incoming.append(blob_frame(json.dumps(raw).encode()))
    try:
        with redirect_stdout(io.StringIO()):
            muse.recv_obj()
        ok &= check("4. HMAC inválido na troca de chaves é recusado",
                    False, "não levantou erro")
    except RuntimeError as e:
        ok &= check("4. HMAC inválido na troca de chaves é recusado",
                    "recusada (hmac)" in str(e), str(e))

    # --- Caso 5: tempestade de épocas novas (2026-12-23). Telefone
    # em loop de reconexão gera época nova a cada ciclo; o cliente
    # aceita as primeiras (reconexão legítima) e falha rápido com
    # a causa acima do teto, em vez de reenviar dezenas de vezes.
    # Casos 1+2 já contaram 2 épocas novas nesta conexão.
    storm_raised = None
    for i in range(6):
        phone = E2EChannel("phone")
        if not phone.complete_key_exchange(muse_ke, auth_key(TOKEN)):
            print("FAIL 5. telefone não completou a época %d" % i)
            return 1
        fake.incoming.append(phone_key_exchange_frame(phone))
        fake.incoming.append(phone_encrypted_frame(
            phone, {"cmd": "storm", "n": i}))
        try:
            with redirect_stdout(io.StringIO()):
                muse.recv_obj()
        except RelayClosedError as e:
            storm_raised = str(e)
            break
    ok &= check("5. tempestade de re-handshake falha rápido com causa",
                storm_raised is not None
                and "reconectando em loop" in storm_raised,
                "erro=%r" % (storm_raised,))

    print("RESULTADO:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
