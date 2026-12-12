// Muse Bridge relay on Cloudflare Workers (Durable Objects).
// One Durable Object per device_id room. It only forwards opaque,
// end-to-end encrypted blobs between Muse and one paired phone.
// It never reads file names, paths or contents, and never stores
// files. No card is needed on Cloudflare's free tier.
//
// Security: a room accepts at most ONE "muse" peer at a time. A
// second hello with role "muse" is rejected (V-G): without this, a
// second muse would overwrite the first in the role map and start
// receiving its replies. Stale-socket caveat, fixed 2026-12-08: if
// the first muse's socket died without a clean close, the room held
// it forever (webSocketClose never fires for a half-dead socket) and
// every legitimate reconnect was refused. Now a muse socket that has
// been silent for over STALE_MUSE_MS is evicted when a new muse hello
// arrives. Since P0-3 (2026-12-12) a live muse client sends an
// application-level {"type":"ping"} every 25 s (handled below: it
// refreshes lastSeen and gets a pong), so a live muse is never
// silent anywhere near STALE_MUSE_MS and cannot be evicted by
// mistake; only the token holder can hello in the first place. The
// phone does the same ping and uses the pong as its half-open
// watchdog signal (P0-2). No Worker change was needed for either:
// ping/pong already existed for presence. (Comment-only change;
// deploying it is optional and can ride the next real deploy.)

const STALE_MUSE_MS = 60_000; // silence after which a muse socket counts as dead
//
// Presence (reconnect notification): the phone also sends a
// non-secret watch_id in its hello. The token room keeps a presence
// record for that watch_id in a second Durable Object instance of
// the same class (id "watch:<watch_id>"), updated on phone hello /
// heartbeat ping / socket close. Anyone can ask
// GET /presence/<watch_id> and get {"online": true/false} — the
// answer is just a boolean, it grants no access and reveals nothing
// else. The watch_id never reveals the pairing token: the token
// room and the watch room are different Durable Object ids.
//
// Deploy: wrangler deploy   (or connect the repo in the dashboard)

const PRESENCE_MAX_AGE_MS = 120_000; // stale record flips to offline
const WATCH_ID_RE = /^[A-Za-z0-9-]{8,64}$/;

function validWatchId(v) {
  return typeof v === "string" && WATCH_ID_RE.test(v);
}

export class RelayRoom {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.sockets = new Map(); // role -> WebSocket
    this.lastSeen = new Map(); // role -> ms of the last message on that socket
    this.watchId = null;
    // After hibernation the DO instance is recreated but its sockets
    // survive: restore the role map from the persisted attachments,
    // otherwise a peer that connected earlier looks "offline".
    // The phone's watch_id is restored the same way, so presence
    // updates keep working after a restart.
    for (const ws of this.state.getWebSockets()) {
      const att = ws.deserializeAttachment();
      if (att?.role) {
        this.sockets.set(att.role, ws);
        // Restored sockets count as just seen: only real silence
        // past STALE_MUSE_MS may evict them.
        this.lastSeen.set(att.role, Date.now());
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
  // relay itself. Called on phone hello / ping / close.
  updatePresence(online) {
    const stub = this.presenceStub();
    if (!stub) return;
    const p = stub.fetch(new Request("http://internal/internal/presence", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ online }),
    })).catch(() => {});
    if (this.state.waitUntil) {
      try { this.state.waitUntil(p); } catch { /* ignore */ }
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    // Internal presence write, issued by a token room via stub.fetch
    // (never routed from the public fetch below, so no outside
    // caller can reach it).
    if (url.pathname === "/internal/presence" && request.method === "POST") {
      let body = {};
      try { body = await request.json(); } catch {
        return new Response("bad json", { status: 400 });
      }
      await this.state.storage.put("presence", {
        online: body.online === true,
        updated_at: Date.now(),
      });
      return new Response("ok");
    }
    // Presence read: GET /presence/<watch_id> on this instance
    // returns {"online": true/false}. A record is only "online"
    // while fresh: if the phone died without a clean close, the
    // record ages out on its own (the phone pings every 25 s).
    if (url.pathname.startsWith("/presence/")) {
      const rec = (await this.state.storage.get("presence")) || {
        online: false,
        updated_at: 0,
      };
      const fresh = rec.online === true &&
        (Date.now() - (rec.updated_at || 0) < PRESENCE_MAX_AGE_MS);
      return new Response(JSON.stringify({ online: fresh }), {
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

  async webSocketMessage(ws, raw) {
    let msg;
    try { msg = JSON.parse(raw); } catch { ws.close(1008, "bad json"); return; }
    if (msg.type === "hello") {
      if (msg.role !== "muse" && msg.role !== "phone") { ws.close(1008, "bad hello"); return; }
      // One "muse" per room (V-G): a second muse would overwrite the
      // first in the role map and hijack its replies. The same socket
      // re-saying hello (heartbeat re-register) is fine. A muse
      // socket silent for over STALE_MUSE_MS is dead (its close never
      // arrived): evict it so a legitimate reconnect is not refused
      // forever; a live muse is never silent that long.
      if (msg.role === "muse" && this.sockets.has("muse") && this.sockets.get("muse") !== ws) {
        const old = this.sockets.get("muse");
        const silentMs = Date.now() - (this.lastSeen.get("muse") || 0);
        if (silentMs > STALE_MUSE_MS) {
          try { old.close(1008, "stale muse evicted"); } catch { /* already gone */ }
          this.sockets.delete("muse");
          this.lastSeen.delete("muse");
        } else {
          ws.send(JSON.stringify({ type: "error", error: "muse already connected" }));
          ws.close(1008, "muse already connected");
          return;
        }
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
      this.lastSeen.set(msg.role, Date.now());
      ws.send(JSON.stringify({ type: "hello-ok" }));
      if (msg.role === "muse") this.sendTo("phone", { type: "peer-online" });
      if (msg.role === "phone") {
        if (this.sockets.has("muse")) {
          ws.send(JSON.stringify({ type: "peer-online" }));
        }
        this.updatePresence(true);
      }
      return;
    }
    if (msg.type === "ping") {
      const role = ws.deserializeAttachment()?.role;
      if (role) {
        this.sockets.set(role, ws);
        this.lastSeen.set(role, Date.now());
      }
      // Heartbeat refreshes the presence record, so a phone that is
      // alive never looks stale.
      if (role === "phone") this.updatePresence(true);
      ws.send(JSON.stringify({ type: "pong" })); return;
    }
    if (msg.type === "blob") {
      const role = ws.deserializeAttachment()?.role;
      if (!role) { ws.close(1008, "no hello"); return; }
      this.sockets.set(role, ws);
      this.lastSeen.set(role, Date.now());
      const other = this.sockets.get(role === "muse" ? "phone" : "muse");
      if (other) other.send(JSON.stringify({ type: "blob", device_id: msg.device_id, data: msg.data }));
      else ws.send(JSON.stringify({ type: "peer-offline" }));
      return;
    }
    ws.close(1008, "unknown type");
  }

  async webSocketClose(ws) {
    const role = ws.deserializeAttachment()?.role;
    if (role && this.sockets.get(role) === ws) {
      this.sockets.delete(role);
      this.lastSeen.delete(role);
      if (role === "muse") this.sendTo("phone", { type: "peer-offline" });
      if (role === "phone") this.updatePresence(false);
    }
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    // Presence check: GET /presence/<watch_id> -> {"online": bool}.
    // No authentication: the answer is just a boolean and the
    // watch_id grants no access. It is routed to the watch room for
    // that id, never to a token room.
    if (url.pathname.startsWith("/presence/")) {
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
    const id = env.RELAY_ROOM.idFromName(deviceId);
    const room = env.RELAY_ROOM.get(id);
    return room.fetch(request);
  },
};
