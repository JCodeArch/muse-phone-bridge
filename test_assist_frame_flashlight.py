#!/usr/bin/env python3
"""Pedidos de 2026-12-14 (teste real de assistência na #219):

1. Indicador de controle: moldura animada ao redor da tela +
   notificação, em vez da mensagem/banner sobre a tela. PARAR
   continua a um toque de qualquer tela (pílula mínima), moldura
   não intercepta toques, sem permissão nova (overlay de
   acessibilidade, como o banner já era).
2. Comandos diretos em vez de menus restritos: lanterna
   liga/desliga/alterna/estado via CameraManager.setTorchMode,
   registro fechado default-deny, mesmo envelope assinado.
   Seq: processo novo do cliente não toma replayed_seq
   (next_seq no assist-start/respostas, anti-replay intacto).
3. Status honesto do Reconectar: detalhe persistente distingue
   "conectado ao servidor, aguardando o Muse" de "tentando
   reconectar" (não só toast).

Teste de fonte + comportamento do cliente Python (Kotlin não
compila na VM; aparelho decide o resto — checklist §13).
"""
import io
import pathlib
import sys
from contextlib import redirect_stdout

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


FRAME = read("AssistControlFrame.kt")
BANNER = read("AssistBanner.kt")
SERVICE = read("MuseAssistService.kt")
RELAY = read("RelayService.kt")
DIRECT = read("AssistDirectActions.kt")
SESSION = read("AssistSession.kt")
STATE = read("ConnectionState.kt")
MAIN = read("MainActivity.kt")
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
INSTR = (ROOT / "app/src/main/assets/muse_instructions.txt").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# 1. Moldura animada, sem banner, sem permissão nova
check("AssistBanner removido e AssistControlFrame existe",
      not BANNER and bool(FRAME))
check("moldura usa TYPE_ACCESSIBILITY_OVERLAY (sem SYSTEM_ALERT_WINDOW)",
      "TYPE_ACCESSIBILITY_OVERLAY" in FRAME
      and "SYSTEM_ALERT_WINDOW" not in MANIFEST
      and "TYPE_APPLICATION_OVERLAY" not in FRAME)
check("moldura não intercepta toques (FLAG_NOT_TOUCHABLE)",
      "FLAG_NOT_TOUCHABLE" in FRAME)
check("moldura animada (animador cancelado ao esconder)",
      "ObjectAnimator" in FRAME and "cancel()" in FRAME
      and "fun hide()" in FRAME)
check("pílula PARAR tocável chama onStop (um toque, qualquer tela)",
      "PARAR" in FRAME and "onStop()" in FRAME
      and "setOnClickListener" in FRAME)
check("serviço mostra/esconde moldura com a sessão e no onDestroy",
      "controlFrame.show()" in SERVICE
      and SERVICE.count("controlFrame.hide()") >= 2)
check("indicador de toque continua existindo",
      "touchIndicator.show(" in SERVICE)
check("notificação da sessão com ação PARAR continua",
      "ACTION_STOP_ASSIST" in RELAY and '"PARAR"' in RELAY)
check("instruções falam moldura/PARAR, não banner",
      "moldura" in INSTR and "banner" not in INSTR)

# 2. Lanterna direta, registro fechado
check("registro fechado de ações diretas do sistema",
      all(a in DIRECT for a in (
          "assist_flashlight", "assist_volume", "assist_ringer",
          "assist_media", "assist_brightness", "assist_auto_rotate",
          "assist_dnd", "assist_open_settings", "assist_vibrate"))
      and "setTorchMode" in DIRECT
      and "FLASH_INFO_AVAILABLE" in DIRECT)
check("restritos declarados e fora do registro (avião/wifi/bt)",
      "WRITE_SECURE_SETTINGS" in DIRECT
      and "AIRPLANE" not in DIRECT
      and "setWifiEnabled(" not in DIRECT)
check("brilho/rotação/DND checam concessão especial, erro honesto",
      "canWrite" in DIRECT
      and "write_settings_not_granted" in DIRECT
      and "isNotificationPolicyAccessGranted" in DIRECT
      and "dnd_access_not_granted" in DIRECT)
check("ações globais novas no serviço (shade/painel/bloquear)",
      "GLOBAL_ACTION_NOTIFICATIONS" in SERVICE
      and "GLOBAL_ACTION_QUICK_SETTINGS" in SERVICE
      and "GLOBAL_ACTION_LOCK_SCREEN" in SERVICE)
check("sem shell/comando arbitrário no registro direto",
      "Runtime.getRuntime" not in DIRECT
      and "ProcessBuilder" not in DIRECT)
check("manifest sem CAMERA/perigosa; normais declaradas",
      "android.permission.CAMERA" not in MANIFEST
      and "BLUETOOTH_CONNECT" not in MANIFEST
      and "android.permission.FLASHLIGHT" in MANIFEST
      and "MODIFY_AUDIO_SETTINGS" in MANIFEST
      and "android.permission.VIBRATE" in MANIFEST)
check("RelayService executa direto após validate, sem dump de tela",
      "AssistDirectActions.isDirect(action)" in RELAY
      and "AssistDirectActions.execute" in RELAY)
check("ação assist desconhecida recusada com unknown_action",
      "unknown_action" in RELAY)
check("audit da ação direta no AssistAuditLog",
      "assist_flashlight" in RELAY and "AssistAuditLog.log" in RELAY)
check("instruções mandam preferir comando direto ao painel rápido",
      "assist_flashlight" in INSTR)

# Seq: next_seq no assist-start e nas respostas
check("AssistSession expõe nextSeq()",
      "fun nextSeq()" in SESSION)
check("assist-start carrega next_seq (início e reenvio)",
      RELAY.count('put("next_seq"') >= 2)
check("respostas assist carregam next_seq",
      RELAY.count('put("next_seq", AssistSession.nextSeq())') >= 2)

# 3. Status honesto persistente
check("waiting diz conectado ao servidor aguardando o Muse",
      "Conectado ao servidor. Aguardando o Muse conectar." in STATE)
check("disconnected diz tentando reconectar",
      "Tentando reconectar ao servidor" in STATE)
check("connecting diz conectando ao servidor (não ao Muse)",
      "Conectando ao servidor..." in RELAY
      and "Conectando ao servidor..." in MAIN)

# Cliente Python: parse, seq, resposta
sys.path.insert(0, str(ROOT))
import muse_relay_assist as assist  # noqa: E402

check("parse flashlight on/off/toggle/status",
      assist.parse_command(["flashlight", "on"])
      == {"cmd": "assist_flashlight", "mode": "on"}
      and assist.parse_command(["flashlight", "off"])["mode"] == "off"
      and assist.parse_command(["flashlight", "toggle"])["mode"] == "toggle"
      and assist.parse_command(["flashlight"])["mode"] == "status")
check("parse dos demais diretos",
      assist.parse_command(["volume", "ring", "set", "40"])
      == {"cmd": "assist_volume", "stream": "ring", "op": "set",
          "percent": 40}
      and assist.parse_command(["volume"])["op"] == "status"
      and assist.parse_command(["ringer", "vibrate"])["mode"] == "vibrate"
      and assist.parse_command(["media", "next"])["action"] == "next"
      and assist.parse_command(["brightness", "set", "70"])["percent"] == 70
      and assist.parse_command(["rotate", "off"])["cmd"]
      == "assist_auto_rotate"
      and assist.parse_command(["dnd", "on"])["cmd"] == "assist_dnd"
      and assist.parse_command(["settings", "wifi"])["screen"] == "wifi"
      and assist.parse_command(["vibrate", "500"])["duration_ms"] == 500
      and assist.parse_command(["notifications"])["cmd"]
      == "assist_notifications"
      and assist.parse_command(["lock"])["cmd"] == "assist_lock")
try:
    assist.parse_command(["flashlight", "blink"])
    bad = False
except ValueError:
    bad = True
check("parse flashlight rejeita modo inválido", bad)

s = assist.AssistSession(None, "ab" * 16, "goal", 900, "token-falso",
                         next_seq=42)
check("cliente novo continua o seq do next_seq (sem replayed_seq)",
      s.seq == 41)


class FakeConn:
    def __init__(self):
        self.sent = []

    def send(self, wire):
        self.sent.append(wire)

    def recv_obj(self):
        return {"cmd": "assist_flashlight", "ok": True,
                "state": "on", "confirmed": True, "next_seq": 99}


s2 = assist.AssistSession(FakeConn(), "cd" * 16, "goal", 900,
                          "token-falso", next_seq=42)
resp = s2.send_command({"cmd": "assist_flashlight", "mode": "on"})
check("comando assinado com seq=42 e envelope completo",
      s2.conn.sent[0]["seq"] == 42
      and "hmac" in s2.conn.sent[0]
      and s2.conn.sent[0]["session_id"] == "cd" * 16)
check("cliente adota next_seq maior da resposta",
      s2.seq == 98)

buf = io.StringIO()
with redirect_stdout(buf):
    ok = assist.handle_response(resp)
check("resposta da lanterna imprime estado confirmado",
      ok and "ligada" in buf.getvalue())

buf = io.StringIO()
with redirect_stdout(buf):
    ok = assist.handle_response(
        {"cmd": "assist_flashlight", "ok": False,
         "error": "unknown_action"})
check("app antigo (unknown_action) erro claro sem encerrar sessão",
      not ok and "unknown_action" in buf.getvalue()
      and "unknown_action" in assist.ERROR_EXPLANATIONS)

failed = [n for n, ok in checks if not ok]
print("\nRESULTADO: %s (%d/%d checks)"
      % ("PASS" if not failed else "FAIL", len(checks) - len(failed),
         len(checks)))
sys.exit(1 if failed else 0)
