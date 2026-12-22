#!/usr/bin/env python3
"""Regressão dos defeitos de 2026-12-13 (#194 no aparelho):
1. tocar na notificação fixa não abria o app (nenhuma notificação
   tinha contentIntent);
2. pós-modo-avião não reconectava sozinho em tempo útil e o botão
   Reconectar (stop+start) podia cair na instância viva e não
   fazer nada com o socket half-open constando conectado;
3. aviso de conexão do Muse não percebido (mesmo canal da
   persistente, sem importância alta; permissão negada em silêncio).

Teste de fonte (Kotlin não compila na VM): verifica os contratos
no código. O comportamento real é do checklist §13 no aparelho.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).parent
RELAY = (ROOT / "app/src/main/java/com/jonathas/musebridge/RelayService.kt").read_text()
MAIN = (ROOT / "app/src/main/java/com/jonathas/musebridge/MainActivity.kt").read_text()

checks = []


def check(name, ok):
    checks.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name)


# 1. contentIntent na base de TODAS as notificações
base = re.search(r"private fun museNotification\(.*?\n    \}", RELAY, re.S)
check("museNotification() chama setContentIntent",
      bool(base) and "setContentIntent(openAppPendingIntent())" in base.group(0))
check("openAppPendingIntent abre MainActivity NEW_TASK|CLEAR_TOP, IMMUTABLE",
      "MainActivity::class.java" in RELAY
      and "FLAG_ACTIVITY_NEW_TASK" in RELAY
      and "FLAG_ACTIVITY_CLEAR_TOP" in RELAY
      and "PendingIntent.getActivity" in RELAY)
check("nenhum Notification.Builder fora da base museNotification",
      RELAY.count("Notification.Builder(") == 1)
check("notifyUpload não usa o ID 2 da persistente",
      bool(re.search(r"fun notifyUpload.*?manager\.notify\(\s*3,", RELAY, re.S)))
check("texto da assistência não promete toque-para-parar",
      "toque para parar" not in RELAY)

# 2. Reconectar forçado + reação à rede
check("ACTION_RECONNECT existe e é tratado no onStartCommand",
      "ACTION_RECONNECT" in RELAY
      and "intent?.action == ACTION_RECONNECT" in RELAY)
check("connect(force) ignora o guarda de idempotência",
      "if (!force && serverConnected && relayClient != null) return" in RELAY)
check("botão Reconectar usa ACTION_RECONNECT, sem stopService",
      bool(re.search(r"reconnectButton.*?ACTION_RECONNECT", MAIN, re.S))
      and "stopService" not in MAIN)
check("revogação usa ACTION_RECONNECT (token novo, socket novo)",
      MAIN.count("ACTION_RECONNECT") >= 2)
check("callback de rede padrão registrado e desregistrado",
      "registerDefaultNetworkCallback" in RELAY
      and "unregisterNetworkCallback" in RELAY)
check("onAvailable com rede nova força reconexão",
      bool(re.search(r"onAvailable.*?connect\(force = true\)", RELAY, re.S)))
check("onLost derruba os fatos (status honesto sem esperar watchdog)",
      bool(re.search(r"onLost.*?serverConnected = false", RELAY, re.S)))

# 3. Aviso de conexão percebível + permissão honesta
check("canal de avisos com IMPORTANCE_HIGH criado",
      '"bridge_alerts"' in RELAY and "IMPORTANCE_HIGH" in RELAY)
check("notifyConnection usa o canal de avisos",
      bool(re.search(r"fun notifyConnection.*?museNotification\(\"bridge_alerts\"\)",
                     RELAY, re.S)))
check("notifyConnection chamado no peer-online",
      'notifyConnection("O Muse conectou ao app.")' in RELAY)
check("permissão POST_NOTIFICATIONS pedida na abertura",
      "requestNotificationPermission.launch" in MAIN)
check("permissão negada aparece na tela inicial (sem nag)",
      "Avisos desligados" in MAIN)

# 4. Revisão adversarial 2026-12-13 (frente serviço/notificações):
# volta da rede após onLost, zumbis pós-onDestroy, alarme exato,
# toque na notificação sem recriar a tela, connecting preso.
check("onAvailable após onLost força reconexão (modo avião)",
      "networkLost" in RELAY
      and bool(re.search(r"onAvailable.*?wasLost.*?connect\(force = true\)",
                         RELAY, re.S)))
check("posts de rede conferem instância viva e cliente capturado",
      "serviceDestroyed" in RELAY
      and bool(re.search(r"onLost.*?capturedClient", RELAY, re.S)))
check("connect/scheduleReconnect guardados contra instância destruída",
      RELAY.count("serviceDestroyed") >= 5)
check("alarme de reinício tem fallback inexato (sem permissão exata)",
      "setAndAllowWhileIdle" in RELAY
      and "canScheduleExactAlarms" in RELAY)
check("toque na notificação não recria a MainActivity (SINGLE_TOP)",
      "FLAG_ACTIVITY_SINGLE_TOP" in RELAY)
check("persistente não realerta a cada status (onlyAlertOnce+ongoing)",
      "setOnlyAlertOnce(true)" in RELAY and "setOngoing(true)" in RELAY)
check("aviso de conexão só na transição offline->online",
      bool(re.search(r"val wasOnline = museOnline.*?if \(!wasOnline\)",
                     RELAY, re.S)))
_connect = RELAY[RELAY.index("private fun connect(force"):]
_connect = _connect[:_connect.index("val token = PairingStore")]
check("connect expirado não deixa connecting preso",
      "connecting = false" in _connect.split("isExpired()")[-1])
check("reconnect agendado serializado (sem dois runnables órfãos)",
      "reconnectLock" in RELAY
      and "cancelScheduledReconnect" in RELAY)
check("onCreate zera working/progresso herdados de processo morto",
      bool(re.search(r"onCreate\(\).*?putBoolean\(\"working\", false\)",
                     RELAY, re.S)))
# Achados das outras frentes (2026-12-13)
check("instruções enviadas com version 14 (texto v14, transparencia+guia)",
      'put("version", 14)' in RELAY and 'put("version", 7)' not in RELAY)
check("cifrar+enviar serializado (ordem de seq = ordem no socket)",
      "sendLock" in RELAY and RELAY.count("synchronized(sendLock)") >= 2)
check("teto de cifra registra e pede época nova",
      "requestRehandshakeIfCap" in RELAY and "encrypt_cap" in RELAY)
check("rate limit na recepção, agregado, antes de enfileirar",
      bool(re.search(r"if \(rateLimited\(\)\).*?reportRepeatedEvent\(\s*\"rate_limited\"",
                     RELAY, re.S))
      and "ArrayBlockingQueue(32)" in RELAY)
check("exceção de comando audita e responde ao Muse",
      "command_failed" in RELAY
      and "Erro no comando: ${e.message}" not in RELAY)
check("audit que lança não mata o comando",
      bool(re.search(r"private fun audit\(.*?try \{.*?SessionAuditLog\.log",
                     RELAY, re.S)))

failed = [n for n, ok in checks if not ok]
print(f"\nRESULTADO: {'PASS' if not failed else 'FAIL'} "
      f"({len(checks) - len(failed)}/{len(checks)} checks)")
sys.exit(1 if failed else 0)
