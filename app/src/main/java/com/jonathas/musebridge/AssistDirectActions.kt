package com.jonathas.musebridge

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.KeyEvent
import org.json.JSONObject

/**
 * Comandos diretos de assistência: configurações e atividades do
 * ANDROID/SISTEMA executadas por API pública, sem depender da UI
 * (pedido do Jonathas, 2026-12-14, após o painel rápido se mostrar
 * ilegível pela acessibilidade e a lanterna não ser localizável).
 * Configuração DENTRO de apps continua via tela (acessibilidade).
 *
 * Registro FECHADO, default-deny: só as ações listadas em
 * [ACTIONS] existem; não há shell, intent arbitrário nem
 * parâmetro livre além dos validados aqui. Cada comando chega
 * pelo mesmo envelope assinado da sessão (session_id+seq+HMAC,
 * AssistSession.validate), com rate limit, teto de ações e audit
 * encadeado no RelayService — este arquivo só executa.
 *
 * Avaliação por candidato no Android 16 (app comum, sem root):
 * - Lanterna: CameraManager.setTorchMode, sem permissão de
 *   câmera (FLASHLIGHT normal declarada). IMPLEMENTADO.
 * - Volume/mudo e modo de toque: AudioManager +
 *   MODIFY_AUDIO_SETTINGS (normal). IMPLEMENTADO.
 * - Mídia (play/pause/próxima/anterior): dispatchMediaKeyEvent,
 *   sem permissão. IMPLEMENTADO.
 * - Brilho e rotação automática: Settings.System exige
 *   WRITE_SETTINGS (concessão especial do usuário, tela própria
 *   do sistema). IMPLEMENTADO com checagem: sem a concessão,
 *   erro honesto write_settings_not_granted — nunca pede sozinho
 *   no meio da sessão.
 * - Não perturbe: setInterruptionFilter exige acesso à política
 *   de notificações (concessão especial). IMPLEMENTADO com
 *   checagem equivalente (dnd_access_not_granted).
 * - Abrir tela de Configurações: intents públicas, lista
 *   CURADA nome→ação (nada de ação crua do peer; segurança/
 *   senhas/biometria fora). IMPLEMENTADO.
 * - Vibrar (alerta tátil): VIBRATE (normal), teto de duração.
 *   IMPLEMENTADO.
 * - Falar no celular (TTS, 2026-12-14): TextToSpeech do sistema,
 *   sem permissão. Texto teto de [MAX_SPEAK_CHARS] caracteres,
 *   pt-BR com fallback declarado, stream de mídia no volume que
 *   o usuário deixou (nunca força o máximo). Só fala por comando
 *   dentro da sessão ativa; a fala para e o motor desliga quando
 *   a sessão encerra por qualquer caminho (listener do
 *   AssistSession). IMPLEMENTADO (assist_speak/assist_speak_stop).
 * - Modo avião, dados móveis, hotspot, NFC, localização (liga/
 *   desliga): Settings.Global/Secure exige WRITE_SECURE_SETTINGS
 *   (só sistema/assinatura). DESCARTADO — abrir a tela de
 *   Configurações correspondente e o Jonathas toca, ou ele mesmo
 *   alterna no painel.
 * - Wi-Fi liga/desliga: setWifiEnabled é só sistema desde o
 *   Android 10. DESCARTADO (idem: tela/painel).
 * - Bluetooth liga/desliga: enable()/disable() depreciados e
 *   BLUETOOTH_CONNECT é permissão perigosa nova. DESCARTADO.
 * - Modo escuro do sistema: MODIFY_DAY_NIGHT_MODE é de
 *   assinatura. DESCARTADO.
 * - Screenshot: decisão anterior do Jonathas (fora da v1).
 *   DESCARTADO aqui também.
 *
 * Estado confirmado quando a API permite: lanterna espera o
 * TorchCallback; volume/modo/brilho/rotação/DND leem o valor de
 * volta depois de escrever. Sem confirmação, erro honesto —
 * nunca "ok" no escuro.
 */
object AssistDirectActions {

    /** Ações diretas existentes. Fora daqui, não existe. */
    val ACTIONS = setOf(
        "assist_flashlight",
        "assist_volume",
        "assist_ringer",
        "assist_media",
        "assist_brightness",
        "assist_auto_rotate",
        "assist_dnd",
        "assist_open_settings",
        "assist_vibrate",
        "assist_speak",
        "assist_speak_stop"
    )

    fun isDirect(action: String): Boolean = action in ACTIONS

    /** Executa uma ação direta. Roda na thread de comandos do
     *  RelayService (pode bloquear esperando callback). Devolve
     *  sempre JSONObject {ok, ...} ou {ok:false, error, detail}. */
    fun execute(context: Context, action: String, params: JSONObject): JSONObject {
        val ctx = context.applicationContext
        return try {
            when (action) {
                "assist_flashlight" -> flashlight(ctx, params)
                "assist_volume" -> volume(ctx, params)
                "assist_ringer" -> ringer(ctx, params)
                "assist_media" -> media(ctx, params)
                "assist_brightness" -> brightness(ctx, params)
                "assist_auto_rotate" -> autoRotate(ctx, params)
                "assist_dnd" -> dnd(ctx, params)
                "assist_open_settings" -> openSettings(ctx, params)
                "assist_vibrate" -> vibrate(ctx, params)
                "assist_speak" -> speak(ctx, params)
                "assist_speak_stop" -> speakStop()
                else -> AssistBridge.errorResult("unknown_action", action)
            }
        } catch (e: Exception) {
            AssistBridge.errorResult(
                "direct_action_failed", e.javaClass.simpleName
            )
        }
    }

    private fun ok(fields: JSONObject.() -> Unit): JSONObject =
        AssistBridge.okResult().apply(fields)

    // ------------------------------------------------------------------
    // Lanterna.
    // ------------------------------------------------------------------

    /** Estado conhecido da lanterna, alimentado pelo TorchCallback
     *  (registrado uma vez). null = ainda não confirmado pelo
     *  sistema. O callback também é a confirmação pós-comando. */
    private object Torch {
        val lock = Object()
        var cameraId: String? = null
        var knownOn: Boolean? = null
        var callbackRegistered = false
    }

    private fun flashlight(ctx: Context, params: JSONObject): JSONObject {
        val mode = params.optString("mode", "status")
        if (mode !in setOf("on", "off", "toggle", "status")) {
            return AssistBridge.errorResult("action_blocked", "bad_mode")
        }
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = synchronized(Torch.lock) {
            Torch.cameraId ?: findTorchCamera(cm)?.also { Torch.cameraId = it }
        } ?: return AssistBridge.errorResult("torch_unavailable", "no_flash_unit")
        ensureTorchCallback(cm)
        // Dá ao callback inicial uma chance de confirmar o estado.
        awaitTorchState(600)
        val current = synchronized(Torch.lock) { Torch.knownOn }
        if (mode == "status") {
            return if (current == null) {
                AssistBridge.errorResult("torch_state_unknown")
            } else {
                ok {
                    put("action", "flashlight")
                    put("state", if (current) "on" else "off")
                    put("confirmed", true)
                }
            }
        }
        val desired = when (mode) {
            "on" -> true
            "off" -> false
            else -> { // toggle
                if (current == null) {
                    return AssistBridge.errorResult("torch_state_unknown")
                }
                !current
            }
        }
        try {
            cm.setTorchMode(cameraId, desired)
        } catch (e: Exception) {
            // Câmera em uso por outro app, hardware ocupado etc.
            return AssistBridge.errorResult(
                "torch_unavailable", e.javaClass.simpleName
            )
        }
        // Confirmação pelo callback; se já estava no estado
        // desejado pode não haver evento novo — aí o estado
        // conhecido igual ao desejado, após o set sem exceção,
        // é a confirmação.
        val confirmed = awaitTorchState(2_000, desired) ||
            synchronized(Torch.lock) { Torch.knownOn } == desired
        return if (confirmed) {
            ok {
                put("action", "flashlight")
                put("state", if (desired) "on" else "off")
                put("confirmed", true)
            }
        } else {
            AssistBridge.errorResult("torch_not_confirmed")
        }
    }

    private fun findTorchCamera(cm: CameraManager): String? {
        var fallback: String? = null
        for (id in cm.cameraIdList) {
            val chars = try {
                cm.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) {
                continue
            }
            if (chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
            ) {
                return id
            }
            if (fallback == null) fallback = id
        }
        return fallback
    }

    private fun ensureTorchCallback(cm: CameraManager) {
        synchronized(Torch.lock) {
            if (Torch.callbackRegistered) return
            Torch.callbackRegistered = true
        }
        try {
            cm.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        synchronized(Torch.lock) {
                            if (cameraId == Torch.cameraId) {
                                Torch.knownOn = enabled
                            }
                            Torch.lock.notifyAll()
                        }
                    }

                    override fun onTorchModeUnavailable(cameraId: String) {
                        synchronized(Torch.lock) {
                            if (cameraId == Torch.cameraId) {
                                Torch.knownOn = null
                            }
                            Torch.lock.notifyAll()
                        }
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (_: Exception) {
            synchronized(Torch.lock) { Torch.callbackRegistered = false }
        }
    }

    /** Espera o estado conhecido virar [desired] (ou qualquer
     *  estado conhecido, se desired for null). true se chegou. */
    private fun awaitTorchState(timeoutMs: Long, desired: Boolean? = null): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(Torch.lock) {
            while (true) {
                val known = Torch.knownOn
                if (desired == null && known != null) return true
                if (desired != null && known == desired) return true
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                try {
                    Torch.lock.wait(left)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Volume e modo de toque.
    // ------------------------------------------------------------------

    private val STREAMS = mapOf(
        "music" to AudioManager.STREAM_MUSIC,
        "ring" to AudioManager.STREAM_RING,
        "notification" to AudioManager.STREAM_NOTIFICATION,
        "alarm" to AudioManager.STREAM_ALARM
    )

    private fun volume(ctx: Context, params: JSONObject): JSONObject {
        val streamName = params.optString("stream", "music")
        val stream = STREAMS[streamName]
            ?: return AssistBridge.errorResult("action_blocked", "bad_stream")
        val op = params.optString("op", "status")
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(stream)
        when (op) {
            "status" -> { /* só lê abaixo */ }
            "up" -> am.adjustStreamVolume(
                stream, AudioManager.ADJUST_RAISE, 0
            )
            "down" -> am.adjustStreamVolume(
                stream, AudioManager.ADJUST_LOWER, 0
            )
            "mute" -> am.adjustStreamVolume(
                stream, AudioManager.ADJUST_MUTE, 0
            )
            "unmute" -> am.adjustStreamVolume(
                stream, AudioManager.ADJUST_UNMUTE, 0
            )
            "set" -> {
                val percent = params.optInt("percent", -1)
                if (percent !in 0..100) {
                    return AssistBridge.errorResult(
                        "action_blocked", "bad_percent"
                    )
                }
                am.setStreamVolume(stream, (max * percent + 50) / 100, 0)
            }
            else -> return AssistBridge.errorResult("action_blocked", "bad_op")
        }
        val now = am.getStreamVolume(stream)
        return ok {
            put("action", "volume")
            put("stream", streamName)
            put("percent", if (max > 0) now * 100 / max else 0)
            put("muted", am.isStreamMute(stream))
            put("confirmed", true)
        }
    }

    private fun ringer(ctx: Context, params: JSONObject): JSONObject {
        val mode = params.optString("mode", "status")
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (mode) {
            "status" -> { /* só lê */ }
            "normal" -> am.ringerMode = AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
            "silent" -> am.ringerMode = AudioManager.RINGER_MODE_SILENT
            else -> return AssistBridge.errorResult("action_blocked", "bad_mode")
        }
        val now = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> "normal"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            AudioManager.RINGER_MODE_SILENT -> "silent"
            else -> "unknown"
        }
        // Silencioso pode ser recusado pela política de DND do
        // sistema: o estado lido de volta é a verdade, e se não
        // bate com o pedido o erro diz isso em vez de fingir.
        if (mode != "status" && now != mode) {
            return AssistBridge.errorResult("ringer_not_confirmed", now)
        }
        return ok {
            put("action", "ringer")
            put("state", now)
            put("confirmed", true)
        }
    }

    // ------------------------------------------------------------------
    // Mídia.
    // ------------------------------------------------------------------

    private fun media(ctx: Context, params: JSONObject): JSONObject {
        val action = params.optString("action", "")
        val keyCode = when (action) {
            "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return AssistBridge.errorResult(
                "action_blocked", "bad_media_action"
            )
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val now = android.os.SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        // Sem API pública para confirmar o efeito no app de mídia:
        // confirmado=false diz isso, em vez de fingir certeza.
        return ok {
            put("action", "media")
            put("media_action", action)
            put("confirmed", false)
            put("music_active", am.isMusicActive)
        }
    }

    // ------------------------------------------------------------------
    // Brilho e rotação (WRITE_SETTINGS: concessão especial).
    // ------------------------------------------------------------------

    private fun brightness(ctx: Context, params: JSONObject): JSONObject {
        val op = params.optString("op", "status")
        val resolver = ctx.contentResolver
        if (op == "set") {
            val percent = params.optInt("percent", -1)
            if (percent !in 0..100) {
                return AssistBridge.errorResult("action_blocked", "bad_percent")
            }
            if (!Settings.System.canWrite(ctx)) {
                return AssistBridge.errorResult("write_settings_not_granted")
            }
            // Manual primeiro: com brilho automático o valor é
            // ignorado pelo sistema e a leitura de volta mentiria.
            Settings.System.putInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS,
                (255 * percent + 50) / 100
            )
        } else if (op != "status") {
            return AssistBridge.errorResult("action_blocked", "bad_op")
        }
        val value = try {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
            -1
        }
        val automatic = try {
            Settings.System.getInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS_MODE
            ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        } catch (_: Exception) {
            false
        }
        return ok {
            put("action", "brightness")
            put("percent", if (value >= 0) value * 100 / 255 else -1)
            put("automatic", automatic)
            put("confirmed", value >= 0)
        }
    }

    private fun autoRotate(ctx: Context, params: JSONObject): JSONObject {
        val mode = params.optString("mode", "status")
        val resolver = ctx.contentResolver
        when (mode) {
            "status" -> { /* só lê */ }
            "on", "off" -> {
                if (!Settings.System.canWrite(ctx)) {
                    return AssistBridge.errorResult(
                        "write_settings_not_granted"
                    )
                }
                Settings.System.putInt(
                    resolver, Settings.System.ACCELEROMETER_ROTATION,
                    if (mode == "on") 1 else 0
                )
            }
            else -> return AssistBridge.errorResult("action_blocked", "bad_mode")
        }
        val now = try {
            Settings.System.getInt(
                resolver, Settings.System.ACCELEROMETER_ROTATION
            ) == 1
        } catch (_: Exception) {
            return AssistBridge.errorResult("direct_action_failed", "read_failed")
        }
        return ok {
            put("action", "auto_rotate")
            put("state", if (now) "on" else "off")
            put("confirmed", true)
        }
    }

    // ------------------------------------------------------------------
    // Não perturbe (acesso à política: concessão especial).
    // ------------------------------------------------------------------

    private fun dnd(ctx: Context, params: JSONObject): JSONObject {
        val mode = params.optString("mode", "status")
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        when (mode) {
            "status" -> { /* só lê */ }
            "on", "off" -> {
                if (!nm.isNotificationPolicyAccessGranted) {
                    return AssistBridge.errorResult("dnd_access_not_granted")
                }
                nm.setInterruptionFilter(
                    if (mode == "on") {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    } else {
                        NotificationManager.INTERRUPTION_FILTER_ALL
                    }
                )
            }
            else -> return AssistBridge.errorResult("action_blocked", "bad_mode")
        }
        val filter = nm.currentInterruptionFilter
        val state = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "on"
            else -> "unknown"
        }
        return ok {
            put("action", "dnd")
            put("state", state)
            put("confirmed", state != "unknown")
        }
    }

    // ------------------------------------------------------------------
    // Abrir tela de Configurações (lista curada) e vibrar.
    // ------------------------------------------------------------------

    /** Nome amigável → ação pública de Configurações. Fora da
     *  lista não abre: segurança, senhas, biometria e privacidade
     *  ficam de fora de propósito (blocklist existente continua
     *  valendo para o assist_open cru). */
    private val SETTINGS_SCREENS = mapOf(
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS,
        "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
        "notifications" to Settings.ACTION_APP_NOTIFICATION_SETTINGS,
        "apps" to Settings.ACTION_APPLICATION_SETTINGS,
        "datetime" to Settings.ACTION_DATE_SETTINGS,
        "language" to Settings.ACTION_LOCALE_SETTINGS,
        "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "about" to Settings.ACTION_DEVICE_INFO_SETTINGS
    )

    private fun openSettings(ctx: Context, params: JSONObject): JSONObject {
        val name = params.optString("screen", "")
        val action = SETTINGS_SCREENS[name]
            ?: return AssistBridge.errorResult(
                "action_blocked", "settings_screen_not_allowed"
            )
        if (AssistPolicy.isSettingsActionBlocked(action)) {
            return AssistBridge.errorResult("action_blocked", "settings_blocked")
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (name == "notifications") {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        }
        ctx.startActivity(intent)
        return ok {
            put("action", "open_settings")
            put("screen", name)
            put("confirmed", false)
        }
    }

    private fun vibrate(ctx: Context, params: JSONObject): JSONObject {
        val ms = params.optInt("duration_ms", 300).coerceIn(50, 2_000)
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            return AssistBridge.errorResult("vibrator_unavailable")
        }
        vibrator.vibrate(
            VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE)
        )
        return ok {
            put("action", "vibrate")
            put("duration_ms", ms)
            put("confirmed", false)
        }
    }

    // ------------------------------------------------------------------
    // Falar no celular (TTS do sistema).
    // ------------------------------------------------------------------

    /**
     * Teto de caracteres por fala. 500 caracteres em pt-BR são
     * ~30–40 s de fala: frase de orientação cabe com folga, e o
     * teto limita abuso (fala longa prendendo o aparelho), o
     * tempo até o PARAR fazer efeito e qualquer vazamento por
     * voz alta. Texto maior é RECUSADO (text_too_long), nunca
     * cortado em silêncio — quem chama divide em falas menores.
     */
    const val MAX_SPEAK_CHARS = 500

    /** Espera máxima pela inicialização do motor TTS. */
    private const val TTS_INIT_TIMEOUT_MS = 5_000L

    /** Espera máxima pelo onStart da fala para confirmar que
     *  começou. Sem onStart nesse prazo, a resposta diz
     *  confirmed=false (aceita pelo motor, início não provado) —
     *  nunca espera a fala inteira: bloquear a fila única de
     *  comandos por ~40 s atrasaria até o assist_end. */
    private const val TTS_START_TIMEOUT_MS = 2_500L

    /**
     * Motor TTS preguiçoso: só nasce no primeiro assist_speak da
     * sessão e é DESLIGADO (shutdown) quando a sessão encerra por
     * qualquer caminho — PARAR na moldura/notificação/aba Ajuda,
     * assist_end, expiração, idle, tela apagada, revogação — via
     * listener do AssistSession (todos os fins passam por
     * AssistSession.end(), que notifica os listeners). Fora de
     * sessão não há motor ligado nem fala possível: o comando só
     * chega aqui depois do AssistSession.validate() no
     * RelayService, e speak() confere isActive de novo antes de
     * falar (a inicialização pode demorar e a sessão pode morrer
     * no meio dela).
     *
     * O texto falado NUNCA entra em "state"/"screen" do resultado:
     * o RelayService grava esse campo no AssistAuditLog. O audit
     * registra que falou (state=speaking) e quantos caracteres,
     * não o conteúdo — voz alta já expõe o texto a quem estiver
     * perto; o log não precisa repetir.
     */
    private object Speaker {
        val lock = Object()
        var tts: android.speech.tts.TextToSpeech? = null
        /** NONE | INITIALIZING | READY | FAILED */
        var initState = "NONE"
        var languageTag = ""
        var utteranceSeq = 0L
        /** utteranceId aguardando onStart ("" = nenhuma). */
        var pendingUtterance = ""
        var pendingStarted = false
        var pendingError = false
        var listenerRegistered = false
        /** Sobe a cada shutdown (fim de sessão): uma inicialização
         *  que começou numa sessão e só termina depois do fim dela
         *  reconhece a geração velha e desliga o motor em vez de
         *  deixá-lo ligado fora de sessão. Sem consultar
         *  AssistSession.isActive sob o Speaker.lock — a ordem de
         *  locks inversa (validate→end→listener→Speaker.lock)
         *  travaria os dois lados. */
        var generation = 0L
    }

    /** Registra (uma vez) o listener que para a fala e desliga o
     *  motor no fim da sessão. Chamado só do caminho de fala. */
    private fun ensureSessionEndListener() {
        synchronized(Speaker.lock) {
            if (Speaker.listenerRegistered) return
            Speaker.listenerRegistered = true
        }
        AssistSession.addListener(object : AssistSession.Listener {
            override fun onSessionStarted(
                sessionId: String, goal: String, expiresInMs: Long
            ) { /* nada: motor nasce preguiçoso no 1º speak */ }

            override fun onSessionEnded(reason: String) {
                shutdownSpeaker()
            }
        })
    }

    /** Para a fala e desliga o motor. Idempotente; chamado do
     *  listener de fim de sessão (thread de quem encerrou). */
    private fun shutdownSpeaker() {
        val engine = synchronized(Speaker.lock) {
            val e = Speaker.tts
            Speaker.tts = null
            Speaker.generation++
            Speaker.initState = "NONE"
            Speaker.languageTag = ""
            Speaker.pendingUtterance = ""
            Speaker.lock.notifyAll()
            e
        }
        try {
            engine?.stop()
            engine?.shutdown()
        } catch (_: Exception) { /* motor já morto */ }
    }

    private fun speak(ctx: Context, params: JSONObject): JSONObject {
        // Texto: obrigatório, sem controles, dentro do teto.
        // Quebras de linha viram espaço; outros controles somem.
        val raw = params.optString("text", "")
        val text = raw.map { c ->
            when {
                c == '\n' || c == '\r' || c == '\t' -> ' '
                c.isISOControl() -> ' '
                else -> c
            }
        }.joinToString("").trim().replace(Regex(" +"), " ")
        if (text.isEmpty()) {
            return AssistBridge.errorResult("action_blocked", "empty_text")
        }
        if (text.length > MAX_SPEAK_CHARS) {
            return AssistBridge.errorResult(
                "action_blocked", "text_too_long:${text.length}>$MAX_SPEAK_CHARS"
            )
        }
        ensureSessionEndListener()
        val engine = ensureTtsEngine(ctx)
            ?: return AssistBridge.errorResult("tts_unavailable")
        // A sessão pode ter encerrado durante a inicialização
        // (PARAR/expiração): falar agora seria falar fora da
        // sessão. O listener já desligou o motor nesse caso.
        if (!AssistSession.isActive) {
            return AssistBridge.errorResult("session_not_active")
        }
        val utteranceId = synchronized(Speaker.lock) {
            Speaker.utteranceSeq++
            "muse-speak-${Speaker.utteranceSeq}".also {
                Speaker.pendingUtterance = it
                Speaker.pendingStarted = false
                Speaker.pendingError = false
            }
        }
        // QUEUE_FLUSH: fala nova substitui a atual — sem fila de
        // falas acumulando atrás do rate limit da sessão.
        val queued = try {
            engine.speak(
                text,
                android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                null,
                utteranceId
            )
        } catch (_: Exception) {
            android.speech.tts.TextToSpeech.ERROR
        }
        if (queued != android.speech.tts.TextToSpeech.SUCCESS) {
            synchronized(Speaker.lock) {
                if (Speaker.pendingUtterance == utteranceId) {
                    Speaker.pendingUtterance = ""
                }
            }
            return AssistBridge.errorResult("tts_unavailable", "speak_rejected")
        }
        // Confirma o INÍCIO (onStart), não o fim: confirmed=true
        // significa "começou a falar", declarado no cliente.
        val started = awaitUtteranceStart(utteranceId)
        synchronized(Speaker.lock) {
            if (Speaker.pendingUtterance == utteranceId) {
                Speaker.pendingUtterance = ""
            }
        }
        if (started == "error") {
            return AssistBridge.errorResult("tts_unavailable", "utterance_error")
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val language = synchronized(Speaker.lock) { Speaker.languageTag }
        return ok {
            put("action", "speak")
            put("state", "speaking")
            put("confirmed", started == "started")
            put("chars", text.length)
            // Estimativa grosseira (~15 caracteres/s em pt-BR)
            // para o Muse saber quanto esperar antes da próxima
            // fala; não é confirmação de término.
            put("est_seconds", (text.length + 14) / 15)
            put("language", language)
            // Volume de mídia como o usuário deixou: se estiver
            // em 0, o Muse sabe que provavelmente ninguém ouviu
            // e avisa no chat em vez de fingir que falou.
            put("media_volume_percent", if (maxVol > 0) vol * 100 / maxVol else 0)
            put("media_muted", am.isStreamMute(AudioManager.STREAM_MUSIC))
        }
    }

    /** Sinal real para a UI (aba Ajuda): o motor está falando
     *  agora? Sem motor ou fora de sessão, false. A UI mostra
     *  "Muse falando" só com este sinal, nunca por estimativa. */
    fun isSpeakingNow(): Boolean {
        val engine = synchronized(Speaker.lock) { Speaker.tts } ?: return false
        return try {
            engine.isSpeaking
        } catch (_: Exception) {
            false
        }
    }

    private fun speakStop(): JSONObject {
        val engine = synchronized(Speaker.lock) { Speaker.tts }
        if (engine == null) {
            return ok {
                put("action", "speak_stop")
                put("state", "idle")
                put("was_speaking", false)
                put("confirmed", true)
            }
        }
        val wasSpeaking = try {
            engine.isSpeaking
        } catch (_: Exception) {
            false
        }
        try {
            engine.stop()
        } catch (_: Exception) { /* motor já morto */ }
        val stillSpeaking = try {
            engine.isSpeaking
        } catch (_: Exception) {
            false
        }
        return ok {
            put("action", "speak_stop")
            put("state", if (stillSpeaking) "speaking" else "stopped")
            put("was_speaking", wasSpeaking)
            put("confirmed", !stillSpeaking)
        }
    }

    /** Motor pronto ou null (indisponível). Cria na thread
     *  principal (contrato do TextToSpeech) e espera o
     *  OnInitListener na thread de comandos, como a lanterna
     *  espera o TorchCallback. Idioma: pt-BR, depois pt, depois
     *  o padrão do aparelho — o que for aceito vai na resposta;
     *  nenhum aceito = tts_unavailable honesto. Stream de mídia
     *  (USAGE_MEDIA): respeita o volume de mídia do usuário,
     *  nunca força o máximo nem fura o silencioso por conta
     *  própria além do que o stream de mídia já faz. */
    private fun ensureTtsEngine(
        ctx: Context
    ): android.speech.tts.TextToSpeech? {
        var generationAtStart = 0L
        synchronized(Speaker.lock) {
            if (Speaker.initState == "READY") return Speaker.tts
            if (Speaker.initState == "FAILED") return null
            if (Speaker.initState == "INITIALIZING") {
                // Outro comando já está inicializando: espera.
                val deadline = System.currentTimeMillis() + TTS_INIT_TIMEOUT_MS
                while (Speaker.initState == "INITIALIZING") {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) return null
                    try {
                        Speaker.lock.wait(left)
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
                return if (Speaker.initState == "READY") Speaker.tts else null
            }
            Speaker.initState = "INITIALIZING"
            generationAtStart = Speaker.generation
        }
        val created = java.util.concurrent.atomic.AtomicReference<
            android.speech.tts.TextToSpeech?>()
        Handler(Looper.getMainLooper()).post {
            try {
                val engine = android.speech.tts.TextToSpeech(ctx) { status ->
                    var lateEngine: android.speech.tts.TextToSpeech? = null
                    synchronized(Speaker.lock) {
                        if (Speaker.generation != generationAtStart) {
                            // A sessão acabou durante a
                            // inicialização (shutdownSpeaker já
                            // rodou): não deixa motor ligado fora
                            // de sessão.
                            lateEngine = created.get()
                            if (Speaker.initState == "INITIALIZING") {
                                Speaker.initState = "NONE"
                            }
                        } else if (status ==
                            android.speech.tts.TextToSpeech.SUCCESS
                        ) {
                            val e = created.get()
                            val tag = if (e != null) pickTtsLanguage(e) else null
                            if (e != null && tag != null) {
                                Speaker.tts = e
                                Speaker.languageTag = tag
                                Speaker.initState = "READY"
                            } else {
                                // Sem idioma aceito: desliga o
                                // motor em vez de deixá-lo ligado
                                // e inútil até o processo morrer.
                                Speaker.initState = "FAILED"
                                lateEngine = e
                            }
                        } else {
                            Speaker.initState = "FAILED"
                            lateEngine = created.get()
                        }
                        Speaker.lock.notifyAll()
                    }
                    try {
                        lateEngine?.shutdown()
                    } catch (_: Exception) { /* já morto */ }
                }
                created.set(engine)
                engine.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(
                            android.media.AudioAttributes.CONTENT_TYPE_SPEECH
                        )
                        .build()
                )
                engine.setOnUtteranceProgressListener(
                    object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            synchronized(Speaker.lock) {
                                if (utteranceId == Speaker.pendingUtterance) {
                                    Speaker.pendingStarted = true
                                    Speaker.lock.notifyAll()
                                }
                            }
                        }

                        override fun onDone(utteranceId: String?) {
                            // Não limpa o pending: fala curtíssima
                            // pode começar e terminar antes de quem
                            // espera acordar, e apagar aqui faria a
                            // confirmação de início virar
                            // confirmed=false à toa. Quem limpa é
                            // o speak(), depois de ler o resultado.
                            synchronized(Speaker.lock) {
                                Speaker.lock.notifyAll()
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            synchronized(Speaker.lock) {
                                if (utteranceId == Speaker.pendingUtterance) {
                                    Speaker.pendingError = true
                                    Speaker.lock.notifyAll()
                                }
                            }
                        }

                        override fun onError(
                            utteranceId: String?, errorCode: Int
                        ) {
                            onError(utteranceId)
                        }
                    }
                )
            } catch (_: Exception) {
                synchronized(Speaker.lock) {
                    Speaker.initState = "FAILED"
                    Speaker.lock.notifyAll()
                }
            }
        }
        val deadline = System.currentTimeMillis() + TTS_INIT_TIMEOUT_MS
        synchronized(Speaker.lock) {
            while (Speaker.initState == "INITIALIZING") {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) {
                    // Timeout: marca FAILED para não esperar de
                    // novo neste comando. Se o OnInit tardio ainda
                    // chegar na mesma sessão, ele marca READY e o
                    // próximo speak usa o motor; se a sessão tiver
                    // acabado, a geração velha faz o callback
                    // desligar o motor em vez de repovoar.
                    Speaker.initState = "FAILED"
                    break
                }
                try {
                    Speaker.lock.wait(left)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            return if (Speaker.initState == "READY") Speaker.tts else null
        }
    }

    /** pt-BR → pt → padrão do aparelho. Devolve a tag aceita ou
     *  null se o motor não fala nenhum deles (dados de voz
     *  ausentes contam como não aceito: LANG_MISSING_DATA). */
    private fun pickTtsLanguage(
        engine: android.speech.tts.TextToSpeech
    ): String? {
        val candidates = listOf(
            java.util.Locale("pt", "BR") to "pt-BR",
            java.util.Locale("pt") to "pt",
            java.util.Locale.getDefault() to
                java.util.Locale.getDefault().toLanguageTag()
        )
        for ((locale, tag) in candidates) {
            val result = try {
                engine.setLanguage(locale)
            } catch (_: Exception) {
                android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (result != android.speech.tts.TextToSpeech.LANG_MISSING_DATA &&
                result != android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return tag
            }
        }
        return null
    }

    /** Espera o onStart da utterance: "started", "error" ou
     *  "timeout" (aceita pelo motor, início não provado). */
    private fun awaitUtteranceStart(utteranceId: String): String {
        val deadline = System.currentTimeMillis() + TTS_START_TIMEOUT_MS
        synchronized(Speaker.lock) {
            while (true) {
                if (Speaker.pendingUtterance == utteranceId &&
                    Speaker.pendingStarted
                ) {
                    return "started"
                }
                if (Speaker.pendingUtterance == utteranceId &&
                    Speaker.pendingError
                ) {
                    return "error"
                }
                // pending limpo sem erro = onDone rapidíssimo ou
                // shutdown no fim da sessão: se a sessão morreu,
                // quem chamou já falou o que deu — reporta
                // timeout (confirmed=false), sem fingir.
                if (Speaker.pendingUtterance != utteranceId) return "timeout"
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return "timeout"
                try {
                    Speaker.lock.wait(left)
                } catch (_: InterruptedException) {
                    return "timeout"
                }
            }
        }
    }
}
