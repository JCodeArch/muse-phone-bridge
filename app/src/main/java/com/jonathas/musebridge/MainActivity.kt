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
 * - Mostra o status do relay (lido do RelayService, em primeiro plano).
 * - Chave de pareamento oculta por padrão, com olho para mostrar/ocultar.
 * - Permissão aos arquivos com interruptor (abre as configurações do Android)
 *   e botões circulares para liberar todos os arquivos ou escolher uma pasta.
 * - Menu hambúrguer com "O que o Muse pode fazer", revogar pareamento e sobre.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var pairingStore: PairingStore
    private lateinit var folderGrantStore: FolderGrantStore
    private lateinit var anyDirectoryAccess: AnyDirectoryAccess
    private var keyVisible = false

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result shown via relay status; notification is best-effort */ }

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
            "connecting" -> "Conectando ao Muse..."
            else -> "Desconectado do Muse"
        }
        // Motivo do status, na tela: sem ele, um "Desconectado" não
        // diz se foi a internet, a chave expirada ou o servidor.
        val detail = prefs.getString("detail", null)
        val detailView = findViewById<TextView>(R.id.relayStatusDetail)
        if (detail.isNullOrBlank()) {
            detailView.visibility = android.view.View.GONE
        } else {
            detailView.text = detail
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
            else "Sem o serviço ativo, o Muse não consegue ver a tela nem tocar nela. Siga o guia abaixo para ativar (só precisa fazer uma vez)."
        val active = AssistSession.isActive
        val remainingMs = AssistSession.remainingMs()
        val sessionRunning = active && remainingMs > 0
        findViewById<android.widget.EditText>(R.id.assistGoalInput).isEnabled = !sessionRunning
        findViewById<Button>(R.id.assistStartButton).visibility =
            if (sessionRunning) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<Button>(R.id.assistStopButton).visibility =
            if (sessionRunning) android.view.View.VISIBLE else android.view.View.GONE
        val remainingView = findViewById<TextView>(R.id.assistRemainingText)
        val goalView = findViewById<TextView>(R.id.assistSessionGoal)
        if (sessionRunning) {
            val totalSeconds = remainingMs / 1000
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            remainingView.text = "Tempo restante: ${minutes}min ${seconds}s"
            remainingView.visibility = android.view.View.VISIBLE
            val goal = AssistSession.goal
            if (goal.isNullOrBlank()) {
                goalView.visibility = android.view.View.GONE
            } else {
                goalView.text = "Objetivo: $goal"
                goalView.visibility = android.view.View.VISIBLE
            }
        } else {
            remainingView.visibility = android.view.View.GONE
            goalView.visibility = android.view.View.GONE
        }
        val prefs = getSharedPreferences("assist_state", MODE_PRIVATE)
        val summary = prefs.getString("last_summary", null)
        findViewById<TextView>(R.id.assistLastSummary).text =
            if (summary.isNullOrBlank()) "Nenhuma sessão de ajuda ainda."
            else summary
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

    private fun showWhatMuseCanDo() {
        AlertDialog.Builder(this)
            .setTitle("O que o Muse pode fazer")
            .setMessage(
                "O Muse só age nos diretórios que você liberou, e só depois " +
                "de você aprovar o diretório no chat.\n\n" +
                "• Listar arquivos — ver nomes, tamanhos e datas de uma pasta\n" +
                "• Contar arquivos — quantos arquivos há em um diretório\n" +
                "• Verificar se um arquivo existe — por nome e caminho\n" +
                "• Receber um arquivo — o app envia o arquivo ao Muse\n" +
                "• Enviar um arquivo ao Drive — o Muse indica o arquivo de " +
                "origem e a pasta de destino, e o app faz o upload direto " +
                "para o Drive (precisa conectar o Google Drive no menu)\n\n" +
                "Ajuda na tela (aba Ajuda): o Muse pode ler a tela e tocar " +
                "nela, mas só durante uma sessão que você inicia no celular, " +
                "tocando em \"Iniciar ajuda do Muse\". A sessão dura 15 " +
                "minutos e você pode parar a qualquer momento. O Muse nunca " +
                "mexe em banco, senha ou pagamento, nunca envia mensagem em " +
                "seu nome, e antes de tocar em qualquer lugar mostra um " +
                "indicador (um círculo com um ponto) onde vai clicar.\n\n" +
                "A chave de pareamento pode ter validade: na aba Chave você " +
                "escolhe por quanto tempo o Muse pode acessar (1 hora, 1 dia, " +
                "7 dias, 30 dias ou sem expiração), e vê a contagem regressiva. " +
                "Quando expira, o acesso é cortado.\n\n" +
                "O app não lê contatos, mensagens, localização ou câmera, " +
                "e você pode revogar o pareamento a qualquer momento no menu."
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
        val sections = listOf(
            R.id.sectionStatus, R.id.sectionKey, R.id.sectionFiles, R.id.sectionDrive,
            R.id.sectionHelp
        )
        val tabs = listOf(
            Pair(R.id.tabStatusIcon, R.id.tabStatusLabel),
            Pair(R.id.tabKeyIcon, R.id.tabKeyLabel),
            Pair(R.id.tabFilesIcon, R.id.tabFilesLabel),
            Pair(R.id.tabDriveIcon, R.id.tabDriveLabel),
            Pair(R.id.tabHelpIcon, R.id.tabHelpLabel)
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
        tabs.forEachIndexed { i, (iconId, labelId) ->
            val selected = i == index
            val color = android.graphics.Color.parseColor(
                if (selected) "#7E57C2" else "#9A94A8"
            )
            findViewById<android.widget.ImageView>(iconId).setColorFilter(color)
            findViewById<TextView>(labelId).setTextColor(color)
        }
    }

    private fun bounceTab(iconId: Int) {
        val icon = findViewById<android.widget.ImageView>(iconId)
        icon.animate().scaleX(1.25f).scaleY(1.25f).setDuration(120).withEndAction {
            icon.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }.start()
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
                        "executa — e só dentro do que você liberou.\n\n" +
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
        findViewById<android.widget.Spinner>(R.id.keyExpirySpinner)
            .setSelection(0, false)
        refreshKeyExpiry()
        findViewById<TextView>(R.id.statusText).text =
            "Pareamento revogado. Um novo código foi gerado."
        stopService(Intent(this, RelayService::class.java))
        startForegroundService(Intent(this, RelayService::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pairingStore = PairingStore(this)
        folderGrantStore = FolderGrantStore(this)
        anyDirectoryAccess = AnyDirectoryAccess()

        showKey(masked = true)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        startForegroundService(Intent(this, RelayService::class.java))
        findViewById<ImageButton>(R.id.menuButton).setOnClickListener {
            showMenu(it as ImageButton)
        }
        findViewById<android.view.View>(R.id.tabStatus).setOnClickListener { showSection(0); bounceTab(R.id.tabStatusIcon) }
        findViewById<android.view.View>(R.id.tabKey).setOnClickListener { showSection(1); bounceTab(R.id.tabKeyIcon) }
        findViewById<android.view.View>(R.id.tabFiles).setOnClickListener { showSection(2); bounceTab(R.id.tabFilesIcon) }
        findViewById<android.view.View>(R.id.tabDrive).setOnClickListener { showSection(3); bounceTab(R.id.tabDriveIcon) }
        findViewById<android.view.View>(R.id.tabHelp).setOnClickListener { showSection(4); bounceTab(R.id.tabHelpIcon) }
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
            stopService(Intent(this, RelayService::class.java))
            startForegroundService(Intent(this, RelayService::class.java))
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
        // Iniciar ajuda: só começa com o toque físico aqui no celular,
        // com um objetivo escrito, e só se o serviço de acessibilidade
        // estiver ativo. AssistSession é da Frente A; se a assinatura
        // diferir quando ela pousar, conferir aqui.
        findViewById<Button>(R.id.assistStartButton).setOnClickListener {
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
                is AssistSession.StartResult.Started ->
                    android.widget.Toast.makeText(
                        this, "Ajuda do Muse iniciada. Você pode parar a qualquer momento.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                is AssistSession.StartResult.Failed ->
                    android.widget.Toast.makeText(
                        this, when (result.reason) {
                            "session_already_active" -> "Já há uma sessão de ajuda ativa."
                            "cooldown" -> "Aguarde um pouco antes de iniciar outra sessão."
                            "empty_goal" -> "Descreva o objetivo da sessão primeiro."
                            "network_not_allowed" -> "A sessão precisa de Wi-Fi (ou libere os dados móveis na aba Drive)."
                            "key_expired" -> "Chave expirada. Revogue o pareamento para gerar uma nova."
                            "assist_service_not_enabled" -> "O serviço de acessibilidade está inativo. Siga o guia de ativação acima primeiro."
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
        // ID de monitoramento (não é segredo): aparece na aba Início
        // com botão de copiar, para o monitoramento de reconexão.
        findViewById<TextView>(R.id.watchIdText).text = WatchId.get(this)
        findViewById<Button>(R.id.copyWatchIdButton).setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Muse Bridge watch id", WatchId.get(this)))
            android.widget.Toast.makeText(this, "ID de monitoramento copiado.", android.widget.Toast.LENGTH_SHORT).show()
        }
        findViewById<ImageButton>(R.id.eyeButton).setOnClickListener {
            keyVisible = !keyVisible
            showKey(masked = !keyVisible)
            findViewById<TextView>(R.id.statusText).text =
                if (keyVisible) "Chave visível. Toque no olho para ocultar."
                else "Chave oculta."
        }
        findViewById<Button>(R.id.copyKeyButton).setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Muse Bridge key", pairingStore.token()))
            findViewById<TextView>(R.id.statusText).text = "Chave copiada. Cole no chat com o Muse."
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
        // QR code with the pairing link, so Muse can pair by scanning.
        try {
            val link = PairingMethods(pairingStore).pairingLink()
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(link, com.google.zxing.BarcodeFormat.QR_CODE, 400, 400)
            val bitmap = android.graphics.Bitmap.createBitmap(400, 400, android.graphics.Bitmap.Config.RGB_565)
            for (x in 0 until 400) for (y in 0 until 400) {
                bitmap.setPixel(x, y, if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
            findViewById<android.widget.ImageView>(R.id.qrCodeImage).setImageBitmap(bitmap)
        } catch (e: Exception) {
            findViewById<TextView>(R.id.statusText).text = "Não foi possível gerar o QR code."
        }
        findViewById<Switch>(R.id.allFilesSwitch)
            .setOnCheckedChangeListener(allFilesSwitchListener)
        findViewById<ImageButton>(R.id.pickFolderButton).setOnClickListener {
            pickFolder.launch(null)
        }
        refreshFolders()
    }

    override fun onResume() {
        super.onResume()
        refreshFolders()
        refreshRelayStatus()
        refreshAssistSection()
        statusHandler.post(statusPoller)
    }

    override fun onPause() {
        super.onPause()
        statusHandler.removeCallbacks(statusPoller)
        stopWorkingAnimation()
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
            if (granted.isEmpty()) "Nenhuma pasta liberada ainda."
            else granted.joinToString("\n")
    }
}
