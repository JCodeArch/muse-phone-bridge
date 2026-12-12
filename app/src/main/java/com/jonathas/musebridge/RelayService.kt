package com.jonathas.musebridge

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock

/**
 * Foreground service that keeps the relay connection alive even when
 * the app is in the background. It owns the RelayClient, answers
 * Muse's commands (count / exists / list) and reconnects on failure.
 *
 * Status is written to SharedPreferences "relay_state" so the screen
 * can show it: status = connected | connecting | disconnected,
 * detail = human text, last_command, updated_at (epoch ms).
 *
 * Commands travel as E2E-encrypted envelopes (protocol v2,
 * CryptoChannel: ECDH + AES-256-GCM + HMAC + anti-replay) over TLS
 * (wss). The relay only sees opaque blobs. The room is the pairing
 * token: only Muse holding that key can complete the key exchange
 * and reach this phone.
 */
class RelayService : Service() {

    companion object {
        /** Ação da notificação PARAR: encerra a sessão de assistência
         *  remota (o PendingIntent volta para este serviço). */
        const val ACTION_STOP_ASSIST = "com.jonathas.musebridge.STOP_ASSIST"
        /** Ação da notificação "Desligar": fecha o Bridge e limpa o
         *  app da memória (o PendingIntent volta para este serviço). */
        const val ACTION_STOP = "com.jonathas.musebridge.STOP"
        /** Reenvio da troca de chaves E2E: intervalo entre tentativas
         *  e máximo de tentativas (ver scheduleKeyExchangeRetry). */
        const val KEY_EXCHANGE_RETRY_MS = 5_000L
        const val KEY_EXCHANGE_MAX_RETRIES = 3
    }

    // Cliente da conexão atual. @Volatile porque é escrito na main
    // (connect/onDestroy/shutdown) e lido nas threads do OkHttp
    // (guardas de identidade dos callbacks, P0-2) e na thread de
    // comandos (sendBlobJson): sem visibilidade garantida, um
    // callback poderia comparar contra um cliente velho e deixar
    // um socket de época anterior derrubar a conexão nova.
    @Volatile
    private var relayClient: RelayClient? = null
    // WakeLock parcial: mantém a CPU acordada no Doze para o socket
    // do relay não morrer quando o app sai do foco. A HyperOS mata
    // apps em segundo plano mesmo com serviço em primeiro plano; sem
    // ele, a conexão cai assim que o app deixa de ser a tela ativa.
    // Não referenciado: adquirido uma vez no onCreate e liberado no
    // onDestroy. O serviço vive enquanto o app está pareado.
    private var wakeLock: PowerManager.WakeLock? = null
    // WakeLock de tela da sessão de assistência: mantém a tela acesa
    // enquanto a sessão está ativa (ver acquireScreenWakeLock). É
    // outro lock, separado do parcial acima: o parcial só segura a
    // CPU; a tela precisa de um lock próprio. Adquirido em
    // onSessionStarted e liberado em onSessionEnded e no onDestroy.
    private var screenWakeLock: PowerManager.WakeLock? = null
    // Reenvio da troca de chaves E2E e reconnect agendado: guardados
    // para cancelar quando a época muda (canal completo, Muse
    // desconectou, novo connect()). Sem o cancelamento, um runnable
    // velho reenvia a troca de chaves de uma época morta ou
    // reconecta por cima de uma conexão nova.
    private var keyExchangeRetryRunnable: Runnable? = null
    private var keyExchangeRetryCount = 0
    private var reconnectRunnable: Runnable? = null
    // Canal E2E da conexão atual: chaves efêmeras por conexão, novas
    // a cada connect(). Ver CryptoChannel.
    private var crypto = CryptoChannel()
    // Fila única de execução de comandos (V-F): um comando por vez,
    // sem criar uma Thread nova por comando. Acks continuam fora
    // daqui (onRelayBlob roda na thread do OkHttp), então um envio
    // longo não trava o recebimento de acks.
    private val commandExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor()
    // Rate limit (V-D): no máximo 20 comandos a cada 10 s. Acks não
    // contam (são tratados antes, em onRelayBlob). Protege contra
    // flood sem atrapalhar o uso normal: um upload em lote manda ~1
    // comando por arquivo, cada um levando segundos.
    private val commandTimes = ArrayDeque<Long>()

    private fun rateLimited(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(commandTimes) {
            while (commandTimes.isNotEmpty() && now - commandTimes.first() > 10_000) {
                commandTimes.removeFirst()
            }
            if (commandTimes.size >= 20) return true
            commandTimes.addLast(now)
            return false
        }
    }

    /** Registra um evento de segurança no log de auditoria (V-E),
     *  separado do histórico comum e à prova de adulteração. */
    private fun audit(event: String, detail: String = "") {
        SessionAuditLog.log(this, event, detail)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var reconnectAttempt = 0
    // Chunk acknowledgements for file transfers (send command).
    private val ackLock = Object()
    @Volatile private var lastAckIndex = -1
    // Indices acked by Muse during the current file transfer.
    private var ackedIndices: MutableSet<Int> = mutableSetOf()

    // Verifica a validade da chave a cada minuto: quando expira, o
    // acesso é cortado mesmo com o app conectado.
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryChecker = object : Runnable {
        override fun run() {
            if (PairingStore(this@RelayService).isExpired()) {
                AssistSession.end("key_expired")
                // disconnect() intencional não emite mais onStatus
                // (P0-2: só morte inesperada avisa, uma vez), então o
                // estado é limpo aqui: sem isso serverConnected
                // ficava true com o socket fechado e o guarda de
                // idempotência de connect() bloqueava qualquer
                // reconexão nesta instância do serviço. relayClient
                // é anulado antes do disconnect pela mesma razão da
                // guarda de identidade em connect().
                val expiredClient = relayClient
                relayClient = null
                serverConnected = false
                museOnline = false
                wasServerConnected = false
                try { expiredClient?.disconnect() } catch (_: Exception) { /* já morto */ }
                ActivityLog.log(this@RelayService, "Chave expirada. Acesso cortado.")
                setStatus(
                    "disconnected",
                    "Chave expirada. Revogue o pareamento para gerar uma nova."
                )
            } else {
                expiryHandler.postDelayed(this, 60_000)
            }
        }
    }

    /** Observa a sessão de assistência: quando começa, avisa o Muse
     *  (assist-start, com session_id/goal/expiração) e troca a
     *  notificação persistente pela de sessão ativa (com PARAR);
     *  quando termina, avisa o Muse (assist-ended) e restaura a
     *  notificação normal. Se o canal E2E ainda não estava pronto no
     *  início, o assist-start é reenviado em sendMuseInstructions().
     *  O assist-ended do assist_end (comando) também passa por aqui:
     *  é a ÚNICA resposta daquele comando. */
    private val assistListener = object : AssistSession.Listener {
        override fun onSessionStarted(sessionId: String, goal: String, expiresInMs: Long) {
            acquireScreenWakeLock()
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "assist-start")
                put("session_id", sessionId)
                put("goal", goal)
                put("expires_in_s", expiresInMs / 1000)
            })
            setAssistNotification(true)
        }

        override fun onSessionEnded(reason: String) {
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "assist-ended")
                put("reason", reason)
            })
            setAssistNotification(false)
            releaseScreenWakeLock()
        }
    }

    override fun onCreate() {
        super.onCreate()
        AssistSession.addListener(assistListener)
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                "bridge_connection", "Conexões do Muse",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        startForeground(
            2,
            withStopAction(
                museNotification()
                    .setContentTitle("Muse Bridge")
                    .setContentText("Conectado ao Muse, aguardando comandos.")
            ).build()
        )
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "MuseBridge:relay"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            // Sem WakeLock o serviço tenta sozinho; a conexão pode
            // cair no Doze, e a isenção de bateria cobre o resto.
            wakeLock = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Botão PARAR da notificação de sessão ativa: encerra a
        // sessão sem reconectar (o serviço já está rodando).
        if (intent?.action == ACTION_STOP_ASSIST) {
            AssistSession.end("user_stop")
            return START_STICKY
        }
        // Ação "Desligar" da notificação: fecha o Bridge e limpa o
        // app da memória. START_NOT_STICKY para o sistema não
        // ressuscitar o serviço depois do desligamento explícito.
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        connect()
        expiryHandler.postDelayed(expiryChecker, 60_000)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        AssistSession.removeListener(assistListener)
        keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
        keyExchangeRetryRunnable = null
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        // Fecha o socket: sem isso, cada reinício do serviço deixava
        // um socket órfão no relay (o gatilho do deadlock de
        // re-handshake de 2026-12-09).
        try { relayClient?.disconnect() } catch (_: Exception) { /* já morto */ }
        relayClient = null
        releaseScreenWakeLock()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) { /* já liberado */ }
        wakeLock = null
        commandExecutor.shutdownNow()
        super.onDestroy()
    }

    /** Mantém a tela acesa durante a sessão de assistência. O
     *  mecanismo certo aqui é o WakeLock de tela do serviço, e não
     *  FLAG_KEEP_SCREEN_ON: a flag só vale enquanto a janela da
     *  MainActivity está visível, mas a sessão continua com o Muse
     *  em OUTROS apps (abrir Configurações, a tela da lanterna...) —
     *  a flag pararia de valer justamente quando é preciso. O
     *  WakeLock é do processo e vale em qualquer app. O usuário
     *  mantém o botão de desligar: o lock impede o apagamento por
     *  timeout, mas não o desligamento manual da tela — e o
     *  ACTION_SCREEN_OFF continua encerrando a sessão, então o botão
     *  de energia segue sendo o "mata-sessão" físico. A permissão
     *  WAKE_LOCK já estava declarada (o WakeLock parcial usa a
     *  mesma). */
    @Suppress("DEPRECATION")
    @Synchronized
    private fun acquireScreenWakeLock() {
        try {
            if (screenWakeLock?.isHeld == true) return
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            screenWakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "MuseBridge:assistScreen"
            ).apply {
                setReferenceCounted(false)
                // 16 min: a sessão não passa de 15 min, então o
                // timeout só dispara se a liberação explícita falhar
                // — o lock nunca fica preso para sempre.
                acquire(16 * 60 * 1000L)
            }
        } catch (_: Exception) {
            // Sem o lock, a sessão continua: a tela pode apagar no
            // timeout e a sessão morre por screen_off, como antes.
            screenWakeLock = null
        }
    }

    @Synchronized
    private fun releaseScreenWakeLock() {
        try {
            if (screenWakeLock?.isHeld == true) screenWakeLock?.release()
        } catch (_: Exception) { /* já liberado */ }
        screenWakeLock = null
    }

    /** O app foi arrastado dos Recentes: a HyperOS mata o processo
     *  junto, então agenda o reinício do serviço 1 s depois por
     *  alarme (que acorda o aparelho mesmo no Doze). O receiver
     *  religa o RelayService e a conexão volta sozinha. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val restartIntent = Intent(this, RestartReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                this, 0, restartIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarm = getSystemService(ALARM_SERVICE) as android.app.AlarmManager
            alarm.setExactAndAllowWhileIdle(
                android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 1_000,
                pending
            )
        } catch (_: Exception) {
            // Sem alarme, o START_STICKY tenta o reinício sozinho.
        }
        super.onTaskRemoved(rootIntent)
    }

    /** Ação "Desligar" da notificação: fecha o Bridge e limpa o app
     *  da memória, por decisão explícita do usuário. Não é desfeito
     *  pelo START_STICKY (onStartCommand devolve START_NOT_STICKY
     *  para ACTION_STOP) nem pelo alarme de reinício, que é
     *  cancelado aqui. Ao reabrir o app, o serviço é iniciado de
     *  novo e tudo volta a funcionar normalmente. */
    private fun shutdown() {
        try {
            ActivityLog.log(this, "Bridge desligado pelo usuário.")
        } catch (_: Exception) { /* o log é acessório */ }
        // Encerra uma sessão de assistência ativa, se houver (o
        // listener tenta avisar o Muse com assist-ended; melhor
        // esforço — o socket fecha logo abaixo).
        try {
            AssistSession.end("user_shutdown")
        } catch (_: Exception) { /* sem sessão ativa */ }
        // Close limpo: o relay marca presença offline e o Muse
        // recebe peer-offline. Mesmo que o frame não saia a tempo,
        // o fechamento do socket pelo fim do processo tem o mesmo
        // efeito no relay.
        try {
            relayClient?.disconnect()
        } catch (_: Exception) { /* socket já morto */ }
        relayClient = null
        // Cancela o alarme de reinício: o MESMO PendingIntent do
        // onTaskRemoved (mesmo requestCode 0 e mesmo Intent). Usa
        // FLAG_NO_CREATE para não criar um novo caso ele nem exista.
        try {
            val restartIntent = Intent(this, RestartReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                this, 0, restartIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pending != null) {
                val alarm = getSystemService(ALARM_SERVICE) as android.app.AlarmManager
                alarm.cancel(pending)
                pending.cancel()
            }
        } catch (_: Exception) { /* sem alarme para cancelar */ }
        // Nenhum reconnect/expiry pendente pode reacordar o serviço.
        try {
            handler.removeCallbacksAndMessages(null)
            expiryHandler.removeCallbacksAndMessages(null)
        } catch (_: Exception) { /* handlers já parados */ }
        try {
            stopForeground(true)
        } catch (_: Exception) { /* já sem foreground */ }
        stopSelf()
        // Tira o app dos Recentes.
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            for (task in am.appTasks) {
                try {
                    task.finishAndRemoveTask()
                } catch (_: Exception) { /* tarefa já fora */ }
            }
        } catch (_: Exception) { /* Recentes ficam como estão */ }
        // Mata o processo para limpar a memória de fato.
        Process.killProcess(Process.myPid())
    }

    /** PendingIntent da ação "Desligar": volta para este serviço
     *  com ACTION_STOP. requestCode 1 (o PARAR usa 0). */
    private fun stopPendingIntent(): PendingIntent {
        val intent = Intent(this, RelayService::class.java).setAction(ACTION_STOP)
        return PendingIntent.getService(
            this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Acrescenta a ação "Desligar" à notificação persistente em
     *  primeiro plano. Aplicado em todos os lugares que remontam
     *  essa notificação (onCreate, setWorking, setStatus e sessão
     *  ativa) para a ação nunca sumir; as notificações avulsas
     *  (conexão, upload) não a recebem. */
    private fun withStopAction(builder: Notification.Builder): Notification.Builder =
        builder.addAction(R.drawable.ic_muse_notification, "Desligar", stopPendingIntent())

    /** Base das notificações do Bridge: ícone do Muse (pequeno,
     *  branco sobre transparente) e o mascote colorido como ícone
     *  grande, para a notificação ser reconhecível na tela de
     *  bloqueio. O bitmap é decodificado uma vez e reutilizado. */
    private val museLargeIcon: android.graphics.Bitmap? by lazy {
        try {
            android.graphics.BitmapFactory.decodeResource(
                resources, R.mipmap.ic_launcher
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun museNotification(): Notification.Builder {
        val builder = Notification.Builder(this, "bridge_connection")
            .setSmallIcon(R.drawable.ic_muse_notification)
            .setColor(android.graphics.Color.parseColor("#7E57C2"))
        if (museLargeIcon != null) builder.setLargeIcon(museLargeIcon)
        return builder
    }

    /** Marca em "relay_state" se o Muse está executando um comando,
     *  para a MainActivity mostrar a animação de trabalho. A
     *  notificação em primeiro plano também reflete o estado — mas
     *  durante uma sessão de assistência ela fica na versão da sessão
     *  (com o botão PARAR), para o usuário nunca perder o controle. */
    private fun setWorking(working: Boolean) {
        val prefs = getSharedPreferences("relay_state", MODE_PRIVATE)
        prefs.edit().putBoolean("working", working).apply()
        if (AssistSession.isActive) {
            setAssistNotification(true)
            return
        }
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val text = if (working) "Muse trabalhando…"
        else prefs.getString("detail", null)
            ?: "Conectado ao Muse, aguardando comandos."
        manager.notify(
            2,
            withStopAction(
                museNotification()
                    .setContentTitle("Muse Bridge")
                    .setContentText(text)
            ).build()
        )
    }

    private fun setStatus(status: String, detail: String) {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putString("status", status)
            .putString("detail", detail)
            .putLong("updated_at", System.currentTimeMillis())
            .apply()
        if (AssistSession.isActive) {
            setAssistNotification(true)
            return
        }
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            2,
            withStopAction(
                museNotification()
                    .setContentTitle("Muse Bridge")
                    .setContentText(detail)
            ).build()
        )
    }

    /** Notificação de sessão ativa ("Assistência remota ativa — toque
     *  para parar", com ação PARAR que volta para este serviço) ou
     *  restauração da notificação normal quando a sessão termina. */
    private fun setAssistNotification(active: Boolean) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (!active) {
            updateConnectionStatus()
            return
        }
        val stopIntent = Intent(this, RelayService::class.java)
            .setAction(ACTION_STOP_ASSIST)
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            2,
            withStopAction(
                museNotification()
                    .setContentTitle("Muse Bridge")
                    .setContentText("Assistência remota ativa — toque para parar")
                    .addAction(R.drawable.ic_muse_notification, "PARAR", stopPending)
            ).build()
        )
    }

    /** Pede uma comemoração na tela: a MainActivity lê essa flag
     *  no próximo ciclo e mostra uma animação aleatória do mascote. */
    private fun triggerCelebration() {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("celebrate", true)
            .apply()
    }

    /** Progresso da ação em andamento, lido pela tela a cada 2 s. */
    private fun setActionProgress(label: String, pct: Int) {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("progress_visible", true)
            .putString("progress_label", label)
            .putInt("progress_pct", pct.coerceIn(0, 100))
            .apply()
    }

    private fun clearActionProgress() {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("progress_visible", false)
            .apply()
    }

    private fun connect() {
        // Idempotente: se já há uma conexão viva, não há nada a
        // fazer. Sem isso, cada startForegroundService (a
        // MainActivity chama sempre no onCreate) derrubava a conexão
        // ativa e criava um CryptoChannel novo — e o canal E2E do
        // Muse morria sem aviso (o deadlock de re-handshake de
        // 2026-12-09). Este guarda só é seguro porque o watchdog de
        // half-open (P0-2, RelayWatchdog.kt) derruba serverConnected
        // quando a conexão morre em silêncio: antes, um socket
        // half-open mantinha serverConnected=true para sempre e
        // este return bloqueava qualquer reconnect.
        if (serverConnected && relayClient != null) return
        // Um reconnect agendado não pode matar a conexão nova.
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        // Fecha o cliente anterior antes de criar o novo: sem isso os
        // sockets órfãos se acumulam (cada connect() criava um
        // RelayClient novo sem fechar o anterior). relayClient é
        // anulado ANTES do disconnect: qualquer callback tardio do
        // cliente velho (onClosed/onFailure/watchdog) falha na
        // guarda de identidade e é ignorado, em vez de derrubar o
        // estado da conexão que está nascendo.
        val previousClient = relayClient
        relayClient = null
        try { previousClient?.disconnect() } catch (_: Exception) { /* já morto */ }
        // Cancela o retry de troca de chaves da época anterior.
        keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
        keyExchangeRetryRunnable = null
        keyExchangeRetryCount = 0
        crypto = CryptoChannel()
        if (PairingStore(this).isExpired()) {
            setStatus(
                "disconnected",
                "Chave expirada. Revogue o pareamento para gerar uma nova."
            )
            return
        }
        val token = PairingStore(this).token()
        val url = "wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id=$token"
        setStatus("connecting", "Conectando ao Muse...")
        // Guardas de identidade (P0-2): cada callback captura ESTA
        // instância de cliente e ignora o evento se ela já não for
        // o relayClient atual. Sem isso, um socket velho — fechado
        // tarde, ou declarado morto pelo watchdog depois de um novo
        // connect() — derrubava serverConnected/museOnline da
        // conexão nova, agendava reconnect por cima dela ou injetava
        // um blob de uma época E2E anterior. O clientRef existe
        // porque as lambdas precisam referenciar o cliente que ainda
        // está sendo construído; ele é preenchido logo abaixo,
        // antes de client.connect(), e o construtor do RelayClient
        // não invoca callback nenhum — nenhum callback pode rodar
        // com clientRef ainda nulo.
        var clientRef: RelayClient? = null
        val client = RelayClient(
            relayUrl = url,
            deviceId = token,
            onBlob = onBlob@{ data ->
                if (relayClient !== clientRef) return@onBlob
                onRelayBlob(data)
            },
            onStatus = onStatus@{ status ->
                if (relayClient !== clientRef) return@onStatus
                when {
                    status == "connected" -> {
                        reconnectAttempt = 0
                        // A conexão voltou: um reconnect agendado não
                        // pode derrubá-la depois.
                        reconnectRunnable?.let { handler.removeCallbacks(it) }
                        reconnectRunnable = null
                        serverConnected = true
                        if (!wasServerConnected) {
                            ActivityLog.log(this, "Conectado ao servidor.")
                        }
                        wasServerConnected = true
                        updateConnectionStatus()
                    }
                    status.startsWith("disconnected") || status == "closed" -> {
                        if (wasServerConnected) {
                            // Registra a razão quando o status traz
                            // detalhe ("disconnected: <razão>", ex.:
                            // o watchdog de half-open): sem isso, o
                            // histórico não distingue queda de rede,
                            // watchdog e erro de TLS, e o diagnóstico
                            // vira chute. O token é mascarado por
                            // defesa em profundidade — o detalhe vem
                            // de mensagens nossas ou do OkHttp, mas o
                            // histórico é persistido e exibido na tela,
                            // e o token NUNCA pode ir parar lá. Só
                            // registra na transição conectado->caído
                            // (wasServerConnected): tentativas de
                            // reconnect que falham em sequência não
                            // inundam o histórico.
                            val detail = status.removePrefix("disconnected")
                                .removePrefix(":").trim()
                            val safeDetail = if (detail.isEmpty()) {
                                ""
                            } else {
                                val currentToken = PairingStore(this).token()
                                val masked = if (currentToken.isNotEmpty()) {
                                    detail.replace(currentToken, "***")
                                } else {
                                    detail
                                }
                                " ($masked)"
                            }
                            ActivityLog.log(
                                this,
                                "Conexão com o servidor perdida$safeDetail. Tentando reconectar..."
                            )
                        }
                        wasServerConnected = false
                        serverConnected = false
                        museOnline = false
                        updateConnectionStatus()
                        scheduleReconnect()
                    }
                    else -> setStatus("connecting", "Conexão: $status")
                }
            },
            onPeer = onPeer@{ online ->
                if (relayClient !== clientRef) return@onPeer
                museOnline = online
                if (online) {
                    // O countdown da chave começa na primeira conexão do Muse.
                    PairingStore(this).startCountdownIfNeeded()
                    ActivityLog.log(this, "Muse conectou.")
                    notifyConnection("O Muse conectou ao app.")
                    // Troca de chaves E2E: o app manda sua chave pública
                    // (com HMAC que prova posse do token). As instruções
                    // só vão depois que o Muse responder com a dele e o
                    // canal cifrado estiver pronto (ver onRelayBlob).
                    sendPlainBlobJson(
                        crypto.keyExchangeMessage(PairingStore(this).token())
                    )
                    // Se o Muse não responder, o canal nunca completa
                    // (ver scheduleKeyExchangeRetry).
                    scheduleKeyExchangeRetry()
                } else {
                    keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
                    keyExchangeRetryRunnable = null
                    ActivityLog.log(this, "Muse desconectou.")
                }
                updateConnectionStatus()
            },
            watchId = WatchId.get(this)
        )
        clientRef = client
        relayClient = client
        client.connect()
    }

    // Estado da conexão (P0-2): escritos nas threads do OkHttp
    // (callbacks onStatus/onPeer do RelayClient) e lidos na main
    // (guarda de idempotência de connect(), updateConnectionStatus)
    // e no Handler de retry de troca de chaves. Sem @Volatile, a
    // main podia nunca enxergar a escrita da thread do OkHttp —
    // serverConnected preso em true era metade do defeito
    // half-open. @Volatile dá visibilidade; não é preciso trava
    // porque cada campo tem um único papel de escrita por vez
    // (callbacks da conexão atual, protegidos pela guarda de
    // identidade) e as leituras são decisões pontuais, não
    // operações compostas de ler-modificar-escrever entre threads.
    @Volatile
    private var serverConnected = false
    @Volatile
    private var museOnline = false
    @Volatile
    private var wasServerConnected = false

    /** O status só diz "Conectado ao Muse" quando o Muse está mesmo
     *  na sala; conectado só ao servidor, mostra "Aguardando o Muse...". */
    private fun updateConnectionStatus() {
        when {
            !serverConnected -> setStatus("disconnected", "Desconectado do Muse")
            museOnline -> setStatus("connected", "Conectado ao Muse")
            else -> setStatus("waiting", "Aguardando o Muse...")
        }
    }

    private fun scheduleReconnect() {
        reconnectAttempt++
        val delayMs = minOf(30_000L, 5_000L * reconnectAttempt)
        // Guardado para cancelar se uma conexão nova voltar antes
        // (um reconnect velho não pode derrubar a conexão nova).
        // Cancela o anterior: dois desconectes seguidos não podem
        // deixar dois reconnects pendentes (o primeiro ficaria
        // sem referência e sem cancelamento).
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable { connect() }
        reconnectRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    /** Reenvio da troca de chaves E2E. Se o Muse não responder à
     *  primeira troca (blob perdido, cliente sem o fix de
     *  re-handshake), o canal nunca completa e tudo que o app manda
     *  é descartado em silêncio — o assist-start perdido de
     *  2026-12-09. O Muse responde a cada troca que recebe, então
     *  reenviar converge. No máximo 3 tentativas (15 s); depois
     *  disso, o canal só se recupera com uma reconexão. Cancelado
     *  quando o canal completa, quando o Muse desconecta ou num novo
     *  connect(). */
    private fun scheduleKeyExchangeRetry() {
        keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
        keyExchangeRetryCount = 0
        val retry = object : Runnable {
            override fun run() {
                keyExchangeRetryRunnable = null
                if (!museOnline || crypto.ready) return
                keyExchangeRetryCount++
                if (keyExchangeRetryCount > KEY_EXCHANGE_MAX_RETRIES) {
                    ActivityLog.log(this@RelayService, "Troca de chaves sem resposta após 3 tentativas; canal E2E parado. Toque em Reconectar.")
                    return
                }
                ActivityLog.log(this@RelayService, "Troca de chaves sem resposta; reenviando (${keyExchangeRetryCount}/3).")
                try {
                    sendPlainBlobJson(
                        crypto.keyExchangeMessage(PairingStore(this@RelayService).token())
                    )
                } catch (_: Exception) { /* socket já morto; o reconnect cuida */ }
                keyExchangeRetryRunnable = this
                handler.postDelayed(this, KEY_EXCHANGE_RETRY_MS)
            }
        }
        keyExchangeRetryRunnable = retry
        handler.postDelayed(retry, KEY_EXCHANGE_RETRY_MS)
    }

    private fun notifyConnection(text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            1,
            museNotification()
                .setContentTitle("Muse Bridge")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    /** Avisa quando um upload ao Drive termina (ou falha), para o
     *  usuário não precisar ficar olhando o app. */
    private fun notifyUpload(title: String, text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            2,
            museNotification()
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    private fun onRelayBlob(base64Data: String) {
        // Limite de blob: 1 MB decodificado (V-J). O base64 tem ~4/3
        // do tamanho decodificado; 1.400.000 caracteres cobrem 1 MB.
        if (base64Data.length > 1_400_000) {
            audit("blob_oversize", "chars=${base64Data.length}")
            ActivityLog.log(this, "Blob ignorado: maior que 1 MB.")
            return
        }
        val envelope = try {
            CryptoChannel.b64decode(base64Data)
        } catch (_: Exception) {
            audit("blob_bad_base64")
            ActivityLog.log(this, "Blob ignorado: base64 inválido.")
            return
        }
        // Troca de chaves: o único blob em texto. Qualquer outro blob
        // em texto (protocolo antigo, sem E2E) é recusado — a Fase 0 é
        // flag day: app e scripts mudam juntos para o protocolo v2.
        val asText = String(envelope, Charsets.UTF_8)
        try {
            val obj = org.json.JSONObject(asText)
            if (obj.optString("type") == "key-exchange") {
                // Re-handshake: o Muse respondeu a uma troca de
                // chaves com o canal já estabelecido (ex.: ele
                // completou um re-handshake e reenviou a dele).
                // Completar de novo é seguro (as chaves derivadas
                // são as mesmas quando a chave pública é a mesma, e
                // os contadores zeram dos dois lados juntos).
                val wasReady = crypto.ready
                if (crypto.completeKeyExchange(obj, PairingStore(this).token())) {
                    if (wasReady) {
                        audit("e2e_rehandshake")
                        ActivityLog.log(this, "Re-handshake E2E com o Muse.")
                    }
                    keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
                    keyExchangeRetryRunnable = null
                    audit("e2e_established")
                    ActivityLog.log(this, "Canal criptografado estabelecido com o Muse.")
                    sendMuseInstructions()
                } else {
                    audit("key_exchange_rejected", "hmac inválido")
                    ActivityLog.log(
                        this,
                        "Troca de chaves recusada: HMAC inválido (peer sem o token)."
                    )
                }
                return
            }
        } catch (_: Exception) { /* não é JSON em texto: tenta decifrar */ }
        val inner = crypto.decrypt(envelope)
        if (inner == null) {
            audit("decrypt_failed")
            ActivityLog.log(this, "Blob ignorado: falha na decifragem ou replay.")
            return
        }
        onDecryptedCommand(inner)
    }

    /** Um comando já decifrado (JSON em texto). Acks de chunks de
     *  arquivo chegam por aqui também. */
    private fun onDecryptedCommand(json: String) {
        try {
            val obj = org.json.JSONObject(json)
            if (obj.optString("cmd") == "ack") {
                synchronized(ackLock) {
                    lastAckIndex = obj.optInt("index", -1)
                    if (lastAckIndex >= 0) ackedIndices.add(lastAckIndex)
                    ackLock.notifyAll()
                }
                return
            }
        } catch (_: Exception) { /* não é ack: cai para os comandos */ }
        handleCommand(json)
    }

    /** Info do pacote instalado, para a versão no device-info
     *  (rastreabilidade P0-0). Usa versionCode (não longVersionCode)
     *  porque o minSdk é 26 e longVersionCode só existe a partir da
     *  API 28. Devolve null se o PackageManager falhar — o device-info
     *  registra "desconhecida" em vez de quebrar a conexão. */
    private fun appPackageInfo(): android.content.pm.PackageInfo? {
        return try {
            if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Quando o Muse conecta, o app envia as instruções de uso
     *  (capacidades, regras e procedimentos) e as condições do
     *  aparelho, para o Muse saber o que fazer em cada pedido. */
    private fun sendMuseInstructions() {
        try {
            val text = assets.open("muse_instructions.txt")
                .bufferedReader().readText()
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "muse-instructions")
                put("version", 7)
                put("text", text)
            })
            val battery = (getSystemService(BATTERY_SERVICE)
                as android.os.BatteryManager)
                .getIntProperty(
                    android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY
                )
            val storage = android.os.StatFs(
                android.os.Environment.getDataDirectory().absolutePath
            )
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "device-info")
                put("battery_pct", battery)
                put("free_bytes", storage.availableBytes)
                put("total_bytes", storage.totalBytes)
                // Versão do app (rastreabilidade P0-0): identifica a
                // build instalada sem depender do comportamento.
                val pkgInfo = appPackageInfo()
                put("app_version", pkgInfo?.versionName ?: "desconhecida")
                @Suppress("DEPRECATION")
                put("app_version_code", pkgInfo?.versionCode ?: -1)
                // ID de monitoramento (não é segredo): só identifica
                // este aparelho na consulta de presença do relay.
                // (Dentro do apply, `this` é o JSONObject; o contexto
                // do serviço é `this@RelayService`.)
                put("watch_id", WatchId.get(this@RelayService))
            })
            ActivityLog.log(this, "Instruções enviadas ao Muse.")
            // Se uma sessão já estava ativa quando o canal E2E ficou
            // pronto (o usuário começou antes do Muse conectar), o
            // assist-start do onSessionStarted foi descartado por não
            // haver canal; reenvia agora para o Muse conhecer a
            // sessão (session_id + goal) e poder assinar comandos.
            if (AssistSession.isActive) {
                val id = AssistSession.sessionId
                val g = AssistSession.goal
                if (id != null && g != null) {
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", "assist-start")
                        put("session_id", id)
                        put("goal", g)
                        put("expires_in_s", AssistSession.remainingMs() / 1000)
                    })
                }
                // O serviço pode ter reiniciado no meio da sessão
                // (ex.: Reconectar): o onDestroy liberou o WakeLock
                // de tela e a sessão sobreviveu no singleton, então
                // o lock precisa voltar — sem ele a tela apagaria no
                // timeout e mataria a sessão. É idempotente: não faz
                // nada se o lock já estiver segurado.
                acquireScreenWakeLock()
            }
        } catch (e: Exception) {
            ActivityLog.log(this, "Falha ao enviar instruções: ${e.message}.")
        }
    }

    /** Envia um JSON pelo canal E2E (envelope v2 cifrado). Se o canal
     *  ainda não está pronto, a mensagem é descartada e registrada:
     *  nada sai em texto depois do handshake. */
    private fun sendBlobJson(obj: org.json.JSONObject) {
        val envelope = crypto.encrypt(obj.toString())
        if (envelope == null) {
            audit("send_no_e2e")
            ActivityLog.log(this, "Mensagem descartada: canal E2E não pronto.")
            return
        }
        relayClient?.sendBlob(CryptoChannel.b64encode(envelope))
    }

    /** Envia um JSON em texto, sem cifrar. Só para a troca de chaves:
     *  antes dela não há chave com que cifrar, e o conteúdo (chave
     *  pública + HMAC) é público por natureza. */
    private fun sendPlainBlobJson(obj: org.json.JSONObject) {
        val encoded = CryptoChannel.b64encode(
            obj.toString().toByteArray(Charsets.UTF_8)
        )
        relayClient?.sendBlob(encoded)
    }

    /** Streams a file to Muse in 320 KB chunks, with a window of 5
     *  chunks in flight: each chunk is acked by Muse, missing acks
     *  are retried. Larger window = much faster than stop-and-wait. */
    private fun sendFile(path: String) {
        val file = java.io.File(path)
        if (!file.isFile) {
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "send-error")
                put("path", path)
                put("error", "not a file")
            })
            return
        }
        val chunkSize = 320 * 1024
        val total = ((file.length() + chunkSize - 1) / chunkSize).toInt()
        val window = 5
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "send-start")
            put("name", file.name)
            put("size", file.length())
            put("chunks", total)
        })
        val acked = mutableSetOf<Int>()
        synchronized(ackLock) { ackedIndices = acked }
        val chunks = mutableListOf<String>()
        java.io.FileInputStream(file).use { input ->
            val buf = ByteArray(chunkSize)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                chunks.add(android.util.Base64.encodeToString(
                    buf.copyOf(read), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
                ))
            }
        }
        val totalChunks = chunks.size
        while (acked.size < totalChunks) {
            val base = (0 until totalChunks).firstOrNull { !acked.contains(it) } ?: break
            for (i in base until minOf(base + window, totalChunks)) {
                if (!acked.contains(i)) {
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", "send-chunk")
                        put("index", i)
                        put("data", chunks[i])
                    })
                }
            }
            setActionProgress(
                "Enviando ${file.name} ao Muse",
                acked.size * 100 / totalChunks
            )
            synchronized(ackLock) { ackLock.wait(2000) }
        }
        clearActionProgress()
        ActivityLog.log(this, "Arquivo enviado ao Muse: ${file.name}.")
        triggerCelebration()
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "send-done")
            put("name", file.name)
            put("size", file.length())
        })
    }

    /** Padrão: uploads ao Drive só acontecem no Wi-Fi. O Jonathas
     *  pode liberar os dados móveis na aba Drive do app. Sem rede
     *  nenhuma, deixa o upload tentar e falhar pelo erro de rede. */
    private fun isMobileDataUploadBlocked(): Boolean {
        val prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("allow_mobile_uploads", false)) return false
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        val onWifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        val onCellular = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
        return !onWifi && onCellular
    }

    /** Uploads a file straight from the phone to a Drive folder.
     *  Muse names the source file and the destination folder over the
     *  relay; the file never travels through Muse. Needs the Google
     *  Drive account connected in the app menu. Progress and the
     *  result go back to Muse over the relay. */
    private fun uploadToDrive(path: String, driveFolderId: String) {
        val file = java.io.File(path)
        if (!file.isFile) {
            ActivityLog.log(this, "Upload recusado: arquivo não encontrado ($path).")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", "not a file")
            })
            return
        }
        if (isMobileDataUploadBlocked()) {
            ActivityLog.log(this, "Upload recusado: só Wi-Fi (dados móveis desligados para uploads).")
            setStatus("connected", "Upload recusado: sem Wi-Fi. Libere os dados móveis na aba Drive ou conecte ao Wi-Fi.")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", "mobile_data_not_allowed")
            })
            return
        }
        val drive = DriveAccount.driveService(this)
        if (drive == null) {
            ActivityLog.log(this, "Upload recusado: Drive não conectado.")
            setStatus("connected", "Drive não conectado: conecte no menu do app.")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", "drive_not_connected")
            })
            return
        }
        ActivityLog.log(this, "Upload iniciado: ${file.name} (${file.length()} bytes).")
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "upload-start")
            put("name", file.name)
            put("size", file.length())
        })
        setStatus("connected", "Enviando ${file.name} ao Drive...")
        setActionProgress("Enviando ${file.name} ao Drive", 0)
        try {
            var lastSent = -1
            val driveFileId = DriveUpload(this).uploadFile(
                drive, file, driveFolderId
            ) { progress ->
                val pct = (100 * progress.uploadedBytes / progress.totalBytes).toInt()
                setActionProgress("Enviando ${file.name} ao Drive", pct)
                if (pct != lastSent && pct % 10 == 0) {
                    lastSent = pct
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", "upload-progress")
                        put("name", file.name)
                        put("uploaded", progress.uploadedBytes)
                        put("total", progress.totalBytes)
                    })
                }
            }
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-done")
                put("name", file.name)
                put("size", file.length())
                put("drive_file_id", driveFileId)
            })
            clearActionProgress()
            ActivityLog.log(this, "Upload concluído: ${file.name}.")
            notifyUpload("Upload concluído", "${file.name} foi enviado ao Drive.")
            triggerCelebration()
            setStatus("connected", "Upload concluído: ${file.name}")
        } catch (e: Exception) {
            clearActionProgress()
            ActivityLog.log(this, "Upload falhou: ${file.name} (${e.message}).")
            notifyUpload("Upload falhou", "Não foi possível enviar ${file.name} ao Drive.")
            setStatus("connected", "Erro no upload: ${e.message}")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", e.message ?: "upload failed")
            })
        }
    }

    private fun commandLabel(action: String): String = when (action) {
        "count" -> "contar arquivos"
        "list" -> "listar arquivos"
        "exists" -> "verificar arquivo"
        "send" -> "enviar arquivo ao Muse"
        "upload_to_drive" -> "enviar arquivo ao Drive"
        "mkdir" -> "criar pasta"
        "move" -> "mover/renomear"
        "delete" -> "apagar"
        "search" -> "buscar arquivo"
        else -> "comando $action"
    }

    private fun handleCommand(plaintextJson: String) {
        commandExecutor.execute {
            if (PairingStore(this).isExpired()) {
                AssistSession.end("key_expired")
                // Mesmo cuidado do expiryChecker (P0-2): disconnect()
                // intencional não emite onStatus, então o estado é
                // limpo aqui — sem isso serverConnected ficava true
                // com o socket fechado e o guarda de connect()
                // bloqueava qualquer reconexão nesta instância.
                val expiredClient = relayClient
                relayClient = null
                serverConnected = false
                museOnline = false
                wasServerConnected = false
                try { expiredClient?.disconnect() } catch (_: Exception) { /* já morto */ }
                ActivityLog.log(this, "Chave expirada. Acesso cortado.")
                setStatus(
                    "disconnected",
                    "Chave expirada. Revogue o pareamento para gerar uma nova."
                )
                return@execute
            }
            // O Muse está trabalhando: a MainActivity mostra a
            // animação até o comando terminar (o finally cobre
            // todos os retornos antecipados daqui de dentro).
            setWorking(true)
            try {
                val cmd = org.json.JSONObject(plaintextJson)
                val action = cmd.optString("cmd")
                val path = cmd.optString("path")
                if (rateLimited()) {
                    audit("rate_limited", action)
                    ActivityLog.log(this, "Comando recusado: muitos comandos seguidos ($action).")
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", action)
                        put("error", "rate_limited")
                    })
                    return@execute
                }
                val display = if (action == "move") {
                    "${cmd.optString("src")} -> ${cmd.optString("dest")}"
                } else {
                    path
                }
                ActivityLog.log(this, "Comando recebido: ${commandLabel(action)} ($display).")
                if (action.startsWith("assist_")) {
                    handleAssistCommand(cmd, action)
                    return@execute
                }
                if (action == "send") {
                    if (BridgeCommandExecutor.safeFile(path) == null) {
                        ActivityLog.log(this, "Comando recusado: caminho fora do armazenamento ($path).")
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", "send-error")
                            put("path", path)
                            put("error", "path_not_allowed")
                        })
                        return@execute
                    }
                    getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                        .putString("last_command", "send $path")
                        .putLong("updated_at", System.currentTimeMillis())
                        .apply()
                    sendFile(path)
                    return@execute
                }
                if (action == "upload_to_drive") {
                    if (BridgeCommandExecutor.safeFile(path) == null) {
                        ActivityLog.log(this, "Comando recusado: caminho fora do armazenamento ($path).")
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", "upload-error")
                            put("path", path)
                            put("error", "path_not_allowed")
                        })
                        return@execute
                    }
                    val driveFolderId = cmd.optString("drive_folder_id")
                    getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                        .putString("last_command", "upload_to_drive $path")
                        .putLong("updated_at", System.currentTimeMillis())
                        .apply()
                    uploadToDrive(path, driveFolderId)
                    return@execute
                }
                val executor = BridgeCommandExecutor(this)
                val result = org.json.JSONObject()
                when (action) {
                    "count" -> result.put("count", executor.count(path))
                    "exists" -> result.put("exists", executor.exists(path))
                    "mkdir" -> {
                        val r = executor.mkdir(path)
                        result.put("ok", r.ok)
                        if (!r.ok) result.put("error", r.error)
                    }
                    "move" -> {
                        val r = executor.move(cmd.optString("src"), cmd.optString("dest"))
                        result.put("ok", r.ok)
                        if (!r.ok) result.put("error", r.error)
                        result.put("src", cmd.optString("src"))
                        result.put("dest", cmd.optString("dest"))
                    }
                    "delete" -> {
                        val r = executor.delete(path)
                        result.put("ok", r.ok)
                        if (!r.ok) result.put("error", r.error)
                    }
                    "list" -> {
                        val files = executor.list(path)
                        // Paginação: 100 por vez, sempre na mesma ordem
                        // de nome, para ler uma pasta inteira de qualquer
                        // tamanho. offset 0 = do começo.
                        val offset = cmd.optInt("offset", 0).coerceAtLeast(0)
                        val page = files.drop(offset).take(100)
                        val arr = org.json.JSONArray()
                        for (f in page) {
                            arr.put(org.json.JSONObject().apply {
                                put("name", f.name)
                                put("isFolder", f.isFolder)
                                put("size", f.sizeBytes)
                            })
                        }
                        result.put("files", arr)
                        result.put("count", files.size)
                        result.put("offset", offset)
                    }
                    "search" -> {
                        val files = executor.search(path, cmd.optString("query"))
                        val arr = org.json.JSONArray()
                        for (f in files.take(100)) {
                            arr.put(org.json.JSONObject().apply {
                                put("name", f.name)
                                put("isFolder", f.isFolder)
                                put("size", f.sizeBytes)
                            })
                        }
                        result.put("files", arr)
                        result.put("count", files.size)
                        result.put("query", cmd.optString("query"))
                    }
                    else -> result.put("error", "unknown cmd: $action")
                }
                result.put("cmd", action)
                result.put("path", path)
                sendBlobJson(result)
                getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                    .putString("last_command", "$action $path")
                    .putLong("updated_at", System.currentTimeMillis())
                    .apply()
            } catch (e: Exception) {
                setStatus("connected", "Erro no comando: ${e.message}")
            } finally {
                setWorking(false)
            }
        }
    }

    /** Comandos assist_*: validados pela sessão e executados no
     *  MuseAssistService via AssistBridge. Roda na fila única de
     *  comandos (commandExecutor), como os demais.
     *
     *  Ordem das verificações (§3.6): 1. sessão/HMAC/seq/rate limit
     *  (AssistSession.validate — HMAC verificado ANTES do seq);
     *  2. tela desbloqueada e acesa; 3. pacote em primeiro plano não
     *  bloqueado e sem diálogo de permissão do sistema; 4. checagens
     *  por comando (assist_open, assist_type); 5. o serviço verifica
     *  nó (existe/visível/dentro da tela/do pacote esperado),
     *  overlay, senha e confirmação financeira antes de executar.
     *  NUNCA ACTION_PASTE nem leitura de clipboard (não existe esse
     *  caminho no serviço).
     *
     *  Cada ação/recusa vai para o AssistAuditLog (append-only com
     *  hash); recusas de HMAC e replay vão também para o
     *  SessionAuditLog. A resposta traz o resultado + um dump compacto
     *  novo (exceto assist_screen, que JÁ é o dump, e assist_end,
     *  cuja resposta é o assist-ended enviado pelo listener). */
    private fun handleAssistCommand(cmd: org.json.JSONObject, action: String) {
        val sessionId = cmd.optString("session_id", "")
        val fgPackage = AssistBridge.currentPackage() ?: ""
        fun refuse(code: String, detail: String = "") {
            AssistAuditLog.log(this, sessionId, action, fgPackage, "", "error:$code")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", action)
                put("error", code)
                if (detail.isNotEmpty()) put("detail", detail)
            })
        }
        // 1. Sessão/HMAC/seq/rate limit.
        when (val v = AssistSession.validate(cmd)) {
            is AssistSession.Validation.Err -> {
                AssistAuditLog.log(
                    this, sessionId, action, fgPackage, "", "error:${v.code}"
                )
                if (v.code == "bad_session_hmac" || v.code == "replayed_seq") {
                    audit("assist_${v.code}", action)
                }
                sendBlobJson(org.json.JSONObject().apply {
                    put("cmd", action)
                    put("error", v.code)
                    if (v.detail.isNotEmpty()) put("detail", v.detail)
                })
                return
            }
            is AssistSession.Validation.Ok -> { /* segue */ }
        }
        // 2. Tela desbloqueada e acesa. Se travou/apagou, a sessão
        // morre aqui mesmo (o receiver de ACTION_SCREEN_OFF já
        // deveria tê-la encerrado; esta é a segunda checagem).
        if (!AssistSession.isUnlocked(this) || !AssistSession.isScreenOn(this)) {
            AssistSession.end("screen_locked")
            refuse("session_not_active", "screen_locked")
            return
        }
        // 3. Pacote em primeiro plano não bloqueado e sem diálogo de
        // permissão do sistema (o serviço confere de novo com a raiz
        // da janela ativa, no instante da ação).
        if (fgPackage.isNotEmpty()) {
            if (AssistPolicy.isPackageBlocked(fgPackage)) {
                refuse("package_not_allowed")
                return
            }
            if (AssistPolicy.isSystemPermissionDialog(fgPackage)) {
                refuse("action_blocked", "system_permission_dialog")
                return
            }
        }
        // assist_end: encerra; a resposta é o assist-ended que o
        // listener do AssistSession envia — não enviar outra aqui.
        if (action == "assist_end") {
            AssistAuditLog.log(
                this, sessionId, action, fgPackage, "", "ok"
            )
            AssistSession.end(cmd.optString("reason", "muse_end"))
            return
        }
        // 4. Checagens por comando.
        when (action) {
            "assist_open" -> {
                val pkg = cmd.optString("package", "")
                val settingsAction = cmd.optString("settings_action", "")
                if (pkg.isNotEmpty() && AssistPolicy.isPackageBlocked(pkg)) {
                    refuse("package_not_allowed")
                    return
                }
                if (settingsAction.isNotEmpty()) {
                    if (!settingsAction.startsWith("android.settings.") ||
                        AssistPolicy.isSettingsActionBlocked(settingsAction)
                    ) {
                        refuse("action_blocked", "settings_blocked")
                        return
                    }
                }
                if (pkg.isEmpty() && settingsAction.isEmpty()) {
                    refuse("action_blocked", "missing_target")
                    return
                }
            }
            "assist_type" -> {
                if (cmd.optString("text", "").length > 500) {
                    refuse("action_blocked", "text_too_long")
                    return
                }
            }
        }
        // 5. Execução no serviço (que verifica nó, overlay, senha e
        // confirmação financeira). Timeouts: 8 s para tap/swipe/type,
        // 5 s para screen e demais.
        val timeoutMs = when (action) {
            "assist_tap", "assist_swipe", "assist_type" -> 8_000L
            else -> 5_000L
        }
        val result = AssistBridge.execute(action, cmd, timeoutMs)
        val ok = result.optBoolean("ok", false)
        val error = result.optString("error", "")
        AssistAuditLog.log(
            this, sessionId, action, fgPackage,
            result.optString("node_text", ""),
            if (ok) "ok" else "error:$error"
        )
        val response = org.json.JSONObject().apply {
            put("cmd", action)
            put("session_id", sessionId)
        }
        val keys = result.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            response.put(k, result.get(k))
        }
        // Dump compacto novo, do estado depois da ação (o Muse decide
        // o próximo passo com a tela atual). Sem dump se a sessão
        // morreu no meio da ação.
        if (action != "assist_screen" && AssistSession.isActive) {
            val fresh = AssistBridge.execute(
                "assist_screen", org.json.JSONObject(), 5_000L
            )
            if (fresh.optBoolean("ok", false)) {
                fresh.remove("ok")
                response.put("screen", fresh)
            }
        }
        sendBlobJson(response)
    }
}
