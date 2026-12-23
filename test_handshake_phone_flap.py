#!/usr/bin/env python3
"""Handshake com celular flapando (defeito de 2026-12-23).

O celular pode estar reconectando (backoff/HyperOS) no instante
em que o Muse entra na sala: o Worker responde peer-offline ao
blob da troca de chaves. Antes, isso matava o handshake na hora
("phone saiu da sala durante o handshake") mesmo com o celular
voltando segundos depois. Agora o cliente espera dentro do
deadline, reenvia a troca ao ver peer-online e a cada fatia, e
só falha no deadline vencido dizendo que o celular nunca entrou.

Uso: venv/bin/python test_handshake_phone_flap.py (0 = passou).
"""
import json
import time

from muse_relay_e2e import E2EChannel, RelayConnection, auth_key, b64e

TOKEN = "token-de-teste-flap"


class FakeWs:
    def __init__(self, incoming):
        self.incoming = list(incoming)
        self.sent = []

    def send(self, data):
        self.sent.append(data)

    def recv(self):
        if not self.incoming:
            raise TimeoutError("fake ws: sem frames")
        return self.incoming.pop(0)

    def close(self, timeout=None):
        pass

    def settimeout(self, _t):
        pass


def blob_frame(payload):
    return json.dumps({"type": "blob", "data": b64e(payload)})


def check(name, cond, detail=""):
    print(("PASS" if cond else "FAIL"), name,
          ("— " + detail) if detail and not cond else "")
    return cond


def main():
    ok = True
    auth = auth_key(TOKEN)

    # Caso 1: peer-offline, depois peer-online + troca do celular.
    phone = E2EChannel("phone")
    kx = phone.key_exchange_message(auth, "phone")
    muse = RelayConnection(TOKEN, ping_interval_s=None,
                           inbound_timeout_s=None)
    muse.ws = FakeWs([
        json.dumps({"type": "peer-offline"}),
        json.dumps({"type": "peer-online"}),
        blob_frame(json.dumps(kx).encode()),
    ])
    muse._last_inbound = time.monotonic()
    try:
        muse._wait_key_exchange(time.monotonic() + 10, auth)
        ok &= check("flap: handshake completa após peer-offline",
                    muse.e2e.ready)
    except Exception as exc:
        ok &= check("flap: handshake completa após peer-offline",
                    False, repr(exc))
    ok &= check("flap: troca reenviada ao ver peer-online",
                len(muse.ws.sent) >= 1)

    # Caso 2: celular nunca entra -> falha só no deadline, com causa.
    muse2 = RelayConnection(TOKEN, ping_interval_s=None,
                            inbound_timeout_s=None)
    muse2.ws = FakeWs([json.dumps({"type": "peer-offline"})] * 50)
    muse2._last_inbound = time.monotonic()
    t0 = time.monotonic()
    try:
        muse2._wait_key_exchange(t0 + 0.6, auth)
        ok &= check("flap: sem celular, falha no deadline", False,
                    "não levantou")
    except RuntimeError as exc:
        ok &= check("flap: sem celular, falha no deadline com causa",
                    "fora da sala" in str(exc), str(exc))
        ok &= check("flap: esperou o deadline (não morreu na hora)",
                    time.monotonic() - t0 >= 0.5)

    print("\nRESULTADO:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
