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
        "assist_vibrate"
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
}
