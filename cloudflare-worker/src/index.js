// Muse Bridge relay on Cloudflare Workers (Durable Objects).
// One Durable Object per device_id room. It only forwards opaque,
// end-to-end encrypted blobs between Muse and one paired phone.
// It never reads file names, paths or contents, and never stores
// files. No card is needed on Cloudflare's free tier.
//
// Security: a room accepts at most ONE "muse" peer at a time. A
// second hello with role "muse" is rejected (V-G): without this, a
// second muse would overwrite the first in the role map and start
// receiving its replies. Note the stale-socket caveat: if the first
// muse's socket died without a clean close, the room still holds it
// until the close is delivered; a legitimate reconnect may be
// rejected once and should retry (the Muse scripts already do).
//
// Deploy: wrangler deploy   (or connect the repo in the dashboard)

export class RelayRoom {
  constructor(state) {
    this.state = state;
    this.sockets = new Map(); // role -> WebSocket
    // After hibernation the DO instance is recreated but its sockets
    // survive: restore the role map from the persisted attachments,
    // otherwise a peer that connected earlier looks "offline".
    for (const ws of this.state.getWebSockets()) {
      const role = ws.deserializeAttachment()?.role;
      if (role) this.sockets.set(role, ws);
    }
  }

  async fetch(request) {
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
      // re-saying hello (heartbeat re-register) is fine.
      if (msg.role === "muse" && this.sockets.has("muse") && this.sockets.get("muse") !== ws) {
        ws.send(JSON.stringify({ type: "error", error: "muse already connected" }));
        ws.close(1008, "muse already connected");
        return;
      }
      ws.serializeAttachment({ role: msg.role });
      this.sockets.set(msg.role, ws);
      ws.send(JSON.stringify({ type: "hello-ok" }));
      if (msg.role === "muse") this.sendTo("phone", { type: "peer-online" });
      if (msg.role === "phone" && this.sockets.has("muse")) {
        ws.send(JSON.stringify({ type: "peer-online" }));
      }
      return;
    }
    if (msg.type === "ping") {
      const role = ws.deserializeAttachment()?.role;
      if (role) this.sockets.set(role, ws);
      ws.send(JSON.stringify({ type: "pong" })); return;
    }
    if (msg.type === "blob") {
      const role = ws.deserializeAttachment()?.role;
      if (!role) { ws.close(1008, "no hello"); return; }
      this.sockets.set(role, ws);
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
      if (role === "muse") this.sendTo("phone", { type: "peer-offline" });
    }
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const deviceId = url.searchParams.get("device_id");
    if (!deviceId) return new Response("muse-bridge-relay ok\n");
    const id = env.RELAY_ROOM.idFromName(deviceId);
    const room = env.RELAY_ROOM.get(id);
    return room.fetch(request);
  },
};
