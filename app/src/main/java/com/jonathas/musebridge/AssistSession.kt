package com.jonathas.musebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Estado da sessão de assistência remota (Frente A, Fase 1).
 *
 * Uma sessão por vez, e SÓ começa com toque físico no aparelho: o
 * start() é chamado pela UI do app (botão "Iniciar ajuda do Muse") e
 * NUNCA por comando vindo do relay. Sem objetivo declarado não há
 * sessão (goal vazio é recusado).
 *
 * Autenticação dos comandos (P1, espelho do que a Frente C faz no
 * script Python):
 *
 *   session_id = 128 bits aleatórios, em hex (32 caracteres).
 *   session_key = HMAC-SHA256(authKey(token),
 *                 ("assist-session-v1" + session_id_hex).encode())
 *   onde authKey(token) = SHA-256("muse-bridge-auth-v1" || token)
 *   (CryptoChannel.authKey). O token é a raiz de autenticação e
 *   nunca vira chave de cifra; a session_key só existe na memória
 *   durante a sessão e é zerada no fim.
 *
 *   Cada comando de assistência carrega `session_id`, `seq`
 *   (contador monotônico) e `hmac`, com:
 *     hmac = HMAC-SHA256(session_key, seq_be8 || canonical_json)
 *   em base64url sem padding, onde seq_be8 são os 8 bytes big-endian
 *   do seq e canonical_json é o JSON do comando SEM o campo "hmac",
 *   com as chaves ordenadas, separadores "," e ":", sem espaços,
 *   strings em UTF-8 cru (sem \uXXXX) e números inteiros em decimal
 *   — ou seja, o equivalente exato de
 *   json.dumps(cmd_sem_hmac, sort_keys=True, separators=(",", ":"),
 *   ensure_ascii=False) no Python. O HMAC é verificado ANTES do seq,
 *   para um seq forjado não conseguir travar o contador (mesma regra
 *   do envelope E2E v2).
 *
 * Fim automático: expiração (15 min), idle (3 min sem comando
 * validado), tela bloqueada/apagada, serviço de acessibilidade
 * desativado, chave expirada, pareamento revogado, guia
 * concluído e confirmado pelo usuário. Sem cooldown entre
 * sessões (2026-12-22): encerrou, pode iniciar outra na hora.
 * O estado vive em memória e tem um espelho em
 * SharedPreferences "assist_state" para a UI ler (active, session_id,
 * goal, started_at, expires_at, actions). O espelho é só um espelho:
 * depois que o processo morre ele pode ficar desatualizado; a UI deve
 * preferir AssistSession.isActive quando estiver no mesmo processo.
 */
object AssistSession {

    /** Resultado da validação de um comando de assistência. */
    sealed class Validation {
        object Ok : Validation()
        data class Err(val code: String, val detail: String = "") : Validation()
    }

    /** Observador de mudanças de estado (RelayService e
     *  MuseAssistService registram um cada). Chamado de forma
     *  síncrona, na thread de quem chamou start()/end(). */
    interface Listener {
        fun onSessionStarted(sessionId: String, goal: String, expiresInMs: Long)
        fun onSessionEnded(reason: String)
    }

    /** Resultado do start() chamado pela UI. */
    sealed class StartResult {
        data class Started(val sessionId: String, val expiresInMs: Long) : StartResult()
        data class Failed(val reason: String) : StartResult()
    }

    private const val PREFS = "assist_state"

    /** Comandos de comunicação isentos do rate limit de ação. */
    val COMM_ACTIONS = setOf(
        "assist_feedback", "assist_speak", "assist_speak_stop",
        "assist_guide", "assist_end"
    )
    const val MAX_COMM_PER_SESSION = 300
    private const val DOMAIN = "assist-session-v1"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<Listener>()

    private var appContext: Context? = null
    private var active = false
    private var sessionIdHex = ""
    private var sessionKey: ByteArray = ByteArray(0)
    private var goalText = ""
    private var startedAtMs = 0L
    private var expiresAtMs = 0L
    private var lastSeq = 0L
    private var actionCount = 0
    /** Comandos de comunicação (feedback/fala/guia/fim): teto
     *  próprio, sem rate limit de ação — ver validate(). */
    private var commCount = 0
    /** Último comando validado (para o idle timeout). */
    private var lastActionAtMs = 0L
    /** Última ação executada (para o rate limit de 1 ação/2 s). */
    private var lastActionExecutedAtMs = 0L
    private var lastEndAtMs = 0L
    /** Quando o Muse confirmou recebimento do assist-start
     *  (ack assinado ou primeiro comando validado); 0 = ainda
     *  aguardando. O idle de 3 min só começa daqui (transparência
     *  2026-12-21: antes ele matava a sessão enquanto o usuário
     *  esperava o Muse conectar, vendo só o relógio). */
    private var ackedAtMs = 0L
    /** Marcos de latência (2026-12-24): sinal sem conteúdo
     *  postado, Muse entrou na sala, primeiro feedback.
     *  0 = ainda não aconteceu. Ver LatencyPolicy. */
    private var signalAtMs = 0L
    private var museConnectedAtMs = 0L
    private var firstFeedbackAtMs = 0L
    /** Linha do tempo da sessão (fatos com horário), espelhada
     *  em prefs para a aba Ajuda mostrar em tempo real e depois
     *  do fim. Textos genéricos: nunca conteúdo de tela. */
    private val timeline = mutableListOf<Pair<Long, String>>()
    private var screenOffReceiver: BroadcastReceiver? = null

    private val expiryRunnable = Runnable { end("expired") }
    private val idleRunnable = Runnable { end("idle") }

    fun addListener(l: Listener) {
        synchronized(this) { listeners.add(l) }
    }

    fun removeListener(l: Listener) {
        synchronized(this) { listeners.remove(l) }
    }

    val isActive: Boolean
        @Synchronized get() = active

    val sessionId: String?
        @Synchronized get() = if (active) sessionIdHex else null

    val goal: String?
        @Synchronized get() = if (active) goalText else null

    /** Próximo seq aceito. Vai no assist-start (e nas respostas)
     *  para um processo novo do cliente continuar a contagem em
     *  vez de reiniciar em 1 e tomar replayed_seq (teste real
     *  2026-12-13). Não enfraquece o anti-replay: o seq continua
     *  monotônico, o HMAC é verificado antes dele e o hint viaja
     *  dentro do canal E2E — quem não tem o token não assina nada
     *  com seq novo, e replay de comando capturado continua
     *  recusado porque o lastSeq já passou dele. */
    @Synchronized
    fun nextSeq(): Long = lastSeq + 1

    val sessionStartedAtMs: Long
        @Synchronized get() = if (active) startedAtMs else 0L

    val sessionAckedAtMs: Long
        @Synchronized get() = ackedAtMs

    val isAcked: Boolean
        @Synchronized get() = active && ackedAtMs > 0L

    /** Cópia da linha do tempo (horário, texto), mais antiga
     *  primeiro. Vale também depois do fim (última sessão). */
    @Synchronized
    fun timelineEvents(): List<Pair<Long, String>> = timeline.toList()

    @Synchronized
    fun remainingMs(): Long =
        if (active) (expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L) else 0L

    /**
     * Inicia a sessão. SÓ pode ser chamado pela UI do app (toque
     * físico no aparelho) — nunca por comando de relay. Recusa se já
     * houver sessão ativa, se o goal estiver
     * vazio, se a rede não permitir sessão (mesma regra dos uploads,
     * AssistPolicy.isSessionNetworkAllowed), se a chave expirou ou se
     * o serviço de acessibilidade não estiver ativo (sem ele a sessão
     * não consegue fazer nada; a UI orienta a ativação e o usuário
     * tenta de novo).
     */
    @Synchronized
    private fun startLocked(context: Context, goal: String): StartResult {
        val now = System.currentTimeMillis()
        if (active) return StartResult.Failed("session_already_active")
        // Sem espera entre sessões (cooldown zerado em
        // AssistPolicy, 2026-12-22): a guarda só vale se um dia
        // o cooldown voltar a ser positivo.
        if (AssistPolicy.COOLDOWN_BETWEEN_SESSIONS_MS > 0 &&
            now - lastEndAtMs < AssistPolicy.COOLDOWN_BETWEEN_SESSIONS_MS
        ) {
            return StartResult.Failed("cooldown")
        }
        if (goal.isBlank()) return StartResult.Failed("empty_goal")
        val appCtx = context.applicationContext
        if (!AssistPolicy.isSessionNetworkAllowed(appCtx)) {
            return StartResult.Failed("network_not_allowed")
        }
        if (PairingStore(appCtx).isExpired()) {
            return StartResult.Failed("key_expired")
        }
        // Sem acessibilidade a sessão AINDA começa (2026-12-21):
        // o Muse pode falar, devolutivar e GUIAR passo a passo
        // (cartão na aba Ajuda + notificação); só não lê a tela
        // nem toca nela. Antes o start era recusado e o usuário
        // ficava sem ajuda nenhuma justamente quando precisava
        // de guia para ativar o serviço.
        val accessibilityOn = AssistBridge.isAlive()
        val idBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        sessionIdHex = idBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val token = PairingStore(appCtx).token()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(CryptoChannel.authKey(token), "HmacSHA256"))
        sessionKey = mac.doFinal((DOMAIN + sessionIdHex).toByteArray(Charsets.UTF_8))
        goalText = goal.trim()
        startedAtMs = now
        expiresAtMs = now + AssistPolicy.SESSION_MAX_MS
        lastSeq = 0L
        actionCount = 0
        commCount = 0
        ackedAtMs = 0L
        signalAtMs = 0L
        museConnectedAtMs = 0L
        firstFeedbackAtMs = 0L
        timeline.clear()
        lastActionAtMs = now
        lastActionExecutedAtMs = 0L
        active = true
        appContext = appCtx
        // Devolutiva é da sessão: a anterior não pode aparecer
        // como se fosse desta (aba Ajuda lê o espelho).
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("last_feedback_status")
            .remove("last_feedback_message")
            .remove("last_feedback_at")
            .remove("last_feedback_session")
            .remove("goal_box_clear_pending")
            // Nova sessão começa limpa (2026-12-22): confirmação
            // breve e espelho da sessão anterior somem no start.
            .remove("last_summary")
            .remove("timeline_json")
            .apply()
        registerScreenOffReceiver(appCtx)
        mainHandler.postDelayed(expiryRunnable, AssistPolicy.SESSION_MAX_MS)
        // Idle NÃO começa aqui: ele mede silêncio DEPOIS que o
        // Muse assumiu (ack/primeiro comando). Antes disso a
        // espera é limitada pela expiração de 15 min e avisada
        // em 30 s/90 s (AssistTransparencyPolicy).
        addTimelineEventLocked(now, "Pedido enviado — aguardando o Muse")
        if (!accessibilityOn) {
            addTimelineEventLocked(
                now,
                "Acessibilidade desligada: posso guiar, mas não " +
                    "tocar por você"
            )
        }
        writeMirror(appCtx)
        return StartResult.Started(sessionIdHex, AssistPolicy.SESSION_MAX_MS)
    }

    fun start(context: Context, goal: String): StartResult {
        val result = startLocked(context, goal)
        // Notifica os listeners SEM o lock: o RelayService envia pelo
        // relay a partir daqui e não pode travar o estado da sessão.
        if (result is StartResult.Started) {
            val snapshot = synchronized(this) { listeners.toList() }
            snapshot.forEach {
                it.onSessionStarted(result.sessionId, goal.trim(), result.expiresInMs)
            }
        }
        return result
    }

    /**
     * Valida um comando de assistência, nesta ordem (§3.6 do
     * documento de segurança): sessão ativa e não expirada, session_id
     * igual, HMAC da sessão válido (verificado ANTES do seq), seq
     * maior que o último, rate limit (1 ação/2 s) e máximo de 150
     * ações. Quando válido, consome o seq, conta a ação e reinicia o
     * idle timer. Não executa nada: só valida.
     */
    @Synchronized
    fun validate(cmd: JSONObject): Validation {
        val now = System.currentTimeMillis()
        if (!active) return Validation.Err("session_not_active")
        if (now >= expiresAtMs) {
            // Encerra com notificação aos listeners (assist-ended,
            // moldura, notificação): endLocked() aqui deixaria a UI e
            // o Muse sem saber que a sessão morreu.
            end("expired")
            return Validation.Err("session_not_active", "expired")
        }
        if (ackedAtMs > 0L &&
            now - lastActionAtMs >= AssistPolicy.IDLE_TIMEOUT_MS
        ) {
            end("idle")
            return Validation.Err("session_not_active", "idle")
        }
        if (cmd.optString("session_id", "") != sessionIdHex) {
            return Validation.Err("session_not_active", "wrong_session")
        }
        val seq = cmd.optLong("seq", -1)
        val hmacB64 = cmd.optString("hmac", "")
        if (seq < 0 || hmacB64.isEmpty()) {
            return Validation.Err("bad_session_hmac", "missing_seq_or_hmac")
        }
        if (!verifySessionHmac(cmd, seq, hmacB64)) {
            return Validation.Err("bad_session_hmac")
        }
        if (seq <= lastSeq) {
            return Validation.Err("replayed_seq")
        }
        // Comunicação não é ação na tela (causa raiz do
        // action_blocked de 2026-12-21): feedback, fala, guia e
        // fim NÃO entram no rate limit de 1 ação/2 s nem no teto
        // de ações. Naquela noite o Muse mandou info → speak →
        // settings em sequência rápida; speak e settings caíram
        // em rate_limited e o failed logo após o needs_tap
        // também — a devolutiva final nunca chegou e a sessão
        // ficou aberta sem fechamento. Devolutiva é exibição e
        // fala é orientação: nunca bloqueadas por ritmo de ação.
        // Teto próprio generoso contra spam de notificação.
        val action0 = cmd.optString("cmd", "")
        val isComm = action0 in COMM_ACTIONS
        if (isComm) {
            if (commCount >= MAX_COMM_PER_SESSION) {
                return Validation.Err(
                    "action_blocked", "max_comm_reached"
                )
            }
        } else {
            if (now - lastActionExecutedAtMs <
                AssistPolicy.MIN_ACTION_INTERVAL_MS
            ) {
                return Validation.Err("action_blocked", "rate_limited")
            }
            if (actionCount >= AssistPolicy.MAX_ACTIONS_PER_SESSION) {
                return Validation.Err(
                    "action_blocked", "max_actions_reached"
                )
            }
        }
        lastSeq = seq
        if (isComm) {
            commCount++
        } else {
            actionCount++
            lastActionExecutedAtMs = now
        }
        lastActionAtMs = now
        // Primeiro comando validado também confirma recebimento
        // do assist-start (cliente antigo sem ack): para o
        // reenvio, começa o idle e entra na linha do tempo.
        markAckedLocked(now)
        val action = action0
        if (action != "assist_feedback" && action != "assist_end" &&
            action != "assist_guide"
        ) {
            addTimelineEventLocked(
                now, AssistTransparencyPolicy.actionEventText(action)
            )
        }
        mainHandler.removeCallbacks(idleRunnable)
        mainHandler.postDelayed(idleRunnable, AssistPolicy.IDLE_TIMEOUT_MS)
        appContext?.let { writeMirror(it) }
        return Validation.Ok
    }

    /**
     * Registra a devolutiva do Muse (assist_feedback já validado
     * pela sessão e pela AssistFeedbackPolicy) no espelho que a
     * aba Ajuda lê. Não encerra nada aqui: quem decide o fim é o
     * RelayService, que notifica e, se terminal, chama end() —
     * o resumo do endLocked inclui esta devolutiva.
     */
    @Synchronized
    fun recordFeedback(status: String, message: String) {
        if (!active) return
        if (firstFeedbackAtMs == 0L) {
            firstFeedbackAtMs = System.currentTimeMillis()
        }
        addTimelineEventLocked(
            System.currentTimeMillis(),
            "${AssistFeedbackPolicy.titleFor(status)}: $message"
        )
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString("last_feedback_status", status)
            ?.putString("last_feedback_message", message)
            ?.putLong("last_feedback_at", System.currentTimeMillis())
            ?.putString("last_feedback_session", sessionIdHex)
            ?.apply()
    }

    /**
     * Confirmação de recebimento do assist-start (assist_ack,
     * envelope assinado igual aos comandos): HMAC antes do seq,
     * seq monotônico, mas SEM rate limit nem contagem de ação —
     * ack não é ação na tela e não pode bloquear a devolutiva
     * info que vem logo depois. Marca acked (para o reenvio do
     * assist-start), começa o idle e registra na linha do tempo.
     */
    @Synchronized
    fun validateAck(cmd: JSONObject): Validation {
        val now = System.currentTimeMillis()
        if (!active) return Validation.Err("session_not_active")
        if (now >= expiresAtMs) {
            end("expired")
            return Validation.Err("session_not_active", "expired")
        }
        if (cmd.optString("session_id", "") != sessionIdHex) {
            return Validation.Err("session_not_active", "wrong_session")
        }
        val seq = cmd.optLong("seq", -1)
        val hmacB64 = cmd.optString("hmac", "")
        if (seq < 0 || hmacB64.isEmpty()) {
            return Validation.Err("bad_session_hmac", "missing_seq_or_hmac")
        }
        if (!verifySessionHmac(cmd, seq, hmacB64)) {
            return Validation.Err("bad_session_hmac")
        }
        if (seq <= lastSeq) return Validation.Err("replayed_seq")
        lastSeq = seq
        lastActionAtMs = now
        markAckedLocked(now)
        mainHandler.removeCallbacks(idleRunnable)
        mainHandler.postDelayed(idleRunnable, AssistPolicy.IDLE_TIMEOUT_MS)
        appContext?.let { writeMirror(it) }
        return Validation.Ok
    }

    /** Fato do modo guiado na linha do tempo. */
    @Synchronized
    fun recordGuideEvent(text: String) {
        if (!active) return
        addTimelineEventLocked(System.currentTimeMillis(), text)
        appContext?.let { writeMirror(it) }
    }

    /** Muse entrou na sala / canal pronto durante a espera:
     *  fato na linha do tempo (uma vez, antes do ack). */
    @Synchronized
    fun recordMuseConnected() {
        if (!active || ackedAtMs > 0L) return
        if (museConnectedAtMs == 0L) {
            museConnectedAtMs = System.currentTimeMillis()
        }
        val text = "Muse conectou — enviando seu pedido"
        if (timeline.lastOrNull()?.second == text) return
        addTimelineEventLocked(System.currentTimeMillis(), text)
        appContext?.let { writeMirror(it) }
    }

    /** Aviso de espera (30 s/90 s) na linha do tempo. */
    @Synchronized
    fun recordWaitingWarning(level: Int) {
        if (!active || ackedAtMs > 0L) return
        addTimelineEventLocked(
            System.currentTimeMillis(),
            AssistTransparencyPolicy.warningText(level)
        )
        appContext?.let { writeMirror(it) }
    }

    /** Marca a confirmação uma vez só (ack ou 1º comando). */
    private fun markAckedLocked(now: Long) {
        if (ackedAtMs > 0L) return
        ackedAtMs = now
        addTimelineEventLocked(
            now,
            "Muse recebeu seu pedido (" +
                LatencyPolicy.formatElapsed(now - startedAtMs) +
                " após o pedido)"
        )
    }

    /** Sinal sem conteúdo postado no relay (ping imediato). */
    @Synchronized
    fun recordSignalSent() {
        if (!active || signalAtMs > 0L) return
        signalAtMs = System.currentTimeMillis()
    }

    /** Resumo dos marcos de latência para o Histórico. */
    @Synchronized
    fun latencySummary(): String = LatencyPolicy.summary(
        startedAtMs, signalAtMs, museConnectedAtMs,
        ackedAtMs, firstFeedbackAtMs
    )

    /** Instante do pedido (para o assist-start carregar e o
     *  cliente medir pedido→ack do lado dele). */
    @Synchronized
    fun requestedAtMs(): Long = if (active) startedAtMs else 0L

    /** Acrescenta fato à linha do tempo (teto, espelho em
     *  prefs). Chamado sempre com o lock. */
    private fun addTimelineEventLocked(atMs: Long, text: String) {
        timeline.add(atMs to text)
        while (timeline.size >
            AssistTransparencyPolicy.MAX_TIMELINE_EVENTS
        ) {
            timeline.removeAt(0)
        }
        appContext?.let { writeTimelineMirror(it) }
    }

    private fun writeTimelineMirror(ctx: Context) {
        val arr = JSONArray()
        for ((at, text) in timeline) {
            arr.put(JSONObject().put("at", at).put("text", text))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("timeline_json", arr.toString())
            .putLong("acked_at", ackedAtMs)
            .apply()
    }

    /** Encerra a sessão (idempotente): limpa o estado, zera a chave,
     *  cancela os timers, remove o receiver de tela apagada, limpa o
     *  espelho e avisa os listeners (que removem a moldura e restauram
     *  a notificação). */
    fun end(reason: String) {
        val snapshot: List<Listener>
        synchronized(this) {
            if (!active) return
            endLocked(reason)
            snapshot = listeners.toList()
        }
        snapshot.forEach { it.onSessionEnded(reason) }
    }

    /** Parte do end() que roda já com o lock. Não notifica os
     *  listeners: quem chama decide. Grava o resumo da sessão
     *  (objetivo, ações, motivo, hora) para a aba Ajuda mostrar. */
    private fun endLocked(reason: String) {
        mainHandler.removeCallbacks(expiryRunnable)
        mainHandler.removeCallbacks(idleRunnable)
        unregisterScreenOffReceiver()
        val finishedGoal = goalText
        val finishedActions = actionCount
        val finishedAt = System.currentTimeMillis()
        addTimelineEventLocked(
            finishedAt, "Sessão encerrada (${reasonLabel(reason)})"
        )
        // A linha do tempo morre com a sessão (2026-12-22): o
        // evento de encerramento acima só existia para o espelho
        // antigo; a confirmação breve é o last_summary. Limpar
        // a memória aqui + remover o espelho abaixo garante que
        // nenhum caminho (UI observando ou não) mostre o
        // histórico depois do fim.
        timeline.clear()
        sessionKey.fill(0)
        sessionKey = ByteArray(0)
        sessionIdHex = ""
        goalText = ""
        active = false
        lastEndAtMs = finishedAt
        appContext?.let {
            val time = java.text.SimpleDateFormat(
                "HH:mm", java.util.Locale("pt", "BR")
            ).format(java.util.Date(finishedAt))
            val noun = if (finishedActions == 1) "ação" else "ações"
            var summary = "Última sessão: $finishedGoal — $finishedActions $noun" +
                " — encerrada (${reasonLabel(reason)}) às $time."
            // Devolutiva do Muse entra no resumo: o cartão da
            // última sessão mostra o resultado nas palavras dele,
            // não só o motivo mecânico do fim (regra 2026-12-20).
            val prefs = it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val feedback = prefs.getString("last_feedback_message", null)
            if (!feedback.isNullOrBlank()) {
                val title = AssistFeedbackPolicy.titleFor(
                    prefs.getString("last_feedback_status", "") ?: ""
                )
                summary += "\n$title: $feedback"
            }
            prefs.edit()
                .putBoolean("active", false)
                .putLong("last_end_at", lastEndAtMs)
                .putString("last_summary", summary)
                // Limpeza ao encerrar (2026-12-22): linha do
                // tempo, devolutiva e objetivo não ficam na aba
                // Ajuda depois do fim — só a confirmação breve
                // (last_summary) por 8 s, via
                // AssistSessionCleanupPolicy. Apagar o espelho
                // aqui é o que impede o histórico de ressuscitar
                // com app em segundo plano/processo recriado.
                .remove("timeline_json")
                .remove("acked_at")
                .remove("last_feedback_status")
                .remove("last_feedback_message")
                .remove("last_feedback_at")
                .remove("last_feedback_session")
                // "O app tem que receber uma notificação e limpar
                // o caixa de pedido" (2026-12-20): a limpeza não
                // pode depender de a aba Ajuda ter OBSERVADO a
                // transição rodando->encerrada (app em segundo
                // plano/recriado ressuscitava o texto restaurado).
                // O flag persiste até a UI limpar uma vez.
                .putBoolean("goal_box_clear_pending", true)
                .apply()
        }
    }

    /** Motivo do fim da sessão em pt-BR, para o resumo na UI. */
    private fun reasonLabel(reason: String): String = when (reason) {
        "user_stop" -> "parada pelo Jonathas"
        "expired" -> "tempo esgotado (15 min)"
        "idle" -> "sem comandos por 3 min"
        "screen_off" -> "tela bloqueada/apagada"
        "pairing_revoked" -> "pareamento revogado"
        "key_expired" -> "chave expirada"
        "assist_service_disabled" -> "serviço de acessibilidade desligado"
        "guide_completed" -> "concluída — você confirmou que deu certo"
        "muse_done" -> "concluída pelo Muse"
        "muse_failed" -> "o Muse não conseguiu concluir"
        "muse_end", "muse-ended" -> "encerrada pelo Muse"
        else -> reason
    }

    /** Tela desbloqueada? O Android não deixa desbloquear pelo
     *  serviço; se a tela travar, a sessão já morreu pelo receiver
     *  de ACTION_SCREEN_OFF, mas cada ação confere de novo. */
    fun isUnlocked(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE)
            as android.app.KeyguardManager
        return !km.isKeyguardLocked
    }

    /** Tela acesa? (Se apagou, o receiver já encerrou a sessão; esta
     *  é a segunda checagem, antes de cada ação.) */
    fun isScreenOn(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as android.os.PowerManager
        return pm.isInteractive
    }

    private fun registerScreenOffReceiver(ctx: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) end("screen_off")
            }
        }
        try {
            // O overload com flag (RECEIVER_NOT_EXPORTED) só existe
            // a partir da API 33; abaixo disso, o overload antigo.
            if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.TIRAMISU
            ) {
                ctx.registerReceiver(
                    receiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            }
            screenOffReceiver = receiver
        } catch (_: Exception) {
            // Sem o receiver, o idle timeout e a checagem de
            // isScreenOn/isUnlocked antes de cada ação continuam
            // encerrando a sessão; só perde o fim imediato.
            screenOffReceiver = null
        }
    }

    private fun unregisterScreenOffReceiver() {
        val receiver = screenOffReceiver ?: return
        screenOffReceiver = null
        try {
            appContext?.unregisterReceiver(receiver)
        } catch (_: Exception) { /* já removido */ }
    }

    private fun writeMirror(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("active", active)
            .putString("session_id", sessionIdHex)
            .putString("goal", goalText)
            .putLong("started_at", startedAtMs)
            .putLong("expires_at", expiresAtMs)
            .putInt("actions", actionCount)
            .putLong("acked_at", ackedAtMs)
            .apply()
    }

    /** HMAC-SHA256(session_key, seq_be8 || canonical_json_sem_hmac),
     *  comparado com MessageDigest.isEqual (tempo constante). */
    private fun verifySessionHmac(cmd: JSONObject, seq: Long, hmacB64: String): Boolean {
        return try {
            val canonical = canonicalJson(cmd).toByteArray(Charsets.UTF_8)
            val input = ByteBuffer.allocate(8).putLong(seq).array() + canonical
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(sessionKey, "HmacSHA256"))
            val expected = mac.doFinal(input)
            MessageDigest.isEqual(expected, CryptoChannel.b64decode(hmacB64))
        } catch (_: Exception) {
            false
        }
    }

    /**
     * JSON canônico do comando SEM o campo "hmac": chaves ordenadas,
     * separadores "," e ":", sem espaços, strings em UTF-8 cru.
     * Espelho exato de json.dumps(cmd_sem_hmac, sort_keys=True,
     * separators=(",", ":"), ensure_ascii=False) no Python, MAIS o
     * escape de "/" como "\/": o JSONObject.quote escapa a barra e
     * o json.dumps não escapa — o lado Python aplica o mesmo replace
     * (ver canonical_json em muse_relay_assist.py). Qualquer diferença
     * aqui quebra a verificação nos dois lados.
     */
    private fun canonicalJson(obj: JSONObject): String {
        val keys = obj.keys().asSequence().toList().sorted()
        val sb = StringBuilder("{")
        var first = true
        for (k in keys) {
            if (k == "hmac") continue
            if (!first) sb.append(",")
            first = false
            sb.append(JSONObject.quote(k)).append(":")
                .append(canonicalValue(obj.get(k)))
        }
        sb.append("}")
        return sb.toString()
    }

    private fun canonicalValue(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> canonicalJson(v)
        is JSONArray -> {
            val sb = StringBuilder("[")
            for (i in 0 until v.length()) {
                if (i > 0) sb.append(",")
                sb.append(canonicalValue(v.get(i)))
            }
            sb.append("]")
            sb.toString()
        }
        is String -> JSONObject.quote(v)
        is Boolean, is Number -> v.toString()
        else -> JSONObject.quote(v.toString())
    }
}
