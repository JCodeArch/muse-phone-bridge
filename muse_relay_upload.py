#!/usr/bin/env python3
"""Ask the phone (over the relay) to upload a file straight to Drive.
Usage: printf %s "$CHAVE" | python3 muse_relay_upload.py <phone_path> <drive_folder_id>
Prints upload-start/progress/done/error lines; exits 0 on upload-done.
Commands travel E2E-encrypted (protocol v3, legacy v2 only
with the #194 app in transition; see muse_relay_e2e.py).
"""
import json, sys, time
import websocket
from muse_relay_e2e import RelayConnection

TOKEN = sys.stdin.readline().strip()
PHONE_PATH, FOLDER_ID = sys.argv[1], sys.argv[2]

conn = RelayConnection(TOKEN)
conn.connect()
print("hello -> hello-ok (E2E v%d)"
      % conn.e2e.negotiated_version)
conn.send({"cmd": "upload_to_drive", "path": PHONE_PATH,
           "drive_folder_id": FOLDER_ID})

start = time.time()
while True:
    obj = conn.recv_obj()
    cmd = obj.get("cmd")
    if cmd == "muse-instructions":
        print(f"INSTRUCTIONS v{obj.get('version')}:\n{obj['text']}", flush=True)
    elif cmd == "device-info":
        print(f"DEVICE-INFO: battery={obj.get('battery_pct')}% "
              f"free={obj.get('free_bytes')} bytes "
              f"total={obj.get('total_bytes')} bytes", flush=True)
    elif cmd == "upload-start":
        print(f"START {obj['name']} size={obj['size']}", flush=True)
    elif cmd == "upload-progress":
        pct = 100 * obj["uploaded"] // obj["total"]
        print(f"progress {obj['uploaded']}/{obj['total']} ({pct}%) "
              f"{obj['uploaded']/max(time.time()-start,1)/1024:.0f} KB/s", flush=True)
    elif cmd == "upload-done":
        print(f"DONE {obj['name']} size={obj['size']} drive_file_id={obj['drive_file_id']}", flush=True)
        sys.exit(0)
    elif cmd == "upload-error":
        print(f"ERROR {obj.get('error')} path={obj.get('path')}", flush=True)
        sys.exit(1)
