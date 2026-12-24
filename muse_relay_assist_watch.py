#!/usr/bin/env python3
"""Wait for a remote-assistance session to become active on the
paired phone, without the pairing key (assist signal, 2026-12-14).

Usage: python3 muse_relay_assist_watch.py <watch_id> <state_file>
           [--wait SECONDS] [--poll SECONDS]

Why: the user writes the goal in the app and starts the session
there; he should not have to come to the chat to tell Muse. The
app reports a bare boolean (assist_active) in its relay hello/pings
— plus an immediate ping on session start/end — the Worker stores
it in the presence record, and GET /presence/<watch_id> answers
{"online": bool, "assist": bool}. No goal, no session id, nothing
else ever reaches the Worker or this script: when this watcher
fires, Muse connects over the E2E channel and reads the goal from
the assist-start message, exactly as before.

This is a SIBLING of muse_relay_watch.py (presence), not a mode of
it, on purpose: the existing presence cron, its output tokens
(TRANSITION_ONLINE etc.) and its state file ({"online": bool}) are
untouched and cannot break because of this file. This watcher has
its own state file ({"assist": bool}) — give it a different path.
(If the two state files are ever mixed up, each script reads the
other's format as "unknown" and recovers on the next run; neither
crashes.)

Outputs (stdout, exactly one token):
- TRANSITION_ASSIST: assist became true (was false, or first run
  with no state file — a session is short-lived, so missing the
  signal is worse than one extra notice; Muse confirms the
  session over E2E before acting). Exits as soon as it is seen,
  without waiting out --wait.
- ASSIST_ACTIVE: assist true and already known true from the
  state file (already notified). A cron prompt may still treat
  this as "connect if you are not already in a session": the
  boolean cannot distinguish a new session that started after the
  previous one ended between checks, and connecting is idempotent
  (no session = no assist-start = nothing to do).
- ASSIST_OFFLINE: assist stayed false for the whole --wait (or
  the single check with --wait 0). Also the answer against an old
  Worker whose presence reply has no "assist" field yet (treated
  as false, noted once on stderr), and when online is false
  whatever assist claims (defensive; the Worker never stores
  assist true while offline).
- ERROR: every check in the window failed (network, non-200, bad
  JSON). The state file is NOT touched, so a transient failure
  never fakes or eats a transition. Reason on stderr as
  "ERROR:<type>:<detail>", stdout stays exactly "ERROR". Errors
  inside the wait window are retried at the next poll; only a
  window that ends on an error reports ERROR.

Recommended cron: every 1 minute with --wait 55 --poll 2. The
script then polls for most of the minute and exits early on a
transition, so the next minute's run starts on schedule.
Honest end-to-end latency with that setup: the app pings the
Worker immediately on session start (~1 RTT), and this watcher
checks every 2 s (default since 2026-12-24, latency request),
so detection is typically <=2 s + network; worst case ~7 s
(session starts just after a check, or in the ~5 s gap between
one run's wait ending and the next cron minute). NOTE: the
Muse platform hook that wakes the chat polls on its own
schedule (~10 s) outside this repo — that floor only falls
with the always-on service, not with faster polling here.
Without the wait cron (e.g. piggybacking on a 5-minute presence
cron) latency is up to that cron's period. If the phone is offline
when the session starts, the signal rides the next hello/ping
after reconnect; if the phone dies mid-session without a clean
close, assist can read true for up to the presence freshness
window (180 s) before ageing out.

A hung request can overshoot --wait by up to the request timeout
(10 s), so a cron minute may occasionally overlap the next run;
the worst outcome is a duplicate TRANSITION_ASSIST (both runs read
the old state), which is harmless because Muse confirms the
session over E2E before acting.

Cost: --wait 55 --poll 2 is ~28 presence GETs per minute,
~40k/day, each counting once against the Worker's free-plan
request meters (100k/day) — acceptable for one phone, and the
presence-write throttle (Worker, 2026-12-24) offsets it. Do
not poll at 1 s; --poll 5 cuts cost for <=5 s typical latency.

Exit codes: 0 for all check outcomes (including ERROR); 2 for bad
arguments. The script never takes, prints or stores the pairing
key: the watch_id is public by design and grants no access.
"""
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

# Same endpoint as muse_relay_watch.py; duplicated (not imported)
# so this script stays standalone and the presence watcher file —
# and the cron that runs it — is not touched by this feature.
RELAY_BASE = "https://muse-bridge-relay.jonathas-js.workers.dev/presence/"
WATCH_ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")
REQUEST_TIMEOUT_S = 10


def read_state(path):
    """Previous assist value, or None if unknown (no file / invalid
    / a presence state file, which has no "assist" key)."""
    try:
        with open(path) as f:
            value = json.load(f)["assist"]
        return value if isinstance(value, bool) else None
    except Exception:
        return None


def write_state(path, assist):
    """Write atomically (temp file + rename) so a kill mid-write
    never leaves a half-written state file behind."""
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump({"assist": assist}, f)
    os.replace(tmp, path)


def check_assist(watch_id):
    """One presence check -> (assist_bool, field_present).

    Strict booleans: only JSON true counts (a string "true" from a
    broken/forged record must not read as a session), and assist
    only counts together with online. A missing "assist" field
    (old Worker) reads as False with field_present=False so the
    caller can note it once. Raises on network/HTTP/JSON errors
    and on a reply without "online" (not a presence reply at all).
    """
    # User-Agent explícito: o proxy de saída desta VM barra o
    # User-Agent padrão do urllib (403), mas aceita um UA qualquer
    # (mesma lição do muse_relay_watch.py).
    req = urllib.request.Request(
        RELAY_BASE + watch_id, method="GET",
        headers={"User-Agent": "MuseBridgeWatch/1.0"},
    )
    with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT_S) as r:
        if r.status != 200:
            raise OSError("non-200 response: %s" % r.status)
        data = json.load(r)
    online = data["online"] is True
    return online and data.get("assist") is True, "assist" in data


def parse_args(argv):
    """(watch_id, state_file, wait_s, poll_s) or None if invalid."""
    if len(argv) < 2:
        return None
    watch_id, state_file = argv[0], argv[1]
    if not WATCH_ID_RE.match(watch_id):
        return None
    wait_s, poll_s = 0.0, 2.0
    rest = argv[2:]
    while rest:
        flag, rest = rest[0], rest[1:]
        if flag not in ("--wait", "--poll") or not rest:
            return None
        try:
            value = float(rest[0])
        except ValueError:
            return None
        rest = rest[1:]
        if flag == "--wait":
            wait_s = value
        else:
            poll_s = value
    if not (0 <= wait_s <= 3600) or not (0.1 <= poll_s <= 60):
        return None
    return watch_id, state_file, wait_s, poll_s


def main(argv=None):
    parsed = parse_args(sys.argv[1:] if argv is None else argv)
    if parsed is None:
        print("usage: muse_relay_assist_watch.py <watch_id> <state_file> "
              "[--wait SECONDS] [--poll SECONDS]", file=sys.stderr)
        return 2
    watch_id, state_file, wait_s, poll_s = parsed
    previous = read_state(state_file)
    deadline = time.monotonic() + wait_s
    noted_missing_field = False
    last_error = None
    while True:
        try:
            assist, field_present = check_assist(watch_id)
            last_error = None
        except (urllib.error.URLError, OSError, ValueError, KeyError) as e:
            assist, field_present = None, True
            last_error = e
        if assist is True:
            write_state(state_file, True)
            print("ASSIST_ACTIVE" if previous is True
                  else "TRANSITION_ASSIST")
            return 0
        if assist is False and not field_present and not noted_missing_field:
            # Old Worker: signal cannot work until it deploys.
            # Once per run on stderr; stdout token stays clean.
            print("note: presence reply has no 'assist' field "
                  "(old Worker?); treating as false", file=sys.stderr)
            noted_missing_field = True
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        time.sleep(min(poll_s, remaining))
    if last_error is not None:
        print("ERROR:%s:%s" % (type(last_error).__name__, last_error),
              file=sys.stderr)
        print("ERROR")
        return 0
    write_state(state_file, False)
    print("ASSIST_OFFLINE")
    return 0


if __name__ == "__main__":
    sys.exit(main())
