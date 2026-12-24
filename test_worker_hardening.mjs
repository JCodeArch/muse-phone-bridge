#!/usr/bin/env node
// Testes do endurecimento do Worker (Fase A: F-06, F-16, F-08
// parte Worker), executando cloudflare-worker/src/index.js de
// verdade num harness local com mocks da plataforma (Durable
// Object state/storage, WebSocketPair, namespace). Sem rede, sem
// deploy: prova o código que vai subir, não o que está no ar.
//
// Rodar: node test_worker_hardening.mjs

import worker, { RelayRoom } from "./cloudflare-worker/src/index.js";

let passed = 0;
let failed = 0;
function check(name, ok, extra = "") {
  if (ok) { passed++; console.log("PASS " + name); }
  else { failed++; console.log("FAIL " + name + (extra ? " — " + extra : "")); }
}
const tick = async () => { for (let i = 0; i < 5; i++) await new Promise(setImmediate); };

class FakeWS {
  constructor() { this.sent = []; this.closed = null; this.att = null; }
  send(s) { this.sent.push(JSON.parse(s)); }
  close(code, reason) { this.closed = [code, reason]; }
  serializeAttachment(a) { this.att = a; }
  deserializeAttachment() { return this.att; }
  lastOfType(t) { return [...this.sent].reverse().find((m) => m.type === t); }
  countOfType(t) { return this.sent.filter((m) => m.type === t).length; }
}

globalThis.WebSocketPair = class {
  constructor() { this[0] = new FakeWS(); this[1] = new FakeWS(); }
};

// O Response do Node recusa status 101 (upgrade); o da Cloudflare
// aceita. Shim só no harness: 101 vira objeto simples com .status.
const NativeResponse = globalThis.Response;
globalThis.Response = class extends NativeResponse {
  constructor(body, init = {}) {
    if (init.status === 101) {
      super(null, { status: 200 });
      Object.defineProperty(this, "status", { value: 101 });
      this.webSocket = init.webSocket;
    } else {
      super(body, init);
    }
  }
};

function makeEnv() {
  const rooms = new Map();
  const env = {
    RELAY_ROOM: {
      idFromName: (name) => name,
      get: (name) => {
        if (!rooms.has(name)) {
          const storage = new Map();
          const state = {
            storage: {
              get: async (k) => storage.get(k),
              put: async (k, v) => { storage.set(k, v); },
            },
            getWebSockets: () => [],
            acceptWebSocket(ws) { this.accepted = ws; },
            waitUntil() {},
          };
          const room = new RelayRoom(state, env);
          room.state = state;
          rooms.set(name, room);
        }
        const room = rooms.get(name);
        return { fetch: (req) => room.fetch(req), room };
      },
    },
    rooms,
  };
  return env;
}

// Conecta um socket numa sala pelo fetch público (como o app/cliente).
async function connect(env, deviceId) {
  const res = await worker.fetch(
    new Request("http://relay/?device_id=" + encodeURIComponent(deviceId)),
    env
  );
  const room = env.rooms.get(deviceId);
  return { res, room, ws: room.state.accepted };
}
const hello = (room, ws, role, extra = {}) =>
  room.webSocketMessage(ws, JSON.stringify({ type: "hello", role, ...extra }));
const send = (room, ws, obj) => room.webSocketMessage(ws, JSON.stringify(obj));
async function presence(env, watchId) {
  const res = await worker.fetch(
    new Request("http://relay/presence/" + watchId), env);
  return (await res.json()).online;
}

const WATCH = "257e0c5e-ec7b-4d0d-8cee-849e89f65fcf";
const TOKEN = "tokenteste123";

// ---------- fluxo normal intacto ----------
{
  const env = makeEnv();
  const phone = await connect(env, TOKEN);
  const muse = await connect(env, TOKEN);
  await hello(phone.room, phone.ws, "phone", { watch_id: WATCH });
  check("normal: phone hello-ok", !!phone.ws.lastOfType("hello-ok"));
  await hello(muse.room, muse.ws, "muse");
  check("normal: muse hello-ok", !!muse.ws.lastOfType("hello-ok"));
  check("normal: phone avisado peer-online", !!phone.ws.lastOfType("peer-online"));
  await send(muse.room, muse.ws, { type: "ping" });
  check("normal: ping/pong muse", !!muse.ws.lastOfType("pong"));
  await send(phone.room, phone.ws, { type: "ping" });
  check("normal: ping/pong phone", !!phone.ws.lastOfType("pong"));
  await send(muse.room, muse.ws, { type: "blob", device_id: TOKEN, data: "abc" });
  check("normal: blob muse->phone", phone.ws.lastOfType("blob")?.data === "abc");
  await send(phone.room, phone.ws, { type: "blob", device_id: TOKEN, data: "xyz" });
  check("normal: blob phone->muse", muse.ws.lastOfType("blob")?.data === "xyz");
  await tick();
  check("normal: presença online após hello/ping", (await presence(env, WATCH)) === true);
  // segundo muse: newest wins (2026-12-23), sem espera de stale
  const muse2 = await connect(env, TOKEN);
  await hello(muse2.room, muse2.ws, "muse");
  check("normal: segundo muse entra (newest wins)",
    !!muse2.ws.lastOfType("hello-ok") && !muse2.ws.closed);
  check("normal: muse antigo despejado 1008 muse replaced",
    muse.ws.closed?.[0] === 1008 && muse.ws.closed?.[1] === "muse replaced");
  // phone fecha limpo: presença offline
  await phone.room.webSocketClose(phone.ws);
  await tick();
  check("normal: presença offline após close do phone",
    (await presence(env, WATCH)) === false);
  // blob sem par: peer-offline
  const env2 = makeEnv();
  const solo = await connect(env2, TOKEN);
  await hello(solo.room, solo.ws, "muse");
  await send(solo.room, solo.ws, { type: "blob", device_id: TOKEN, data: "a" });
  check("normal: blob sem par responde peer-offline",
    !!solo.ws.lastOfType("peer-offline"));
}

// ---------- F-06: presença não forjável de fora ----------
{
  const env = makeEnv();
  const phone = await connect(env, TOKEN);
  await hello(phone.room, phone.ws, "phone", { watch_id: WATCH });
  await tick();
  check("F-06: presença online legítima", (await presence(env, WATCH)) === true);
  // A forja reproduzida na revisão: POST interno via device_id=watch:<id>
  const forge = await worker.fetch(new Request(
    "http://relay/internal/presence?device_id=watch:" + WATCH,
    { method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ online: false }) }), env);
  check("F-06: POST /internal/presence externo = 404", forge.status === 404);
  await tick();
  check("F-06: presença intacta após forja offline",
    (await presence(env, WATCH)) === true);
  // Forja no outro sentido, com o header interno chutado
  const forge2 = await worker.fetch(new Request(
    "http://relay/internal/presence?device_id=watch:" + WATCH,
    { method: "POST",
      headers: { "Content-Type": "application/json",
                 "x-muse-bridge-internal": "presence-write" },
      body: JSON.stringify({ online: false }) }), env);
  check("F-06: forja com header chutado = 404", forge2.status === 404);
  // Endereçar a sala watch direto, qualquer caminho
  const direct = await worker.fetch(
    new Request("http://relay/?device_id=watch:" + WATCH), env);
  check("F-06: device_id=watch:* externo = 404", direct.status === 404);
  // POST na rota de leitura
  const post = await worker.fetch(new Request(
    "http://relay/presence/" + WATCH,
    { method: "POST", body: JSON.stringify({ online: false }) }), env);
  check("F-06: POST /presence/<id> = 404", post.status === 404);
  await tick();
  check("F-06: presença segue online", (await presence(env, WATCH)) === true);
  // Direto no DO sem header (tripwire): recusado
  const watchRoom = env.rooms.get("watch:" + WATCH);
  const noHeader = await watchRoom.fetch(new Request(
    "http://internal/internal/presence",
    { method: "POST", body: JSON.stringify({ online: false }) }));
  check("F-06: escrita interna sem header = 404", noHeader.status === 404);
  // E o caminho legítimo continua: ping renova, close derruba
  await phone.room.webSocketClose(phone.ws);
  await tick();
  check("F-06: close legítimo derruba presença",
    (await presence(env, WATCH)) === false);
  const phone2 = await connect(env, TOKEN);
  await hello(phone2.room, phone2.ws, "phone", { watch_id: WATCH });
  await tick();
  check("F-06: hello legítimo volta a online",
    (await presence(env, WATCH)) === true);
}

// ---------- F-16: unicidade do phone, newest wins ----------
{
  const env = makeEnv();
  const muse = await connect(env, TOKEN);
  await hello(muse.room, muse.ws, "muse");
  const p1 = await connect(env, TOKEN);
  await hello(p1.room, p1.ws, "phone", { watch_id: WATCH });
  await tick();
  // Reconectar: novo phone hello com o antigo ainda "vivo" na sala
  const p2 = await connect(env, TOKEN);
  await hello(p2.room, p2.ws, "phone", { watch_id: WATCH });
  check("F-16: novo phone entra sem esperar stale",
    !!p2.ws.lastOfType("hello-ok") && !p2.ws.closed);
  check("F-16: phone antigo despejado 1008 phone replaced",
    p1.ws.closed?.[0] === 1008 && p1.ws.closed?.[1] === "phone replaced");
  await tick();
  check("F-16: presença online com o novo phone",
    (await presence(env, WATCH)) === true);
  // Blob do muse vai só para o phone atual
  await send(muse.room, muse.ws, { type: "blob", device_id: TOKEN, data: "cmd" });
  check("F-16: blob vai para o phone atual",
    p2.ws.lastOfType("blob")?.data === "cmd" && !p1.ws.lastOfType("blob"));
  // Socket despejado não retoma o papel por ping nem por blob
  const pongsBefore = p1.ws.countOfType("pong");
  await send(p1.room, p1.ws, { type: "ping" });
  check("F-16: ping do despejado sem pong (superseded)",
    p1.ws.countOfType("pong") === pongsBefore &&
    p1.ws.closed?.[1] === "superseded");
  await send(p1.room, p1.ws, { type: "blob", device_id: TOKEN, data: "fake" });
  check("F-16: blob do despejado não é entregue",
    muse.ws.lastOfType("blob")?.data !== "fake");
  // Close tardio do despejado não derruba presença nem o papel
  await p1.room.webSocketClose(p1.ws);
  await tick();
  check("F-16: close tardio do despejado não derruba presença",
    (await presence(env, WATCH)) === true);
  await send(p2.room, p2.ws, { type: "ping" });
  check("F-16: phone atual segue com pong", !!p2.ws.lastOfType("pong"));
  // Queda do atual + reconexão legítima
  await p2.room.webSocketClose(p2.ws);
  await tick();
  check("F-16: queda do atual derruba presença",
    (await presence(env, WATCH)) === false);
  const p3 = await connect(env, TOKEN);
  await hello(p3.room, p3.ws, "phone", { watch_id: WATCH });
  await tick();
  check("F-16: reconexão após queda funciona",
    !!p3.ws.lastOfType("hello-ok") && (await presence(env, WATCH)) === true);
}

// ---------- F-08 Worker: tamanho e taxa ----------
{
  const env = makeEnv();
  const phone = await connect(env, TOKEN);
  await hello(phone.room, phone.ws, "phone", { watch_id: WATCH });
  const muse = await connect(env, TOKEN);
  await hello(muse.room, muse.ws, "muse");
  // Maior frame legítimo (~933 KB: entrada de fila de 700 KB
  // cifrada + base64) passa
  const legit = "A".repeat(933_000);
  await send(phone.room, phone.ws, { type: "blob", device_id: TOKEN, data: legit });
  check("F-08: frame legítimo de ~933 KB entregue",
    muse.ws.lastOfType("blob")?.data === legit && !phone.ws.closed);
  // Acima de 1 MiB: fecha 1008, não entrega, par avisado
  const huge = "B".repeat(1_100_000);
  await send(phone.room, phone.ws, { type: "blob", device_id: TOKEN, data: huge });
  check("F-08: frame > 1 MiB fecha 1008 frame too large",
    phone.ws.closed?.[0] === 1008 && phone.ws.closed?.[1] === "frame too large");
  check("F-08: frame gigante não entregue",
    muse.ws.lastOfType("blob")?.data !== huge);
  // Contrato atual preservado: phone que cai não empurra
  // peer-offline para o muse (ele descobre no próximo blob);
  // empurrar quebraria a espera do cliente durante um Reconectar.
  await send(muse.room, muse.ws, { type: "blob", device_id: TOKEN, data: "cmd" });
  check("F-08: muse descobre peer-offline no próximo blob",
    !!muse.ws.lastOfType("peer-offline"));
  await tick();
  check("F-08: presença offline após corte do phone",
    (await presence(env, WATCH)) === false);
  // Blob malformado (data não-string)
  const env2 = makeEnv();
  const m2 = await connect(env2, TOKEN);
  await hello(m2.room, m2.ws, "muse");
  await send(m2.room, m2.ws, { type: "blob", device_id: TOKEN, data: 12345 });
  check("F-08: blob com data não-string fecha bad blob",
    m2.ws.closed?.[1] === "bad blob");
  // Taxa: rajada muito acima do teto fecha o socket; uso normal não
  const env3 = makeEnv();
  const p3 = await connect(env3, TOKEN);
  await hello(p3.room, p3.ws, "phone", { watch_id: WATCH });
  for (let i = 0; i < 100; i++) await send(p3.room, p3.ws, { type: "ping" });
  check("F-08: 100 pings em rajada não cortam (burst legítimo)",
    !p3.ws.closed && p3.ws.countOfType("pong") === 100);
  for (let i = 0; i < 400 && !p3.ws.closed; i++) {
    await send(p3.room, p3.ws, { type: "ping" });
  }
  check("F-08: inundação fecha 1008 rate limit",
    p3.ws.closed?.[0] === 1008 && p3.ws.closed?.[1] === "rate limit",
    "pongs=" + p3.ws.countOfType("pong"));
}

// ---------- assist signal: booleano sem conteúdo na presença ----------
// O app inclui assist_active no hello/ping do phone; o Worker grava
// só o booleano no registro de presença e GET /presence devolve
// {online, assist}. Objetivo/session_id nunca chegam aqui.
async function presenceFull(env, watchId) {
  const res = await worker.fetch(
    new Request("http://relay/presence/" + watchId), env);
  return res.json();
}
{
  const env = makeEnv();
  // Muse não forja: hello/ping do muse com assist_active são ignorados
  const muse = await connect(env, TOKEN);
  await hello(muse.room, muse.ws, "muse", { assist_active: true });
  await send(muse.room, muse.ws, { type: "ping", assist_active: true });
  await tick();
  let p = await presenceFull(env, WATCH);
  check("assist: muse não forja (hello/ping ignorados)",
    p.online === false && p.assist === false, JSON.stringify(p));
  // App antigo: hello/ping sem o campo = assist false, online normal
  const phone = await connect(env, TOKEN);
  await hello(phone.room, phone.ws, "phone", { watch_id: WATCH });
  await tick();
  p = await presenceFull(env, WATCH);
  check("assist: app antigo sem campo = online true, assist false",
    p.online === true && p.assist === false, JSON.stringify(p));
  await send(muse.room, muse.ws, { type: "ping", assist_active: true });
  await tick();
  p = await presenceFull(env, WATCH);
  check("assist: ping do muse não liga assist do phone",
    p.online === true && p.assist === false, JSON.stringify(p));
  // Phone sinaliza no ping (início de sessão) e desliga no ping (fim)
  await send(phone.room, phone.ws, { type: "ping", assist_active: true });
  await tick();
  p = await presenceFull(env, WATCH);
  check("assist: ping do phone liga assist",
    p.online === true && p.assist === true, JSON.stringify(p));
  check("assist: ping com campo extra continua respondendo pong",
    !!phone.ws.lastOfType("pong"));
  await send(phone.room, phone.ws, { type: "ping", assist_active: false });
  await tick();
  p = await presenceFull(env, WATCH);
  check("assist: ping do phone desliga assist",
    p.online === true && p.assist === false, JSON.stringify(p));
  // Não-booleano não liga: só `true` literal
  await send(phone.room, phone.ws, { type: "ping", assist_active: "true" });
  await send(phone.room, phone.ws, { type: "ping", assist_active: 1 });
  await tick();
  p = await presenceFull(env, WATCH);
  check("assist: assist_active não-booleano = false",
    p.assist === false, JSON.stringify(p));
  // Hello do phone já carrega o estado (sessão iniciada offline /
  // reconexão no meio da sessão)
  const env2 = makeEnv();
  const p2 = await connect(env2, TOKEN);
  await hello(p2.room, p2.ws, "phone",
    { watch_id: WATCH, assist_active: true });
  await tick();
  p = await presenceFull(env2, WATCH);
  check("assist: hello do phone liga assist",
    p.online === true && p.assist === true, JSON.stringify(p));
  // Fechar o socket do phone derruba online E assist
  await p2.room.webSocketClose(p2.ws);
  await tick();
  p = await presenceFull(env2, WATCH);
  check("assist: close do phone = online false, assist false",
    p.online === false && p.assist === false, JSON.stringify(p));
  // Superseded não sinaliza em nenhum sentido
  const env3 = makeEnv();
  const oldPhone = await connect(env3, TOKEN);
  await hello(oldPhone.room, oldPhone.ws, "phone",
    { watch_id: WATCH, assist_active: true });
  const newPhone = await connect(env3, TOKEN);
  await hello(newPhone.room, newPhone.ws, "phone",
    { watch_id: WATCH, assist_active: false });
  await tick();
  p = await presenceFull(env3, WATCH);
  check("assist: phone novo (newest wins) define o assist",
    p.online === true && p.assist === false, JSON.stringify(p));
  await send(oldPhone.room, oldPhone.ws, { type: "ping", assist_active: true });
  await tick();
  p = await presenceFull(env3, WATCH);
  check("assist: ping do superseded não liga assist",
    p.assist === false && oldPhone.ws.closed?.[1] === "superseded",
    JSON.stringify(p));
  await send(newPhone.room, newPhone.ws, { type: "ping", assist_active: true });
  await oldPhone.room.webSocketClose(oldPhone.ws);
  await tick();
  p = await presenceFull(env3, WATCH);
  check("assist: close tardio do superseded não derruba assist",
    p.online === true && p.assist === true, JSON.stringify(p));
  // Forja externa continua 404 mesmo pedindo assist
  const forge = await worker.fetch(new Request(
    "http://relay/internal/presence?device_id=watch:" + WATCH,
    { method: "POST", headers: { "Content-Type": "application/json",
        "x-muse-bridge-internal": "presence-write" },
      body: JSON.stringify({ online: true, assist: false }) }), env3);
  await tick();
  p = await presenceFull(env3, WATCH);
  check("assist: forja externa de presença/assist = 404, intacto",
    forge.status === 404 && p.assist === true, JSON.stringify(p));
  // Expiração: registro velho = online false E assist false
  const watchRoom = env3.rooms.get("watch:" + WATCH);
  await watchRoom.state.storage.put("presence",
    { online: true, assist: true, updated_at: Date.now() - 181_000 });
  p = await presenceFull(env3, WATCH);
  check("assist: registro expirado = online false, assist false",
    p.online === false && p.assist === false, JSON.stringify(p));
  // Registro antigo sem campo assist (Worker anterior): assist false
  await watchRoom.state.storage.put("presence",
    { online: true, updated_at: Date.now() });
  p = await presenceFull(env3, WATCH);
  check("assist: registro sem campo assist = assist false",
    p.online === true && p.assist === false, JSON.stringify(p));
  // Phone sem watch_id não cria presença nem assist
  const env4 = makeEnv();
  const anon = await connect(env4, TOKEN);
  await hello(anon.room, anon.ws, "phone", { assist_active: true });
  await tick();
  p = await presenceFull(env4, WATCH);
  check("assist: phone sem watch_id não sinaliza presença",
    p.online === false && p.assist === false, JSON.stringify(p));
}


// ---------- muse fantasma: newest wins (2026-12-23) ----------
// Sintoma: sessões iniciadas no app, mas toda conexão nova do Muse
// recusada com "muse already connected" por minutos. Duas causas:
// processo muse esquecido pingando a cada 25 s (nunca "stale") e
// hibernação restaurando lastSeen=now a cada wake do DO. Correção:
// hello novo de muse despeja o anterior, igual ao phone (F-16).
{
  const env = makeEnv();
  const phone = await connect(env, TOKEN);
  await hello(phone.room, phone.ws, "phone",
    { watch_id: WATCH, assist_active: true });
  const ghost = await connect(env, TOKEN);
  await hello(ghost.room, ghost.ws, "muse");
  // Fantasma vivo: pingando (lastSeen sempre fresco no desenho antigo)
  await send(ghost.room, ghost.ws, { type: "ping" });
  await send(ghost.room, ghost.ws, { type: "ping" });
  const peerOfflineBefore = phone.ws.countOfType("peer-offline");
  const muse = await connect(env, TOKEN);
  await hello(muse.room, muse.ws, "muse");
  check("fantasma: muse novo entra mesmo com fantasma pingando",
    !!muse.ws.lastOfType("hello-ok") && !muse.ws.closed);
  check("fantasma: fantasma despejado 1008 muse replaced",
    ghost.ws.closed?.[0] === 1008 && ghost.ws.closed?.[1] === "muse replaced");
  check("fantasma: phone não recebe peer-offline na troca",
    phone.ws.countOfType("peer-offline") === peerOfflineBefore);
  check("fantasma: phone avisado peer-online do muse novo",
    phone.ws.countOfType("peer-online") >= 2);
  await tick();
  const p = await presenceFull(env, WATCH);
  check("fantasma: presença/assist intactos após a troca",
    p.online === true && p.assist === true, JSON.stringify(p));
  // Blobs fluem só pelo muse atual, nos dois sentidos
  await send(muse.room, muse.ws, { type: "blob", device_id: TOKEN, data: "cmd" });
  check("fantasma: blob do muse novo chega ao phone",
    phone.ws.lastOfType("blob")?.data === "cmd");
  await send(phone.room, phone.ws, { type: "blob", device_id: TOKEN, data: "resp" });
  check("fantasma: resposta do phone vai ao muse novo, não ao fantasma",
    muse.ws.lastOfType("blob")?.data === "resp" &&
    ghost.ws.lastOfType("blob")?.data !== "resp");
  // Fantasma despejado não retoma o papel por ping nem por blob
  const pongsBefore = ghost.ws.countOfType("pong");
  await send(ghost.room, ghost.ws, { type: "ping" });
  check("fantasma: ping do despejado sem pong (superseded)",
    ghost.ws.countOfType("pong") === pongsBefore &&
    ghost.ws.closed?.[1] === "superseded");
  await send(ghost.room, ghost.ws, { type: "blob", device_id: TOKEN, data: "fake" });
  check("fantasma: blob do despejado não é entregue",
    phone.ws.lastOfType("blob")?.data !== "fake");
  // Close tardio do fantasma não derruba o muse atual nem avisa offline
  await ghost.room.webSocketClose(ghost.ws);
  check("fantasma: close tardio não gera peer-offline",
    phone.ws.countOfType("peer-offline") === peerOfflineBefore);
  await send(muse.room, muse.ws, { type: "ping" });
  check("fantasma: muse atual segue com pong", !!muse.ws.lastOfType("pong"));
  // Mesmo socket re-hello (heartbeat re-register) não se despeja
  await hello(muse.room, muse.ws, "muse");
  check("fantasma: re-hello do mesmo socket não despeja a si mesmo",
    !muse.ws.closed && muse.ws.countOfType("hello-ok") === 2);
  // Queda limpa do muse atual avisa peer-offline uma vez
  await muse.room.webSocketClose(muse.ws);
  check("fantasma: queda do muse atual gera peer-offline",
    phone.ws.countOfType("peer-offline") === peerOfflineBefore + 1);
  // Hibernação: DO recriado com sockets restaurados; hello novo
  // despeja o muse restaurado sem depender de relógio de silêncio
  const env2 = makeEnv();
  const ph2 = await connect(env2, TOKEN);
  await hello(ph2.room, ph2.ws, "phone", { watch_id: WATCH });
  const oldMuse = await connect(env2, TOKEN);
  await hello(oldMuse.room, oldMuse.ws, "muse");
  const state2 = {
    storage: ph2.room.state.storage,
    getWebSockets: () => [ph2.ws, oldMuse.ws],
    acceptWebSocket(ws) { this.accepted = ws; },
    waitUntil() {},
  };
  const room2 = new RelayRoom(state2, env2);
  const fresh = new FakeWS();
  await hello(room2, fresh, "muse");
  check("fantasma: após hibernação, muse novo despeja o restaurado",
    !!fresh.lastOfType("hello-ok") &&
    oldMuse.ws.closed?.[1] === "muse replaced");
  await send(room2, fresh, { type: "blob", device_id: TOKEN, data: "pos-hibernacao" });
  check("fantasma: phone restaurado recebe blob do muse novo",
    ph2.ws.lastOfType("blob")?.data === "pos-hibernacao");
  // Celular (re)entrando avisa o muse (2026-12-23): muse esperando
  // no handshake reenvia a troca de chaves na hora, sem polling.
  const env3 = makeEnv();
  const mu3 = await connect(env3, TOKEN);
  await hello(mu3.room, mu3.ws, "muse");
  check("phone-join: muse sozinho não recebe peer-online",
    mu3.ws.countOfType("peer-online") === 0);
  const ph3 = await connect(env3, TOKEN);
  await hello(ph3.room, ph3.ws, "phone", { watch_id: WATCH });
  check("phone-join: muse recebe peer-online quando o phone entra",
    mu3.ws.countOfType("peer-online") === 1);
  check("phone-join: phone recebe peer-online (muse já estava)",
    ph3.ws.countOfType("peer-online") === 1);
  // Phone substituído (reconnect) avisa de novo; o despejado não
  // gera peer-offline para o muse.
  const ph3b = await connect(env3, TOKEN);
  await hello(ph3b.room, ph3b.ws, "phone", { watch_id: WATCH });
  check("phone-join: reconnect do phone avisa peer-online de novo",
    mu3.ws.countOfType("peer-online") === 2 &&
    ph3.ws.closed?.[1] === "phone replaced");
  check("phone-join: despejo do phone velho não avisa peer-offline",
    mu3.ws.countOfType("peer-offline") === 0);
}

// Presenca estrangulada (2026-12-24): ping repetido sem mudanca
// de estado nao escreve; mudanca (assist on) escreve na hora.
{
  const env = makeEnv();
  const ph = await connect(env, TOKEN);
  await hello(ph.room, ph.ws, "phone", { watch_id: WATCH });
  await tick();
  const watchRoom = env.rooms.get("watch:" + WATCH);
  let writes = 0;
  const origPut = watchRoom.state.storage.put;
  watchRoom.state.storage.put = async (k, v) => { writes++; return origPut(k, v); };
  for (let i = 0; i < 5; i++) {
    await send(ph.room, ph.ws, { type: "ping", assist_active: false });
  }
  await tick();
  check("presenca: 5 pings sem mudanca = 0 escritas", writes === 0);
  await send(ph.room, ph.ws, { type: "ping", assist_active: true });
  await tick();
  check("presenca: assist ligou = escreve na hora", writes === 1);
  await send(ph.room, ph.ws, { type: "ping", assist_active: true });
  await tick();
  check("presenca: assist repetido = sem escrita nova", writes === 1);
}

console.log(`\nRESULTADO: ${failed === 0 ? "PASS" : "FAIL"} (${passed}/${passed + failed} checks)`);
process.exit(failed === 0 ? 0 : 1);
