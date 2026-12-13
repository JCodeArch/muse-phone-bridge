#!/usr/bin/env python3
"""Teste do heartbeat + falha rápida do cliente Python (P0-3).

Sobe um Worker falso local (servidor WebSocket mínimo em stdlib,
127.0.0.1, porta efêmera, sem rede externa) que reproduz fielmente
o comportamento de cloudflare-worker/src/index.js que importa aqui:

- hello/hello-ok com um único "muse" por sala; segundo hello muse é
  recusado com frame de erro "muse already connected" + close 1008;
- muse silencioso há mais que o stale é despejado (close 1008
  "stale muse evicted") quando um novo hello muse chega;
- {"type":"ping"} atualiza o lastSeen do papel e responde
  {"type":"pong"} (presença é só do phone e não é modelada);
- blob é roteado para o outro papel; sem o outro papel, responde
  peer-offline; peer-online avisa a entrada do outro papel;
- tipo desconhecido / JSON inválido / blob sem hello: close 1008.

O telefone falso é um cliente WebSocket cru + E2EChannel do próprio
módulo: faz a troca de chaves real e responde "echo" cifrado. O
token é descartável, gerado por cenário, e nunca impresso (as
mensagens de erro são conferidas quanto a isso).

Cenários (ordem de execução: rápidos primeiro, prova central por
último):
  e) close() para a thread de heartbeat, é idempotente, e send/recv
     após o fechamento levantam RelayClosedError;
  d) semântica legada: com pongs fluindo e nenhum blob, recv_obj
     levanta WebSocketTimeoutException na janela do connect, e a
     conexão continua utilizável depois;
  c) half-open: Worker para de responder pong (silêncio total) e o
     cliente detecta pelo inbound_timeout, com socket fechado;
  b) sem heartbeat, cliente silencioso além do stale é despejado no
     segundo hello e o recv levanta RelayClosedError rápido, com
     código/razão — não loop silencioso até o timeout legado;
  f) queda abrupta do socket (TCP sem frame de close) durante o
     recv: RelayClosedError rápido, sem loop silencioso;
  a) prova central em tempo real de produção: ping 25 s / inbound
     75 s contra stale de 60 s por mais de 65 s em espera; o segundo
     hello é recusado ("muse already connected"), provando que o
     primeiro não foi despejado, e ele ainda troca blob cifrado.

Uso: /tmp/bridge-venv/bin/python test_relay_heartbeat.py
(saída 0 = passou; duração total ~80 s, dominada pelo cenário a).
"""
import base64
import hashlib
import json
import secrets
import socket
import struct
import sys
import threading
import time
import urllib.parse

import websocket

from muse_relay_e2e import (E2EChannel, PeerOfflineError,
                            RelayClosedError, RelayConnection, auth_key,
                            b64d, b64e)

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
OP_CONT, OP_TEXT, OP_BINARY = 0, 1, 2
OP_CLOSE, OP_PING, OP_PONG = 8, 9, 10

_TOKENS = []  # só para scrub de mensagens; nunca impressos


def scrub(text):
    for token in _TOKENS:
        text = text.replace(token, "<token>")
    return text


def novo_token():
    token = secrets.token_hex(16)
    _TOKENS.append(token)
    return token


# ---------------------------------------------------------------------
# Worker falso
# ---------------------------------------------------------------------

class _Conn:
    """Uma conexão aceita pelo Worker falso."""

    def __init__(self, sock):
        self.sock = sock
        self.buf = bytearray()
        self.role = None
        self.room_id = None
        self.send_lock = threading.Lock()
        self.closed = False

    def read_exact(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("eof")
            self.buf.extend(chunk)
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out

    def send_frame(self, opcode, payload=b""):
        if isinstance(payload, str):
            payload = payload.encode()
        header = bytes([0x80 | opcode])
        if len(payload) < 126:
            header += bytes([len(payload)])
        elif len(payload) < 65536:
            header += bytes([126]) + struct.pack(">H", len(payload))
        else:
            header += bytes([127]) + struct.pack(">Q", len(payload))
        with self.send_lock:
            if self.closed:
                return
            self.sock.sendall(header + payload)

    def send_obj(self, obj):
        self.send_frame(OP_TEXT, json.dumps(obj))

    def drop(self):
        """Queda abrupta: fecha o TCP sem frame de close."""
        with self.send_lock:
            self.closed = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    def close(self, code=1000, reason=""):
        with self.send_lock:
            if self.closed:
                return
            self.closed = True
            try:
                payload = struct.pack(">H", code) + reason.encode()
                header = bytes([0x80 | OP_CLOSE, len(payload)])
                self.sock.sendall(header + payload)
            except OSError:
                pass
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


class FakeWorker:
    """Réplica mínima e fiel do RelayRoom para os testes."""

    def __init__(self, stale_ms=60_000):
        self.stale_s = stale_ms / 1000.0
        self.mute_pong = False  # cenário c: silêncio total p/ o muse
        self.lock = threading.Lock()
        self.rooms = {}  # device_id -> {"sockets": {}, "last_seen": {}}
        self.conns = set()
        self.listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.listener.setsockopt(socket.SOL_SOCKET,
                                 socket.SO_REUSEADDR, 1)
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen(16)
        self.port = self.listener.getsockname()[1]
        self._accept_thread = threading.Thread(
            target=self._accept_loop, name="fake-worker-accept",
            daemon=True)
        self._accept_thread.start()

    def url(self, token):
        return "ws://127.0.0.1:%d/?device_id=%s" % (self.port, token)

    def shutdown(self):
        try:
            self.listener.close()
        except OSError:
            pass
        with self.lock:
            conns = list(self.conns)
        for conn in conns:
            conn.close(1001, "test over")

    def has_muse(self, token):
        with self.lock:
            room = self.rooms.get(token) or {}
            return "muse" in room.get("sockets", {})

    def drop_muse(self, token):
        with self.lock:
            room = self.rooms.get(token) or {}
            conn = room.get("sockets", {}).get("muse")
        if conn is not None:
            conn.drop()

    def muse_last_seen_age(self, token):
        with self.lock:
            room = self.rooms.get(token) or {}
            seen = room.get("last_seen", {}).get("muse")
        return None if seen is None else time.monotonic() - seen

    # -- transporte ----------------------------------------------------

    def _accept_loop(self):
        while True:
            try:
                sock, _ = self.listener.accept()
            except OSError:
                return
            conn = _Conn(sock)
            with self.lock:
                self.conns.add(conn)
            threading.Thread(target=self._handle, args=(conn,),
                             name="fake-worker-conn", daemon=True).start()

    def _handshake(self, conn):
        while b"\r\n\r\n" not in conn.buf:
            chunk = conn.sock.recv(65536)
            if not chunk:
                raise ConnectionError("eof no handshake")
            conn.buf.extend(chunk)
        head, _, rest = bytes(conn.buf).partition(b"\r\n\r\n")
        conn.buf = bytearray(rest)
        lines = head.decode("iso-8859-1").split("\r\n")
        path = lines[0].split(" ")[1]
        headers = {}
        for line in lines[1:]:
            if ":" in line:
                key, value = line.split(":", 1)
                headers[key.strip().lower()] = value.strip()
        query = urllib.parse.parse_qs(urllib.parse.urlparse(path).query)
        conn.room_id = (query.get("device_id") or [""])[0]
        accept = base64.b64encode(hashlib.sha1(
            (headers["sec-websocket-key"] + WS_GUID).encode()
        ).digest()).decode()
        conn.sock.sendall((
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            "Sec-WebSocket-Accept: %s\r\n\r\n" % accept).encode())

    def _read_frame(self, conn):
        """Retorna (opcode, payload) de uma mensagem completa."""
        payload = b""
        msg_opcode = None
        while True:
            b0, b1 = conn.read_exact(2)
            fin = bool(b0 & 0x80)
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack(">H", conn.read_exact(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", conn.read_exact(8))[0]
            mask = conn.read_exact(4) if masked else None
            data = conn.read_exact(length) if length else b""
            if mask:
                data = bytes(c ^ mask[i % 4] for i, c in enumerate(data))
            if opcode in (OP_CLOSE, OP_PING, OP_PONG):
                return opcode, data
            if msg_opcode is None:
                msg_opcode = opcode
            payload += data
            if fin:
                return msg_opcode, payload

    # -- lógica do RelayRoom -------------------------------------------

    def _room(self, room_id):
        return self.rooms.setdefault(room_id,
                                     {"sockets": {}, "last_seen": {}})

    def _send_to(self, room, role, obj):
        conn = room["sockets"].get(role)
        if conn is not None:
            try:
                conn.send_obj(obj)
            except OSError:
                pass

    def _handle(self, conn):
        try:
            self._handshake(conn)
            while True:
                opcode, payload = self._read_frame(conn)
                if opcode == OP_CLOSE:
                    conn.close(1000, "")
                    return
                if opcode == OP_PING:
                    conn.send_frame(OP_PONG, payload)
                    continue
                if opcode == OP_PONG:
                    continue
                if not self._on_message(conn, payload):
                    return
        except (ConnectionError, OSError):
            pass
        finally:
            self._cleanup(conn)
            with self.lock:
                self.conns.discard(conn)
            conn.close(1001, "")

    def _cleanup(self, conn):
        # Espelha webSocketClose: só remove se o socket da sala ainda
        # for este; muse que sai avisa o phone (peer-offline).
        with self.lock:
            room = self.rooms.get(conn.room_id)
            if (room and conn.role
                    and room["sockets"].get(conn.role) is conn):
                del room["sockets"][conn.role]
                room["last_seen"].pop(conn.role, None)
                if conn.role == "muse":
                    self._send_to(room, "phone",
                                  {"type": "peer-offline"})

    def _on_message(self, conn, payload):
        """False = encerrar esta conexão."""
        try:
            msg = json.loads(payload)
        except Exception:
            conn.close(1008, "bad json")
            return False
        tipo = msg.get("type") if isinstance(msg, dict) else None
        now = time.monotonic()
        with self.lock:
            room = self._room(conn.room_id)
            if tipo == "hello":
                role = msg.get("role")
                if role not in ("muse", "phone"):
                    conn.close(1008, "bad hello")
                    return False
                if (role == "muse" and "muse" in room["sockets"]
                        and room["sockets"]["muse"] is not conn):
                    silent = now - room["last_seen"].get("muse", 0)
                    if silent > self.stale_s:
                        room["sockets"]["muse"].close(
                            1008, "stale muse evicted")
                        del room["sockets"]["muse"]
                        room["last_seen"].pop("muse", None)
                    else:
                        conn.send_obj({"type": "error",
                                       "error": "muse already connected"})
                        conn.close(1008, "muse already connected")
                        return False
                conn.role = role
                room["sockets"][role] = conn
                room["last_seen"][role] = now
                conn.send_obj({"type": "hello-ok"})
                if role == "muse":
                    self._send_to(room, "phone", {"type": "peer-online"})
                if role == "phone" and "muse" in room["sockets"]:
                    conn.send_obj({"type": "peer-online"})
                return True
            if tipo == "ping":
                if conn.role:
                    room["sockets"][conn.role] = conn
                    room["last_seen"][conn.role] = now
                if not (self.mute_pong and conn.role == "muse"):
                    conn.send_obj({"type": "pong"})
                return True
            if tipo == "blob":
                if not conn.role:
                    conn.close(1008, "no hello")
                    return False
                room["sockets"][conn.role] = conn
                room["last_seen"][conn.role] = now
                other_role = "phone" if conn.role == "muse" else "muse"
                other = room["sockets"].get(other_role)
                if other is not None:
                    other.send_obj({"type": "blob",
                                    "device_id": msg.get("device_id"),
                                    "data": msg.get("data")})
                else:
                    conn.send_obj({"type": "peer-offline"})
                return True
            conn.close(1008, "unknown type")
            return False


# ---------------------------------------------------------------------
# Telefone falso
# ---------------------------------------------------------------------

class FakePhone:
    """Cliente cru + E2EChannel: troca de chaves real, echo cifrado."""

    def __init__(self, worker, token):
        self.token = token
        self.e2e = E2EChannel("phone")
        self.send_lock = threading.Lock()
        self.stop_event = threading.Event()
        self.ws = websocket.create_connection(worker.url(token),
                                              timeout=5)
        self.ws.send(json.dumps({"type": "hello", "role": "phone",
                                 "device_id": token}))
        hello = json.loads(self.ws.recv())
        assert hello.get("type") == "hello-ok", hello
        self.ws.settimeout(0.5)
        self.thread = threading.Thread(target=self._loop,
                                       name="fake-phone", daemon=True)
        self.thread.start()

    def _send_blob(self, data_bytes):
        with self.send_lock:
            self.ws.send(json.dumps(
                {"type": "blob", "device_id": self.token,
                 "data": b64e(data_bytes)}))

    def send_encrypted(self, obj):
        self._send_blob(self.e2e.encrypt(json.dumps(obj)))

    def _loop(self):
        while not self.stop_event.is_set():
            try:
                raw = self.ws.recv()
            except websocket.WebSocketTimeoutException:
                continue
            except Exception:
                return
            if not raw:
                return
            try:
                msg = json.loads(raw)
            except Exception:
                continue
            if msg.get("type") != "blob":
                continue
            data = b64d(msg["data"])
            try:
                plain = json.loads(data.decode())
            except Exception:
                plain = None
            if isinstance(plain, dict) \
                    and plain.get("type") == "key-exchange":
                if self.e2e.complete_key_exchange(
                        plain, auth_key(self.token)):
                    ke = self.e2e.key_exchange_message(
                        auth_key(self.token), "phone")
                    self._send_blob(json.dumps(ke).encode())
                continue
            inner = self.e2e.decrypt(data)
            if inner is None:
                continue
            obj = json.loads(inner)
            if obj.get("cmd") == "echo":
                self.send_encrypted({"cmd": "echo-reply",
                                     "n": obj.get("n")})

    def stop(self):
        self.stop_event.set()
        try:
            self.ws.close()
        except Exception:
            pass
        self.thread.join(timeout=2)


# ---------------------------------------------------------------------
# Cenários
# ---------------------------------------------------------------------

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append(bool(cond))
    print("%s %s%s" % ("PASS" if cond else "FAIL", name,
                       (" — " + scrub(detail)) if detail else ""),
          flush=True)
    return bool(cond)


def raw_hello(worker, token):
    """Segundo hello muse cru; retorna (ws, primeiro frame)."""
    ws = websocket.create_connection(worker.url(token), timeout=5)
    ws.send(json.dumps({"type": "hello", "role": "muse",
                        "device_id": token}))
    return ws, json.loads(ws.recv())


def cenario_e():
    print("\n== e) close() para o heartbeat, idempotente ==", flush=True)
    worker = FakeWorker()
    token = novo_token()
    phone = FakePhone(worker, token)
    conn = RelayConnection(token, ping_interval_s=0.5,
                           inbound_timeout_s=10.0, url=worker.url(token))
    try:
        conn.connect(timeout=10)
        thread = conn._heartbeat_thread
        check("e. heartbeat rodando após connect",
              thread is not None and thread.is_alive())
        t0 = time.monotonic()
        conn.close()
        elapsed = time.monotonic() - t0
        check("e. close() para a thread de heartbeat (sem vazamento)",
              not thread.is_alive(), "close levou %.2f s" % elapsed)
        conn.close()
        check("e. close() idempotente (2ª chamada sem erro)", True)
        try:
            conn.send({"cmd": "echo", "n": 1})
            check("e. send() após close levanta RelayClosedError", False,
                  "não levantou")
        except RelayClosedError as exc:
            check("e. send() após close levanta RelayClosedError",
                  token not in str(exc), str(exc))
        t0 = time.monotonic()
        try:
            conn.recv_obj()
            check("e. recv_obj() após close levanta RelayClosedError",
                  False, "não levantou")
        except RelayClosedError as exc:
            check("e. recv_obj() após close levanta RelayClosedError",
                  time.monotonic() - t0 < 1.0, str(exc))
        check("e. RelayClosedError é PeerOfflineError (assist/organize)",
              issubclass(RelayClosedError, PeerOfflineError))
        check("e. RelayClosedError é WebSocketException (batch upload)",
              issubclass(RelayClosedError, websocket.WebSocketException))
    finally:
        conn.close()
        phone.stop()
        worker.shutdown()


def cenario_d():
    print("\n== d) semântica legada com pongs fluindo ==", flush=True)
    worker = FakeWorker()
    token = novo_token()
    phone = FakePhone(worker, token)
    conn = RelayConnection(token, ping_interval_s=0.5,
                           inbound_timeout_s=10.0, url=worker.url(token))
    try:
        conn.connect(timeout=3)  # janela legada de 3 s
        t0 = time.monotonic()
        try:
            conn.recv_obj()
            check("d. recv_obj sem blob levanta timeout legado", False,
                  "não levantou")
        except RelayClosedError as exc:
            check("d. recv_obj sem blob levanta timeout legado", False,
                  "levantou RelayClosedError: %s" % exc)
        except websocket.WebSocketTimeoutException:
            elapsed = time.monotonic() - t0
            check("d. WebSocketTimeoutException na janela do connect "
                  "mesmo com pong a cada 0,5 s",
                  2.7 <= elapsed <= 5.0, "%.2f s" % elapsed)
        phone.send_encrypted({"cmd": "notify", "n": 7})
        obj = conn.recv_obj()
        check("d. conexão continua utilizável após o timeout legado",
              obj == {"cmd": "notify", "n": 7}, "recebido=%r" % (obj,))
    finally:
        conn.close()
        phone.stop()
        worker.shutdown()


def cenario_c():
    print("\n== c) half-open: silêncio total do relay ==", flush=True)
    worker = FakeWorker()
    token = novo_token()
    phone = FakePhone(worker, token)
    conn = RelayConnection(token, ping_interval_s=0.5,
                           inbound_timeout_s=3.0, url=worker.url(token))
    try:
        conn.connect(timeout=30)
        worker.mute_pong = True  # relay para de responder: silêncio
        t0 = time.monotonic()
        try:
            conn.recv_obj()
            check("c. silêncio detectado por inbound_timeout", False,
                  "não levantou")
        except RelayClosedError as exc:
            elapsed = time.monotonic() - t0
            check("c. RelayClosedError por silêncio dentro da margem",
                  2.4 <= elapsed <= 6.0 and token not in str(exc),
                  "%.2f s; %s" % (elapsed, exc))
        conn.close()
        check("c. heartbeat parado após a morte",
              not conn._heartbeat_thread.is_alive())
        deadline = time.monotonic() + 3
        while worker.has_muse(token) and time.monotonic() < deadline:
            time.sleep(0.05)
        check("c. socket fechado (Worker falso viu o muse sair)",
              not worker.has_muse(token))
    finally:
        conn.close()
        phone.stop()
        worker.shutdown()


def cenario_b():
    print("\n== b) sem heartbeat: despejo por stale ==", flush=True)
    worker = FakeWorker(stale_ms=3_000)
    token = novo_token()
    phone = FakePhone(worker, token)
    conn = RelayConnection(token, ping_interval_s=None,
                           inbound_timeout_s=60.0, url=worker.url(token))
    try:
        conn.connect(timeout=30)  # janela legada de 30 s
        resultado = {}

        def espera():
            try:
                conn.recv_obj()
                resultado["exc"] = None
            except BaseException as exc:  # noqa: BLE001 - teste
                resultado["exc"] = exc
            resultado["quando"] = time.monotonic()

        thread = threading.Thread(target=espera, daemon=True)
        thread.start()
        time.sleep(4.2)  # silêncio além do stale de 3 s
        t0 = time.monotonic()
        raw, hello = raw_hello(worker, token)
        check("b. segundo hello aceito após despejar o silencioso",
              hello.get("type") == "hello-ok", "frame=%r" % (hello,))
        thread.join(timeout=5)
        exc = resultado.get("exc")
        latencia = resultado.get("quando", t0) - t0
        check("b. recv do despejado levanta RelayClosedError rápido "
              "(bem abaixo dos 30 s legados)",
              isinstance(exc, RelayClosedError) and latencia < 2.0,
              "latência %.2f s; exc=%r" % (latencia, exc))
        check("b. mensagem traz código/razão do despejo, sem token",
              exc is not None and "1008" in str(exc)
              and "stale muse evicted" in str(exc)
              and token not in str(exc),
              str(exc))
        raw.close()
    finally:
        conn.close()
        phone.stop()
        worker.shutdown()


def cenario_f():
    print("\n== f) queda abrupta do socket durante o recv ==",
          flush=True)
    worker = FakeWorker()
    token = novo_token()
    phone = FakePhone(worker, token)
    conn = RelayConnection(token, ping_interval_s=0.5,
                           inbound_timeout_s=30.0, url=worker.url(token))
    try:
        conn.connect(timeout=30)
        resultado = {}

        def espera():
            try:
                conn.recv_obj()
                resultado["exc"] = None
            except BaseException as exc:  # noqa: BLE001 - teste
                resultado["exc"] = exc
            resultado["quando"] = time.monotonic()

        thread = threading.Thread(target=espera, daemon=True)
        thread.start()
        time.sleep(0.3)
        t0 = time.monotonic()
        worker.drop_muse(token)
        thread.join(timeout=5)
        exc = resultado.get("exc")
        latencia = resultado.get("quando", t0) - t0
        check("f. queda abrupta levanta RelayClosedError rápido",
              isinstance(exc, RelayClosedError) and latencia < 3.0
              and token not in str(exc),
              "latência %.2f s; %s" % (latencia, exc))
    finally:
        conn.close()
        phone.stop()
        worker.shutdown()


def cenario_a():
    print("\n== a) prova central: produção (ping 25 s) x stale 60 s, "
          "espera > 65 s ==", flush=True)
    worker = FakeWorker(stale_ms=60_000)
    token = novo_token()
    phone = FakePhone(worker, token)
    # Defaults de produção: ping_interval_s=25, inbound_timeout_s=75.
    conn = RelayConnection(token, url=worker.url(token))
    try:
        check("a. defaults de produção (ping 25 s, inbound 75 s)",
              conn.ping_interval_s == 25.0
              and conn.inbound_timeout_s == 75.0)
        conn.connect(timeout=30)
        t0 = time.monotonic()

        def avisa_depois():
            time.sleep(66)
            phone.send_encrypted({"cmd": "still-alive"})

        threading.Thread(target=avisa_depois, daemon=True).start()
        timeouts = 0
        while True:
            try:
                obj = conn.recv_obj()
                break
            except websocket.WebSocketTimeoutException:
                timeouts += 1  # janela legada; chamador re-checaria
        elapsed = time.monotonic() - t0
        check("a. cliente em espera sobreviveu > 65 s (stale 60 s) e "
              "recebeu o blob cifrado",
              elapsed >= 65.5 and obj == {"cmd": "still-alive"},
              "%.1f s de espera, %d timeouts legados no caminho"
              % (elapsed, timeouts))
        age = worker.muse_last_seen_age(token)
        check("a. lastSeen do muse fresco no Worker (heartbeat pingou)",
              age is not None and age < 30.0,
              "idade do lastSeen %.1f s" % (age or -1))
        raw, frame = raw_hello(worker, token)
        check("a. segundo hello recusado: primeiro NÃO foi despejado",
              frame.get("type") == "error"
              and frame.get("error") == "muse already connected",
              "frame=%r" % (frame,))
        raw.close()
        conn.send({"cmd": "echo", "n": 42})
        obj = conn.recv_obj()
        check("a. primeiro cliente ainda troca blob cifrado (echo)",
              obj == {"cmd": "echo-reply", "n": 42},
              "recebido=%r" % (obj,))
    finally:
        conn.close()
        phone.stop()
        worker.shutdown()


def main():
    inicio = time.monotonic()
    for cenario in (cenario_e, cenario_d, cenario_c, cenario_b,
                    cenario_f, cenario_a):
        try:
            cenario()
        except BaseException as exc:  # noqa: BLE001 - teste
            check("%s sem exceção inesperada" % cenario.__name__, False,
                  "%s: %s" % (type(exc).__name__, scrub(str(exc))))
    total = time.monotonic() - inicio
    ok = all(RESULTS) and bool(RESULTS)
    print("\nRESULTADO: %s (%d/%d checks, %.1f s no total)"
          % ("PASS" if ok else "FAIL", sum(RESULTS), len(RESULTS),
             total), flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
