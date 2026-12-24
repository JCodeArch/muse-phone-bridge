package com.jonathas.musebridge

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Tela principal do Muse Bridge.
 *
 * - Mostra o status da conexão (lido do RelayService, em primeiro plano).
 * - Chave de pareamento e QR code ocultos por padrão (F-11): só aparecem
 *   com toque explícito e voltam a ocultar ao trocar de aba, sair da tela
 *   ou revogar. O QR contém a chave, então nunca fica exposto sozinho.
 * - ID de monitoramento oculto por padrão (F-15), como a chave.
 * - Permissão aos arquivos com interruptor (abre as configurações do Android)
 *   e botão circular para escolher uma pasta. Honestidade (F-05): com
 *   "acesso a todos os arquivos" liberado, o alcance real do Muse é o
 *   armazenamento compartilhado inteiro; as pastas escolhidas são
 *   atalhos/organização, NÃO uma fronteira — o caminho de comandos não
 *   consulta a lista de pastas (FolderGrantStore só alimenta esta tela).
 * - Menu hambúrguer com "O que o Muse pode fazer", revogar pareamento e sobre.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var pairingStore: PairingStore
    private lateinit var folderGrantStore: FolderGrantStore
    private lateinit var anyDirectoryAccess: AnyDirectoryAccess
    private var keyVisible = false
    private var qrVisible = false
    private var watchIdVisible = false
    private var qrToggleButton: Button? = null

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result shown via relay status; notification is best-effort */ }

    // Ditado do objetivo por voz (2026-12-14): SpeechRecognizer
    // embutido na aba Ajuda, só ANTES da sessão e só com toque
    // explícito no botão de microfone. A permissão RECORD_AUDIO é
    // pedida nesse toque e em nenhum outro lugar — nunca na
    // abertura do app. Negada, o campo digitado continua valendo.
    private var speechRecognizer: android.speech.SpeechRecognizer? = null
    private var dictationListening = false
    /** Texto que já estava no campo quando o ditado começou: o
     *  reconhecido (parcial e final) é acrescentado a ele, nunca
     *  apaga o que ele já digitou. */
    private var dictationBaseText = ""
    private val dictationWatchdog = Runnable {
        // Teto duro de escuta: sem resultado/erro em 30 s, cancela.
        // Nada de escuta contínua nem microfone esquecido ligado.
        if (dictationListening) {
            cancelDictation(
                "Parei de ouvir (tempo esgotado). Toque no microfone " +
                    "para tentar de novo ou digite o objetivo."
            )
        }
    }
    private val requestRecordAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startDictation()
        } else {
            setMicStatus(
                "Permissão do microfone negada: sem ela não dá para " +
                    "ditar. Você pode digitar o objetivo normalmente."
            )
        }
    }

    // The relay connection now lives in RelayService (foreground), so
    // it keeps working in the background. This screen only shows its
    // status, read from SharedPreferences "relay_state" every 2 s.
    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusPoller = object : Runnable {
        override fun run() {
            refreshRelayStatus()
            statusHandler.postDelayed(this, 2000)
        }
    }

    // Reconectar: o usuário toca no botão e espera uma resposta. O
    // texto "Reconectando..." some em até 2 s (o poller reescreve a
    // linha), então o resultado vai num Toast quando o status assenta,
    // e o motivo (detalhe) fica visível na tela — "Muse indisponível",
    // "Chave expirada" ou similar, em vez de silêncio.
    private var reconnectPending = false
    private var reconnectStartedAt = 0L

    // Animação de trabalho: o mascote balança enquanto o Muse
    // executa um comando; começa só na transição parado → trabalhando.
    private var workingAnimator: android.animation.AnimatorSet? = null
    private var workingAnimRunning = false

    private fun refreshRelayStatus() {
        val prefs = getSharedPreferences("relay_state", MODE_PRIVATE)
        val status = prefs.getString("status", "connecting") ?: "connecting"
        val lastCommand = prefs.getString("last_command", null)
        val dot = findViewById<TextView>(R.id.relayDot)
        val big = findViewById<TextView>(R.id.relayStatusBig)
        dot.text = "●"
        dot.setTextColor(
            when (status) {
                "connected" -> android.graphics.Color.parseColor("#1E9E4A")
                // Âmbar: a caminho, mas ainda não é "conectado".
                // channel_pending (P0-4) é o Muse na sala com o
                // canal criptografado ainda não pronto — antes ele
                // aparecia verde como "Conectado ao Muse".
                // waiting também é âmbar: servidor alcançado, mas
                // o Muse ainda não está na sala — vermelho é só
                // para desconectado de verdade.
                "connecting", "channel_pending", "waiting" ->
                    android.graphics.Color.parseColor("#E6A700")
                else -> android.graphics.Color.parseColor("#D32F2F")
            }
        )
        big.text = when (status) {
            "connected" -> "Conectado ao Muse"
            "waiting" -> "Aguardando o Muse..."
            "channel_pending" -> "Preparando canal seguro..."
            "connecting" -> "Conectando ao servidor..."
            else -> "Desconectado do Muse"
        }
        // Motivo do status, na tela: sem ele, um "Desconectado" não
        // diz se foi a internet, a chave expirada ou o servidor.
        val detail = prefs.getString("detail", null)
        val detailView = findViewById<TextView>(R.id.relayStatusDetail)
        // Avisos negados, ditos na tela (2026-12-13): sem a
        // permissão de notificações, o aviso "o Muse conectou"
        // é descartado pelo sistema em silêncio e o usuário
        // conclui que o app não avisou. A linha aparece junto do
        // detalhe, sem diálogo nem insistência; some sozinha
        // quando a permissão é concedida. A permissão é pedida
        // na abertura do app (onCreate) após instalação limpa.
        val notificationsDenied =
            android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        val shownDetail = when {
            notificationsDenied && detail.isNullOrBlank() ->
                "Avisos desligados: permita as notificações " +
                    "para ser avisado quando o Muse conectar."
            notificationsDenied ->
                "$detail Avisos desligados: permita as " +
                    "notificações para ser avisado quando o " +
                    "Muse conectar."
            else -> detail
        }
        if (shownDetail.isNullOrBlank()) {
            detailView.visibility = android.view.View.GONE
        } else {
            detailView.text = shownDetail
            detailView.visibility = android.view.View.VISIBLE
        }
        // Resultado do Reconectar: avisa quando o status assenta, ou
        // após 15 s se continuar conectando.
        if (reconnectPending) {
            val outcome: String? = when {
                status == "connected" ->
                    "Muse conectado!"
                status == "waiting" ->
                    "Conectado ao servidor. Aguardando o Muse responder."
                status == "channel_pending" ->
                    "Conectado ao servidor. Preparando o canal seguro com o Muse."
                status == "disconnected" ->
                    if (detail?.contains("expirada", ignoreCase = true) == true)
                        "Chave expirada. Revogue o pareamento para gerar uma nova."
                    else
                        "Não foi possível conectar ao servidor. Verifique a internet e tente de novo."
                System.currentTimeMillis() - reconnectStartedAt > 15_000 ->
                    "Ainda conectando... verifique a internet e tente de novo."
                else -> null
            }
            if (outcome != null) {
                reconnectPending = false
                android.widget.Toast.makeText(this, outcome, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        if (status == "connected" || status == "waiting" ||
            status == "connecting" || status == "channel_pending") startDotPulse(dot)
        else stopDotPulse(dot)
        findViewById<TextView>(R.id.relayLastCommand).text =
            if (lastCommand != null) "Último comando: $lastCommand"
            else "Nenhum comando recebido ainda."
        // Mascote trabalhando enquanto o Muse executa um comando.
        val working = prefs.getBoolean("working", false)
        val workingRow = findViewById<android.widget.LinearLayout>(R.id.workingRow)
        val workingMascot = findViewById<android.widget.ImageView>(R.id.workingMascot)
        if (working) {
            workingRow.visibility = android.view.View.VISIBLE
            if (!workingAnimRunning) {
                workingAnimRunning = true
                workingAnimator = android.animation.AnimatorSet().apply {
                    playTogether(
                        android.animation.ObjectAnimator.ofFloat(
                            workingMascot, "rotation", 0f, -10f, 10f, -10f, 10f, 0f
                        ).apply {
                            duration = 1200
                            repeatCount = android.animation.ValueAnimator.INFINITE
                        },
                        android.animation.ObjectAnimator.ofFloat(
                            workingMascot, "scaleX", 1f, 1.1f, 1f
                        ).apply {
                            duration = 1200
                            repeatCount = android.animation.ValueAnimator.INFINITE
                        },
                        android.animation.ObjectAnimator.ofFloat(
                            workingMascot, "scaleY", 1f, 1.1f, 1f
                        ).apply {
                            duration = 1200
                            repeatCount = android.animation.ValueAnimator.INFINITE
                        }
                    )
                    start()
                }
            }
        } else {
            workingRow.visibility = android.view.View.GONE
            stopWorkingAnimation()
        }
        // Progresso da ação em andamento (upload ao Drive ou envio ao Muse).
        val progressVisible = prefs.getBoolean("progress_visible", false)
        val progressBar = findViewById<android.widget.ProgressBar>(R.id.actionProgressBar)
        val progressLabel = findViewById<TextView>(R.id.actionProgressLabel)
        if (progressVisible) {
            val pct = prefs.getInt("progress_pct", 0)
            progressLabel.text = prefs.getString("progress_label", "") + " — $pct%"
            progressLabel.visibility = android.view.View.VISIBLE
            progressBar.progress = pct
            progressBar.visibility = android.view.View.VISIBLE
        } else {
            progressLabel.visibility = android.view.View.GONE
            progressBar.visibility = android.view.View.GONE
        }
        // O RelayService pede uma comemoração quando uma tarefa
        // termina (upload ao Drive ou envio ao Muse).
        if (prefs.getBoolean("celebrate", false)) {
            prefs.edit().remove("celebrate").apply()
            showCelebration()
        }
        // Rede atual, mostrada na aba Drive.
        findViewById<TextView>(R.id.driveNetworkText)?.text =
            "Rede atual: ${currentNetworkLabel()}"
        refreshBackgroundCard()
        refreshKeyExpiry()
        refreshAssistSection()
    }

    /** Aba Ajuda: status do serviço de acessibilidade, tempo restante
     *  da sessão e resumo da última sessão. O estado em memória do
     *  AssistSession vale mais que o espelho em SharedPreferences
     *  "assist_state" (que pode ficar desatualizado se o processo
     *  morrer no meio da sessão); as prefs só guardam o resumo da
     *  última sessão encerrada. */
    private fun isAssistServiceEnabled(): Boolean {
        // Checagem antiga (builds #160/#163) lia
        // Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES e comparava
        // cada entrada com "com.jonathas.musebridge/.MuseAssistService",
        // mas o Android grava o nome completo da classe
        // ("com.jonathas.musebridge/com.jonathas.musebridge.MuseAssistService"),
        // então a comparação nunca batia: a aba Ajuda sempre mostrava
        // "inativo" e o botão de iniciar recusava, mesmo com o serviço
        // ligado nas Configurações. A API do AccessibilityManager
        // resolve o nome do componente do jeito certo.
        val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        return am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name.endsWith("MuseAssistService")
        }
    }

    // Estado visual da sessao (redesenho 2026-12-14): a pilula e o
    // detalhe so afirmam o que ha sinal real para afirmar —
    // servico de acessibilidade (AccessibilityManager), conexao
    // com o Muse (relay_state: connected/waiting/channel_pending/
    // connecting/disconnected), Muse executando comando agora
    // (relay_state "working", marcado pelo RelayService em volta
    // de cada comando), Muse falando (motor TTS isSpeaking) e a
    // sessao em si (AssistSession). A espera pelo toque do
    // Jonathas tem sinal desde 2026-12-20: a devolutiva
    // assist_feedback needs_tap, mostrada no detalhe abaixo.
    private var assistWasRunning = false
    private var assistJustEnded = false
    /** Checagem única do espelho de sessão obsoleto (processo
     *  morto no meio da sessão) para limpar a caixa restaurada. */
    private var goalInputStaleChecked = false
    private var assistMascotAnimator: android.animation.ObjectAnimator? = null
    private var micPulseAnimator: android.animation.ObjectAnimator? = null

    // Atualizacao fina da aba Ajuda (contagem regressiva e sinal
    // de fala nao podem esperar o poller de 2 s da conexao).
    private val assistPoller = object : Runnable {
        override fun run() {
            refreshAssistSection()
            statusHandler.postDelayed(this, 500)
        }
    }

    private fun setAssistChip(text: String, bgRes: Int, colorHex: String) {
        val chip = findViewById<TextView>(R.id.assistStateChip)
        chip.text = text
        chip.setBackgroundResource(bgRes)
        chip.setTextColor(android.graphics.Color.parseColor(colorHex))
    }

    /** Mascote pulsa so quando ha atividade real (comando em
     *  execucao, fala ou ditado); parado, volta a pose normal. */
    private fun setAssistMascotActive(active: Boolean) {
        val mascot = findViewById<android.widget.ImageView>(R.id.assistMascot)
        if (active) {
            if (assistMascotAnimator == null) {
                assistMascotAnimator = android.animation.ObjectAnimator
                    .ofFloat(mascot, "scaleX", 1f, 1.12f, 1f).apply {
                        duration = 700
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        addUpdateListener {
                            val v = it.animatedValue as Float
                            mascot.scaleY = v
                        }
                        start()
                    }
            }
        } else {
            assistMascotAnimator?.cancel()
            assistMascotAnimator = null
            mascot.scaleX = 1f
            mascot.scaleY = 1f
        }
    }

    /** Dispensa a confirmação breve do resultado (cartão +
     *  chip "Sessão encerrada") quando o Jonathas já está indo
     *  para o próximo pedido. Não toca no Histórico nem na
     *  notificação do resultado. */
    private fun dismissResultConfirmation() {
        if (!assistJustEnded &&
            getSharedPreferences("assist_state", MODE_PRIVATE)
                .getString("last_summary", null).isNullOrBlank()
        ) {
            return
        }
        assistJustEnded = false
        getSharedPreferences("assist_state", MODE_PRIVATE).edit()
            .remove("last_summary")
            .apply()
        refreshAssistSection()
    }

    private fun refreshAssistSection() {
        val serviceOn = isAssistServiceEnabled()
        val dot = findViewById<TextView>(R.id.assistServiceDot)
        dot.setTextColor(
            android.graphics.Color.parseColor(if (serviceOn) "#1E9E4A" else "#D32F2F")
        )
        findViewById<TextView>(R.id.assistServiceStatus).text =
            if (serviceOn) "Serviço de acessibilidade: ativo"
            else "Serviço de acessibilidade: inativo"
        findViewById<TextView>(R.id.assistServiceHint).text =
            if (serviceOn) "O serviço está ativo. O Muse só lê a tela e toca nela durante uma sessão que você iniciar aqui — nunca sozinho."
            else "Acessibilidade desligada: posso guiar, mas não tocar por você. O Muse ainda fala, avisa e guia passo a passo; para ele ver a tela e tocar nela, ative o serviço pelo guia abaixo (uma vez só)."
        // Guia e atalhos de ativacao so aparecem quando fazem falta.
        findViewById<android.view.View>(R.id.assistGuideCard).visibility =
            if (serviceOn) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<Button>(R.id.openAppSettingsButton).visibility =
            if (serviceOn) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<Button>(R.id.openAccessibilityButton).visibility =
            if (serviceOn) android.view.View.GONE else android.view.View.VISIBLE

        val active = AssistSession.isActive
        val remainingMs = AssistSession.remainingMs()
        val sessionRunning = active && remainingMs > 0
        val relayPrefs = getSharedPreferences("relay_state", MODE_PRIVATE)
        val relayStatus = relayPrefs.getString("status", "connecting")
            ?: "connecting"
        val museWorking = relayPrefs.getBoolean("working", false)
        val museSpeaking = sessionRunning &&
            AssistDirectActions.isSpeakingNow()

        // Transicao rodando -> encerrada observada nesta tela:
        // pilula "encerrada" e destaque no cartao da ultima sessao.
        val wasRunning = assistWasRunning
        if (assistWasRunning && !sessionRunning) {
            assistJustEnded = true
            val card = findViewById<android.view.View>(
                R.id.assistLastSessionCard
            )
            card.alpha = 0.4f
            card.animate().alpha(1f).setDuration(600).start()
        }
        if (sessionRunning) assistJustEnded = false
        // A confirmação breve também expira (2026-12-22): passado
        // o RESULT_VISIBLE_MS, chip e detalhe voltam ao estado
        // limpo "Pronto", sem histórico da sessão encerrada.
        if (assistJustEnded && !AssistSessionCleanupPolicy.showResult(
                System.currentTimeMillis(),
                getSharedPreferences("assist_state", MODE_PRIVATE)
                    .getLong("last_end_at", 0L),
                sessionRunning
            )
        ) {
            assistJustEnded = false
        }
        assistWasRunning = sessionRunning

        val detail = findViewById<TextView>(R.id.assistStateDetail)
        when {
            sessionRunning && museWorking -> {
                setAssistChip(
                    "Muse atuando agora", R.drawable.bg_pill_green, "#1E7A38"
                )
                detail.text = "O Muse está executando um passo na tela. " +
                    "A moldura roxa mostra o controle; toque em Parar " +
                    "agora (ou na pílula PARAR) para interromper."
            }
            sessionRunning && museSpeaking -> {
                setAssistChip(
                    "Muse falando", R.drawable.bg_pill_purple, "#7E57C2"
                )
                detail.text = "O Muse está falando no celular para " +
                    "orientar você. A sessão continua ativa."
            }
            sessionRunning && relayStatus == "connected" &&
                AssistSession.isAcked -> {
                setAssistChip(
                    "Muse conectado e trabalhando",
                    R.drawable.bg_pill_green, "#1E7A38"
                )
                detail.text = "O Muse confirmou que recebeu seu " +
                    "pedido e está na sessão. A linha do tempo " +
                    "abaixo mostra cada passo com horário."
            }
            sessionRunning && relayStatus == "disconnected" -> {
                setAssistChip(
                    "Sessão ativa — sem conexão com o Muse",
                    R.drawable.bg_pill_red, "#B3261E"
                )
                detail.text = "A conexão com o Muse caiu. A sessão " +
                    "continua aberta até o tempo acabar ou você tocar " +
                    "em Parar agora; sem conexão, ele não atua."
            }
            sessionRunning && !AssistSession.isAcked -> {
                val elapsedMs = System.currentTimeMillis() -
                    AssistSession.sessionStartedAtMs
                setAssistChip(
                    AssistTransparencyPolicy.headline(
                        AssistTransparencyPolicy.Phase.WAITING_MUSE,
                        elapsedMs
                    ),
                    R.drawable.bg_pill_amber, "#8A6100"
                )
                detail.text = if (elapsedMs >=
                    AssistTransparencyPolicy.WARN1_MS
                ) {
                    AssistTransparencyPolicy.warningText(
                        if (elapsedMs >=
                            AssistTransparencyPolicy.WARN2_MS
                        ) 2 else 1
                    )
                } else {
                    "Seu pedido foi registrado e o Muse está " +
                        "sendo avisado. Assim que ele conectar e " +
                        "confirmar, esta tela mostra na hora — " +
                        "você não precisa ficar olhando o relógio."
                }
            }
            sessionRunning -> {
                setAssistChip(
                    "Muse conectado e trabalhando",
                    R.drawable.bg_pill_green, "#1E7A38"
                )
                detail.text = "O Muse confirmou que recebeu seu " +
                    "pedido. A linha do tempo abaixo mostra cada " +
                    "passo com horário."
            }
            !serviceOn -> {
                setAssistChip(
                    "Falta ativar o serviço", R.drawable.bg_pill_red, "#B3261E"
                )
                detail.text = "Sem acessibilidade o Muse guia você " +
                    "passo a passo, mas não toca na tela. Ative pelo " +
                    "guia abaixo (uma vez só) para ajuda completa — " +
                    "ou declare o objetivo e toque em Iniciar mesmo assim."
            }
            assistJustEnded -> {
                setAssistChip(
                    "Sessão encerrada", R.drawable.bg_pill_purple, "#7E57C2"
                )
                detail.text = "A ajuda terminou e o Muse não está " +
                    "mais no controle. O resultado está no cartão " +
                    "abaixo por alguns segundos e na notificação. " +
                    "Para outra ajuda, declare um novo objetivo e " +
                    "toque em Iniciar."
            }
            relayStatus == "connected" -> {
                setAssistChip(
                    "Pronto — Muse conectado",
                    R.drawable.bg_pill_green, "#1E7A38"
                )
                detail.text = "O Muse está conectado: ao tocar em " +
                    "Iniciar, ele é avisado na hora e age a partir " +
                    "do objetivo declarado aqui."
            }
            relayStatus == "disconnected" -> {
                setAssistChip(
                    "Pronto — Muse desconectado",
                    R.drawable.bg_pill_amber, "#8A6100"
                )
                detail.text = "Você pode iniciar a sessão, mas o " +
                    "Muse só age quando conectar. Confira a aba " +
                    "Início se ele não aparecer."
            }
            else -> {
                setAssistChip(
                    "Pronto — aguardando o Muse conectar",
                    R.drawable.bg_pill_amber, "#8A6100"
                )
                detail.text = "Ao tocar em Iniciar, o Muse é avisado " +
                    "do objetivo assim que conectar e age a partir " +
                    "dele, sem você repetir o pedido no chat."
            }
        }

        // Devolutiva mais recente DESTA sessão (assist_feedback):
        // durante o trabalho a explicação fica na tela, não só
        // na notificação — needs_tap em especial ("precisa do
        // seu toque") não pode deixar a caixa travada sem dizer
        // por quê (regras de 2026-12-20).
        if (sessionRunning) {
            val fbPrefs = getSharedPreferences("assist_state", MODE_PRIVATE)
            val fbMessage = fbPrefs.getString("last_feedback_message", null)
            val fbSession = fbPrefs.getString("last_feedback_session", null)
            if (!fbMessage.isNullOrBlank() &&
                fbSession == AssistSession.sessionId
            ) {
                val fbTitle = AssistFeedbackPolicy.titleFor(
                    fbPrefs.getString("last_feedback_status", "") ?: ""
                )
                detail.text = "${detail.text}\n\n$fbTitle: $fbMessage"
            }
        }

        // Antes da sessao: objetivo editavel + ditado + fluxo.
        // Durante: objetivo em destaque, contagem e PARAR — e a
        // caixa de pedido continua VISIVEL, limpa e desabilitada
        // (pedido de 2026-12-19: "enquanto o Muse tiver
        // trabalhando, eles tem que ficar desabilitado"). Ao
        // finalizar, a caixa segue limpa e reabilita para um novo
        // pedido. Tabela-verdade em AssistGoalInputPolicy.
        findViewById<android.view.View>(R.id.assistFlowText).visibility =
            if (sessionRunning) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<android.view.View>(R.id.assistGoalInputRow).visibility =
            android.view.View.VISIBLE
        // Ditado so antes da sessao: qualquer escuta em andamento e
        // cancelada quando a sessao comeca — o microfone nunca
        // fica aberto com a sessao rodando. Antes de aplicar o
        // estado desabilitado, porque cancelar devolve alfa 1 ao
        // botao e o estado abaixo e quem manda no visual final.
        if (sessionRunning && dictationListening) {
            cancelDictation(null)
        }
        val goalInputState =
            AssistGoalInputPolicy.resolve(sessionRunning, wasRunning)
        val goalInput = findViewById<android.widget.EditText>(
            R.id.assistGoalInput
        )
        // Processo morto no meio da sessao: o espelho em prefs diz
        // "ativa", mas a sessao em memoria nao existe mais e o
        // texto restaurado da caixa e o objetivo ja consumido —
        // limpa uma vez para nao ressuscitar pedido antigo.
        if (!goalInputStaleChecked) {
            goalInputStaleChecked = true
            val mirrorActive = getSharedPreferences(
                "assist_state", MODE_PRIVATE
            ).getBoolean("active", false)
            if (mirrorActive && !AssistSession.isActive &&
                goalInput.text.isNotEmpty()
            ) {
                goalInput.setText("")
            }
        }
        if (goalInputState.clearText && goalInput.text.isNotEmpty()) {
            goalInput.setText("")
        }
        // Limpeza pendente gravada no fim da sessão (regra de
        // 2026-12-20: "limpar o caixa de pedido"): cobre o fim
        // que esta tela não observou (app em segundo plano,
        // processo recriado, texto restaurado pelo Android).
        // Limpa uma vez e consome o flag; nunca durante a sessão
        // (o flag é removido no start).
        val assistPrefs = getSharedPreferences("assist_state", MODE_PRIVATE)
        if (!sessionRunning &&
            assistPrefs.getBoolean("goal_box_clear_pending", false)
        ) {
            if (goalInput.text.isNotEmpty()) goalInput.setText("")
            assistPrefs.edit().remove("goal_box_clear_pending").apply()
        }
        goalInput.isEnabled = goalInputState.inputEnabled
        goalInput.alpha = if (goalInputState.inputEnabled) 1f else 0.55f
        val goalHint = if (goalInputState.inputEnabled) {
            "O que o Muse vai fazer? Ex.: configurar o Wi-Fi do emulador"
        } else {
            "Muse trabalhando… aguarde o fim da sessão"
        }
        // Refresh roda a cada 500 ms: so troca o hint na transicao.
        if (goalInput.hint?.toString() != goalHint) {
            goalInput.hint = goalHint
        }
        val micButton = findViewById<android.widget.ImageButton>(R.id.assistMicButton)
        micButton.isEnabled = goalInputState.micEnabled
        if (!dictationListening) {
            micButton.alpha = if (goalInputState.micEnabled) 1f else 0.45f
        }
        findViewById<Button>(R.id.assistStartButton).visibility =
            if (sessionRunning) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<Button>(R.id.assistStopButton).visibility =
            if (sessionRunning) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.view.View>(R.id.assistGoalBox).visibility =
            if (sessionRunning) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.view.View>(R.id.assistCountdownRow).visibility =
            if (sessionRunning) android.view.View.VISIBLE else android.view.View.GONE
        val countdownBar = findViewById<android.widget.ProgressBar>(
            R.id.assistCountdownBar
        )
        countdownBar.visibility =
            if (sessionRunning) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.view.View>(R.id.assistSpeakingRow).visibility =
            if (museSpeaking) android.view.View.VISIBLE else android.view.View.GONE

        if (sessionRunning) {
            val totalSeconds = (remainingMs / 1000).toInt()
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            findViewById<TextView>(R.id.assistRemainingText).text =
                "Limite da sessão: %d:%02d restantes".format(minutes, seconds)
            countdownBar.progress = totalSeconds.coerceIn(0, 900)
            countdownBar.progressTintList =
                android.content.res.ColorStateList.valueOf(
                    android.graphics.Color.parseColor(
                        if (totalSeconds < 60) "#B3261E" else "#7E57C2"
                    )
                )
            val goal = AssistSession.goal
            findViewById<TextView>(R.id.assistSessionGoal).text =
                if (goal.isNullOrBlank()) "(objetivo não declarado)" else goal
        }

        // Modo guiado: passo atual + botões na aba Ajuda (é o
        // guia quando não há overlay; com overlay, espelha).
        val guideRow = findViewById<android.view.View>(
            R.id.assistGuideStepRow
        )
        val guideCurrent = if (sessionRunning) {
            AssistGuideState.current()
        } else {
            null
        }
        if (guideCurrent == null) {
            guideRow.visibility = android.view.View.GONE
        } else {
            val (guide, idx) = guideCurrent
            guideRow.visibility = android.view.View.VISIBLE
            findViewById<TextView>(R.id.assistGuideStepText).text =
                AssistGuidePolicy.stepLabel(
                    idx, guide.steps.size, guide.steps[idx].text
                )
            findViewById<Button>(R.id.assistGuideNextButton)
                .setOnClickListener { AssistGuideState.next() }
            findViewById<Button>(R.id.assistGuideCancelButton)
                .setOnClickListener { AssistGuideState.cancel() }
        }

        // Linha do tempo (transparência 2026-12-21): fatos com
        // horário DURANTE a sessão. Ao encerrar, limpa tudo
        // (2026-12-22): histórico de sessão encerrada não fica
        // na aba Ajuda nem ressuscita de espelho antigo — só a
        // confirmação breve do resultado, por 8 s. Relógio de
        // 15 min é só o limite.
        val timelineView = findViewById<TextView>(R.id.assistTimeline)
        val events = if (sessionRunning) {
            AssistSession.timelineEvents()
        } else {
            emptyList()
        }
        if (!AssistSessionCleanupPolicy.showTimeline(
                sessionRunning, events.size
            )
        ) {
            timelineView.visibility = android.view.View.GONE
        } else {
            val fmt = java.text.SimpleDateFormat(
                "HH:mm:ss", java.util.Locale("pt", "BR")
            )
            timelineView.text = "O que está acontecendo:\n" +
                events.joinToString("\n") { (at, text) ->
                    "• ${fmt.format(java.util.Date(at))} — $text"
                }
            timelineView.visibility = android.view.View.VISIBLE
        }
        // Dica da chave (2026-12-23): espera sem ack há 30 s+
        // pode ser chave trocada e não enviada — o Muse entra
        // na sala errada e nada acontece. Mostra a dica com
        // atalho para copiar a chave atual; some no ack/fim.
        val showKeyHint = KeyNoticePolicy.shouldShowWaitingHint(
            sessionRunning,
            AssistSession.isAcked,
            System.currentTimeMillis() -
                AssistSession.sessionStartedAtMs
        )
        findViewById<android.view.View>(R.id.assistKeyHintRow)
            .visibility =
            if (showKeyHint) android.view.View.VISIBLE
            else android.view.View.GONE
        if (showKeyHint) {
            findViewById<TextView>(R.id.assistKeyHintText).text =
                KeyNoticePolicy.WAITING_HINT
        }
        setAssistMascotActive(
            (sessionRunning && (museWorking || museSpeaking)) ||
                dictationListening
        )

        // Confirmação breve do resultado (2026-12-22): o cartão
        // da última sessão aparece só por 8 s após o fim, para
        // quem está olhando; depois some e a aba volta limpa,
        // pronta para nova sessão. O resultado permanente é a
        // notificação + Histórico da aba Início.
        val prefs = getSharedPreferences("assist_state", MODE_PRIVATE)
        val summary = prefs.getString("last_summary", null)
        val showResult = !summary.isNullOrBlank() &&
            AssistSessionCleanupPolicy.showResult(
                System.currentTimeMillis(),
                prefs.getLong("last_end_at", 0L),
                sessionRunning
            )
        findViewById<android.view.View>(R.id.assistLastSessionCard)
            .visibility =
            if (showResult) android.view.View.VISIBLE
            else android.view.View.GONE
        if (showResult) {
            findViewById<TextView>(R.id.assistLastSummary).text = summary
        }
    }

    // ------------------------------------------------------------------
    // Ditado do objetivo (aba Ajuda, antes da sessão).
    //
    // Escolha: SpeechRecognizer embutido em vez de RecognizerIntent.
    // Embutido, o app controla o indicador de gravação, mostra o
    // texto parcial no próprio campo, mapeia cada erro para uma
    // mensagem honesta e nunca sai da aba Ajuda; a intent abriria
    // a tela de outro app (no HyperOS, a do serviço de voz do
    // Google) e devolveria só o resultado final.
    //
    // Honestidade sobre para onde vai a voz: quem reconhece é o
    // serviço de voz do SISTEMA, não este app. Nosso código não
    // grava, não guarda e não envia áudio — ele só recebe texto.
    // No HyperOS esse serviço normalmente é o do Google, que pode
    // processar a fala nos servidores dele e nem sempre funciona
    // offline; EXTRA_PREFER_OFFLINE pede preferência por
    // reconhecimento no aparelho quando o serviço oferece, mas é
    // uma preferência, não uma garantia. Sem rede e sem modelo
    // offline, o erro aparece na tela (nada de fingir que ouviu).
    //
    // Privacidade: microfone só com toque explícito no botão de
    // microfone, só antes da sessão (durante a sessão o botão
    // fica desabilitado — ditar no meio da sessão exigiria
    // indicador na moldura e não é necessário: o objetivo já foi
    // declarado). O texto
    // reconhecido cai no campo editável e a sessão NUNCA começa
    // sozinha com ele: ele confere/edita e toca em Iniciar.
    // ------------------------------------------------------------------

    private fun setMicStatus(message: String?) {
        val view = findViewById<TextView>(R.id.assistMicStatus)
        if (message.isNullOrBlank()) {
            view.visibility = android.view.View.GONE
        } else {
            view.text = message
            view.visibility = android.view.View.VISIBLE
        }
    }

    /** Botão de microfone em estado de gravação ou normal. Só
     *  ícone (pedido de 2026-12-19: "o botão falar deve ser um
     *  ícone de microfone") — ouvindo, o ícone vira parar, o
     *  fundo fica vermelho e pulsa: o indicador de gravação é o
     *  próprio botão, visível o tempo todo em que o microfone
     *  está aberto. O nome acessível continua dito por extenso. */
    private fun setMicButtonListening(listening: Boolean) {
        dictationListening = listening
        val button = findViewById<android.widget.ImageButton>(
            R.id.assistMicButton
        )
        // Ícone no src do ImageButton (centrado pelo scaleType),
        // nunca drawable composto: o MaterialButton deslocava o
        // ícone para a direita (defeito de 2026-12-22).
        button.setImageResource(
            if (listening) R.drawable.ic_stop else R.drawable.ic_mic
        )
        button.imageTintList =
            android.content.res.ColorStateList.valueOf(
                android.graphics.Color.WHITE
            )
        button.backgroundTintList = android.content.res.ColorStateList.valueOf(
            android.graphics.Color.parseColor(
                if (listening) "#B3261E" else "#7E57C2"
            )
        )
        button.contentDescription = if (listening) {
            "Ouvindo. Toque para parar de ditar"
        } else {
            "Ditar o objetivo por voz"
        }
        // Pulso leve enquanto ouve: o indicador de gravação não é
        // só texto — botão vermelho pulsando, impossível esquecer
        // o microfone aberto. Para junto com a escuta.
        if (listening) {
            if (micPulseAnimator == null) {
                micPulseAnimator = android.animation.ObjectAnimator
                    .ofFloat(button, "alpha", 1f, 0.55f, 1f).apply {
                        duration = 900
                        repeatCount =
                            android.animation.ValueAnimator.INFINITE
                        start()
                    }
            }
        } else {
            micPulseAnimator?.cancel()
            micPulseAnimator = null
            button.alpha = 1f
        }
    }

    /** Toque no botão de microfone: se já está ouvindo, para (e o serviço
     *  tenta fechar com o que ouviu); senão pede a permissão se
     *  faltar — é o ÚNICO lugar do app que pede RECORD_AUDIO — ou
     *  começa a ouvir. */
    private fun onMicButtonTapped() {
        if (dictationListening) {
            try {
                speechRecognizer?.stopListening()
            } catch (_: Exception) { /* erro vem pelo listener */ }
            setMicStatus("Parando de ouvir...")
            return
        }
        if (AssistSession.isActive) {
            setMicStatus(
                "O ditado é só antes da sessão, para declarar o " +
                    "objetivo. Durante a sessão o microfone fica fechado."
            )
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestRecordAudioPermission.launch(
                android.Manifest.permission.RECORD_AUDIO
            )
            return
        }
        startDictation()
    }

    private fun startDictation() {
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            setMicStatus(
                "Este aparelho não tem serviço de reconhecimento de " +
                    "voz disponível. Digite o objetivo normalmente."
            )
            return
        }
        val goalInput = findViewById<android.widget.EditText>(
            R.id.assistGoalInput
        )
        dictationBaseText = goalInput.text.toString().trim()
        val recognizer = speechRecognizer
            ?: android.speech.SpeechRecognizer.createSpeechRecognizer(this)
                .also { speechRecognizer = it }
        recognizer.setRecognitionListener(dictationListener)
        val intent = Intent(
            android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH
        ).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE,
                "pt-BR"
            )
            putExtra(
                android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true
            )
            // Preferência por reconhecimento no aparelho quando o
            // serviço oferece modelo offline (nem sempre oferece;
            // ver comentário da seção).
            putExtra(
                android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE, true
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(
                android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE,
                packageName
            )
        }
        setMicButtonListening(true)
        setMicStatus("Ouvindo... fale o objetivo. Toque em parar quando terminar.")
        statusHandler.removeCallbacks(dictationWatchdog)
        statusHandler.postDelayed(dictationWatchdog, 30_000)
        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            cancelDictation(
                "Não consegui abrir o microfone agora. Digite o " +
                    "objetivo ou tente de novo."
            )
        }
    }

    /** Cancela a escuta e volta o botão ao normal, com mensagem
     *  honesta (ou nenhuma, se message for null). Usado em erro,
     *  timeout, troca de aba, saída da tela e início de sessão. */
    private fun cancelDictation(message: String?) {
        statusHandler.removeCallbacks(dictationWatchdog)
        if (dictationListening) {
            try {
                speechRecognizer?.cancel()
            } catch (_: Exception) { /* já parado */ }
        }
        setMicButtonListening(false)
        if (message != null) setMicStatus(message)
    }

    /** Fim normal da escuta (resultado ou erro já tratado): botão
     *  volta ao normal sem cancelar o que já foi reconhecido. */
    private fun finishDictation(message: String?) {
        statusHandler.removeCallbacks(dictationWatchdog)
        setMicButtonListening(false)
        if (message != null) setMicStatus(message)
    }

    private fun applyDictatedText(spoken: String, isFinal: Boolean) {
        val goalInput = findViewById<android.widget.EditText>(
            R.id.assistGoalInput
        )
        val combined = listOf(dictationBaseText, spoken.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        goalInput.setText(combined)
        goalInput.setSelection(goalInput.text.length)
        if (isFinal) {
            // NUNCA inicia a sessão com texto reconhecido: ele
            // confere, edita se precisar e toca em Iniciar.
            finishDictation(
                "Ouvi o objetivo acima. Confira, edite se precisar " +
                    "e toque em \"Iniciar ajuda do Muse\"."
            )
        }
    }

    private val dictationListener =
        object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                setMicStatus(
                    "Ouvindo... fale o objetivo. Toque em parar " +
                        "quando terminar."
                )
            }

            override fun onBeginningOfSpeech() { /* indicador já visível */ }

            override fun onRmsChanged(rmsdB: Float) { /* sem medidor */ }

            override fun onBufferReceived(buffer: ByteArray?) {
                // Áudio cru nunca é usado nem guardado por nós.
            }

            override fun onEndOfSpeech() {
                if (dictationListening) setMicStatus("Entendendo o que você falou...")
            }

            override fun onError(error: Int) {
                // Para sozinho em erro/silêncio/timeout, com o
                // motivo dito na tela — nunca escuta contínua.
                finishDictation(
                    when (error) {
                        android.speech.SpeechRecognizer.ERROR_NO_MATCH,
                        android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            "Não ouvi nada (silêncio ou fala não " +
                                "entendida). Toque no microfone para " +
                                "tentar de novo ou digite o objetivo."
                        android.speech.SpeechRecognizer.ERROR_NETWORK,
                        android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "O reconhecimento de voz precisa de " +
                                "internet neste aparelho e a rede " +
                                "falhou. Conecte-se ou digite o objetivo."
                        android.speech.SpeechRecognizer
                            .ERROR_INSUFFICIENT_PERMISSIONS ->
                            "Sem permissão do microfone não dá para " +
                                "ditar. Você pode digitar o objetivo " +
                                "normalmente."
                        android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                            "O reconhecimento de voz está ocupado " +
                                "agora. Espere um instante e tente de novo."
                        android.speech.SpeechRecognizer.ERROR_AUDIO ->
                            "Problema ao captar o áudio do microfone. " +
                                "Tente de novo ou digite o objetivo."
                        else ->
                            "O reconhecimento de voz falhou (erro " +
                                "$error). Tente de novo ou digite o objetivo."
                    }
                )
            }

            override fun onResults(results: Bundle?) {
                val spoken = results
                    ?.getStringArrayList(
                        android.speech.SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    ?.firstOrNull()
                    .orEmpty()
                if (spoken.isBlank()) {
                    finishDictation(
                        "Não entendi o que foi dito. Toque no microfone " +
                            "para tentar de novo ou digite o objetivo."
                    )
                } else {
                    applyDictatedText(spoken, isFinal = true)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val spoken = partialResults
                    ?.getStringArrayList(
                        android.speech.SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    ?.firstOrNull()
                    .orEmpty()
                if (spoken.isNotBlank()) {
                    applyDictatedText(spoken, isFinal = false)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {
                /* eventos do serviço, sem uso */
            }
        }

    /** Cartão de segundo plano: mostra se o app está isento da
     *  otimização de bateria — sem ela, a HyperOS pode matar a
     *  conexão quando o app sai do foco — e desliga o botão quando
     *  já está protegido. */
    private fun refreshBackgroundCard() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        findViewById<TextView>(R.id.batteryOptText).text =
            "Protegido contra economia de bateria: " + if (exempt) "sim" else "não"
        findViewById<Button>(R.id.keepAliveButton).apply {
            isEnabled = !exempt
            text = if (exempt) "Já protegido" else "Manter sempre ativo"
        }
    }

    /** Para a animação de trabalho e devolve o mascote à pose normal. */
    private fun stopWorkingAnimation() {
        workingAnimator?.cancel()
        workingAnimator = null
        workingAnimRunning = false
        findViewById<android.widget.ImageView>(R.id.workingMascot)?.apply {
            clearAnimation()
            rotation = 0f
            scaleX = 1f
            scaleY = 1f
        }
    }

    private fun currentNetworkLabel(): String {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "sem conexão"
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "dados móveis"
            else -> "outra rede"
        }
    }

    /** Comemoração aleatória quando uma tarefa termina: o mascote do
     *  Muse solta fogos, dança, pula de alegria ou gira, com confetes.
     *  Dura pouco mais de 2 segundos e some sozinha. */
    private fun showCelebration() {
        val overlay = findViewById<android.widget.FrameLayout>(R.id.celebrationOverlay)
            ?: return
        val mascot = findViewById<android.widget.ImageView>(R.id.celebrationMascot)
            ?: return
        val confetti = findViewById<CelebrationView>(R.id.celebrationConfetti)
            ?: return
        mascot.clearAnimation()
        mascot.rotation = 0f
        mascot.translationY = 0f
        mascot.scaleX = 1f
        mascot.scaleY = 1f
        overlay.visibility = android.view.View.VISIBLE
        val animator = android.animation.AnimatorSet()
        when (listOf("fogos", "danca", "pulo", "giro").random()) {
            "fogos" -> {
                confetti.burst()
                animator.playTogether(
                    android.animation.ObjectAnimator.ofFloat(mascot, "scaleX", 0.5f, 1.15f, 1f),
                    android.animation.ObjectAnimator.ofFloat(mascot, "scaleY", 0.5f, 1.15f, 1f)
                )
            }
            "danca" -> {
                confetti.rain()
                animator.playTogether(
                    android.animation.ObjectAnimator.ofFloat(
                        mascot, "rotation", 0f, -18f, 18f, -18f, 18f, 0f
                    ),
                    android.animation.ObjectAnimator.ofFloat(
                        mascot, "translationY", 0f, -30f, 0f, -30f, 0f
                    )
                )
            }
            "pulo" -> {
                confetti.burst()
                animator.playTogether(
                    android.animation.ObjectAnimator.ofFloat(
                        mascot, "translationY", 0f, -110f, 0f, -80f, 0f, -50f, 0f
                    )
                )
            }
            else -> { // giro
                confetti.rain()
                animator.playTogether(
                    android.animation.ObjectAnimator.ofFloat(mascot, "rotation", 0f, 720f)
                )
            }
        }
        animator.duration = 1800
        animator.start()
        statusHandler.postDelayed(
            { overlay.visibility = android.view.View.GONE }, 2400
        )
    }

    private fun refreshHistory() {
        val text = findViewById<TextView>(R.id.historyText) ?: return
        val entries = ActivityLog.entries(this)
        text.text = if (entries.isEmpty()) "Nenhuma atividade ainda."
        else entries.take(5).joinToString("\n")
    }

    private fun showFullHistory() {
        val entries = ActivityLog.entries(this)
        val textView = TextView(this).apply {
            text = if (entries.isEmpty()) "Nenhuma atividade ainda."
            else entries.joinToString("\n")
            textSize = 13f
            setPadding(48, 24, 48, 24)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this)
            .setTitle("Histórico de atividades")
            .setView(scroll)
            .setPositiveButton("Fechar", null)
            .setNeutralButton("Limpar histórico") { _, _ ->
                ActivityLog.clear(this)
                refreshHistory()
            }
            .show()
    }

    // Durações da validade da chave, na mesma ordem das opções do Spinner.
    private val expiryDurationsMs = listOf(
        0L, 3_600_000L, 21_600_000L, 86_400_000L, 604_800_000L, 2_592_000_000L
    )

    private fun refreshKeyExpiry() {
        val text = findViewById<TextView>(R.id.keyExpiryText) ?: return
        if (pairingStore.isExpired()) {
            text.text = "Chave expirada. Revogue o pareamento no menu para gerar uma nova."
            return
        }
        val duration = pairingStore.expiryDurationMs()
        if (duration <= 0L) {
            text.text = "Sem expiração."
            return
        }
        if (!pairingStore.countdownStarted()) {
            text.text = "Validade de ${expiryLabel(duration)} — o countdown começa quando o Muse conectar."
            return
        }
        val remaining = pairingStore.remainingMs()
        val totalSeconds = remaining / 1000
        val days = totalSeconds / 86_400
        val hours = (totalSeconds % 86_400) / 3_600
        val minutes = (totalSeconds % 3_600) / 60
        val seconds = totalSeconds % 60
        text.text = when {
            days > 0 -> "Expira em ${days}d ${hours}h ${minutes}min"
            hours > 0 -> "Expira em ${hours}h ${minutes}min ${seconds}s"
            else -> "Expira em ${minutes}min ${seconds}s"
        }
    }

    private fun expiryLabel(durationMs: Long): String = when (durationMs) {
        3_600_000L -> "1 hora"
        21_600_000L -> "6 horas"
        86_400_000L -> "1 dia"
        604_800_000L -> "7 dias"
        2_592_000_000L -> "30 dias"
        else -> "sem expiração"
    }

    private fun setupKeyExpirySpinner() {
        val spinner = findViewById<android.widget.Spinner>(R.id.keyExpirySpinner)
        // Posição inicial conforme a duração salva (o countdown em si
        // só começa na primeira conexão do Muse).
        val initialPosition = expiryDurationsMs.indexOf(pairingStore.expiryDurationMs())
            .takeIf { it >= 0 } ?: 0
        // A seleção é feita antes de registrar o listener, para a
        // primeira escolha do usuário não ser ignorada.
        spinner.setSelection(initialPosition, false)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>, view: android.view.View?,
                position: Int, id: Long
            ) {
                pairingStore.setExpiry(expiryDurationsMs[position])
                ActivityLog.log(
                    this@MainActivity,
                    "Validade da chave: ${expiryLabel(expiryDurationsMs[position])}."
                )
                refreshKeyExpiry()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>) {}
        }
    }

    private var dotPulse: android.animation.ObjectAnimator? = null

    private fun startDotPulse(dot: TextView) {
        if (dotPulse?.isRunning == true) return
        dotPulse = android.animation.ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.45f).apply {
            duration = 700
            repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopDotPulse(dot: TextView) {
        dotPulse?.cancel()
        dotPulse = null
        dot.alpha = 1f
    }

    private val allFilesSwitchListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            // The system permission can only be granted in Settings;
            // the switch opens Settings and reflects the real state on return.
            openAllFilesSettings()
            findViewById<TextView>(R.id.allFilesStatus).text =
                if (isChecked) "Abrindo as configurações para liberar o acesso..."
                else "Abrindo as configurações. Desligue o acesso lá, se quiser."
        }

    private val pickFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            folderGrantStore.add(it)
            refreshFolders()
        }
    }

    private fun openAllFilesSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
        intent.data = Uri.parse("package:$packageName")
        startActivity(intent)
    }

    private fun showKey(masked: Boolean) {
        val code = findViewById<TextView>(R.id.pairingCode)
        code.text = if (masked) "•".repeat(12) else pairingStore.token()
        findViewById<ImageButton>(R.id.eyeButton).setImageResource(
            if (masked) R.drawable.ic_eye else R.drawable.ic_eye_off
        )
    }

    /** Copia marcando o conteúdo como sensível (F-11): no Android 13+
     *  (API 33) o sistema esconde a prévia do clipboard e apps em
     *  segundo plano não leem a área de transferência. Em versões
     *  anteriores não existe a marca (EXTRA_IS_SENSITIVE é da API 33);
     *  a cópia continua só por toque explícito do usuário. */
    private fun copySensitive(label: String, value: String) {
        val clip = android.content.ClipData.newPlainText(label, value)
        if (android.os.Build.VERSION.SDK_INT >=
            android.os.Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(
                    android.content.ClipDescription.EXTRA_IS_SENSITIVE, true
                )
            }
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(clip)
    }

    /** QR code da chave (F-11): o QR contém a chave de pareamento,
     *  então ele nasce oculto, o desenho só é gerado no toque de
     *  mostrar e é apagado ao ocultar — fotografar a aba Chave não
     *  leva a chave sem uma ação explícita do usuário. */
    private fun setQrVisible(visible: Boolean) {
        qrVisible = visible
        val image = findViewById<android.widget.ImageView>(R.id.qrCodeImage)
        qrToggleButton?.text =
            if (visible) "Ocultar QR code" else "Mostrar QR code"
        if (!visible) {
            image.setImageBitmap(null)
            image.visibility = android.view.View.GONE
            return
        }
        try {
            val link = PairingMethods(pairingStore).pairingLink()
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                link, com.google.zxing.BarcodeFormat.QR_CODE, 400, 400
            )
            val bitmap = android.graphics.Bitmap.createBitmap(
                400, 400, android.graphics.Bitmap.Config.RGB_565
            )
            for (x in 0 until 400) for (y in 0 until 400) {
                bitmap.setPixel(
                    x, y,
                    if (matrix.get(x, y)) android.graphics.Color.BLACK
                    else android.graphics.Color.WHITE
                )
            }
            image.setImageBitmap(bitmap)
            image.visibility = android.view.View.VISIBLE
            findViewById<TextView>(R.id.statusText).text =
                "QR code visível: ele contém a chave. Toque em " +
                "\"Ocultar QR code\" quando terminar."
        } catch (e: Exception) {
            qrVisible = false
            image.setImageBitmap(null)
            image.visibility = android.view.View.GONE
            qrToggleButton?.text = "Mostrar QR code"
            findViewById<TextView>(R.id.statusText).text =
                "Não foi possível gerar o QR code."
        }
    }

    /** ID de monitoramento oculto por padrão (F-15): quem conhece o ID
     *  consegue sondar se o celular está online, então ele só aparece
     *  (e só pode ser copiado) depois de um toque explícito. */
    private fun setWatchIdVisible(visible: Boolean) {
        watchIdVisible = visible
        findViewById<TextView>(R.id.watchIdText).text =
            if (visible) WatchId.get(this) else "•••••••• (oculto)"
        findViewById<Button>(R.id.copyWatchIdButton).text =
            if (visible) "Copiar" else "Mostrar"
    }

    /** Volta a ocultar chave, QR e ID de monitoramento. Chamado ao
     *  trocar de aba, sair da tela e revogar — segredo visível não
     *  fica esperando na tela. */
    private fun hideSecrets() {
        val wasShowingKeyOrQr = keyVisible || qrVisible
        if (keyVisible) {
            keyVisible = false
            showKey(masked = true)
        }
        if (qrVisible) setQrVisible(false)
        if (watchIdVisible) setWatchIdVisible(false)
        if (wasShowingKeyOrQr) {
            // Sem isto, voltar à aba Chave mostrava "Chave visível"/
            // "QR code visível" com tudo já oculto (texto mentindo).
            findViewById<TextView>(R.id.statusText).text =
                "Chave e QR code ocultos."
        }
    }

    private fun showWhatMuseCanDo() {
        // F-05 (honestidade): o texto diz o alcance REAL do código.
        // Com "acesso a todos os arquivos" liberado, quem tem a chave
        // de pareamento alcança o armazenamento compartilhado inteiro
        // (fotos, documentos, downloads...), não só as pastas
        // escolhidas na aba Arquivos — elas são atalhos/organização,
        // não uma fronteira, e o celular NÃO pede confirmação a cada
        // comando. O consentimento é a conversa no chat: o Muse deve
        // pedir permissão antes de acessar uma pasta e esperar sua
        // aprovação antes de mover/apagar. Por isso a chave é secreta,
        // pode ter validade e pode ser revogada a qualquer momento.
        AlertDialog.Builder(this)
            .setTitle("O que o Muse pode fazer")
            .setMessage(
                "Alcance real: com o \"acesso a todos os arquivos\" " +
                "liberado na aba Arquivos, o Muse alcança o armazenamento " +
                "compartilhado inteiro do celular (fotos, documentos, " +
                "downloads e outras pastas), quando você pede no chat. " +
                "As pastas escolhidas na aba Arquivos são só atalhos e " +
                "organização — elas NÃO limitam o que o Muse alcança.\n\n" +
                "O celular não pede confirmação a cada comando: a " +
                "proteção é a chave de pareamento (secreta, com validade " +
                "opcional e revogável) e o combinado no chat — o Muse " +
                "pede permissão antes de acessar uma pasta e espera sua " +
                "aprovação antes de mover ou apagar qualquer coisa.\n\n" +
                "Nos arquivos, o Muse pode:\n" +
                "• Listar, contar e procurar arquivos numa pasta\n" +
                "• Verificar se um arquivo existe\n" +
                "• Receber um arquivo pequeno aqui pelo app\n" +
                "• Enviar um arquivo direto ao seu Google Drive (precisa " +
                "conectar o Drive na aba Drive)\n" +
                "• Criar pastas e mover/renomear arquivos e pastas " +
                "(nunca por cima de algo que já existe)\n" +
                "• Apagar um arquivo ou uma pasta vazia por vez (nunca " +
                "uma pasta com conteúdo de uma vez)\n\n" +
                "Ajuda na tela (aba Ajuda): o Muse pode ler a tela e tocar " +
                "nela, mas só durante uma sessão que você inicia no celular, " +
                "tocando em \"Iniciar ajuda do Muse\". A sessão dura 15 " +
                "minutos e você pode parar a qualquer momento. Nessa ajuda, " +
                "o Muse vê o que estiver na tela da sessão; ele nunca " +
                "mexe em banco, senha ou pagamento, nunca envia mensagem em " +
                "seu nome, e antes de tocar em qualquer lugar mostra um " +
                "indicador (um círculo com um ponto) onde vai clicar. " +
                "Durante a sessão, uma moldura roxa animada ao redor da " +
                "tela mostra que o Muse está no controle, com um botão " +
                "PARAR no canto. Configurações do Android (lanterna, " +
                "volume, brilho etc.) ele pode ajustar por comando direto, " +
                "sem abrir menus. " +
                "Áudio: antes da sessão, você pode ditar o objetivo " +
                "tocando no microfone na aba Ajuda — o microfone só abre " +
                "nesse toque, com o botão vermelho pulsando " +
                "visível, e fecha sozinho em silêncio, erro ou ao sair " +
                "da aba. Quem transforma a fala em texto é o serviço de " +
                "voz do sistema (normalmente o do Google, que pode usar " +
                "a internet); este app não grava nem envia a sua voz, e " +
                "a sessão só começa quando você confere o texto e toca " +
                "em Iniciar. Durante a sessão, o Muse pode falar frases " +
                "curtas no celular (voz do sistema, no volume de mídia " +
                "que você deixou) para orientar você; a fala para na " +
                "hora em que a sessão encerra, por qualquer caminho. " +
                "Ele nunca abre o microfone sozinho.\n\n" +
                "A chave de pareamento pode ter validade: na aba Chave você " +
                "escolhe por quanto tempo o Muse pode acessar (1 hora, 6 horas, 1 dia, " +
                "7 dias, 30 dias ou sem expiração), e vê a contagem regressiva. " +
                "Quando expira, o acesso é cortado.\n\n" +
                "O que o Muse nunca faz por este app: sair do " +
                "armazenamento compartilhado (dados privados de outros " +
                "apps e pastas do sistema ficam fora), executar código, " +
                "instalar aplicativos, nem controlar a tela sem uma sessão " +
                "de ajuda iniciada por você. Você pode revogar o " +
                "pareamento a qualquer momento no menu — a chave antiga " +
                "para de valer na hora."
            )
            .setPositiveButton("Fechar", null)
            .show()
    }

    private val driveSignIn = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        try {
            val task = com.google.android.gms.auth.api.signin.GoogleSignIn
                .getSignedInAccountFromIntent(result.data)
            val account = task.getResult(com.google.android.gms.common.api.ApiException::class.java)
            DriveAccount.rememberEmail(this, account?.email)
            ActivityLog.log(this, "Google Drive conectado (${account?.email ?: ""}).")
            refreshDriveSection()
            android.widget.Toast.makeText(
                this, "Google Drive conectado.", android.widget.Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            // Mostra o erro na própria aba do Drive (antes ele ia para a
            // aba da chave, invisível) e com o código, para diagnosticar.
            val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
            val detail = if (code != null) " (erro $code)" else ""
            findViewById<TextView>(R.id.driveStatusText).text =
                "Não foi possível conectar ao Google Drive$detail. " +
                "Toque no botão para tentar de novo."
            findViewById<Button>(R.id.driveConnectButton).apply {
                text = "Conectar ao Google Drive"
                isEnabled = true
            }
            android.widget.Toast.makeText(
                this, "Falha ao conectar ao Google Drive$detail.",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun setDriveBusy(busy: Boolean) {
        findViewById<Button>(R.id.driveConnectButton).isEnabled = !busy
        if (busy) {
            findViewById<TextView>(R.id.driveStatusText).text =
                "Conectando ao Google Drive..."
        }
    }

    private fun refreshDriveSection() {
        val email = DriveAccount.savedEmail(this)
        val connected = email != null && DriveAccount.signedInAccount(this) != null
        findViewById<TextView>(R.id.driveStatusText).text =
            if (connected) "Conectado como $email.\n\nO Muse pode pedir ao app para enviar arquivos direto para o Drive."
            else "Não conectado. Conecte sua conta Google para o app enviar arquivos direto ao Drive."
        findViewById<Button>(R.id.driveConnectButton).apply {
            text = if (connected) "Desconectar do Google Drive" else "Conectar ao Google Drive"
            isEnabled = true
        }
    }

    private fun showSection(index: Int) {
        hideSecrets()
        // Sair da aba Ajuda fecha o microfone: o indicador de
        // gravação mora lá e escuta sem indicador visível não pode.
        if (index != 4 && dictationListening) {
            cancelDictation("Parei de ouvir porque você saiu da aba Ajuda.")
        }
        val sections = listOf(
            R.id.sectionStatus, R.id.sectionKey, R.id.sectionFiles, R.id.sectionDrive,
            R.id.sectionHelp
        )
        val tabs = listOf(
            Triple(R.id.tabStatus, R.id.tabStatusIcon, R.id.tabStatusLabel),
            Triple(R.id.tabKey, R.id.tabKeyIcon, R.id.tabKeyLabel),
            Triple(R.id.tabFiles, R.id.tabFilesIcon, R.id.tabFilesLabel),
            Triple(R.id.tabDrive, R.id.tabDriveIcon, R.id.tabDriveLabel),
            Triple(R.id.tabHelp, R.id.tabHelpIcon, R.id.tabHelpLabel)
        )
        sections.forEachIndexed { i, id ->
            val view = findViewById<android.view.View>(id)
            if (i == index) {
                view.visibility = android.view.View.VISIBLE
                // Animação de entrada: sobe um pouco e aparece.
                view.alpha = 0f
                view.translationY = 24f
                view.animate().alpha(1f).translationY(0f).setDuration(220).start()
            } else {
                view.visibility = android.view.View.GONE
            }
        }
        tabs.forEachIndexed { i, (tabId, _, _) ->
            findViewById<android.view.View>(tabId).isSelected = i == index
        }
        animateNavBarTo(index)
    }

    // Barra de navegação animada (referência do Jonathas,
    // 2026-12-23): o círculo roxo desliza até a aba, o recorte
    // (notch) acompanha e o ícone ativo sobe para dentro do
    // círculo, clareando de cinza para branco; o antigo desce.
    private var navPosition = 0f
    private var navAnimator: android.animation.ValueAnimator? = null

    private fun animateNavBarTo(index: Int) {
        navAnimator?.cancel()
        val from = navPosition
        val to = index.toFloat()
        if (from == to) {
            applyNavPosition(to)
            return
        }
        navAnimator = android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = NavBarGeometry.ANIMATION_MS
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { applyNavPosition(it.animatedValue as Float) }
            start()
        }
    }

    private fun applyNavPosition(position: Float) {
        navPosition = NavBarGeometry.clampPosition(position)
        findViewById<AnimatedNavBarView>(R.id.navBarBackground)
            ?.position = navPosition
        val tabs = listOf(
            Pair(R.id.tabStatusIcon, R.id.tabStatusLabel),
            Pair(R.id.tabKeyIcon, R.id.tabKeyLabel),
            Pair(R.id.tabFilesIcon, R.id.tabFilesLabel),
            Pair(R.id.tabDriveIcon, R.id.tabDriveLabel),
            Pair(R.id.tabHelpIcon, R.id.tabHelpLabel)
        )
        val density = resources.displayMetrics.density
        val inactive = android.graphics.Color.parseColor("#B8B2C4")
        // Largura da barra em dp para o ícone acompanhar o círculo
        // também na horizontal durante o deslize.
        val barWidthDp = (findViewById<AnimatedNavBarView>(
            R.id.navBarBackground
        )?.width ?: 0) / density
        tabs.forEachIndexed { i, (iconId, labelId) ->
            val elevation = NavBarGeometry.elevation(navPosition, i)
            val icon = findViewById<android.widget.ImageView>(iconId)
            // Deslocamento a partir do repouso (centro da aba):
            // ativo = centro do círculo, inteiro e centralizado.
            // O layout desliga clipToPadding/clipChildren das abas,
            // senão o paddingTop corta o ícone elevado (defeito
            // visto no aparelho: sobrava só um traço no círculo).
            icon.translationX = if (barWidthDp > 0f) {
                (NavBarGeometry.iconCenterX(navPosition, i, barWidthDp) -
                    NavBarGeometry.centerX(i, barWidthDp)) * density
            } else 0f
            icon.translationY =
                (NavBarGeometry.iconCenterY(navPosition, i) -
                    NavBarGeometry.ICON_REST_CENTER_Y_DP) * density
            icon.setColorFilter(
                NavBarGeometry.lerpColor(
                    inactive, android.graphics.Color.WHITE, elevation
                )
            )
            findViewById<TextView>(labelId).setTextColor(
                NavBarGeometry.lerpColor(
                    inactive,
                    android.graphics.Color.parseColor("#EDE7F6"),
                    elevation
                )
            )
        }
    }

    private fun showMenu(anchor: ImageButton) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add("O que o Muse pode fazer")
        menu.menu.add("Compartilhar diagnóstico")
        menu.menu.add("Revogar pareamento")
        menu.menu.add("Sobre o app")
        menu.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "O que o Muse pode fazer" -> showWhatMuseCanDo()
                "Compartilhar diagnóstico" -> shareDiagnostic()
                "Revogar pareamento" -> revokePairing()
                "Sobre o app" -> AlertDialog.Builder(this)
                    .setTitle("Muse Bridge")
                    .setMessage(
                        "Extensão do Muse no seu celular: o Muse pede, o app " +
                        "executa — com o alcance descrito em \"O que o Muse pode fazer\".\n\n" +
                        appVersionText()
                    )
                    .setPositiveButton("Fechar", null)
                    .show()
            }
            true
        }
        menu.show()
    }

    /** Versão instalada, para identificar a build no celular
     *  (rastreabilidade P0-0): "Versão 0.1.<run> (build <run>)" nas
     *  builds de CI; build local mostra "0.1.0-dev". Usa versionCode
     *  (não longVersionCode) porque o minSdk é 26 e longVersionCode
     *  só existe a partir da API 28. */
    private fun appVersionParts(): Pair<String, Int> {
        return try {
            val info = if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            @Suppress("DEPRECATION")
            Pair(info.versionName ?: "desconhecida", info.versionCode)
        } catch (_: Exception) {
            Pair("desconhecida", -1)
        }
    }

    private fun appVersionText(): String {
        val (name, code) = appVersionParts()
        return if (code < 0) "Versão desconhecida"
        else "Versão $name (build $code)"
    }

    /**
     * Snapshot de diagnóstico (P1-2): monta o texto no aparelho e
     * abre o seletor de compartilhamento do Android — o Jonathas
     * escolhe onde colar (chat com o Muse) e vê o texto antes.
     * Sem conta, sem upload, sem comando remoto.
     *
     * Coleta só metadados e estado: NUNCA lê a chave de
     * pareamento (pairingStore.token() nem é chamado aqui — só
     * validade), nunca o e-mail do Drive (só conectado sim/não),
     * nunca o objetivo/ID da sessão de ajuda, nunca o texto de
     * tela da auditoria de ajuda e nunca os hashes das cadeias.
     * A redação final é do DiagnosticSnapshot.sanitize, como
     * segunda barreira sobre as linhas livres (Histórico pode
     * conter caminho completo e e-mail de registros antigos).
     */
    private fun shareDiagnostic() {
        try {
            val nowWallMs = System.currentTimeMillis()
            val dateFormat = java.text.SimpleDateFormat(
                "dd/MM/yyyy HH:mm:ss", java.util.Locale("pt", "BR")
            )
            val (versionName, versionCode) = appVersionParts()
            val battery = try {
                (getSystemService(BATTERY_SERVICE)
                    as android.os.BatteryManager)
                    .getIntProperty(
                        android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY
                    ).takeIf { it in 0..100 }
            } catch (_: Exception) {
                null
            }
            val storage = try {
                android.os.StatFs(
                    android.os.Environment.getDataDirectory().absolutePath
                )
            } catch (_: Exception) {
                null
            }
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val device = DeviceDiagnostic(
                appVersionName = versionName,
                appVersionCode = versionCode,
                androidRelease = android.os.Build.VERSION.RELEASE
                    ?: "desconhecido",
                androidSdk = android.os.Build.VERSION.SDK_INT,
                deviceModel = listOf(
                    android.os.Build.MANUFACTURER,
                    android.os.Build.MODEL
                ).filter { !it.isNullOrBlank() }
                    .joinToString(" ").ifBlank { "desconhecido" },
                batteryPct = battery,
                freeBytes = storage?.availableBytes,
                totalBytes = storage?.totalBytes,
                networkLabel = currentNetworkLabel(),
                batteryOptimizationExempt =
                    pm.isIgnoringBatteryOptimizations(packageName),
                allFilesAccess = anyDirectoryAccess.hasAllFilesAccess(),
                grantedFolderCount = folderGrantStore.all().size,
                driveConnected = DriveAccount.savedEmail(this) != null &&
                    DriveAccount.signedInAccount(this) != null,
                assistServiceEnabled = isAssistServiceEnabled(),
                assistSessionActive = AssistSession.isActive,
                assistSessionRemainingMs = AssistSession.remainingMs()
            )
            val pairing = PairingDiagnostic(
                expired = pairingStore.isExpired(),
                expiryDurationMs = pairingStore.expiryDurationMs(),
                countdownStarted = pairingStore.countdownStarted(),
                remainingMs = pairingStore.remainingMs()
            )
            val sessionEntries = SessionAuditLog.entries(this)
            val assistEntries = AssistAuditLog.entries(this)
            val text = DiagnosticSnapshot.build(
                generatedAtText = dateFormat.format(
                    java.util.Date(nowWallMs)
                ),
                nowWallMs = nowWallMs,
                formatWallMs = { wallMs ->
                    dateFormat.format(java.util.Date(wallMs))
                },
                device = device,
                connection = RelayService.diagnosticState(this),
                pairing = pairing,
                historyLines = ActivityLog.entries(this),
                sessionAudit = sessionEntries.map {
                    SessionAuditDiagnostic(it.ts, it.event, it.detail)
                },
                sessionAuditTotal = sessionEntries.size,
                sessionAuditChainOk = SessionAuditLog.verifyChain(this),
                // Sem nodeText e sem sessionId: conteúdo de tela
                // e ID de sessão não entram no snapshot.
                assistAudit = assistEntries.map {
                    AssistAuditDiagnostic(
                        it.ts, it.cmd, it.packageName, it.result
                    )
                },
                assistAuditTotal = assistEntries.size,
                assistAuditChainOk = AssistAuditLog.verifyChain(this)
            )
            // Registro depois de montar: a geração em si é um
            // evento auditável, mas não precisa aparecer no
            // próprio snapshot que ela gerou.
            SessionAuditLog.log(this, "diagnostic_snapshot_generated")
            ActivityLog.log(
                this, "Diagnóstico gerado para compartilhamento."
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Diagnóstico Muse Bridge")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(
                Intent.createChooser(
                    sendIntent, "Compartilhar diagnóstico"
                )
            )
        } catch (_: Exception) {
            android.widget.Toast.makeText(
                this,
                "Não foi possível gerar o diagnóstico.",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Revoga a chave atual e gera uma nova na próxima leitura: o
     *  Muse perde o acesso até o usuário compartilhar a nova chave.
     *  Reinicia o serviço para a conexão antiga cair de imediato. */
    private fun revokePairing() {
        // Revogar mata o acesso remoto: uma sessão de ajuda em curso
        // termina junto, para ninguém continuar controlando a tela.
        AssistSession.end("pairing_revoked")
        pairingStore.revoke()
        ActivityLog.log(this, "Pareamento revogado. Nova chave gerada.")
        keyVisible = false
        showKey(masked = true)
        setQrVisible(false)
        setWatchIdVisible(false)
        findViewById<android.widget.Spinner>(R.id.keyExpirySpinner)
            .setSelection(0, false)
        refreshKeyExpiry()
        findViewById<TextView>(R.id.statusText).text =
            KeyNoticePolicy.NEW_KEY_NOTICE
        // Aviso imediato (2026-12-23): sem enviar a chave nova
        // no chat, o Muse tenta a antiga, entra na sala errada
        // e a sessão fica aguardando em silêncio. Copiar/
        // compartilhar só por toque explícito; o valor da chave
        // não vai para log nem notificação.
        AlertDialog.Builder(this)
            .setTitle("Chave nova gerada")
            .setMessage(KeyNoticePolicy.NEW_KEY_NOTICE)
            .setPositiveButton("Copiar chave") { _, _ ->
                copyKeyForChat()
            }
            .setNeutralButton("Compartilhar") { _, _ ->
                shareKeyForChat()
            }
            .setNegativeButton("Depois", null)
            .show()
        // ACTION_RECONNECT força socket novo com o token novo na
        // mesma instância (o stop+start antigo podia cair na
        // instância ainda viva e o connect() idempotente manter
        // o socket do pareamento revogado — defeito de
        // 2026-12-13). A fila do pareamento antigo é limpa com
        // registro no caminho (checkOutboundQueueToken).
        startForegroundService(
            Intent(this, RelayService::class.java)
                .setAction(RelayService.ACTION_RECONNECT)
        )
    }

    /** Copia a chave atual (sensível) para colar no chat. */
    private fun copyKeyForChat() {
        copySensitive("Muse Bridge chave", pairingStore.token())
        android.widget.Toast.makeText(
            this,
            "Chave copiada. Cole no chat com o Muse.",
            android.widget.Toast.LENGTH_LONG
        ).show()
    }

    /** Compartilha a chave atual só por toque explícito. */
    private fun shareKeyForChat() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, pairingStore.token())
        }
        startActivity(Intent.createChooser(send, "Enviar chave para o Muse"))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pairingStore = PairingStore(this)
        folderGrantStore = FolderGrantStore(this)
        anyDirectoryAccess = AnyDirectoryAccess()

        showKey(masked = true)
        // Permissão de notificações: pede UMA vez (instalação
        // limpa). Negada, quem avisa é a linha "Avisos desligados"
        // na Início — sem diálogo a cada abertura do app
        // (insistência que o texto da tela promete não fazer).
        val uiPrefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !uiPrefs.getBoolean("notif_permission_requested", false)) {
            uiPrefs.edit().putBoolean("notif_permission_requested", true)
                .apply()
            requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        startForegroundService(Intent(this, RelayService::class.java))
        findViewById<ImageButton>(R.id.menuButton).setOnClickListener {
            showMenu(it as ImageButton)
        }
        findViewById<android.view.View>(R.id.tabStatus).setOnClickListener { showSection(0) }
        findViewById<android.view.View>(R.id.tabKey).setOnClickListener { showSection(1) }
        findViewById<android.view.View>(R.id.tabFiles).setOnClickListener { showSection(2) }
        findViewById<android.view.View>(R.id.tabDrive).setOnClickListener { showSection(3) }
        findViewById<android.view.View>(R.id.tabHelp).setOnClickListener { showSection(4) }
        findViewById<Button>(R.id.driveConnectButton).setOnClickListener {
            if (DriveAccount.signedInAccount(this) != null) {
                DriveAccount.signOut(this)
                ActivityLog.log(this, "Google Drive desconectado.")
                refreshDriveSection()
            } else {
                setDriveBusy(true)
                driveSignIn.launch(DriveAccount.signInIntent(this))
            }
        }
        // Uploads ao Drive só no Wi-Fi por padrão; o usuário pode
        // liberar os dados móveis aqui na aba Drive.
        val mobilePrefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
        findViewById<Switch>(R.id.mobileDataSwitch).apply {
            isChecked = mobilePrefs.getBoolean("allow_mobile_uploads", false)
            setOnCheckedChangeListener { _, checked ->
                mobilePrefs.edit().putBoolean("allow_mobile_uploads", checked).apply()
                ActivityLog.log(
                    this@MainActivity,
                    if (checked) "Uploads com dados móveis: permitido."
                    else "Uploads com dados móveis: bloqueado (só Wi-Fi)."
                )
            }
        }

        findViewById<Button>(R.id.historyAllButton).setOnClickListener {
            showFullHistory()
        }
        showSection(0)
        handleOpenTabIntent(intent)
        refreshDriveSection()
        setupKeyExpirySpinner()
        refreshKeyExpiry()
        // Manter sempre ativo: abre o diálogo do sistema para isentar
        // o app da otimização de bateria, para a conexão sobreviver
        // em segundo plano. O status é atualizado no refresh.
        findViewById<Button>(R.id.keepAliveButton).setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        }
        findViewById<Button>(R.id.reconnectButton).setOnClickListener {
            // ACTION_RECONNECT, não stop+start: o stop é
            // assíncrono e o start podia ser entregue à instância
            // ainda viva, onde o connect() idempotente retornava
            // sem fazer nada com o socket half-open constando
            // conectado — o botão parecia morto pós-modo-avião
            // (2026-12-13). A ação força socket novo na hora.
            startForegroundService(
                Intent(this, RelayService::class.java)
                    .setAction(RelayService.ACTION_RECONNECT)
            )
            // Resposta imediata ao toque (o texto "Reconectando..."
            // na tela some em até 2 s, reescrito pelo poller): o
            // resultado final chega num Toast quando o status assenta.
            reconnectPending = true
            reconnectStartedAt = System.currentTimeMillis()
            android.widget.Toast.makeText(this, "Reconectando ao Muse...", android.widget.Toast.LENGTH_SHORT).show()
        }
        // Aba Ajuda: atalhos para as telas do sistema que ativam o
        // serviço de acessibilidade. O app não pode ativar sozinho;
        // só abre a tela certa e o usuário liga lá.
        findViewById<Button>(R.id.openAppSettingsButton).setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        }
        findViewById<Button>(R.id.openAccessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        // Ditado do objetivo: o toque aqui é o único gatilho do
        // microfone (e do pedido de permissão) em todo o app.
        findViewById<android.widget.ImageButton>(R.id.assistMicButton).setOnClickListener {
            onMicButtonTapped()
        }
        // Nova sessão sem demora (2026-12-22): tocar na caixa de
        // novo pedido dispensa a confirmação breve do resultado
        // na hora — ela nunca bloqueia caixa/Iniciar, só some.
        findViewById<android.widget.EditText>(R.id.assistGoalInput)
            .setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) dismissResultConfirmation()
            }
        // Iniciar ajuda: só começa com o toque físico aqui no celular,
        // com um objetivo escrito, e só se o serviço de acessibilidade
        // estiver ativo. AssistSession é da Frente A; se a assinatura
        // diferir quando ela pousar, conferir aqui.
        findViewById<Button>(R.id.assistStartButton).setOnClickListener {
            // Sessão começando: microfone fecha antes, sempre.
            cancelDictation(null)
            val goal = findViewById<android.widget.EditText>(R.id.assistGoalInput)
                .text.toString().trim()
            if (goal.isEmpty()) {
                android.widget.Toast.makeText(
                    this, "Descreva o objetivo da sessão primeiro.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            if (!isAssistServiceEnabled()) {
                android.widget.Toast.makeText(
                    this, "O serviço de acessibilidade está inativo. Siga o guia de ativação acima primeiro.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            when (val result = AssistSession.start(this, goal)) {
                is AssistSession.StartResult.Started -> {
                    // Objetivo consumido: a caixa limpa na hora e o
                    // refresh a mantem desabilitada ate o fim da
                    // sessao (AssistGoalInputPolicy).
                    val startedInput = findViewById<android.widget.EditText>(
                        R.id.assistGoalInput
                    )
                    startedInput.setText("")
                    // Caixa desabilitada nao segura foco/teclado.
                    startedInput.clearFocus()
                    (getSystemService(INPUT_METHOD_SERVICE)
                        as android.view.inputmethod.InputMethodManager)
                        .hideSoftInputFromWindow(
                            startedInput.windowToken, 0
                        )
                    setMicStatus(null)
                    android.widget.Toast.makeText(
                        this, "Ajuda do Muse iniciada. Você pode parar a qualquer momento.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
                is AssistSession.StartResult.Failed ->
                    android.widget.Toast.makeText(
                        this, when (result.reason) {
                            "session_already_active" -> "Já há uma sessão de ajuda ativa."
                            "cooldown" -> "Aguarde um pouco antes de iniciar outra sessão."
                            "empty_goal" -> "Descreva o objetivo da sessão primeiro."
                            "network_not_allowed" -> "A sessão precisa de Wi-Fi (ou libere os dados móveis na aba Drive)."
                            "key_expired" -> "Chave expirada. Revogue o pareamento para gerar uma nova."
                            "assist_service_not_enabled" -> "O serviço de acessibilidade está inativo."
                            else -> "Não foi possível iniciar a ajuda (${result.reason})."
                        },
                        android.widget.Toast.LENGTH_LONG
                    ).show()
            }
            refreshAssistSection()
        }
        findViewById<Button>(R.id.assistStopButton).setOnClickListener {
            AssistSession.end("user_stop")
            android.widget.Toast.makeText(
                this, "Ajuda do Muse encerrada.", android.widget.Toast.LENGTH_SHORT
            ).show()
            refreshAssistSection()
        }
        // ID de monitoramento (F-15): não dá acesso a arquivos, mas
        // quem o conhece sonda se o celular está online — por isso
        // nasce oculto, como a chave. Primeiro toque mostra, segundo
        // copia (clipboard marcado sensível). "Trocar" gera um ID
        // novo: o antigo para de receber presença e o monitoramento
        // precisa ser atualizado com o novo.
        setWatchIdVisible(false)
        findViewById<Button>(R.id.copyWatchIdButton).setOnClickListener {
            if (!watchIdVisible) {
                setWatchIdVisible(true)
            } else {
                copySensitive("Muse Bridge monitoramento", WatchId.get(this))
                android.widget.Toast.makeText(
                    this, "ID de monitoramento copiado.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        val watchRow = findViewById<TextView>(R.id.watchIdText).parent
            as android.widget.LinearLayout
        val rotateWatchButton = Button(this).apply {
            text = "Trocar"
            textSize = 12f
            setTextColor(android.graphics.Color.parseColor("#7E57C2"))
            backgroundTintList = android.content.res.ColorStateList.valueOf(
                android.graphics.Color.parseColor("#EFEAF7")
            )
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Trocar o ID de monitoramento?")
                    .setMessage(
                        "Um ID novo é gerado e o antigo para de mostrar " +
                        "se o celular está online. O aviso de reconexão " +
                        "só volta a funcionar depois de atualizar o " +
                        "monitoramento com o ID novo (mostre e copie " +
                        "aqui) e tocar em Reconectar. A chave de " +
                        "pareamento não muda."
                    )
                    .setPositiveButton("Trocar") { _, _ ->
                        WatchId.rotate(this@MainActivity)
                        setWatchIdVisible(false)
                        ActivityLog.log(
                            this@MainActivity,
                            "ID de monitoramento trocado."
                        )
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "ID trocado. Mostre e copie o novo para " +
                                "atualizar o monitoramento.",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
        }
        watchRow.addView(rotateWatchButton)
        findViewById<ImageButton>(R.id.eyeButton).setOnClickListener {
            keyVisible = !keyVisible
            showKey(masked = !keyVisible)
            findViewById<TextView>(R.id.statusText).text =
                if (keyVisible) "Chave visível. Toque no olho para ocultar."
                else "Chave oculta."
        }
        findViewById<TextView>(R.id.keyNoticeText).text =
            KeyNoticePolicy.KEY_TAB_EXPLANATION
        findViewById<Button>(R.id.shareKeyButton).setOnClickListener {
            shareKeyForChat()
        }
        findViewById<Button>(R.id.assistCopyKeyButton)
            .setOnClickListener { copyKeyForChat() }
        findViewById<Button>(R.id.copyKeyButton).setOnClickListener {
            copySensitive("Muse Bridge chave", pairingStore.token())
            // A marca de sensível só existe no Android 13+; antes
            // disso o texto não promete o que o sistema não faz.
            findViewById<TextView>(R.id.statusText).text =
                if (android.os.Build.VERSION.SDK_INT >=
                    android.os.Build.VERSION_CODES.TIRAMISU)
                    "Chave copiada (área de transferência marcada " +
                        "como sensível). Cole no chat com o Muse."
                else
                    "Chave copiada. Cole no chat com o Muse e " +
                        "apague da área de transferência depois."
        }
        // Botão de revogar na aba Chave: pede confirmação, porque a
        // chave atual morre na hora e o Muse perde o acesso até a
        // nova chave ser compartilhada. (O mesmo comando existe no
        // menu hambúrguer, sem confirmação.)
        findViewById<Button>(R.id.revokeKeyButton).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Revogar chave de pareamento?")
                .setMessage(
                    "A chave atual deixa de valer na hora e o Muse " +
                    "perde o acesso ao celular. Uma nova chave é gerada " +
                    "e você precisa compartilhá-la no chat para o Muse " +
                    "conectar de novo."
                )
                .setPositiveButton("Revogar") { _, _ -> revokePairing() }
                .setNegativeButton("Cancelar", null)
                .show()
        }
        // QR code da chave (F-11): oculto por padrão. O botão de
        // mostrar/ocultar entra logo acima da imagem; o desenho só é
        // gerado no toque de mostrar e some ao ocultar, trocar de
        // aba, sair da tela ou revogar (ver setQrVisible/hideSecrets).
        val qrImage = findViewById<android.widget.ImageView>(R.id.qrCodeImage)
        qrImage.visibility = android.view.View.GONE
        val qrParent = qrImage.parent as android.widget.LinearLayout
        val qrButton = Button(this).apply {
            text = "Mostrar QR code"
            setTextColor(android.graphics.Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(
                android.graphics.Color.parseColor("#7E57C2")
            )
            setOnClickListener { setQrVisible(!qrVisible) }
        }
        qrToggleButton = qrButton
        qrParent.addView(
            qrButton, qrParent.indexOfChild(qrImage),
            android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
        )

        // Aba Arquivos honesta (F-05): explicação do alcance real logo
        // abaixo da lista de pastas escolhidas, sem prometer uma
        // fronteira que o código não impõe.
        val folderList = findViewById<TextView>(R.id.folderListText)
        val filesParent = folderList.parent as android.widget.LinearLayout
        val reachText = TextView(this).apply {
            text = "Com o acesso a todos os arquivos liberado, o Muse " +
                "alcança o armazenamento compartilhado inteiro quando " +
                "você pede no chat — as pastas escolhidas acima são " +
                "atalhos e organização, não um limite. Sem essa " +
                "liberação, o alcance cai para o que o Android deixar " +
                "o app ler. O Muse pede permissão no chat antes de " +
                "acessar uma pasta e espera sua aprovação antes de " +
                "mover ou apagar."
            textSize = 12f
            setTextColor(android.graphics.Color.parseColor("#6E6480"))
        }
        filesParent.addView(
            reachText, filesParent.indexOfChild(folderList) + 1,
            android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
        )
        findViewById<Switch>(R.id.allFilesSwitch)
            .setOnCheckedChangeListener(allFilesSwitchListener)
        findViewById<ImageButton>(R.id.pickFolderButton).setOnClickListener {
            pickFolder.launch(null)
        }
        refreshFolders()
    }

    /** Toque na notificação de devolutiva abre direto na aba
     *  Ajuda (extra open_tab do RelayService.notifyFeedback):
     *  é lá que estão a devolutiva, o cartão da última sessão e
     *  a caixa limpa para o próximo pedido. Consome o extra
     *  para uma rotação/recriação não prender o usuário na aba. */
    private fun handleOpenTabIntent(intent: Intent?) {
        if (intent?.getStringExtra("open_tab") == "ajuda") {
            intent.removeExtra("open_tab")
            showSection(4)
            refreshAssistSection()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenTabIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshFolders()
        refreshRelayStatus()
        refreshAssistSection()
        statusHandler.post(statusPoller)
        statusHandler.removeCallbacks(assistPoller)
        statusHandler.post(assistPoller)
    }

    override fun onPause() {
        super.onPause()
        hideSecrets()
        // App saiu do foco: microfone fecha junto.
        cancelDictation(null)
        setAssistMascotActive(false)
        statusHandler.removeCallbacks(assistPoller)
        statusHandler.removeCallbacks(statusPoller)
        stopWorkingAnimation()
    }

    override fun onDestroy() {
        cancelDictation(null)
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) { /* já destruído */ }
        speechRecognizer = null
        super.onDestroy()
    }

    private fun refreshFolders() {
        val allFiles = anyDirectoryAccess.hasAllFilesAccess()
        val sw = findViewById<Switch>(R.id.allFilesSwitch)
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = allFiles
        sw.setOnCheckedChangeListener(allFilesSwitchListener)
        findViewById<TextView>(R.id.allFilesStatus).text =
            if (allFiles) "Acesso a todos os arquivos: liberado"
            else "Acesso a todos os arquivos: não liberado"
        val granted = folderGrantStore.all()
        findViewById<TextView>(R.id.folderListText).text =
            if (granted.isEmpty())
                "Nenhuma pasta escolhida ainda (opcional)."
            else "Pastas escolhidas (atalhos):\n" +
                granted.joinToString("\n")
    }
}
