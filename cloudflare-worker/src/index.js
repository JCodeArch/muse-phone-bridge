// Muse Bridge relay on Cloudflare Workers (Durable Objects).
// One Durable Object per device_id room. It only forwards opaque,
// end-to-end encrypted blobs between Muse and one paired phone.
// It never reads file names, paths or contents, and never stores
// files. No card is needed on Cloudflare's free tier.
//
// Security: a room accepts at most ONE peer per role at a time,
// newest wins for BOTH roles (phone since F-16, muse since
// 2026-12-23): a second hello evicts the previous socket of the
// same role with 1008 instead of being refused. Entering the room
// already requires the pairing token, so eviction grants a token
// holder nothing it does not already have — with the token it
// could hello as muse into an empty room and command the phone,
// or evict the phone itself. What refusal DID grant was a lockout
// of the legitimate owner: until 2026-12-23 a second muse hello
// was rejected ("muse already connected") unless the first muse
// had been silent for over 60 s, and that stale check was
// defeated twice over — a forgotten earlier muse process keeps
// pinging every 25 s (never silent), and after hibernation the
// constructor restored lastSeen as "now", so the first hello
// after each wake always saw a fresh-looking ghost and the
// rejection repeated for minutes. The newest muse hello is the
// live client instance; the evicted socket gets 1008
// "muse replaced" and, via the superseded guard on ping/blob,
// can never reclaim the role. Two muse processes fighting would
// evict each other visibly (close reason in the client log)
// instead of one silently starving. E2E is untouched: blobs stay
// opaque, the phone re-keys with whichever muse is current, and
// presence only ever comes from the phone socket.
//
// Presence (reconnect notification): the phone also sends a
// non-secret watch_id in its hello. The token room keeps a presence
// record for that watch_id in a second Durable Object instance of
// the same class (id "watch:<watch_id>"), updated on phone hello /
// heartbeat ping / socket close. Anyone can ask
// GET /presence/<watch_id> and get {"online": bool, "assist": bool}
// — the answer is just two booleans, it grants no access and
// reveals nothing else. The watch_id never reveals the pairing
// token: the token room and the watch room are different Durable
// Object ids.
//
// Assist signal (2026-12-14): the phone also sends a boolean
// assist_active in its hello and pings (plus an immediate ping
// when a remote-assistance session starts/ends, so the signal does
// not wait for the 25 s heartbeat). It rides the same presence
// record, so Muse can learn "a session is waiting" without the
// user coming to the chat to say so. ONLY the boolean ever reaches
// this Worker: the session goal and id stay inside the E2E channel
// (assist-start blob), which this Worker forwards as opaque bytes.
// Only the current phone socket in the token room can set it (muse
// hellos/pings never touch presence, superseded phone sockets are
// closed before they can ping, external presence writes are F-06
// 404s). assist is only ever true together with a fresh online
// record: same freshness window, phone socket close flips both
// false, and a record that ages out (half-open death, no close)
// flips both false on read. An older app that never sends the
// field reads as assist false; an older Worker ignores the extra
// field in hello/ping (it only rejects unknown message types), so
// app and Worker can deploy in any order — but the signal only
// works once both are new.
//
// Deploy: wrangler deploy   (or connect the repo in the dashboard)

// Presence write throttle (2026-12-24, latency/cost quick win):
// the phone pings every 25 s and every ping used to write the
// presence record (~103k writes/month/phone). Now a write only
// happens when the state actually changes (connect/disconnect/
// assist on/off — session start/end still signal immediately)
// or once a minute as a freshness heartbeat. Max age grows to
// 180 s to match: 60 s throttle + 25 s ping + margin, so a live
// phone never looks stale and a dead one ages out in ~3 min.
const PRESENCE_WRITE_THROTTLE_MS = 60_000;
const PRESENCE_MAX_AGE_MS = 180_000; // stale record flips to offline
const WATCH_ID_RE = /^[A-Za-z0-9-]{8,64}$/;

// Frame size and rate ceilings (F-08, Worker side). Until now the
// ~1 MiB frame limit the app assumes did not exist here: a peer
// could send arbitrarily large frames and flood the phone, which
// audits and logs every invalid blob. Numbers from legitimate use:
//  - Largest legitimate frame: the app's outbound queue accepts a
//    700,000-byte plaintext entry (OutboundQueue.MAX_ENTRY_BYTES,
//    sized exactly so envelope + base64 stays under ~1 MiB);
//    encrypted and base64-wrapped that is ~933 KB on the wire. A
//    320 KiB send-chunk frame is ~570 KB. 1 MiB therefore admits
//    every legitimate frame with headroom and nothing beyond what
//    the app itself can produce.
//  - Legitimate frame rate: commands are capped at 20/10 s by the
//    app; send-chunks and their acks are bounded by the ack window
//    of 5 over an internet RTT; ping is every 25 s. A token bucket
//    of 240 burst / 120 per second sustained per socket is far
//    above that (120 chunks/s would be ~39 MB/s of file data) and
//    only stops pathological flooding. The app-side cost of
//    invalid blobs (audit + history per blob) is a separate fix;
//    this ceiling bounds the blast radius until then.
// Exceeding either closes the socket with 1008: the sender holds
// the token, legitimate clients never reach these numbers, and
// silently dropping frames would corrupt chunk/ack accounting in
// ways that are harder to diagnose than a clean close + reconnect.
const MAX_FRAME_BYTES = 1_048_576; // 1 MiB
const RATE_BUCKET_CAPACITY = 240; // frames
const RATE_REFILL_PER_SEC = 120; // frames/s sustained

function validWatchId(v) {
  return typeof v === "string" && WATCH_ID_RE.test(v);
}

export class RelayRoom {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.sockets = new Map(); // role -> WebSocket
    this.rateBuckets = new Map(); // WebSocket -> {tokens, updatedAt}
    this.watchId = null;
    this.lastPresenceWrite = null; // {online, assist, at} throttle
    // After hibernation the DO instance is recreated but its sockets
    // survive: restore the role map from the persisted attachments,
    // otherwise a peer that connected earlier looks "offline".
    // The phone's watch_id is restored the same way, so presence
    // updates keep working after a restart.
    for (const ws of this.state.getWebSockets()) {
      const att = ws.deserializeAttachment();
      if (att?.role) {
        this.sockets.set(att.role, ws);
        if (att.role === "phone" && validWatchId(att.watchId)) {
          this.watchId = att.watchId;
        }
      }
    }
  }

  // Presence record for this room's phone, kept in a separate
  // Durable Object instance of the same class ("watch:<watch_id>").
  // The record lives in that instance's storage, so it survives
  // hibernation of this room too.
  presenceStub() {
    if (!this.watchId || !this.env) return null;
    return this.env.RELAY_ROOM.get(
      this.env.RELAY_ROOM.idFromName("watch:" + this.watchId)
    );
  }

  // Fire-and-forget: a failed presence write must never break the
  // relay itself. Called on phone hello / ping / close. `assist`
  // is the phone-reported session boolean; it is forced false
  // whenever online is false, so the stored record can never claim
  // a session on an offline phone.
  updatePresence(online, assist = false) {
    const stub = this.presenceStub();
    if (!stub) return;
    const nextAssist = online === true && assist === true;
    const now = Date.now();
    const last = this.lastPresenceWrite;
    if (last && last.online === online && last.assist === nextAssist &&
        now - last.at < PRESENCE_WRITE_THROTTLE_MS) {
      return; // unchanged state inside the throttle window
    }
    this.lastPresenceWrite = { online, assist: nextAssist, at: now };
    const p = stub.fetch(new Request("http://internal/internal/presence", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        // Tripwire, not authentication: the real boundary is the
        // public fetch below, which refuses /internal/* and
        // watch:* device_ids, so this route is only reachable via
        // stub.fetch from a token room (F-06). The header makes a
        // future routing mistake fail closed instead of silently
        // reopening the forgeable-presence hole.
        "x-muse-bridge-internal": "presence-write",
      },
      body: JSON.stringify({ online, assist: online === true && assist === true }),
    })).catch(() => {});
    if (this.state.waitUntil) {
      try { this.state.waitUntil(p); } catch { /* ignore */ }
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    // Internal presence write, issued by a token room via stub.fetch.
    // F-06: this used to be reachable from outside as
    // POST /internal/presence?device_id=watch:<watch_id> — the public
    // fetch routed any path with a device_id to that room, and the
    // watch room treated this path as a presence write, so anyone
    // who knew the (non-secret) watch_id could forge presence. The
    // public fetch now refuses /internal/* and watch:* device_ids,
    // so only stub.fetch from a token room reaches this handler;
    // the header check is a fail-closed tripwire on top.
    if (url.pathname === "/internal/presence" && request.method === "POST") {
      if (request.headers.get("x-muse-bridge-internal") !== "presence-write") {
        return new Response("not found", { status: 404 });
      }
      let body = {};
      try { body = await request.json(); } catch {
        return new Response("bad json", { status: 400 });
      }
      await this.state.storage.put("presence", {
        online: body.online === true,
        // Strict boolean, and never true while offline. A write
        // without the field (older token room) stores false.
        assist: body.online === true && body.assist === true,
        updated_at: Date.now(),
      });
      return new Response("ok");
    }
    // Presence read: GET /presence/<watch_id> on this instance
    // returns {"online": bool, "assist": bool}. A record is only
    // "online" while fresh: if the phone died without a clean
    // close, the record ages out on its own (the phone pings
    // every 25 s). assist shares that exact window (no separate,
    // shorter one): the same hello/ping refreshes both, and the
    // app pings immediately on session start/end, so a shorter
    // window would only add false "session ended" reads during
    // Doze/HyperOS ping suspension without making the true signal
    // any fresher. Records written before the assist field
    // existed have no `assist` and read as false.
    if (url.pathname.startsWith("/presence/")) {
      const rec = (await this.state.storage.get("presence")) || {
        online: false,
        updated_at: 0,
      };
      const fresh = rec.online === true &&
        (Date.now() - (rec.updated_at || 0) < PRESENCE_MAX_AGE_MS);
      return new Response(JSON.stringify({
        online: fresh,
        assist: fresh && rec.assist === true,
      }), {
        headers: { "Content-Type": "application/json" },
      });
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.state.acceptWebSocket(server);
    return new Response(null, { status: 101, webSocket: client });
  }

  // Avisa um papel quando o outro entra ou sai: é assim que o celular
  // sabe se o Muse está mesmo conectado (e não só o servidor).
  sendTo(role, obj) {
    const ws = this.sockets.get(role);
    if (!ws) return;
    try { ws.send(JSON.stringify(obj)); } catch { /* socket fechado */ }
  }

  // Token bucket per socket (F-08). In-memory only: after
  // hibernation buckets reset, which is fine — the ceiling is a
  // flood guard, not accounting.
  rateOk(ws) {
    const now = Date.now();
    let bucket = this.rateBuckets.get(ws);
    if (!bucket) {
      bucket = { tokens: RATE_BUCKET_CAPACITY, updatedAt: now };
      this.rateBuckets.set(ws, bucket);
    }
    const refill = ((now - bucket.updatedAt) / 1000) * RATE_REFILL_PER_SEC;
    bucket.tokens = Math.min(RATE_BUCKET_CAPACITY, bucket.tokens + refill);
    bucket.updatedAt = now;
    if (bucket.tokens < 1) return false;
    bucket.tokens -= 1;
    return true;
  }

  // Remove a socket from the role map if it is still the current
  // one for its role, with the same peer-offline / presence effects
  // as a clean close. Idempotent: webSocketClose may still fire
  // after a forced close and must not repeat the effects (in
  // particular, an evicted old phone must never flip presence
  // offline after its replacement already flipped it online).
  dropSocket(ws) {
    this.rateBuckets.delete(ws);
    const role = ws.deserializeAttachment()?.role;
    if (role && this.sockets.get(role) === ws) {
      this.sockets.delete(role);
      if (role === "muse") this.sendTo("phone", { type: "peer-offline" });
      if (role === "phone") this.updatePresence(false);
    }
  }

  // Force-close a socket that violated a ceiling, cleaning the
  // role map first so the peer sees peer-offline / presence flips
  // exactly as on a clean disconnect.
  rejectSocket(ws, reason) {
    this.dropSocket(ws);
    try { ws.close(1008, reason); } catch { /* already gone */ }
  }

  async webSocketMessage(ws, raw) {
    // Size first (cheap, before parse), then rate: a flood of
    // oversized or unparseable frames is bounded by both (F-08).
    const frameBytes = typeof raw === "string" ? raw.length : raw.byteLength;
    if (frameBytes > MAX_FRAME_BYTES) {
      this.rejectSocket(ws, "frame too large");
      return;
    }
    if (!this.rateOk(ws)) {
      this.rejectSocket(ws, "rate limit");
      return;
    }
    let msg;
    try { msg = JSON.parse(raw); } catch { this.rejectSocket(ws, "bad json"); return; }
    if (msg.type === "hello") {
      if (msg.role !== "muse" && msg.role !== "phone") { this.rejectSocket(ws, "bad hello"); return; }
      // One "muse" per room, newest wins (2026-12-23): evict the
      // previous muse socket instead of refusing the new hello.
      // See the header for why refusal locked the legitimate
      // owner out (pinging ghost process, hibernation resetting
      // the silence clock) and why eviction is not a security
      // regression (room entry already requires the token).
      if (msg.role === "muse" && this.sockets.has("muse") && this.sockets.get("muse") !== ws) {
        const old = this.sockets.get("muse");
        // Replace in the map before closing the old socket, so its
        // webSocketClose (whenever it fires) sees it is no longer
        // current and does not push peer-offline to the phone.
        this.sockets.set("muse", ws);
        this.rateBuckets.delete(old);
        try { old.close(1008, "muse replaced"); } catch { /* already gone */ }
      }
      // One "phone" per room (F-16), same newest-wins discipline
      // as muse above: the old socket is evicted. Until
      // now a second phone hello silently overwrote the role map,
      // the old socket stayed open, and its next ping/blob stole
      // the role back (ping/blob re-registered the sender), so two
      // phone sockets could split-brain the room — commands to one,
      // replies from the other, presence flapping.
      // Why not refuse the new phone like muse? The phone is a
      // singleton app whose legitimate reconnect (Reconectar =
      // stop+start, network switch, process restart) routinely
      // hellos while the previous socket still looks alive to the
      // room — its close may never arrive (half-open zombie) and
      // it may have pinged seconds ago. Refusing would lock the
      // real phone out of its own room until a stale window
      // expired, for no security gain: entering the room already
      // requires the pairing token, and a token holder can already
      // hello as muse and command the phone. The newest phone
      // hello is the live app instance; the old socket is evicted
      // with 1008 and, via the superseded guard on ping/blob,
      // can never reclaim the role. If two app instances somehow
      // run at once, each eviction is visible in the app history
      // instead of a silent split-brain.
      if (msg.role === "phone" && this.sockets.has("phone") && this.sockets.get("phone") !== ws) {
        const old = this.sockets.get("phone");
        // Replace in the map before closing the old socket, so its
        // webSocketClose (whenever it fires) sees it is no longer
        // current and does not flip presence offline.
        this.sockets.set("phone", ws);
        this.rateBuckets.delete(old);
        try { old.close(1008, "phone replaced"); } catch { /* already gone */ }
      }
      // The phone sends a non-secret watch_id (a random UUID) so its
      // presence can be checked without the pairing token. Missing
      // (older app) just means no presence record for this phone.
      const watchId = msg.role === "phone" && validWatchId(msg.watch_id)
        ? msg.watch_id
        : null;
      if (msg.role === "phone" && watchId) this.watchId = watchId;
      ws.serializeAttachment({ role: msg.role, watchId });
      this.sockets.set(msg.role, ws);
      ws.send(JSON.stringify({ type: "hello-ok" }));
      if (msg.role === "muse") this.sendTo("phone", { type: "peer-online" });
      if (msg.role === "phone") {
        if (this.sockets.has("muse")) {
          ws.send(JSON.stringify({ type: "peer-online" }));
          // Symmetric notice (2026-12-23): tell muse the phone
          // (re)entered so a muse waiting in the key-exchange
          // handshake resends at once instead of polling with
          // blobs. Harmless to older muse clients, which ignore
          // presence frames outside the handshake.
          this.sendTo("muse", { type: "peer-online" });
        }
        // Assist boolean from the phone hello (strict true only;
        // missing/non-boolean from an older app = false). A muse
        // hello never reaches this branch, so muse cannot forge it.
        this.updatePresence(true, msg.assist_active === true);
      }
      return;
    }
    if (msg.type === "ping" || msg.type === "blob") {
      const role = ws.deserializeAttachment()?.role;
      if (!role) { this.rejectSocket(ws, "no hello"); return; }
      // Superseded guard (F-16): only the current socket for a role
      // may act for it. A replaced phone (or any stale socket that
      // still carries a role attachment) must not reclaim the role
      // by pinging, refresh presence, or inject blobs — it is
      // closed so the app instance behind it, if any, reconnects
      // cleanly and hellos as the newest instead of split-braining.
      if (this.sockets.get(role) !== ws) {
        this.rateBuckets.delete(ws);
        try { ws.close(1008, "superseded"); } catch { /* already gone */ }
        return;
      }
      if (msg.type === "ping") {
        // Heartbeat refreshes the presence record, so a phone that
        // is alive never looks stale. The assist boolean rides
        // along (the app also pings immediately on session
        // start/end). Only the current phone socket gets here:
        // muse pings skip presence entirely and superseded phone
        // sockets were closed by the guard above.
        if (role === "phone") {
          this.updatePresence(true, msg.assist_active === true);
        }
        ws.send(JSON.stringify({ type: "pong" }));
        return;
      }
      // Blob shape: data is the opaque base64 envelope, always a
      // string from legitimate clients. Anything else is a broken
      // or hostile peer; forwarding it would only make the other
      // side audit/log garbage (F-08).
      if (typeof msg.data !== "string" ||
          (msg.device_id !== undefined && typeof msg.device_id !== "string")) {
        this.rejectSocket(ws, "bad blob");
        return;
      }
      const other = this.sockets.get(role === "muse" ? "phone" : "muse");
      if (other) other.send(JSON.stringify({ type: "blob", device_id: msg.device_id, data: msg.data }));
      else ws.send(JSON.stringify({ type: "peer-offline" }));
      return;
    }
    this.rejectSocket(ws, "unknown type");
  }

  async webSocketClose(ws) {
    this.dropSocket(ws);
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    // F-06: internal routes are never public. Presence writes reach
    // the watch room only via stub.fetch from a token room, which
    // bypasses this handler entirely; anything arriving here with
    // an /internal/ path is an outside caller and gets a plain 404
    // (the forge was POST /internal/presence?device_id=watch:<id>).
    if (url.pathname.startsWith("/internal/")) {
      return new Response("not found", { status: 404 });
    }
    // Presence check: GET /presence/<watch_id> ->
    // {"online": bool, "assist": bool}. No authentication: the
    // answer is just two booleans and the watch_id grants no
    // access. It is routed to the watch room for that id, never
    // to a token room. Read-only: only GET.
    if (url.pathname.startsWith("/presence/")) {
      if (request.method !== "GET") {
        return new Response("not found", { status: 404 });
      }
      const watchId = decodeURIComponent(
        url.pathname.slice("/presence/".length)
      ).split("/")[0];
      if (!validWatchId(watchId)) {
        return new Response(JSON.stringify({ error: "bad watch_id" }), {
          status: 400,
          headers: { "Content-Type": "application/json" },
        });
      }
      const room = env.RELAY_ROOM.get(
        env.RELAY_ROOM.idFromName("watch:" + watchId)
      );
      return room.fetch(request);
    }
    const deviceId = url.searchParams.get("device_id");
    if (!deviceId) return new Response("muse-bridge-relay ok\n");
    // F-06: watch rooms are reachable only through the presence
    // read above. A pairing token is never "watch:*", so an
    // external device_id with that prefix is someone addressing a
    // presence object directly — refuse it whatever the path.
    if (deviceId.startsWith("watch:")) {
      return new Response("not found", { status: 404 });
    }
    const id = env.RELAY_ROOM.idFromName(deviceId);
    const room = env.RELAY_ROOM.get(id);
    return room.fetch(request);
  },
};
