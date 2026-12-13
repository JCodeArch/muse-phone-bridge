#!/usr/bin/env python3
"""Batch-upload files from the phone straight to a Drive folder.
Usage: printf %s "$CHAVE" | python3 muse_relay_batch_upload.py <files.json> <drive_folder_id>
files.json: [{"phone_path": "...", "name": "..."}]
Sends upload_to_drive for each file, waits for upload-done/error,
retries once on failure, reconnects if the relay drops and keeps
going. A file whose result is unknown after a drop is reported as
UNKNOWN (verify it in Drive before retrying, so it is not uploaded
twice). Prints progress and a final summary. Exits 0 only when every
file uploaded.
Commands travel E2E-encrypted (protocol v3, legacy v2 only
with the #194 app in transition; see muse_relay_e2e.py).
"""
import json, sys, time
import websocket
from muse_relay_e2e import RelayConnection

TOKEN = sys.stdin.readline().strip()
FILES_JSON, FOLDER_ID = sys.argv[1], sys.argv[2]
FILES = json.load(open(FILES_JSON))

conn = None

def connect():
    global conn
    conn = RelayConnection(TOKEN)
    conn.connect()
    print("hello -> hello-ok (E2E v%d)"
          % conn.e2e.negotiated_version, flush=True)

connect()

def upload_one(entry):
    """Returns (status, detail): status is ok / failed / unknown."""
    try:
        conn.send({"cmd": "upload_to_drive", "path": entry["phone_path"],
                   "drive_folder_id": FOLDER_ID})
    except websocket.WebSocketException:
        return reconnect_and_unknown()
    start = time.time()
    while time.time() - start < 300:
        try:
            obj = conn.recv_obj()
        except websocket.WebSocketException:
            return reconnect_and_unknown()
        cmd = obj.get("cmd")
        if cmd == "muse-instructions":
            print("INSTRUCTIONS v%s received (%d chars)" % (
                obj.get("version"), len(obj.get("text", ""))), flush=True)
        elif cmd == "device-info":
            print("DEVICE-INFO: battery=%s%% free=%s bytes" % (
                obj.get("battery_pct"), obj.get("free_bytes")), flush=True)
        elif cmd == "upload-start":
            print("  START %s size=%s" % (obj["name"], obj["size"]), flush=True)
        elif cmd == "upload-progress":
            pass
        elif cmd == "upload-done" and obj.get("name") == entry["name"]:
            return "ok", obj.get("drive_file_id")
        elif cmd == "upload-error":
            return "failed", obj.get("error")
    return "failed", "timeout"

def reconnect_and_unknown():
    print("  connection lost, reconnecting...", flush=True)
    time.sleep(5)
    try:
        connect()
    except Exception as e:
        print(f"  reconnect failed: {e}", flush=True)
        time.sleep(10)
        connect()
    return "unknown", "connection lost"

ok, failed, unknown = [], [], []
for i, entry in enumerate(FILES, 1):
    print(f"[{i}/{len(FILES)}] {entry['name']}", flush=True)
    status, detail = upload_one(entry)
    if status == "failed":
        print(f"  retry: {detail}", flush=True)
        status, detail = upload_one(entry)
    if status == "ok":
        ok.append(entry["name"])
        print(f"  DONE drive_file_id={detail}", flush=True)
    elif status == "unknown":
        unknown.append(entry["name"])
        print(f"  UNKNOWN: {detail} (verify in Drive)", flush=True)
    else:
        failed.append((entry["name"], detail))
        print(f"  FAILED: {detail}", flush=True)

print(f"SUMMARY ok={len(ok)} failed={len(failed)} unknown={len(unknown)}", flush=True)
for name, err in failed:
    print(f"  FAILED {name}: {err}", flush=True)
for name in unknown:
    print(f"  UNKNOWN {name}", flush=True)
sys.exit(0 if not failed and not unknown else 1)
