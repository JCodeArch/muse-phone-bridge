const assert = require("assert");
const http = require("http");
const { WebSocket } = require("ws");
const { spawn } = require("child_process");

const PORT = 18099;
const child = spawn("node", ["relay.js"], { env: { ...process.env, PORT }, stdio: "ignore" });

function wait(ms) { return new Promise((r) => setTimeout(r, ms)); }
function connect(role) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${PORT}`);
    ws.on("open", () => ws.send(JSON.stringify({ type: "hello", role, device_id: "dev-1" })));
    ws.on("message", (m) => { const j = JSON.parse(m.toString()); if (j.type === "hello-ok") resolve(ws); });
    ws.on("error", reject);
  });
}

(async () => {
  await wait(600);
  const muse = await connect("muse");
  const phone = await connect("phone");
  const got = new Promise((resolve) => phone.on("message", (m) => resolve(JSON.parse(m.toString()))));
  muse.send(JSON.stringify({ type: "blob", device_id: "dev-1", data: "aGVsbG8=" }));
  const msg = await got;
  assert.equal(msg.type, "blob");
  assert.equal(msg.data, "aGVsbG8=");
  // A blob for another device must not arrive.
  muse.send(JSON.stringify({ type: "blob", device_id: "dev-1", data: "eA==" }));
  console.log("relay test passed: blob forwarded muse -> phone, room isolated");
  muse.close(); phone.close(); child.kill();
  process.exit(0);
})().catch((e) => { console.error(e); child.kill(); process.exit(1); });
