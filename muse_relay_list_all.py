#!/usr/bin/env python3
"""List EVERY file in a phone folder, paging past the 100-item cap.
Usage: printf %s "$CHAVE" | python3 muse_relay_list_all.py <phone_path> <out.json>
Writes [{"name": ..., "isFolder": ..., "size": ...}] with all entries.
Commands travel E2E-encrypted (protocol v3, legacy v2 only
with the #194 app in transition; see muse_relay_e2e.py).
"""
import json, sys, time
import websocket
from muse_relay_e2e import RelayConnection

TOKEN = sys.stdin.readline().strip()
PATH, OUT = sys.argv[1], sys.argv[2]

conn = RelayConnection(TOKEN)
conn.connect()
print("hello -> hello-ok (E2E v%d)"
      % conn.e2e.negotiated_version)

all_files = []
offset = 0
total = None
while True:
    conn.send({"cmd": "list", "path": PATH, "offset": offset})
    start = time.time()
    while time.time() - start < 60:
        obj = conn.recv_obj()
        if obj.get("cmd") in ("muse-instructions", "device-info"):
            continue
        if obj.get("cmd") == "list":
            page = obj["files"]
            total = obj["count"]
            all_files.extend(page)
            print(f"page offset={offset} got={len(page)} total={total}", flush=True)
            offset += len(page)
            break
    else:
        print("TIMEOUT waiting for list page", flush=True)
        sys.exit(2)
    if total is not None and offset >= total:
        break
    if not page:
        break

json.dump(all_files, open(OUT, "w"))
print(f"wrote {len(all_files)} files to {OUT} (total reported: {total})", flush=True)
