#!/usr/bin/env python3
"""Audio nos dois sentidos + redesenho da sessao (2026-12-14).

Pedido: "Interessante se tivesse como passar audio tambem" e
"Tinha que ser mais elaborada essa parte da sessao. Esta muito
ruim visualmente".

1. Ditado do objetivo na aba Ajuda: SpeechRecognizer embutido,
   RECORD_AUDIO pedida so no toque do microfone, texto no campo
   editavel, sessao NUNCA comeca sozinha com texto reconhecido,
   indicador de gravacao, para em erro/silencio/timeout, so antes
   da sessao.
2. Muse fala no celular: assist_speak/assist_speak_stop no
   registro fechado de comandos diretos, teto de 500 caracteres,
   pt-BR com fallback, volume de midia respeitado, para e desliga
   o motor no fim da sessao por qualquer caminho, erro honesto
   tts_unavailable, texto falado fora do audit.
3. Cliente: speak/speak-stop com limites e explicacoes; app
   antigo (#225) responde unknown_action e a sessao continua.
4. Visual da sessao: pilula de estado com sinais reais (servico,
   relay, working, TTS), objetivo em destaque, contagem com
   barra, PARAR forte sempre visivel durante a sessao, guia some
   quando o servico ja esta ativo, fluxo "pedir aqui basta" na
   tela. Estado sem sinal real nao e fingido.

Teste de fonte + comportamento do cliente Python (Kotlin nao
compila na VM; aparelho/CI decide o resto).
"""
import io
import pathlib
import re
import sys
from contextlib import redirect_stdout

ROOT = pathlib.Path(__file__).parent
PKG = ROOT / "app/src/main/java/com/jonathas/musebridge"


def read(name):
    p = PKG / name
    return p.read_text() if p.exists() else ""


MAIN = read("MainActivity.kt")
POLICY_TRANSPARENCY = read("AssistTransparencyPolicy.kt")
DIRECT = read("AssistDirectActions.kt")
SESSION = read("AssistSession.kt")
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
LAYOUT = (ROOT / "app/src/main/res/layout/activity_main.xml").read_text()

checks = []


def check(name, ok):
    checks.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name)


# ------------------------------------------------------------------
# 1. Ditado do objetivo (STT)
# ------------------------------------------------------------------
check("SpeechRecognizer embutido (nao RecognizerIntent como tela)",
      "SpeechRecognizer.createSpeechRecognizer" in MAIN
      and "startActivityForResult" not in MAIN)
check("pt-BR + parciais + preferencia offline declarada",
      '"pt-BR"' in MAIN
      and "EXTRA_PARTIAL_RESULTS" in MAIN
      and "EXTRA_PREFER_OFFLINE" in MAIN
      and "onPartialResults" in MAIN)
check("RECORD_AUDIO declarada no manifest (perigosa, runtime)",
      "android.permission.RECORD_AUDIO" in MANIFEST)
check("queries do servico de reconhecimento e do TTS (Android 11+)",
      "android.speech.RecognitionService" in MANIFEST
      and "android.intent.action.TTS_SERVICE" in MANIFEST)
check("microfone opcional (uses-feature required=false)",
      "android.hardware.microphone" in MANIFEST
      and 'android:required="false"' in MANIFEST)
# Permissao pedida num unico lugar: o toque no microfone.
check("RECORD_AUDIO pedida uma unica vez no codigo (toque no mic)",
      MAIN.count("requestRecordAudioPermission.launch") == 1
      and "fun onMicButtonTapped" in MAIN)
on_create = MAIN[MAIN.index("override fun onCreate"):]
on_create = on_create[:on_create.index("override fun onResume")]
check("abertura do app nao pede microfone nem comeca a ouvir",
      "RECORD_AUDIO" not in on_create
      and "startDictation" not in on_create)
check("permissao negada: mensagem honesta, campo digitado continua",
      "Permissão do microfone negada" in MAIN
      and "digitar o objetivo normalmente" in MAIN)
check("reconhecido cai no campo editavel (parcial e final)",
      "applyDictatedText(spoken, isFinal = true)" in MAIN
      and "applyDictatedText(spoken, isFinal = false)" in MAIN
      and "assistGoalInput" in MAIN)
# Confirmacao antes de iniciar: o listener de reconhecimento nao
# pode chamar AssistSession.start; so o botao Iniciar chama.
listener = MAIN[MAIN.index("private val dictationListener"):]
listener = listener[:listener.index("Cartão de segundo plano")]
check("reconhecimento NUNCA inicia sessao sozinho",
      "AssistSession.start" not in listener
      and MAIN.count("AssistSession.start") == 1
      and "Confira, edite se precisar" in MAIN)
check("indicador de gravacao: icone parar vermelho + pulso (2026-12-19)",
      "R.drawable.ic_stop" in MAIN
      and "Ouvindo. Toque para parar de ditar" in MAIN
      and "#B3261E" in MAIN
      and "micPulseAnimator" in MAIN)
check("para sozinho em erro/silencio/timeout (watchdog 30 s)",
      "ERROR_NO_MATCH" in MAIN
      and "ERROR_SPEECH_TIMEOUT" in MAIN
      and "ERROR_NETWORK" in MAIN
      and "dictationWatchdog" in MAIN
      and "30_000" in MAIN)
check("offline/rede: erro honesto dito na tela",
      "precisa de" in MAIN and "internet neste aparelho" in MAIN)
check("so antes da sessao: durante, escuta cancelada e mic some",
      "sessionRunning && dictationListening" in MAIN
      and "assistGoalInputRow" in MAIN
      and "O ditado é só antes da sessão" in MAIN)
check("sair da aba/app fecha o microfone",
      "saiu da aba Ajuda" in MAIN
      and "cancelDictation(null)" in MAIN)
check("audio cru nao e usado nem guardado (onBufferReceived vazio)",
      "onBufferReceived" in MAIN
      and "AudioRecord" not in MAIN
      and "MediaRecorder" not in MAIN)
check("honestidade: quem reconhece e o servico do sistema",
      "serviço de voz do SISTEMA" in MAIN
      and "grava, não guarda e não envia áudio" in MAIN)

# ------------------------------------------------------------------
# 2. Muse fala no celular (TTS)
# ------------------------------------------------------------------
check("assist_speak/assist_speak_stop no registro fechado",
      '"assist_speak"' in DIRECT and '"assist_speak_stop"' in DIRECT
      and "val ACTIONS = setOf(" in DIRECT)
check("teto de 500 caracteres, recusado sem cortar em silencio",
      "MAX_SPEAK_CHARS = 500" in DIRECT
      and "text_too_long" in DIRECT
      and "empty_text" in DIRECT)
check("pt-BR com fallback pt -> padrao do aparelho",
      'Locale("pt", "BR")' in DIRECT
      and "LANG_MISSING_DATA" in DIRECT
      and "LANG_NOT_SUPPORTED" in DIRECT)
check("volume de midia respeitado, nunca forcado ao maximo",
      "USAGE_MEDIA" in DIRECT
      and "media_volume_percent" in DIRECT
      and "setStreamVolume" not in
      DIRECT.rsplit("Falar no celular (TTS do sistema)", 1)[1])
check("TTS preguicoso: nasce no 1o speak, erro honesto se ausente",
      "ensureTtsEngine" in DIRECT
      and "tts_unavailable" in DIRECT
      and "TTS_INIT_TIMEOUT_MS" in DIRECT)
check("resposta confirma inicio (onStart), nao finge o fim",
      "UtteranceProgressListener" in DIRECT
      and "awaitUtteranceStart" in DIRECT
      and "est_seconds" in DIRECT)
check("fala para e motor desliga no fim da sessao (listener)",
      "AssistSession.addListener" in DIRECT
      and "onSessionEnded" in DIRECT
      and "shutdownSpeaker" in DIRECT
      and "engine?.shutdown()" in DIRECT)
check("todos os fins de sessao passam por end() que notifica",
      "snapshot.forEach { it.onSessionEnded(reason) }" in SESSION)
check("nao fala fora da sessao (reconfere isActive apos init)",
      "if (!AssistSession.isActive)" in DIRECT)
check("texto falado fora do audit (state=speaking, sem eco do texto)",
      'put("state", "speaking")' in DIRECT
      and 'put("text"' not in DIRECT)
check("QUEUE_FLUSH: fala nova substitui, sem fila acumulando",
      "QUEUE_FLUSH" in DIRECT)
check("speak_stop para na hora e diz se estava falando",
      "was_speaking" in DIRECT and "engine.stop()" in DIRECT)
check("sinal real de fala para a UI (isSpeakingNow)",
      "fun isSpeakingNow()" in DIRECT and "engine.isSpeaking" in DIRECT)
check("sem shell/intent arbitrario no caminho de audio",
      "Runtime.getRuntime" not in DIRECT
      and "ProcessBuilder" not in DIRECT)

# ------------------------------------------------------------------
# 3. Cliente Python
# ------------------------------------------------------------------
sys.path.insert(0, str(ROOT))
import muse_relay_assist as assist  # noqa: E402

check("parse speak junta o texto",
      assist.parse_command(["speak", "olha", "a", "tela"])
      == {"cmd": "assist_speak", "text": "olha a tela"})
check("parse speak-stop e speak_stop",
      assist.parse_command(["speak-stop"]) == {"cmd": "assist_speak_stop"}
      and assist.parse_command(["speak_stop"])["cmd"]
      == "assist_speak_stop")
check("teto do cliente espelha o do app (500)",
      assist.MAX_SPEAK_CHARS == 500
      and assist.parse_command(["speak", "x" * 500])["text"] == "x" * 500)
for bad_args in (["speak"], ["speak", "x" * 501], ["speak-stop", "extra"]):
    try:
        assist.parse_command(bad_args)
        bad = False
    except ValueError:
        bad = True
    check("parse rejeita %s" % (bad_args[0] + " invalido"), bad)
check("explicacao de tts_unavailable e unknown_action (app antigo)",
      "tts_unavailable" in assist.ERROR_EXPLANATIONS
      and "unknown_action" in assist.ERROR_EXPLANATIONS)
check("uso e docstring citam speak/speak-stop",
      "speak <texto...>" in assist.USAGE
      and "speak-stop" in assist.USAGE)

buf = io.StringIO()
with redirect_stdout(buf):
    ok = assist.handle_response(
        {"cmd": "assist_speak", "ok": True, "state": "speaking",
         "confirmed": True, "chars": 20, "est_seconds": 2,
         "language": "pt-BR", "media_volume_percent": 60,
         "media_muted": False})
check("resposta speak: inicio confirmado + estimativa + volume",
      ok and "comecou a falar" in buf.getvalue()
      and "60%" in buf.getvalue())

buf = io.StringIO()
with redirect_stdout(buf):
    ok = assist.handle_response(
        {"cmd": "assist_speak", "ok": True, "state": "speaking",
         "confirmed": False, "chars": 20, "est_seconds": 2,
         "language": "pt-BR", "media_volume_percent": 0,
         "media_muted": False})
check("volume 0: aviso honesto de que provavelmente nao ouviu",
      ok and "NAO ouviu" in buf.getvalue()
      and "inicio nao confirmado" in buf.getvalue())

buf = io.StringIO()
with redirect_stdout(buf):
    ok = assist.handle_response(
        {"cmd": "assist_speak", "ok": False, "error": "unknown_action"})
check("cliente novo x app #225: unknown_action, sessao intacta",
      not ok and "unknown_action" in buf.getvalue())

buf = io.StringIO()
with redirect_stdout(buf):
    ok = assist.handle_response(
        {"cmd": "assist_speak", "ok": False, "error": "tts_unavailable"})
check("tts_unavailable explicado sem encerrar sessao",
      not ok and "motor de voz" in buf.getvalue())

# Comando speak assinado no envelope da sessao, como os demais.
class FakeConn:
    def __init__(self):
        self.sent = []

    def send(self, wire):
        self.sent.append(wire)

    def recv_obj(self):
        return {"cmd": "assist_speak", "ok": True, "state": "speaking",
                "confirmed": True, "chars": 3, "est_seconds": 1,
                "language": "pt-BR", "media_volume_percent": 50,
                "next_seq": 7}


sess = assist.AssistSession(FakeConn(), "ef" * 16, "goal", 900,
                            "token-falso", next_seq=3)
sess.send_command(assist.parse_command(["speak", "oi", "Jonathas"]))
wire = sess.conn.sent[0]
check("speak viaja no envelope assinado (session_id+seq+hmac)",
      wire["cmd"] == "assist_speak" and wire["seq"] == 3
      and wire["session_id"] == "ef" * 16 and "hmac" in wire
      and wire["text"] == "oi Jonathas")

# ------------------------------------------------------------------
# 4. Visual da sessao (aba Ajuda)
# ------------------------------------------------------------------
for view_id in ("assistStateChip", "assistStateDetail", "assistFlowText",
                "assistGoalBox", "assistSessionGoal",
                "assistCountdownRow", "assistRemainingText",
                "assistCountdownBar", "assistSpeakingRow",
                "assistMascot", "assistLastSessionCard",
                "assistGuideCard", "assistMicButton", "assistMicStatus"):
    check("layout tem %s" % view_id, "@+id/" + view_id in LAYOUT)
check("paleta existente (lavanda/branco/roxo/textos)",
      "#EDE7F6" in LAYOUT and "#7E57C2" in LAYOUT
      and "#2D2338" in LAYOUT and "#6E6480" in LAYOUT)
check("PARAR forte: fundo vermelho, texto branco, icone, 52dp",
      'android:text="Parar agora"' in LAYOUT
      and 'app:backgroundTint="#B3261E"' in LAYOUT
      and "@drawable/ic_stop" in LAYOUT)
check("iniciar com icone e texto branco sobre roxo",
      "@drawable/ic_play" in LAYOUT
      and 'android:text="Iniciar ajuda do Muse"' in LAYOUT)
check("fluxo na tela: pedir aqui basta, sem repetir no chat",
      "não precisa repetir o pedido no chat" in LAYOUT
      and "o Muse é avisado aqui pelo app" in LAYOUT)
check("objetivo em destaque (caixa OBJETIVO 16sp bold)",
      'android:text="OBJETIVO"' in LAYOUT
      and "@drawable/bg_goal_box" in LAYOUT)
check("limite da sessao com barra (900 s), relogio secundario (2026-12-21)",
      'android:max="900"' in LAYOUT and "@drawable/ic_clock" in LAYOUT
      and "Limite da sessão" in MAIN)
check("estados honestos com sinais reais",
      "Muse atuando agora" in MAIN
      and "aguardando o Muse" in MAIN
      and "Muse conectado" in MAIN
      and "Sessão encerrada" in MAIN
      and 'relayPrefs.getBoolean("working"' in MAIN
      and "AssistDirectActions.isSpeakingNow()" in MAIN)
check("aguardando toque so com sinal real (needs_tap/timeline)",
      "Aguardando seu toque" in POLICY_TRANSPARENCY
      and "last_feedback" in MAIN)
check("guia some quando servico ativo (compacto)",
      "R.id.assistGuideCard" in MAIN
      and "if (serviceOn) android.view.View.GONE" in MAIN)
check("animacoes com proposito (mascote ativo, mic pulsando)",
      "setAssistMascotActive" in MAIN and "micPulseAnimator" in MAIN)
check("atualizacao fina 500 ms (contagem/fala) so com tela aberta",
      "assistPoller" in MAIN and "postDelayed(this, 500)" in MAIN
      and "removeCallbacks(assistPoller)" in MAIN)
check("ultima sessao com icone e resumo",
      "@drawable/ic_check" in LAYOUT and "assistLastSummary" in LAYOUT)
# IDs referenciados existem no layout (nada quebrado no redesenho).
used = set(re.findall(r"R\.id\.(\w+)", MAIN))
defined = set(re.findall(r"@\+id/(\w+)", LAYOUT))
check("todos os R.id da MainActivity existem no layout",
      used <= defined)

failed = [n for n, ok in checks if not ok]
print("\nRESULTADO: %s (%d/%d checks)"
      % ("PASS" if not failed else "FAIL", len(checks) - len(failed),
         len(checks)))
sys.exit(1 if failed else 0)
