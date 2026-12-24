package com.jonathas.musebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

/**
 * Serviço de acessibilidade da assistência remota (Frente A, Fase 1).
 *
 * O serviço SÓ lê a árvore da janela ativa e executa gestos/ações sob
 * demanda: não escuta eventos continuamente nem lê notificações. O
 * eventos observados são TYPE_WINDOW_STATE_CHANGED (pacote/activity
 * em primeiro plano) e TYPE_VIEW_SCROLLED (reposicionar a bolinha
 * do modo guiado na rolagem; sem guia ativo, ignorado) — ver
 * res/xml/assist_service_config.xml.
 *
 * Tudo aqui roda na main thread (gestos e ações de nó exigem isso);
 * o AssistBridge posta o trabalho aqui e aguarda o resultado.
 *
 * Antes de CADA ação, nesta ordem (§3.6): o pacote em primeiro plano
 * (da raiz da janela ativa, fonte autoritativa) não está bloqueado
 * (AssistPolicy.isPackageBlocked) e não é diálogo de permissão do
 * sistema; nenhuma janela de overlay de outro pacote por cima
 * (getWindows()); o nó existe, está visível, dentro da tela e é do
 * pacote esperado; o nó não é senha nem confirmação financeira.
 * NUNCA ACTION_PASTE, nunca leitura de clipboard.
 *
 * O indicador de toque aparece ~400 ms ANTES do toque (para o
 * Jonathas ver onde o Muse vai clicar), pulsa durante o toque e some
 * ~300 ms depois. A moldura da sessão é mostrada/escondida pelo
 * listener do AssistSession.
 *
 * A sessão morre junto com o serviço: onUnbind/onDestroy encerram a
 * sessão (serviço desativado), removem moldura e indicador.
 */
class MuseAssistService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var controlFrame: AssistControlFrame
    private lateinit var touchIndicator: AssistTouchIndicator
    private lateinit var guideOverlay: AssistGuideOverlay

    /** Pacote em primeiro plano (último TYPE_WINDOW_STATE_CHANGED). */
    @Volatile
    var currentPackage: String? = null
        private set

    /** Activity em primeiro plano (className do último
     *  TYPE_WINDOW_STATE_CHANGED). */
    @Volatile
    var currentActivity: String? = null
        private set

    private val sessionListener = object : AssistSession.Listener {
        override fun onSessionStarted(sessionId: String, goal: String, expiresInMs: Long) {
            // Moldura NÃO aparece na espera (2026-12-21): só
            // quando o Muse conectou e confirmou (ack), via
            // AssistBridge.showControlFrame() do RelayService.
        }

        override fun onSessionEnded(reason: String) {
            AssistGuideState.clear()
            mainHandler.post {
                controlFrame.hide()
                touchIndicator.hide()
                if (::guideOverlay.isInitialized) guideOverlay.hide()
            }
        }
    }

    /** Guia avançou/concluiu/cancelou: redesenha ou esconde. */
    private val guideListener = object : AssistGuideState.Listener {
        override fun onGuideEvent(event: String, index: Int, total: Int) {
            mainHandler.post {
                if (AssistGuideState.isActive) refreshGuide()
                else if (::guideOverlay.isInitialized) {
                    guideOverlay.hide()
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        controlFrame = AssistControlFrame(this) { AssistSession.end("user_stop") }
        touchIndicator = AssistTouchIndicator(this)
        guideOverlay = AssistGuideOverlay(this)
        AssistBridge.set(this)
        AssistSession.addListener(sessionListener)
        AssistGuideState.addListener(guideListener)
        // Se o processo morreu no meio de uma sessão, o estado em
        // memória se foi; o espelho em prefs pode dizer "ativa", mas
        // sem sessão viva não há o que mostrar. A moldura só aparece
        // em onSessionStarted de uma sessão nova.
        if (AssistSession.isAcked) controlFrame.show()
        if (AssistGuideState.isActive) refreshGuide()
    }

    /** Último reposicionamento do guia por rolagem (throttle). */
    private var lastGuideScrollRefreshMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Rolagem durante o guia: a bolinha acompanha o alvo
        // (reprocurado pelo texto). Throttle de 150 ms para não
        // redesenhar a cada frame de scroll; sem guia, ignora.
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (!AssistGuideState.isActive) return
            val now = System.currentTimeMillis()
            if (now - lastGuideScrollRefreshMs < 150L) return
            lastGuideScrollRefreshMs = now
            mainHandler.post { refreshGuide() }
            return
        }
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        event.packageName?.toString()?.let { currentPackage = it }
        event.className?.toString()?.let { currentActivity = it }
        // Modo guiado: avanço automático quando a tela vira a
        // esperada pelo passo atual; senão, redesenha o destaque
        // (o alvo pode ter aparecido/mudado de lugar).
        val current = AssistGuideState.current() ?: return
        val (guide, idx) = current
        val step = guide.steps[idx]
        if (AssistGuidePolicy.expects(step, currentPackage, null)) {
            AssistGuideState.next(auto = true)
        } else {
            mainHandler.post { refreshGuide() }
        }
    }

    /** Moldura só com Muse conectado+ack (chamado pelo
     *  RelayService via AssistBridge). */
    fun showControlFrame() {
        mainHandler.post { controlFrame.show() }
    }

    /** Desenha o passo atual do guia: cartão + destaque no alvo
     *  (texto procurado na janela ativa; fallback bounds do
     *  dump). false = sem guia ativo. */
    fun refreshGuide(): Boolean {
        val (guide, idx) = AssistGuideState.current() ?: return false
        val step = guide.steps[idx]
        mainHandler.post {
            var target: Rect? = null
            if (step.targetText.isNotEmpty()) {
                target = findNodeBounds(step.targetText)
            }
            // Bounds do dump só valem sem target_text: com texto,
            // alvo não encontrado (rolou para fora/sumiu) esconde
            // a bolinha em vez de apontar posição velha inventada.
            if (target == null && step.targetText.isEmpty() &&
                step.bounds != null
            ) {
                target = Rect(
                    step.bounds[0], step.bounds[1],
                    step.bounds[2], step.bounds[3]
                )
            }
            // Avanço por texto esperado já visível.
            if (step.expectText.isNotEmpty() &&
                findNodeBounds(step.expectText) != null
            ) {
                AssistGuideState.next(auto = true)
                return@post
            }
            if (::guideOverlay.isInitialized) {
                guideOverlay.show(
                    guide.title, idx, guide.steps.size, step.text,
                    target
                )
            }
        }
        return true
    }

    fun hideGuide() {
        mainHandler.post {
            if (::guideOverlay.isInitialized) guideOverlay.hide()
        }
    }

    /** Bounds do primeiro nó visível com este texto (busca
     *  limitada na janela ativa). Nunca lê campo de senha. */
    private fun findNodeBounds(text: String): Rect? {
        val root = rootInActiveWindow ?: return null
        try {
            val found = root.findAccessibilityNodeInfosByText(text)
            for (node in found) {
                if (node.isPassword) continue
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty) return r
            }
        } catch (_: Exception) { /* sem alvo: só cartão */ }
        return null
    }

    override fun onInterrupt() {
        // Nada contínuo para interromper: as ações são sob demanda.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // Serviço desativado (ou desvinculado): a sessão termina.
        AssistSession.end("service_disabled")
        AssistBridge.clear(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AssistSession.end("service_disabled")
        AssistSession.removeListener(sessionListener)
        AssistGuideState.removeListener(guideListener)
        AssistBridge.clear(this)
        try {
            controlFrame.hide()
        } catch (_: Exception) { /* serviço morrendo */ }
        try {
            touchIndicator.hide()
        } catch (_: Exception) { /* serviço morrendo */ }
        super.onDestroy()
    }

    /** Pulso breve da moldura quando uma ação direta executa
     *  (lanterna, volume...): sinal visual sem toque na tela. */
    fun flashControlFrame() {
        mainHandler.post {
            try {
                controlFrame.flash()
            } catch (_: Exception) { /* moldura acessória */ }
        }
    }

    // ------------------------------------------------------------------
    // Ponto de entrada (chamado pelo AssistBridge, na main thread).
    // done() é chamado exatamente uma vez, sempre.
    // ------------------------------------------------------------------

    fun performAssistAction(action: String, params: JSONObject, done: (JSONObject) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { performAssistAction(action, params, done) }
            return
        }
        var doneCalled = false
        val doneOnce: (JSONObject) -> Unit = { r ->
            if (!doneCalled) {
                doneCalled = true
                done(r)
            }
        }
        try {
            when (action) {
                "assist_screen" -> doneOnce(screenDump())
                "assist_tap" -> tap(params, doneOnce)
                "assist_swipe" -> swipe(params, doneOnce)
                "assist_type" -> type(params, doneOnce)
                "assist_scroll" -> scroll(params, doneOnce)
                "assist_back" -> doneOnce(globalAction(GLOBAL_ACTION_BACK))
                "assist_home" -> doneOnce(globalAction(GLOBAL_ACTION_HOME))
                "assist_recents" -> doneOnce(globalAction(GLOBAL_ACTION_RECENTS))
                "assist_notifications" ->
                    doneOnce(globalAction(GLOBAL_ACTION_NOTIFICATIONS))
                "assist_quick_settings" ->
                    doneOnce(globalAction(GLOBAL_ACTION_QUICK_SETTINGS))
                // Bloquear a tela encerra a sessão (tela apagada):
                // é o objetivo em si quando o Jonathas pede.
                "assist_lock" -> doneOnce(
                    if (android.os.Build.VERSION.SDK_INT >= 28) {
                        globalAction(GLOBAL_ACTION_LOCK_SCREEN)
                    } else {
                        AssistBridge.errorResult(
                            "action_blocked", "lock_unsupported"
                        )
                    }
                )
                "assist_open" -> open(params, doneOnce)
                else -> doneOnce(AssistBridge.errorResult("unknown_action", action))
            }
        } catch (e: Exception) {
            doneOnce(AssistBridge.errorResult("action_failed", e.message ?: "exception"))
        }
    }

    // ------------------------------------------------------------------
    // Ações.
    // ------------------------------------------------------------------

    /** Dump da janela ativa (o RelayService devolve ele ao Muse).
     *  O dump é o dado mais sensível da sessão, então passa pelo gate
     *  (pacote bloqueado / diálogo de permissão / overlay) mesmo
     *  sendo só leitura. */
    private fun screenDump(): JSONObject {
        when (val g = gateCheck()) {
            is GateResult.Refused -> return g.error
            is GateResult.Ok -> { /* segue */ }
        }
        val root = rootInActiveWindow
        return try {
            val dump = ScreenDump.build(
                root, root?.packageName?.toString() ?: currentPackage, currentActivity
            )
            dump.put("ok", true)
            dump
        } finally {
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
        }
    }

    /** Tap por node_id ou por coordenadas (x, y). Parâmetro opcional
     *  "long": true faz toque longo no nó (não vale para coordenadas). */
    private fun tap(params: JSONObject, done: (JSONObject) -> Unit) {
        if (params.has("node_id")) {
            tapNode(params.optInt("node_id", -1), params.optBoolean("long", false), done)
            return
        }
        val x = params.optInt("x", -1)
        val y = params.optInt("y", -1)
        if (!tappableBounds().contains(x, y)) {
            done(AssistBridge.errorResult("action_blocked", "out_of_bounds"))
            return
        }
        val gate = when (val g = gateCheck()) {
            is GateResult.Refused -> {
                done(g.error)
                return
            }
            is GateResult.Ok -> g.gate
        }
        // Tap por coordenada é cego: verifica o que está sob o ponto
        // (nó mais específico contendo x,y) e recusa senha/confirmação.
        val root = rootInActiveWindow
        try {
            val under = findNodeAt(root, x, y)
            try {
                if (under != null) {
                    val check = nodeCheck(under, gate)
                    if (check != null) {
                        done(check)
                        return
                    }
                }
            } finally {
                try {
                    under?.recycle()
                } catch (_: Exception) { /* já reciclado */ }
            }
        } finally {
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
        }
        // Pílula PARAR sai da frente se cobre o alvo (2026-12-24).
        controlFrame.dodgeForTap(x, y)
        touchIndicator.show(x, y)
        mainHandler.postDelayed({
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
                .build()
            try {
                dispatchGesture(gesture, gestureCallback(done), null)
            } catch (_: Exception) {
                touchIndicator.hide()
                done(AssistBridge.errorResult("action_blocked", "dispatch_failed"))
            }
        }, INDICATOR_LEAD_MS)
    }

    private fun tapNode(nodeId: Int, longPress: Boolean, done: (JSONObject) -> Unit) {
        val gate = when (val g = gateCheck()) {
            is GateResult.Refused -> {
                done(g.error)
                return
            }
            is GateResult.Ok -> g.gate
        }
        val root = rootInActiveWindow
        val node = ScreenDump.findNodeById(root, nodeId)
        if (node == null) {
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(AssistBridge.errorResult("node_not_found"))
            return
        }
        val check = nodeCheck(node, gate)
        if (check != null) {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(check)
            return
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val nodeText = nodeDisplayText(node)
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK
            else AccessibilityNodeInfo.ACTION_CLICK
        controlFrame.dodgeForTap(rect.centerX(), rect.centerY())
        touchIndicator.show(rect.centerX(), rect.centerY())
        mainHandler.postDelayed({
            val ok = try {
                node.performAction(action)
            } catch (_: Exception) {
                false
            } finally {
                node.recycle()
                try {
                    root?.recycle()
                } catch (_: Exception) { /* já reciclado */ }
            }
            mainHandler.postDelayed({
                touchIndicator.hide()
                done(if (ok) AssistBridge.okResult().apply {
                    put("node_text", nodeText)
                } else AssistBridge.errorResult("action_blocked", "perform_action_failed"))
            }, INDICATOR_TRAIL_MS)
        }, INDICATOR_LEAD_MS)
    }

    /** Swipe de (x1,y1) a (x2,y2) em duration_ms (máx 2000). O
     *  indicador marca o ponto de início. Também é assim que se rola
     *  a tela (não há comando de scroll por nó em v1). */
    private fun swipe(params: JSONObject, done: (JSONObject) -> Unit) {
        val x1 = params.optInt("x1", -1)
        val y1 = params.optInt("y1", -1)
        val x2 = params.optInt("x2", -1)
        val y2 = params.optInt("y2", -1)
        val duration = params.optInt("duration_ms", 300)
        val bounds = tappableBounds()
        if (!bounds.contains(x1, y1) || !bounds.contains(x2, y2)) {
            done(AssistBridge.errorResult("action_blocked", "out_of_bounds"))
            return
        }
        if (duration > 2000) {
            done(AssistBridge.errorResult("action_blocked", "duration_too_long"))
            return
        }
        when (val g = gateCheck()) {
            is GateResult.Refused -> {
                done(g.error)
                return
            }
            is GateResult.Ok -> { /* segue */ }
        }
        controlFrame.dodgeForTap(x1, y1)
        controlFrame.dodgeForTap(x2, y2)
        touchIndicator.show(x1, y1)
        mainHandler.postDelayed({
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            val gesture = GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        path, 0, duration.coerceIn(50, 2000).toLong()
                    )
                )
                .build()
            try {
                dispatchGesture(gesture, gestureCallback(done), null)
            } catch (_: Exception) {
                touchIndicator.hide()
                done(AssistBridge.errorResult("action_blocked", "dispatch_failed"))
            }
        }, INDICATOR_LEAD_MS)
    }

    /** Digita text (máx 500, validado no RelayService) num campo
     *  editável. Campo de senha é recusado. */
    private fun type(params: JSONObject, done: (JSONObject) -> Unit) {
        val nodeId = params.optInt("node_id", -1)
        val text = params.optString("text", "")
        val gate = when (val g = gateCheck()) {
            is GateResult.Refused -> {
                done(g.error)
                return
            }
            is GateResult.Ok -> g.gate
        }
        val root = rootInActiveWindow
        val node = ScreenDump.findNodeById(root, nodeId)
        if (node == null) {
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(AssistBridge.errorResult("node_not_found"))
            return
        }
        val check = nodeCheck(node, gate)
        if (check != null) {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(check)
            return
        }
        if (!node.isEditable) {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(AssistBridge.errorResult("action_blocked", "node_not_editable"))
            return
        }
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
            )
        }
        val ok = try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        } finally {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
        }
        done(if (ok) AssistBridge.okResult()
            else AssistBridge.errorResult("action_blocked", "set_text_failed"))
    }

    /** Rola um nó rolável para frente ou para trás (direction =
     *  "forward" | "backward"). Ação de serviço, sem comando de relay
     *  em v1 — a rolagem pelo Muse usa assist_swipe (gesto). */
    private fun scroll(params: JSONObject, done: (JSONObject) -> Unit) {
        val nodeId = params.optInt("node_id", -1)
        val forward = params.optString("direction", "forward") != "backward"
        val gate = when (val g = gateCheck()) {
            is GateResult.Refused -> {
                done(g.error)
                return
            }
            is GateResult.Ok -> g.gate
        }
        val root = rootInActiveWindow
        val node = ScreenDump.findNodeById(root, nodeId)
        if (node == null) {
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(AssistBridge.errorResult("node_not_found"))
            return
        }
        val check = nodeCheck(node, gate)
        if (check != null) {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(check)
            return
        }
        if (!node.isScrollable) {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
            done(AssistBridge.errorResult("action_blocked", "node_not_scrollable"))
            return
        }
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val ok = try {
            node.performAction(action)
        } catch (_: Exception) {
            false
        } finally {
            node.recycle()
            try {
                root?.recycle()
            } catch (_: Exception) { /* já reciclado */ }
        }
        done(if (ok) AssistBridge.okResult()
            else AssistBridge.errorResult("action_blocked", "scroll_failed"))
    }

    private fun globalAction(action: Int): JSONObject {
        val ok = try {
            performGlobalAction(action)
        } catch (_: Exception) {
            false
        }
        return if (ok) AssistBridge.okResult()
            else AssistBridge.errorResult("action_blocked", "global_action_failed")
    }

    /** Abre um app por nome amigável ("Shopee") ou pacote
     *  (com.shopee.br), ou tela de Configurações por
     *  settings_action (já validada no RelayService).
     *
     *  2026-12-23: open com.shopee.br falhou no_launch_intent com
     *  a Shopee instalada — visibilidade de pacotes (Android
     *  11+): sem <queries> MAIN/LAUNCHER o sistema esconde os
     *  outros apps. Manifest corrigido; aqui a resolução usa
     *  queryIntentActivities (rótulo + pacote, AppLaunchPolicy),
     *  lança o componente exato, CONFIRMA o app em primeiro
     *  plano e, se a intent não trouxer o app para a frente,
     *  cai para o launcher: HOME, procura o ícone pelo rótulo
     *  na tela inicial e toca (indicador antes do toque).
     *  Pacote resolvido bloqueado (banco/senha) recusa igual ao
     *  pacote cru. Falha final: erro com mensagem amigável
     *  FALADA no celular — nunca silêncio. */
    private fun open(params: JSONObject, done: (JSONObject) -> Unit) {
        val query = params.optString("package", "")
            .ifEmpty { params.optString("app", "") }
        val settingsAction = params.optString("settings_action", "")
        if (settingsAction.isNotEmpty()) {
            try {
                val intent = Intent(settingsAction)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                done(AssistBridge.okResult())
            } catch (e: Exception) {
                done(AssistBridge.errorResult(
                    "action_blocked", e.message ?: "open_failed"))
            }
            return
        }
        if (query.isEmpty()) {
            done(AssistBridge.errorResult("action_blocked", "missing_target"))
            return
        }
        val candidates = launchableApps()
        when (val r = AppLaunchPolicy.resolve(query, candidates)) {
            is AppLaunchPolicy.Resolution.Found -> {
                val c = r.candidate
                if (AssistPolicy.isPackageBlocked(c.packageName)) {
                    failOpen(query, "package_not_allowed", done)
                    return
                }
                launchCandidate(c, query, done)
            }
            is AppLaunchPolicy.Resolution.Ambiguous -> {
                val msg = AppLaunchPolicy.friendlyFailure(
                    query, "app_ambiguous")
                speakFriendly(msg)
                done(AssistBridge.errorResult("app_ambiguous", msg).apply {
                    put("candidates", org.json.JSONArray(r.labels))
                    put("friendly_message", msg)
                })
            }
            AppLaunchPolicy.Resolution.NotFound -> {
                // Pacote cru fora da lista visível: última chance
                // pela intent clássica antes do launcher.
                if (AppLaunchPolicy.looksLikePackage(query) &&
                    !AssistPolicy.isPackageBlocked(query)) {
                    val intent = try {
                        packageManager.getLaunchIntentForPackage(query)
                    } catch (_: Exception) { null }
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            startActivity(intent)
                            verifyForeground(query, query, null, done)
                            return
                        } catch (_: Exception) { /* launcher abaixo */ }
                    }
                }
                launcherFallback(query, null, done)
            }
        }
    }

    /** Apps lançáveis visíveis (query MAIN/LAUNCHER do manifest). */
    private fun launchableApps(): List<AppLaunchPolicy.Candidate> {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = try {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, 0)
        } catch (_: Exception) {
            emptyList()
        }
        return infos.mapNotNull { info ->
            val ai = info.activityInfo ?: return@mapNotNull null
            AppLaunchPolicy.Candidate(
                label = info.loadLabel(packageManager).toString(),
                packageName = ai.packageName,
                activityName = ai.name
            )
        }
    }

    private fun launchCandidate(
        c: AppLaunchPolicy.Candidate,
        query: String,
        done: (JSONObject) -> Unit
    ) {
        try {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(c.packageName, c.activityName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {
            launcherFallback(query, c, done)
            return
        }
        verifyForeground(c.packageName, query, c, done)
    }

    /** Confirma o app em primeiro plano; sem confirmação em
     *  ~1,5 s, tenta o launcher (uma vez) antes de falhar. */
    private fun verifyForeground(
        pkg: String,
        query: String,
        candidate: AppLaunchPolicy.Candidate?,
        done: (JSONObject) -> Unit,
        allowLauncher: Boolean = true
    ) {
        mainHandler.postDelayed({
            if (!AssistSession.isActive) {
                done(AssistBridge.errorResult("session_not_active"))
                return@postDelayed
            }
            val fg = rootInActiveWindow?.packageName?.toString()
                ?: currentPackage
            if (fg == pkg) {
                done(AssistBridge.okResult().apply {
                    put("opened_package", pkg)
                    candidate?.let { put("opened_label", it.label) }
                })
            } else if (allowLauncher && candidate != null) {
                launcherFallback(query, candidate, done)
            } else {
                failOpen(query, "open_not_foreground", done)
            }
        }, 1_500L)
    }

    /** Fallback seguro: HOME, procura o ícone pelo rótulo na
     *  tela inicial e toca no centro dele (indicador visível
     *  antes). Só toca nó cujo texto/descrição casa com o
     *  rótulo procurado — nunca toca ícone qualquer. */
    private fun launcherFallback(
        query: String,
        candidate: AppLaunchPolicy.Candidate?,
        done: (JSONObject) -> Unit
    ) {
        val label = candidate?.label ?: query
        if (candidate != null &&
            AssistPolicy.isPackageBlocked(candidate.packageName)) {
            failOpen(query, "package_not_allowed", done)
            return
        }
        if (!performGlobalAction(GLOBAL_ACTION_HOME)) {
            failOpen(query, "app_not_found", done)
            return
        }
        mainHandler.postDelayed({
            if (!AssistSession.isActive) {
                done(AssistBridge.errorResult("session_not_active"))
                return@postDelayed
            }
            val bounds = findNodeBounds(label)
            if (bounds == null) {
                failOpen(query, "app_not_found", done)
                return@postDelayed
            }
            // Indicador antes do toque, como nos taps normais.
            try {
                controlFrame.dodgeForTap(
                    bounds.centerX(), bounds.centerY())
                touchIndicator.show(bounds.centerX(), bounds.centerY())
            } catch (_: Exception) { /* indicador acessório */ }
            mainHandler.postDelayed({
                val tapped = dispatchTap(
                    bounds.centerX(), bounds.centerY())
                try { touchIndicator.hide() } catch (_: Exception) {}
                if (!tapped) {
                    failOpen(query, "open_not_foreground", done)
                    return@postDelayed
                }
                if (candidate != null) {
                    verifyForeground(
                        candidate.packageName, query, candidate,
                        done, allowLauncher = false)
                } else {
                    // Sem pacote conhecido: sucesso é sair do
                    // launcher para algum app não bloqueado.
                    mainHandler.postDelayed({
                        val fg = rootInActiveWindow
                            ?.packageName?.toString() ?: currentPackage
                        if (!fg.isNullOrEmpty() &&
                            !AssistPolicy.isPackageBlocked(fg) &&
                            fg != packageName) {
                            done(AssistBridge.okResult().apply {
                                put("opened_package", fg)
                                put("via", "launcher")
                            })
                        } else {
                            failOpen(query, "app_not_found", done)
                        }
                    }, 1_500L)
                }
            }, 450L)
        }, 900L)
    }

    /** Toque por gesto (mesmo caminho dos taps por coordenada). */
    private fun dispatchTap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return try {
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    private fun failOpen(
        query: String,
        reason: String,
        done: (JSONObject) -> Unit
    ) {
        val msg = AppLaunchPolicy.friendlyFailure(query, reason)
        speakFriendly(msg)
        done(AssistBridge.errorResult(reason, msg).apply {
            put("friendly_message", msg)
        })
    }

    /** Fala a mensagem amigável no celular (thread separada:
     *  o TTS bloqueia esperando o início da fala). */
    private fun speakFriendly(msg: String) {
        if (!AssistSession.isActive) return
        Thread {
            try {
                AssistDirectActions.execute(
                    this, "assist_speak",
                    JSONObject().put("text", msg))
            } catch (_: Exception) { /* fala acessória */ }
        }.start()
    }

    // ------------------------------------------------------------------
    // Verificações pré-ação (§3.6).
    // ------------------------------------------------------------------

    /** Pacote em primeiro plano no momento da ação. */
    private data class Gate(val foregroundPackage: String)

    private sealed class GateResult {
        data class Ok(val gate: Gate) : GateResult()
        data class Refused(val error: JSONObject) : GateResult()
    }

    /** Checa pacote em primeiro plano e overlay, com o erro explícito
     *  de cada recusa. A fonte é a raiz da janela ativa, autoritativa
     *  no instante da ação (o RelayService já fez as mesmas checagens
     *  com o pacote do evento; aqui é a segunda camada). */
    private fun gateCheck(): GateResult {
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: currentPackage
        try {
            root?.recycle()
        } catch (_: Exception) { /* já reciclado */ }
        if (pkg.isNullOrEmpty()) {
            return GateResult.Refused(
                AssistBridge.errorResult("action_blocked", "no_foreground_package")
            )
        }
        if (AssistPolicy.isPackageBlocked(pkg)) {
            return GateResult.Refused(AssistBridge.errorResult("package_not_allowed"))
        }
        if (AssistPolicy.isSystemPermissionDialog(pkg)) {
            return GateResult.Refused(
                AssistBridge.errorResult("action_blocked", "system_permission_dialog")
            )
        }
        if (overlayDetected(pkg)) {
            return GateResult.Refused(AssistBridge.errorResult("overlay_detected"))
        }
        return GateResult.Ok(Gate(pkg))
    }

    /** Checagens do nó: existe (já garantido por quem chamou),
     *  visível, dentro da tela, do pacote esperado, não é senha nem
     *  confirmação financeira. Devolve null quando passa. */
    private fun nodeCheck(node: AccessibilityNodeInfo, gate: Gate): JSONObject? {
        if (!node.isVisibleToUser) {
            return AssistBridge.errorResult("node_not_visible")
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!tappableBounds().contains(rect.centerX(), rect.centerY())) {
            return AssistBridge.errorResult("node_not_visible", "out_of_screen")
        }
        val nodePkg = node.packageName?.toString() ?: ""
        if (nodePkg.isNotEmpty() && nodePkg != gate.foregroundPackage) {
            return AssistBridge.errorResult("package_not_allowed")
        }
        if (node.isPassword) {
            return AssistBridge.errorResult("password_field")
        }
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        if (AssistPolicy.isConfirmationText(text) ||
            AssistPolicy.isConfirmationText(desc)
        ) {
            return AssistBridge.errorResult("action_blocked", "confirmation_text")
        }
        return null
    }

    /** Nenhuma janela de overlay de outro pacote por cima da janela
     *  ativa. A moldura, a pílula PARAR e o indicador do próprio Bridge são
     *  TYPE_ACCESSIBILITY_OVERLAY do próprio pacote e não contam. */
    private fun overlayDetected(expectedPackage: String): Boolean {
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return false
        val ownPackage = packageName
        for (w in wins) {
            try {
                val type = w.type
                // AccessibilityWindowInfo só conhece TYPE_SYSTEM (que cobre
                // janelas de sistema/alerta/overlay) e
                // TYPE_ACCESSIBILITY_OVERLAY; as constantes
                // TYPE_APPLICATION_OVERLAY/TYPE_SYSTEM_ALERT são de
                // WindowManager.LayoutParams e nunca aparecem aqui.
                val isOverlayType = type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                val root = try {
                    w.root
                } catch (_: Exception) {
                    null
                }
                val pkg = root?.packageName?.toString()
                try {
                    root?.recycle()
                } catch (_: Exception) { /* já reciclado */ }
                if (pkg.isNullOrEmpty() || pkg == ownPackage) continue
                if (isOverlayType) return true
                if (type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isFocused &&
                    pkg != expectedPackage
                ) {
                    return true
                }
            } finally {
                try {
                    w.recycle()
                } catch (_: Exception) { /* já reciclado */ }
            }
        }
        return false
    }

    /** Nó mais específico (menor área) contendo o ponto, entre os
     *  visíveis — para validar um tap por coordenada. */
    private fun findNodeAt(root: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {
        val nodes = ScreenDump.collect(root)
        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE
        val rect = Rect()
        for (n in nodes) {
            n.getBoundsInScreen(rect)
            if (!rect.contains(x, y)) continue
            val area = rect.width() * rect.height()
            if (area < bestArea) {
                bestArea = area
                best = n
            }
        }
        for (n in nodes) {
            if (n !== best) {
                try {
                    n.recycle()
                } catch (_: Exception) { /* já reciclado */ }
            }
        }
        return best
    }

    /** Texto do nó para o log de auditoria (sem conteúdo sensível:
     *  senha vira "", códigos de 6 dígitos redigidos, máx 100). */
    private fun nodeDisplayText(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return ""
        val text = node.text?.toString() ?: node.contentDescription?.toString() ?: ""
        return AssistPolicy.redactSixDigitCodes(text.take(100))
    }

    /**
     * Limites tocáveis: tela física menos as barras do sistema.
     *
     * NÃO usar resources.displayMetrics aqui: num serviço de
     * acessibilidade ele devolve a área útil sem as system bars,
     * menor que a tela física, e a barra inferior do app alvo
     * (ex.: aba "Eu" da Shopee) ficava fora do limite de tap.
     * maximumWindowMetrics (API 30+) dá o tamanho físico e os
     * insets reais das barras; abaixo disso, getRealMetrics +
     * dimensões do sistema.
     */
    private fun tappableBounds(): TapBoundsPolicy.Bounds {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.maximumWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars()
            )
            return TapBoundsPolicy.tappableBounds(
                physicalWidth = metrics.bounds.width(),
                physicalHeight = metrics.bounds.height(),
                statusBarInset = insets.top,
                navigationBarInset = insets.bottom
            )
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        val width = if (dm.widthPixels > 0) dm.widthPixels
            else resources.displayMetrics.widthPixels
        val height = if (dm.heightPixels > 0) dm.heightPixels
            else resources.displayMetrics.heightPixels
        return TapBoundsPolicy.tappableBounds(
            physicalWidth = width,
            physicalHeight = height,
            statusBarInset = systemDimenPx("status_bar_height"),
            navigationBarInset = systemDimenPx("navigation_bar_height")
        )
    }

    private fun systemDimenPx(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /** Callback de gesto: esconde o indicador ~300 ms depois de
     *  concluir/cancelar e devolve o resultado. */
    private fun gestureCallback(done: (JSONObject) -> Unit) =
        object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                mainHandler.postDelayed({
                    touchIndicator.hide()
                    done(AssistBridge.okResult())
                }, INDICATOR_TRAIL_MS)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                mainHandler.postDelayed({
                    touchIndicator.hide()
                    done(AssistBridge.errorResult("action_blocked", "gesture_cancelled"))
                }, INDICATOR_TRAIL_MS)
            }
        }

    companion object {
        /** O indicador aparece este tempo ANTES do toque. */
        private const val INDICATOR_LEAD_MS = 400L
        /** O indicador some este tempo DEPOIS do toque. */
        private const val INDICATOR_TRAIL_MS = 300L
    }
}
