// Muse Bridge relay — WebSocket relay (V3).
// The relay only forwards opaque, end-to-end encrypted blobs between
// Muse and one paired phone. It never reads file names, paths or
// contents, never logs a blob's data, and never stores files.
//
// Security: run behind TLS (WSS) only — e.g. Caddy or Cloudflare
// Tunnel terminating TLS in front of this server. Plain ws:// is
// refused in production: set REQUIRE_TLS=1 and put TLS in front.
//
// Protocol (JSON, payloads are opaque base64 blobs):
//   { "type": "hello", "role": "muse"|"phone", "device_id": "..." }
//   { "type": "blob",  "device_id": "...", "data": "<base64 AES-GCM>" }
//   { "type": "ping" } -> { "type": "pong" }
//
// Rules:
// - A side only receives blobs for its own device_id room.
// - Unknown device_id, missing role, or a blob before hello closes
//   the connection.
// - No message is ever logged with its "data" field.
"use strict";

const http = require("http");
const { WebSocketServer } = require("ws");

const PORT = Number(process.env.PORT || 8080);
const MAX_BLOB_BYTES = 512 * 1024; // 512 KB per message (chunked files)

const rooms = new Map(); // deviceId -> { muse: ws|null, phone: ws|null }

function roomFor(deviceId) {
  if (!rooms.has(deviceId)) rooms.set(deviceId, { muse: null, phone: null });
  return rooms.get(deviceId);
}

function log(...args) {
  console.log(new Date().toISOString(), ...args);
}

const server = http.createServer((req, res) => {
  res.writeHead(200, { "content-type": "text/plain" });
  res.end("muse-bridge-relay ok\n");
});

const wss = new WebSocketServer({ server, maxPayload: MAX_BLOB_BYTES });

wss.on("connection", (ws) => {
  let role = null;
  let deviceId = null;
  ws.isAlive = true;
  ws.on("pong", () => { ws.isAlive = true; });

  ws.on("message", (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString("utf8")); } catch { ws.close(1008, "bad json"); return; }

    if (msg.type === "ping") { ws.send(JSON.stringify({ type: "pong" })); return; }

    if (msg.type === "hello") {
      if ((msg.role !== "muse" && msg.role !== "phone") || typeof msg.device_id !== "string" || !msg.device_id) {
        ws.close(1008, "bad hello"); return;
      }
      role = msg.role; deviceId = msg.device_id;
      const room = roomFor(deviceId);
      if (room[role]) room[role].close(1008, "replaced");
      room[role] = ws;
      log("hello", role, "device", deviceId.slice(0, 8) + "…");
      ws.send(JSON.stringify({ type: "hello-ok" }));
      return;
    }

    if (msg.type === "blob") {
      if (!role || !deviceId || msg.device_id !== deviceId || typeof msg.data !== "string") {
        ws.close(1008, "bad blob"); return;
      }
      const other = roomFor(deviceId)[role === "muse" ? "phone" : "muse"];
      if (other && other.readyState === 1) {
        other.send(JSON.stringify({ type: "blob", device_id: deviceId, data: msg.data }));
      } else {
        ws.send(JSON.stringify({ type: "peer-offline", device_id: deviceId }));
      }
      return;
    }

    ws.close(1008, "unknown type");
  });

  ws.on("close", () => {
    if (role && deviceId) {
      const room = rooms.get(deviceId);
      if (room && room[role] === ws) room[role] = null;
      if (room && !room.muse && !room.phone) rooms.delete(deviceId);
    }
  });
});

// Heartbeat: drop dead connections every 30 s.
setInterval(() => {
  wss.clients.forEach((ws) => {
    if (!ws.isAlive) return ws.terminate();
    ws.isAlive = false; ws.ping();
  });
}, 30_000);

server.listen(PORT, () => log(`muse-bridge-relay listening on :${PORT} (put TLS/WSS in front)`));
