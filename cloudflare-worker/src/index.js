// Muse Bridge relay on Cloudflare Workers (Durable Objects).
// One Durable Object per device_id room. It only forwards opaque,
// end-to-end encrypted blobs between Muse and one paired phone.
// It never reads file names, paths or contents, and never stores
// files. No card is needed on Cloudflare's free tier.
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

  async webSocketMessage(ws, raw) {
    let msg;
    try { msg = JSON.parse(raw); } catch { ws.close(1008, "bad json"); return; }
    if (msg.type === "hello") {
      if (msg.role !== "muse" && msg.role !== "phone") { ws.close(1008, "bad hello"); return; }
      ws.serializeAttachment({ role: msg.role });
      this.sockets.set(msg.role, ws);
      ws.send(JSON.stringify({ type: "hello-ok" }));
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
    if (role && this.sockets.get(role) === ws) this.sockets.delete(role);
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
