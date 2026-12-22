package com.jonathas.musebridge

import android.os.Handler
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Ponte RelayService ↔ MuseAssistService, no mesmo processo (Frente
 * A, Fase 3).
 *
 * O AccessibilityService vive no processo do app, mas o RelayService
 * não pode falar direto com ele: o serviço de acessibilidade é
 * vinculado pelo SISTEMA (não pelo app), então o RelayService não tem
 * um binder dele. A ponte é um singleton que guarda a instância viva
 * do serviço (set/clear em onServiceConnected/onDestroy) e entrega
 * cada ação na main thread do serviço — gestos e ações de nó SÓ
 * funcionam na main thread — aguardando o resultado com
 * CountDownLatch + timeout.
 *
 * O serviço é exported=false e a ponte é só memória do processo: nada
 * aqui é exposto a outros apps.
 */
object AssistBridge {

    @Volatile
    private var service: MuseAssistService? = null

    /** Chamado pelo MuseAssistService em onServiceConnected. */
    fun set(svc: MuseAssistService) {
        service = svc
    }

    /** Chamado pelo MuseAssistService em onDestroy/onUnbind. */
    fun clear(svc: MuseAssistService) {
        if (service === svc) service = null
    }

    /** O serviço de acessibilidade está vivo (vinculado pelo
     *  sistema)? O AssistSession.start() exige isso. */
    fun isAlive(): Boolean = service != null

    /** Pacote em primeiro plano segundo o último
     *  TYPE_WINDOW_STATE_CHANGED, ou null se o serviço não está vivo. */
    fun currentPackage(): String? = service?.currentPackage

    /**
     * Executa uma ação de assistência no serviço e aguarda o
     * resultado. O trabalho roda na main thread do serviço; o
     * chamador (thread de comandos do RelayService) bloqueia no latch
     * até o timeout. Timeouts: 8 s para tap/swipe/type, 5 s para
     * screen e demais.
     *
     * Devolve sempre um JSONObject: {"ok": true, ...} ou
     * {"ok": false, "error": "<código>", "detail": "..."}.
     */
    fun execute(action: String, params: JSONObject, timeoutMs: Long): JSONObject {
        val svc = service ?: return errorResult("service_not_available")
        val latch = CountDownLatch(1)
        var result: JSONObject? = null
        val done: (JSONObject) -> Unit = { r ->
            result = r
            latch.countDown()
        }
        Handler(svc.mainLooper).post {
            try {
                svc.performAssistAction(action, params, done)
            } catch (e: Exception) {
                done(errorResult("action_failed", e.message ?: "exception"))
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result ?: errorResult("timeout", "action=$action")
    }

    /** Mostra a moldura — SÓ depois do ack do Muse (2026-12-21:
     *  "só deve aparecer quando o Muse realmente estiver
     *  conectado"). Quem chama é o RelayService ao validar ack/
     *  primeiro comando. Sem serviço vivo, nada acontece (a
     *  notificação persistente continua sendo o sinal). */
    fun showControlFrame() {
        try {
            service?.showControlFrame()
        } catch (_: Exception) { /* acessório */ }
    }

    /** Atualiza o cartão/destaque do modo guiado no overlay.
     *  Devolve false sem serviço de acessibilidade (guia degrada
     *  para notificação + aba Ajuda). */
    fun refreshGuide(): Boolean = try {
        service?.refreshGuide() ?: false
    } catch (_: Exception) {
        false
    }

    fun hideGuide() {
        try {
            service?.hideGuide()
        } catch (_: Exception) { /* acessório */ }
    }

    /** Sinal visual de ação direta executada (pulso da moldura).
     *  Acessório: sem serviço vivo, nada acontece. */
    fun flashControlFrame() {
        try {
            service?.flashControlFrame()
        } catch (_: Exception) { /* acessório */ }
    }

    fun errorResult(error: String, detail: String = ""): JSONObject =
        JSONObject().apply {
            put("ok", false)
            put("error", error)
            if (detail.isNotEmpty()) put("detail", detail)
        }

    fun okResult(): JSONObject = JSONObject().apply { put("ok", true) }
}
