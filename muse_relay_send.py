#!/usr/bin/env python3
"""Receive a file from the phone over the relay (send command).
Usage: printf %s "$CHAVE" | python3 muse_relay_send.py <phone_path> <local_out>
Prints progress lines; exits 0 when the file is complete and size matches.
Commands travel E2E-encrypted (protocol v3, legacy v2 only
with the #194 app in transition; see muse_relay_e2e.py).
"""
import json, sys, time
import websocket
from muse_relay_e2e import RelayConnection, b64d

TOKEN = sys.stdin.readline().strip()
PHONE_PATH, OUT = sys.argv[1], sys.argv[2]

conn = RelayConnection(TOKEN)
conn.connect()
print("hello -> hello-ok (E2E v%d)"
      % conn.e2e.negotiated_version)
conn.send({"cmd": "send", "path": PHONE_PATH})

received = 0
seen = set()
total = None
size = None
start = time.time()
with open(OUT, "wb") as f:
    while True:
        obj = conn.recv_obj()
        cmd = obj.get("cmd")
        if cmd == "muse-instructions":
            print(f"INSTRUCTIONS v{obj.get('version')}:\n{obj['text']}", flush=True)
        elif cmd == "device-info":
            print(f"DEVICE-INFO: battery={obj.get('battery_pct')}% "
                  f"free={obj.get('free_bytes')} bytes "
                  f"total={obj.get('total_bytes')} bytes", flush=True)
        elif cmd == "send-start":
            size, total = obj["size"], obj["chunks"]
            print(f"START {obj['name']} size={size} chunks={total}", flush=True)
        elif cmd == "send-chunk":
            data = b64d(obj["data"])
            f.seek(obj["index"] * 320 * 1024)
            f.write(data)
            if obj["index"] not in seen:
                seen.add(obj["index"])
                received += len(data)
            ack = {"cmd": "ack", "index": obj["index"]}
            # Ecoa o transfer_id: ack atrasado de transferência
            # anterior não conta na atual (app valida; app antigo
            # ignora o campo extra).
            if obj.get("transfer_id"):
                ack["transfer_id"] = obj["transfer_id"]
            conn.send(ack)
            if obj["index"] % 100 == 0 or received == size:
                print(f"progress {received}/{size} ({100*received//size}%) "
                      f"{received/(time.time()-start)/1024:.0f} KB/s", flush=True)
        elif cmd == "send-done":
            print(f"DONE received={received} expected={size}", flush=True)
            break
        elif cmd == "send-error":
            print("ERROR from phone:", obj, flush=True)
            sys.exit(2)
conn.close()
import os
actual = os.path.getsize(OUT)
print(f"file on disk: {actual} bytes", flush=True)
sys.exit(0 if actual == size else 3)
