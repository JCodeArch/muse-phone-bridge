#!/usr/bin/env python3
"""Muse-side relay test client. Token comes from stdin (never stored).
Usage: printf %s "$CHAVE" | python3 muse_relay_test.py list /storage/emulated/0
Commands travel E2E-encrypted (protocol v3, legacy v2 only
with the #194 app in transition; see muse_relay_e2e.py).
"""
import json, sys, time
from muse_relay_e2e import RelayConnection

TOKEN = sys.stdin.readline().strip()
CMD = sys.argv[1]

conn = RelayConnection(TOKEN)
conn.connect()
print("hello -> hello-ok (E2E v%d)"
      % conn.e2e.negotiated_version)
if CMD == "move":
    SRC, DEST = sys.argv[2], sys.argv[3]
    obj = {"cmd": "move", "src": SRC, "dest": DEST}
    print("sent move", SRC, "->", DEST)
elif CMD == "search":
    PATH, QUERY = sys.argv[2], sys.argv[3]
    obj = {"cmd": "search", "path": PATH, "query": QUERY}
    print("sent search", QUERY, "in", PATH)
elif CMD == "list":
    PATH = sys.argv[2]
    obj = {"cmd": "list", "path": PATH}
    if len(sys.argv) > 3:
        obj["offset"] = int(sys.argv[3])
    print("sent list", PATH, "offset", obj.get("offset", 0))
else:
    PATH = sys.argv[2]
    obj = {"cmd": CMD, "path": PATH}
    print("sent", CMD, PATH)
conn.send(obj)
deadline = time.time() + 30
while time.time() < deadline:
    obj = conn.recv_obj()
    if obj.get("cmd") == "muse-instructions":
        print("INSTRUCTIONS v%s:\n%s" % (obj.get("version"), obj["text"]), flush=True)
        continue
    if obj.get("cmd") == "device-info":
        print("DEVICE-INFO: battery=%s%% free=%s bytes total=%s bytes" % (
            obj.get("battery_pct"), obj.get("free_bytes"),
            obj.get("total_bytes")), flush=True)
        continue
    print("RESULT:", obj)
    break
else:
    print("TIMEOUT: no blob reply in 30s (phone may be offline or app closed)")
conn.close()
