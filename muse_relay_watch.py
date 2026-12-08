#!/usr/bin/env python3
"""Check whether the paired phone is online on the relay, without the
pairing token (reconnect notification).

Usage: python3 muse_relay_watch.py <watch_id> <state_file>

The phone sends a non-secret watch_id (a random UUID, shown in the
app's Home tab) in its hello; the relay keeps a presence record for
it and answers GET /presence/<watch_id> with {"online": true/false}.
This script does ONE check per run (a cron calls it every few
minutes) and compares with the previous state saved in <state_file>
(JSON: {"online": bool}):

- TRANSITION_ONLINE: was offline, now online. This is the case the
  cron notifies about. (First run with no state file reports ONLINE,
  not a transition, so installing the watcher never spams a notice.)
- ONLINE: online, was already online (or state file missing).
- TRANSITION_OFFLINE: was online, now offline.
- OFFLINE: offline, was already offline (or state file missing).
- ERROR: the endpoint failed (network, non-200, bad JSON). The state
  file is NOT touched, so a transient failure never fakes a
  transition.

Exit codes: 0 for all check outcomes (including ERROR); 2 for bad
arguments. The script never takes, prints or stores the pairing
token: the watch_id is public by design and grants no access.
"""
import json
import os
import re
import sys
import urllib.error
import urllib.request

RELAY_BASE = "https://muse-bridge-relay.jonathas-js.workers.dev/presence/"
WATCH_ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")


def read_state(path):
    """Previous online value, or None if unknown (no file / invalid)."""
    try:
        with open(path) as f:
            return bool(json.load(f)["online"])
    except Exception:
        return None


def write_state(path, online):
    """Write atomically (temp file + rename) so a kill mid-write
    never leaves a half-written state file behind."""
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump({"online": online}, f)
    os.replace(tmp, path)


def check_online(watch_id):
    # User-Agent explícito: o proxy de saída desta VM barra o
    # User-Agent padrão do urllib (403), mas aceita um UA qualquer.
    req = urllib.request.Request(
        RELAY_BASE + watch_id, method="GET",
        headers={"User-Agent": "MuseBridgeWatch/1.0"},
    )
    with urllib.request.urlopen(req, timeout=15) as r:
        if r.status != 200:
            return None
        return bool(json.load(r)["online"])


def main():
    if len(sys.argv) != 3:
        print("usage: muse_relay_watch.py <watch_id> <state_file>",
              file=sys.stderr)
        return 2
    watch_id, state_file = sys.argv[1], sys.argv[2]
    if not WATCH_ID_RE.match(watch_id):
        print("usage: muse_relay_watch.py <watch_id> <state_file>",
              file=sys.stderr)
        return 2
    try:
        online = check_online(watch_id)
    except (urllib.error.URLError, OSError, ValueError, KeyError):
        print("ERROR")
        return 0
    if online is None:
        print("ERROR")
        return 0
    previous = read_state(state_file)
    if online and previous is False:
        print("TRANSITION_ONLINE")
    elif online:
        print("ONLINE")
    elif previous is True:
        print("TRANSITION_OFFLINE")
    else:
        print("OFFLINE")
    write_state(state_file, online)
    return 0


if __name__ == "__main__":
    sys.exit(main())
