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
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that keeps the relay connection alive even when
 * the app is in the background. It owns the RelayClient, answers
 * Muse's commands (count / exists / list) and reconnects on failure.
 *
 * Status is written to SharedPreferences "relay_state" so the screen
 * can show it: status = connected | channel_pending | waiting |
 * connecting | disconnected (ver ConnectionState.kt — "connected"
 * só com o Muse na sala E o canal E2E pronto, P0-4), detail =
 * human text, last_command, updated_at (epoch ms).
 *
 * Mensagens para o Muse que não podem sair na hora (canal caído,
 * socket morto) esperam na fila de saída (OutboundQueue.kt) em
 * texto puro e são cifradas na descarga, com as chaves/seq da
 * época em que saem; o que não pode esperar (instruções, chunk de
 * arquivo, assist-start) falha com registro, nunca em silêncio.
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
        /** Reconectar manual/revogação: força um socket novo na
         *  MESMA instância. Antes era stopService +
         *  startForegroundService, mas o Android pode entregar o
         *  start à instância ainda viva (o stop é assíncrono) e o
         *  connect() idempotente retornava sem fazer nada se o
         *  socket half-open ainda constasse conectado — o botão
         *  Reconectar parecia morto justamente quando era preciso
         *  (observado no aparelho em 2026-12-13, pós-modo avião). */
        const val ACTION_RECONNECT = "com.jonathas.musebridge.RECONNECT"
        /** Ações de assistência que este app conhece (tela +
         *  globais). Diretas vivem em AssistDirectActions.ACTIONS.
         *  Fora dos dois conjuntos: unknown_action, sem executar
         *  nada — cliente novo com app antigo falha claro e a
         *  sessão continua. */
        val KNOWN_ASSIST_ACTIONS = setOf(
            "assist_screen", "assist_tap", "assist_swipe",
            "assist_type", "assist_scroll", "assist_back",
            "assist_home", "assist_recents", "assist_notifications",
            "assist_quick_settings", "assist_lock", "assist_open",
            "assist_feedback", "assist_ack", "assist_end",
            "assist_guide"
        )
        /** Verificação de expiração da chave: de quanto em quanto
         *  tempo o expiryChecker confere a validade. Um minuto é o
         *  compromisso antigo e continua: expiração é evento raro
         *  e o corte pode atrasar até um ciclo sem dano (o
         *  handleCommand e o connect() conferem na hora também);
         *  acordar mais vezes só gastaria bateria. O que o P1-3
         *  corrige não é o intervalo, é a unicidade do agendamento
         *  (ver scheduleExpiryChecker). */
        const val EXPIRY_CHECK_MS = 60_000L
        /** Tempo de conexão estável para zerar o backoff de
         *  reconexão (2026-12-23): hello-ok sozinho não prova
         *  estabilidade — socket que conecta e cai zerava o
         *  backoff e reconectava a cada 5 s em loop, gerando uma
         *  época E2E nova por ciclo. 60 s cobre dois ciclos de
         *  ping (25 s) com pong, prova real de caminho vivo. */
        const val RECONNECT_STABLE_RESET_MS = 60_000L
        /** Varredura da fila de saída (P0-4): de quanto em quanto
         *  tempo as entradas vencidas são expiradas e registradas
         *  enquanto a fila não estiver vazia. 15 s é metade do
         *  menor TTL (30 s), então uma entrada vencida é registrada
         *  no máximo ~15 s depois de vencer, sem acordar o handler
         *  à toa com a fila vazia (a varredura para de se agendar). */
        const val OUTBOUND_SWEEP_MS = 15_000L
        /** Espera mínima na fila para a entrega merecer linha no
         *  Histórico e evento de audit (P0-4). Com o canal pronto,
         *  toda mensagem QUEUE passa por offer+descarga imediata:
         *  registrar cada uma inundaria o Histórico (100 entradas)
         *  e o audit (1000) com "entregue" de rotina, empurrando
         *  para fora justamente os registros de falha. Só quem
         *  esperou de verdade — canal caído, reconnect — é
         *  registrado como descarga da fila. */
        const val OUTBOUND_FLUSH_LOG_MIN_WAIT_MS = 2_000L

        // Envio de arquivo ao Muse (F-09): blocos de 320 KB com
        // janela de 5 em voo, lidos sob demanda — nunca o arquivo
        // inteiro em memória. Os prazos destravam a fila única de
        // comandos com erro registrado em vez de travar para
        // sempre esperando um ack que nunca vem:
        // - sem nenhum ack novo por SEND_ACK_TIMEOUT_MS, aborta
        //   (o cliente confirma cada bloco ao receber; 30 s sem
        //   progresso é canal morto, não rede lenta);
        // - prazo total proporcional ao tamanho: base + 1 s por
        //   bloco (piso de ~320 KB/s de vazão média), para um
        //   gotejamento de acks não segurar a fila sem limite.
        const val SEND_CHUNK_BYTES = 320 * 1024
        const val SEND_WINDOW = 5
        const val SEND_ACK_TIMEOUT_MS = 30_000L
        const val SEND_TOTAL_BASE_MS = 90_000L
        const val SEND_TOTAL_PER_CHUNK_MS = 1_000L
        // Reenvio de bloco não confirmado e ritmo de conferência
        // do guarda de transferência (expiração/revogação).
        const val SEND_RESEND_MS = 2_000L
        const val SEND_POLL_MS = 500L
        // Conferência de rede/validade durante o upload ao Drive:
        // o stream guardado pergunta a cada bloco de 256 KB, mas a
        // resposta é reaproveitada por este intervalo.
        const val UPLOAD_GUARD_CHECK_MS = 2_000L

        // Guarda de transferência (F-10): geração estática que
        // expiração, revogação, Desligar e destruição do serviço
        // incrementam para interromper send/upload em execução.
        // Estática porque a revogação troca a instância do serviço
        // (stop+start) enquanto a thread de comandos da instância
        // antiga ainda pode estar no meio da transferência — ela
        // enxerga a geração nova e para. O rótulo da transferência
        // ativa (nome reduzido) permite ao Desligar registrar o
        // que foi interrompido antes de matar o processo.
        private val transferCancelGeneration = AtomicInteger(0)
        @Volatile
        private var transferCancelReason: String? = null
        @Volatile
        private var activeTransferLabel: String? = null

        fun cancelActiveTransfers(reason: String) {
            transferCancelReason = reason
            transferCancelGeneration.incrementAndGet()
        }

        // Fila de saída (P0-4) e seu estado de descarga: ESTÁTICOS,
        // sobrevivem à troca de instância do serviço. O botão
        // Reconectar força socket novo (ACTION_RECONNECT) e o
        // serviço pode trocar de instância por outros caminhos —
        // se a fila morasse na instância, o onDestroy a limparia
        // e o resultado guardado nunca chegaria, justamente no
        // fluxo que o R1/R12 exercitam. A revogação usa a mesma
        // ação, mas troca o token: a fila guarda o HASH do
        // token sob o qual foi enchida (queueTokenHash, nunca o
        // token) e a instância nova limpa com registro se o hash
        // não conferir (checkOutboundQueueToken). Desligar
        // (shutdown), chave expirada e Muse fora da sala limpam
        // explicitamente. Morte do processo perde a fila sem
        // registro — persistir texto puro em disco seria pior
        // (ver OutboundQueue.kt).
        private val outboundQueue = OutboundQueue()
        // Geração de limpeza da fila (revisão 2026-12-13): toda
        // limpeza (peer-offline, expiração, revogação, Desligar)
        // incrementa, mesmo com a fila vazia. A descarga captura a
        // geração antes do poll e confere antes de enviar/devolver
        // à cabeça: sem isso, uma entrada já retirada da fila por
        // uma descarga em andamento escapava da limpeza — era
        // entregue depois dela ou, se o transporte recusasse,
        // ressuscitava na fila limpa e saía para o próximo Muse /
        // sob a chave nova. Estática como a fila.
        private val outboundClearGeneration = AtomicInteger(0)
        private val flushingOutbound = AtomicBoolean(false)
        private val supersededProgressCount = AtomicInteger(0)
        private val flushFailureLogged = AtomicBoolean(false)
        private val outboundSweepScheduled = AtomicBoolean(false)
        @Volatile
        private var queueTokenHash: String? = null

        // Espelho de diagnóstico (P1-2): os fatos vivos da conexão
        // para o snapshot que a MainActivity monta no menu. São
        // estáticos porque a instância do serviço troca no
        // Reconectar/revogação e a tela não tem referência à
        // instância atual; o espelho é atualizado em setStatus()
        // (toda escrita de status passa por lá) e nas transições
        // do reenvio de troca de chaves. Nenhum segredo aqui:
        // booleanos, contadores, instantes e o detalhe que já vai
        // para a tela. O contador de não entregues é persistido
        // em SharedPreferences "bridge_diagnostics" (sobrevive à
        // morte do processo pela HyperOS, que é justamente um dos
        // cenários que o snapshot precisa diagnosticar); o resto é
        // do processo e o snapshot diz isso ("neste processo").
        @Volatile
        private var diagServiceRunning = false
        @Volatile
        private var diagServerConnected = false
        @Volatile
        private var diagMuseOnline = false
        @Volatile
        private var diagChannelReady = false
        @Volatile
        private var diagStatusKey = "disconnected"
        @Volatile
        private var diagStatusDetail = "Desconectado do Muse"
        @Volatile
        private var diagStatusUpdatedWallMs = 0L
        @Volatile
        private var diagRetryActive = false
        @Volatile
        private var diagRetryAttempt = 0
        @Volatile
        private var diagRetryNextDelayMs = 0L
        @Volatile
        private var diagLastKeyExchangeWallMs: Long? = null

        private val undeliveredLock = Any()

        /**
         * Registra [count] mensagens não entregues e não
         * regeneráveis (P1-2): rejeitadas da fila, expiradas,
         * limpas sem entrega, chunk abortado. Instruções/
         * device-info adiados e assist-start adiado NÃO contam —
         * são regenerados/reenviados na conclusão do canal, não
         * perdidos; contá-los inflaria o número com rotina.
         * [reason] é código curto interno (nunca payload). A
         * escrita é ler-modificar-escrever sob lock: as falhas
         * vêm de threads diferentes (comandos, OkHttp, main) e
         * são raras, então o lock não é caminho quente.
         */
        fun registerUndelivered(
            context: android.content.Context,
            count: Int,
            reason: String
        ) {
            if (count <= 0) return
            synchronized(undeliveredLock) {
                val prefs = context.getSharedPreferences(
                    "bridge_diagnostics", android.content.Context.MODE_PRIVATE
                )
                prefs.edit()
                    .putInt(
                        "undelivered_total",
                        prefs.getInt("undelivered_total", 0) + count
                    )
                    .putString("undelivered_last_reason", reason)
                    .putLong(
                        "undelivered_last_wall_ms",
                        System.currentTimeMillis()
                    )
                    .apply()
            }
        }

        /** Fatos de conexão para o snapshot (P1-2). A fila é lida
         *  ao vivo (estática, thread-safe); o resto vem do
         *  espelho. [lastCommand]/[working] vêm das prefs que a
         *  tela já lê — o último comando pode conter caminho, e
         *  quem redige é o DiagnosticSnapshot.sanitize. */
        fun diagnosticState(
            context: android.content.Context
        ): ConnectionDiagnostic {
            val relayPrefs = context.getSharedPreferences(
                "relay_state", android.content.Context.MODE_PRIVATE
            )
            val diagPrefs = context.getSharedPreferences(
                "bridge_diagnostics", android.content.Context.MODE_PRIVATE
            )
            val updatedAt = if (diagServiceRunning) {
                diagStatusUpdatedWallMs
            } else {
                relayPrefs.getLong("updated_at", 0L)
            }
            return ConnectionDiagnostic(
                serviceRunning = diagServiceRunning,
                statusKey = if (diagServiceRunning) diagStatusKey
                else relayPrefs.getString("status", "disconnected")
                    ?: "disconnected",
                statusDetail = if (diagServiceRunning) diagStatusDetail
                else relayPrefs.getString("detail", "") ?: "",
                statusAgeMs = if (updatedAt > 0) {
                    (System.currentTimeMillis() - updatedAt)
                        .coerceAtLeast(0L)
                } else {
                    null
                },
                serverConnected = diagServerConnected,
                museOnline = diagMuseOnline,
                channelReady = diagChannelReady,
                lastKeyExchangeWallMs = diagLastKeyExchangeWallMs,
                keyExchangeRetryActive = diagRetryActive,
                keyExchangeRetryAttempt = diagRetryAttempt,
                keyExchangeNextDelayMs = diagRetryNextDelayMs,
                outboundQueueSize = outboundQueue.size,
                outboundQueueBytes = outboundQueue.totalBytes,
                undeliveredTotal = diagPrefs.getInt(
                    "undelivered_total", 0
                ),
                undeliveredLastReason = diagPrefs.getString(
                    "undelivered_last_reason", null
                ),
                undeliveredLastWallMs = diagPrefs.getLong(
                    "undelivered_last_wall_ms", 0L
                ).takeIf { it > 0 },
                // Soma dos contadores por categoria do agregador
                // anti-inundação (F-08): flood_<categoria>_total.
                floodSuppressedTotal = diagPrefs.all.entries
                    .filter {
                        it.key.startsWith("flood_") &&
                            it.key.endsWith("_total")
                    }
                    .sumOf { (it.value as? Int) ?: 0 },
                floodLastWallMs = diagPrefs.getLong(
                    "flood_last_wall_ms", 0L
                ).takeIf { it > 0 },
                lastCommand = relayPrefs.getString("last_command", null),
                working = relayPrefs.getBoolean("working", false)
            )
        }
    }

    // Cliente da conexão atual. @Volatile porque é escrito na main
    // (connect/onDestroy/shutdown) e lido nas threads do OkHttp
    // (guardas de identidade dos callbacks, P0-2) e na thread de
    // comandos (sendBlobJson): sem visibilidade garantida, um
    // callback poderia comparar contra um cliente velho e deixar
    // um socket de época anterior derrubar a conexão nova.
    @Volatile
    private var relayClient: RelayClient? = null
    // Instância destruída/desligada (revisão 2026-12-13): callbacks
    // tardios (OkHttp, rede, timers) e posts já enfileirados no
    // Handler da main não podem ressuscitar esta instância —
    // connect() criava socket novo num serviço morto, sem
    // foreground, escrevendo status por cima da instância nova.
    // Ligado no início do onDestroy e do shutdown; connect(),
    // scheduleReconnect(), scheduleKeyExchangeRetry(),
    // scheduleOutboundSweep() e os posts de rede conferem.
    @Volatile
    private var serviceDestroyed = false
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
    //
    // O estado do reenvio (P1-3) é tocado de três threads: main
    // (Handler do reenvio, onDestroy, connect via onStartCommand),
    // OkHttp (onPeer agenda/cancela, onRelayBlob cancela na
    // conclusão, onStatus cancela na queda) e comandos
    // (handleCommand cancela na expiração). Por isso tudo passa
    // por keyExchangeLock e por uma geração: cada agendamento ou
    // cancelamento incrementa a geração, e o runnable captura a
    // geração dele — se ela mudou quando ele acorda (ou depois de
    // enviar), ele não reenvia nem se reagenda. removeCallbacks
    // sozinho não basta: ele não para um runnable que já começou
    // a rodar na main enquanto o cancelamento vem do OkHttp.
    // O lock nunca é segurado durante envio, log ou escrita de
    // status: só protege os campos abaixo.
    private val keyExchangeLock = Any()
    private var keyExchangeRetryRunnable: Runnable? = null
    private var keyExchangeRetryCount = 0
    private var keyExchangeRetryActive = false
    private var keyExchangeNextDelayMs = 0L
    private var keyExchangeGeneration = 0
    private var reconnectRunnable: Runnable? = null
    // Canal E2E da conexão atual: chaves efêmeras por conexão, novas
    // a cada connect(). Ver CryptoChannel. @Volatile (P0-4): é
    // escrito na main (connect) e lido nas threads do OkHttp
    // (onRelayBlob, retry de troca de chaves via handler), na thread
    // de comandos (sendBlobJson) e no listener de assistência. Sem
    // visibilidade garantida, uma thread podia cifrar — ou julgar o
    // canal pronto — com o canal de uma época anterior. O estado
    // interno do canal (ready, contadores) já é @Volatile/
    // @Synchronized no próprio CryptoChannel.
    @Volatile
    private var crypto = CryptoChannel()
    // Serializa cifrar+enviar (revisão 2026-12-13): o seq é
    // alocado dentro do encrypt, mas o envio acontecia fora — duas
    // threads podiam cifrar seq 1 e 2 e enviar na ordem inversa,
    // e o anti-replay do par recusava o seq menor em silêncio
    // (mensagem perdida sem registro). O lock cobre só
    // encrypt+sendBlob (enqueue não-bloqueante do OkHttp), nunca
    // log/audit/status.
    private val sendLock = Any()
    // Fila de saída e estado de descarga moram no companion
    // (estáticos, sobrevivem ao Reconectar — ver lá). A varredura
    // é desta instância: o Runnable roda no handler dela e é
    // cancelado no onDestroy; a instância nova reagenda se a fila
    // herdada não estiver vazia. O flag de agendamento é estático
    // para duas instâncias não agendarem varreduras duplicadas, e
    // o onDestroy o reseta ao cancelar.
    private val outboundSweepRunnable = object : Runnable {
        override fun run() {
            // A varredura roda na main thread: uma exceção aqui
            // derrubaria o app por causa de uma tarefa acessória.
            // Se algo falhar, o próximo enqueue/descarga reagenda.
            try {
                runSweep()
            } catch (_: Exception) { /* varredura é acessória */ }
        }

        private fun runSweep() {
            outboundSweepScheduled.set(false)
            val expired = outboundQueue.expire(SystemClock.elapsedRealtime())
            if (expired.isNotEmpty()) registerExpiredOutbound(expired)
            if (outboundQueue.size > 0) {
                // Rede de segurança da descarga: se uma descarga
                // falhou no meio (socket morrendo) e nenhum gatilho
                // novo chegou — sem enqueue novo, sem conclusão de
                // canal —, a fila ficaria parada até o TTL mesmo com
                // o canal já recuperado. A varredura tenta de novo;
                // a guarda única e o registro por episódio evitam
                // duplicação e spam de Histórico.
                tryFlushOutbound()
                scheduleOutboundSweep()
            } else {
                flushFailureLogged.set(false)
                auditSupersededProgress()
            }
            updateConnectionStatus()
        }
    }
    // Fila única de execução de comandos (V-F): um comando por vez,
    // sem criar uma Thread nova por comando. Acks continuam fora
    // daqui (onRelayBlob roda na thread do OkHttp), então um envio
    // longo não trava o recebimento de acks.
    // Fila LIMITADA (revisão 2026-12-13): o executor de thread
    // única padrão tem fila ilimitada e cada tarefa guarda o JSON
    // do comando (até ~1 MB) — inundação de comandos válidos
    // estourava a memória antes de o rate limit (que rodava dentro
    // da tarefa) recusar qualquer um. 32 tarefas é muito além do
    // uso real (o cliente espera a resposta de cada comando);
    // cheia, o handleCommand recusa com registro agregado.
    private val commandExecutor =
        java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue(32)
        )
    // Rate limit (V-D): no máximo 20 comandos a cada 10 s. Acks não
    // contam (são tratados antes, em onRelayBlob). Protege contra
    // flood sem atrapalhar o uso normal: um upload em lote manda ~1
    // comando por arquivo, cada um levando segundos.
    private val commandTimes = ArrayDeque<Long>()
    // Agregação de blobs inválidos/repetidos (F-08): primeiro da
    // janela registra, o resto conta e vira resumo. Ver
    // InvalidBlobAggregator e reportRepeatedEvent.
    private val repeatedEvents = InvalidBlobAggregator()
    private val floodSummaryScheduled = AtomicBoolean(false)
    private val floodSummaryRunnable = object : Runnable {
        override fun run() {
            try {
                flushRepeatedEventSummaries()
            } catch (_: Exception) { /* resumo é acessório */ }
        }
    }
    // PairingStore em cache: a guarda de transferência confere a
    // validade a cada bloco e construir o cofre cifrado toda vez
    // seria desperdício; a leitura do prazo continua vindo das
    // prefs a cada conferência.
    private val pairingStore by lazy { PairingStore(this) }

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
        // Auditoria que lança (disco cheio, prefs corrompidas) não
        // pode matar o comando em silêncio nem derrubar a thread
        // do socket: o fato vai para o Histórico e a quebra da
        // cadeia aparece na verificação do snapshot/abertura.
        try {
            SessionAuditLog.log(this, event, detail)
        } catch (_: Exception) {
            try {
                ActivityLog.log(
                    this,
                    "Atenção: não foi possível gravar o registro " +
                        "de segurança ($event)."
                )
            } catch (_: Exception) { /* registro é acessório aqui */ }
        }
    }

    /** Comando de arquivo na auditoria íntegra (F-07): comando,
     *  resultado, tamanho/contagem e nome REDUZIDO no máximo —
     *  nunca caminho completo, nunca conteúdo. Antes, comando
     *  bem-sucedido (inclusive apagar/mover/enviar/subir ao Drive)
     *  só existia no Histórico apagável. */
    private fun auditFileCommand(
        cmd: String,
        result: String,
        sizeBytes: Long? = null,
        count: Int? = null,
        name: String? = null
    ) {
        val parts = mutableListOf("cmd=${safeCmd(cmd)}", "result=$result")
        if (sizeBytes != null) parts.add("size=$sizeBytes")
        if (count != null) parts.add("count=$count")
        if (name != null) parts.add("name=${LogNames.reduced(name)}")
        audit("file_cmd", parts.joinToString(" "))
    }

    /** Guarda de transferência (F-10): devolve o código do corte
     *  ou null para continuar. Conferida por bloco no send e por
     *  intervalo no upload ao Drive. Cobre: cancelamento explícito
     *  (expiração detectada pelo checker, revogação, Desligar,
     *  destruição do serviço), chave vencida no relógio (mesmo
     *  antes de o checker de 1 min acordar) e troca de pareamento
     *  detectada pela instância nova (hash do token mudou). */
    private fun transferAbortReason(startGeneration: Int): String? {
        if (transferCancelGeneration.get() != startGeneration) {
            return transferCancelReason ?: "cancelled"
        }
        if (pairingStore.isExpired()) return "key_expired"
        val mine = instanceQueueTokenHash
        if (mine != null && queueTokenHash != mine) {
            return "pairing_revoked"
        }
        return null
    }

    /** Texto amigável do resumo de eventos repetidos (F-08). */
    private fun repeatedEventLabel(category: String): String =
        when (category) {
            "blob_oversize" -> "mensagens grandes demais"
            "blob_bad_base64" -> "mensagens ilegíveis"
            "decrypt_failed" ->
                "mensagens que não passaram na verificação"
            "key_exchange_rejected" ->
                "tentativas de conexão sem a chave certa"
            "e2e_established" -> "reconexões do canal seguro"
            "e2e_rehandshake" -> "renovações do canal seguro"
            "rate_limited" -> "comandos recusados por excesso"
            "command_queue_full" -> "comandos recusados por fila cheia"
            "encrypt_cap" -> "renovações do canal por limite de mensagens"
            else -> "eventos repetidos"
        }

    /** Registra um evento que pode vir em inundação (F-08): o
     *  primeiro da janela vai para auditoria + Histórico na hora;
     *  os seguintes só contam e viram um resumo ao fim da janela
     *  (flushRepeatedEventSummaries), com o total acumulado
     *  persistido em bridge_diagnostics. Nada fica escondido —
     *  só deixa de custar uma reescrita de prefs por blob e de
     *  expulsar a evidência antiga dos logs. */
    /** Devolve true se este evento foi o primeiro da janela (e
     *  foi registrado na hora); quem responde ao Muse usa isso
     *  para não amplificar inundação com uma resposta por evento. */
    private fun reportRepeatedEvent(
        category: String,
        auditDetail: String,
        historyText: String
    ): Boolean {
        // Instância morta não agenda resumo nem escreve registro
        // por cima da nova (blob tardio de socket velho).
        if (serviceDestroyed) return false
        val decision = repeatedEvents.offer(
            category, SystemClock.elapsedRealtime()
        )
        val first =
            decision == InvalidBlobAggregator.Decision.LOG_FIRST
        if (first) {
            audit(category, auditDetail)
            try {
                ActivityLog.log(this, historyText)
            } catch (_: Exception) { /* histórico é acessório */ }
        }
        // Resumo agendado UMA vez por janela: reagendar a cada
        // blob adiaria o resumo para sempre durante a inundação
        // justamente quando o contador importa.
        if (floodSummaryScheduled.compareAndSet(false, true)) {
            handler.postDelayed(
                floodSummaryRunnable, InvalidBlobAggregator.WINDOW_MS
            )
        }
        return first
    }

    private fun flushRepeatedEventSummaries() {
        floodSummaryScheduled.set(false)
        val summaries = repeatedEvents.pollSummaries(
            SystemClock.elapsedRealtime()
        )
        for (summary in summaries) {
            audit(
                "${summary.category}_summary",
                "suppressed=${summary.suppressed} " +
                    "window_s=${InvalidBlobAggregator.WINDOW_MS / 1000}"
            )
            ActivityLog.log(
                this,
                "Repetições ignoradas: ${summary.suppressed} " +
                    "${repeatedEventLabel(summary.category)} " +
                    "no último minuto."
            )
            // Total acumulado persistido (sobrevive ao processo):
            // o contador da inundação não some com o resumo.
            synchronized(undeliveredLock) {
                val prefs = getSharedPreferences(
                    "bridge_diagnostics", MODE_PRIVATE
                )
                val key = "flood_${summary.category}_total"
                prefs.edit()
                    .putInt(
                        key,
                        prefs.getInt(key, 0) + summary.suppressed + 1
                    )
                    .putLong(
                        "flood_last_wall_ms",
                        System.currentTimeMillis()
                    )
                    .apply()
            }
        }
        if (repeatedEvents.hasOpenWindow() &&
            floodSummaryScheduled.compareAndSet(false, true)
        ) {
            handler.postDelayed(
                floodSummaryRunnable, InvalidBlobAggregator.WINDOW_MS
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    // Reconnect agendado é tocado da main (onLost, Reconectar), do
    // OkHttp (onStatus) e do watchdog: sem lock, dois
    // scheduleReconnect() simultâneos deixavam dois runnables
    // pendentes (um órfão, sem cancelamento) e o segundo derrubava
    // a conexão que o primeiro acabara de abrir. O lock só cobre
    // os campos + post/remove no Handler, nunca I/O nem callback.
    private val reconnectLock = Any()
    private var reconnectAttempt = 0
    // Reset do backoff só após conexão ESTÁVEL (2026-12-23): antes
    // o hello-ok zerava reconnectAttempt, então um socket que
    // conectava e caía em seguida reconectava a cada 5 s para
    // sempre — cada ciclo um CryptoChannel novo, uma época E2E
    // nova e um re-handshake no Muse (dezenas em sequência).
    // Agora o reset é agendado para 60 s depois do "connected" e
    // cancelado se o socket cair antes: flapping mantém o backoff
    // crescendo até o teto de 30 s, e só conexão que dura zera.
    // Reconectar manual e volta de rede continuam zerando na hora
    // (quem pede sabe que o caminho mudou).
    private var reconnectStableResetRunnable: Runnable? = null

    private fun cancelScheduledReconnect(resetAttempt: Boolean = false) {
        synchronized(reconnectLock) {
            reconnectRunnable?.let { handler.removeCallbacks(it) }
            reconnectRunnable = null
            if (resetAttempt) reconnectAttempt = 0
        }
    }

    private fun scheduleReconnectBackoffReset(client: RelayClient?) {
        synchronized(reconnectLock) {
            reconnectStableResetRunnable?.let {
                handler.removeCallbacks(it)
            }
            val runnable = Runnable {
                synchronized(reconnectLock) {
                    if (relayClient === client && serverConnected) {
                        reconnectAttempt = 0
                    }
                    reconnectStableResetRunnable = null
                }
            }
            reconnectStableResetRunnable = runnable
            handler.postDelayed(runnable, RECONNECT_STABLE_RESET_MS)
        }
    }

    private fun cancelReconnectBackoffReset() {
        synchronized(reconnectLock) {
            reconnectStableResetRunnable?.let {
                handler.removeCallbacks(it)
            }
            reconnectStableResetRunnable = null
        }
    }

    // Reação à volta/troca da rede padrão (2026-12-13): sem isto,
    // sair do modo avião só reconectava quando o watchdog de
    // half-open declarava o socket morto (até ~75–100 s de
    // silêncio) MAIS o backoff do scheduleReconnect (até 30 s) —
    // e a tela dizia "Conectado" durante boa parte disso, porque
    // serverConnected só caía na declaração. Com o callback:
    // rede padrão perdida derruba os fatos na hora (status
    // honesto) e rede nova força socket novo imediatamente,
    // sem esperar watchdog nem backoff. O watchdog (P0-2)
    // continua como rede de segurança para mortes sem evento de
    // rede (NAT expirado, servidor sumindo). ACCESS_NETWORK_STATE
    // já estava declarada; nenhum dado de rede é lido além da
    // identidade do objeto Network para detectar a troca.
    @Volatile
    private var defaultNetwork: android.net.Network? = null
    // A rede padrão foi perdida e ainda não voltou. Sem esta flag,
    // o caso principal quebrava (revisão 2026-12-13): onLost zera
    // defaultNetwork, então o onAvailable da volta (modo avião
    // desligado) via previous == null, tratava como "registro
    // inicial" e NÃO forçava — a reconexão esperava o backoff do
    // scheduleReconnect, que era justamente o defeito a corrigir.
    @Volatile
    private var networkLost = false
    @Volatile
    private var networkCallbackRegistered = false
    private val networkCallback =
        object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val previous = defaultNetwork
                val wasLost = networkLost
                defaultNetwork = network
                networkLost = false
                // O primeiro onAvailable é o registro inicial
                // (previous == null e nada foi perdido): o
                // connect() normal já cuida. Rede DIFERENTE da
                // anterior ou volta depois de uma perda = o
                // caminho mudou (modo avião desligado,
                // Wi-Fi↔dados): o socket velho está preso à rede
                // morta mesmo que ainda conste conectado — força
                // um novo já. O Worker (F-16, newest-wins) despeja
                // o socket antigo. Duplicado da mesma rede não
                // força nada.
                if (wasLost || (previous != null && previous != network)) {
                    val capturedClient = relayClient
                    handler.post {
                        // Post velho não derruba conexão nova: se o
                        // cliente trocou desde o evento (Reconectar
                        // manual já conectou na rede nova) ou a
                        // instância morreu, não há o que forçar.
                        if (serviceDestroyed) return@post
                        // null = o teardown do onLost já rodou e
                        // anulou o cliente: forçar é justamente o
                        // trabalho deste post. Cliente novo e
                        // diferente = alguém já reconectou.
                        if (relayClient != null &&
                            relayClient !== capturedClient
                        ) return@post
                        if (defaultNetwork != network) return@post
                        ActivityLog.log(
                            this@RelayService,
                            "Rede voltou/mudou; reconectando."
                        )
                        cancelScheduledReconnect(resetAttempt = true)
                        connect(force = true)
                    }
                }
            }

            override fun onLost(network: android.net.Network) {
                if (defaultNetwork != network) return
                defaultNetwork = null
                networkLost = true
                val capturedClient = relayClient
                handler.post {
                    if (serviceDestroyed) return@post
                    // Se uma rede nova já assumiu ou o cliente já
                    // trocou, este post é velho: quem cuida é o
                    // onAvailable da rede nova.
                    if (defaultNetwork != null) return@post
                    if (relayClient != null &&
                        relayClient !== capturedClient
                    ) return@post
                    // Sem rede padrão o socket está morto na
                    // prática: derruba os fatos já (a tela para de
                    // dizer "Conectado") e agenda o reconnect; o
                    // onAvailable da rede que voltar força a
                    // tentativa imediata, sem esperar o backoff.
                    if (serverConnected || connecting) {
                        val previousClient = relayClient
                        relayClient = null
                        try {
                            // Sem rede o socket não responde ao
                            // close: aborta (ver RelayClient.disconnect).
                            previousClient?.disconnect(abort = true)
                        } catch (_: Exception) { /* já morto */ }
                        serverConnected = false
                        museOnline = false
                        wasServerConnected = false
                        connecting = false
                        cancelKeyExchangeRetry(resetCount = false)
                        ActivityLog.log(
                            this@RelayService,
                            "Rede perdida. Tentando reconectar..."
                        )
                        updateConnectionStatus()
                        scheduleReconnect()
                    }
                }
            }
        }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(
                android.content.Context.CONNECTIVITY_SERVICE
            ) as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
            // Sem callback, o watchdog + backoff continuam
            // recuperando (mais devagar) — nunca é fatal.
            networkCallbackRegistered = false
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        try {
            val cm = getSystemService(
                android.content.Context.CONNECTIVITY_SERVICE
            ) as android.net.ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) { /* já desregistrado */ }
    }
    // Chunk acknowledgements for file transfers (send command).
    private val ackLock = Object()
    // Índices confirmados da transferência ativa. Só contam ack
    // válido (revisão 2026-12-13): índice dentro da faixa, bloco
    // já enviado de verdade e, se o ack trouxer transfer_id, o da
    // transferência ativa. Antes qualquer index>=0 entrava no
    // conjunto e acked.size>=totalChunks declarava sucesso com
    // blocos faltando (ack espúrio/atrasado de outra transferência).
    private var ackedIndices: MutableSet<Int> = mutableSetOf()
    private var activeSendTotalChunks = -1
    private var activeSendId: String? = null
    private var activeSentIndices: MutableSet<Int> = mutableSetOf()

    // Verifica a validade da chave a cada minuto: quando expira, o
    // acesso é cortado mesmo com o app conectado.
    //
    // Unicidade do agendamento (P1-3): os únicos caminhos que
    // postam este Runnable são scheduleExpiryChecker() — chamado
    // pelo onStartCommand (toda partida do serviço: abertura do
    // app, Reconectar, revogação, reinício por alarme/START_STICKY)
    // e pelo próprio checker ao se reagendar. Antes, o
    // onStartCommand postava direto sem removeCallbacks: cada
    // startForegroundService na MESMA instância (a MainActivity
    // chama no onCreate dela, e ela recria sem o serviço morrer)
    // empilhava mais um checker, todos acordando a cada minuto
    // para sempre. E o onDestroy não removia nenhum: um checker
    // da instância morta continuava vivo no Handler da main,
    // segurando a instância e podendo cortar a conexão da
    // instância nova ao "expirar" por ela. Agora schedule remove
    // antes de postar (no máximo um agendado por instância) e o
    // onDestroy remove o dele. onCreate/connect() nunca postaram
    // o checker — conferido por busca no código.
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryChecker = object : Runnable {
        override fun run() {
            if (PairingStore(this@RelayService).isExpired()) {
                // Transferência em execução para aqui (F-10): a
                // guarda por bloco enxerga a geração nova e aborta
                // com registro, em vez de concluir sob chave vencida.
                cancelActiveTransfers("key_expired")
                // Chave expirada mata também o reenvio da troca de
                // chaves (P1-3): sem isso ele continuaria reenviando
                // troca com uma chave que não vale mais.
                cancelKeyExchangeRetry(resetCount = true)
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
                // A fila morre com a chave (P0-4): resultado guardado
                // não pode ser entregue depois, sob uma chave nova.
                // O assist-ended do AssistSession.end acima ainda
                // teve a chance de sair na descarga imediata; o que
                // restou é registrado como não entregue.
                clearOutboundQueue("key_expired", "chave expirada")
                try { expiredClient?.disconnect() } catch (_: Exception) { /* já morto */ }
                ActivityLog.log(this@RelayService, "Chave expirada. Acesso cortado.")
                setStatus(
                    "disconnected",
                    "Chave expirada. Revogue o pareamento para gerar uma nova."
                )
                // Expirada: NÃO se reagenda. O corte já aconteceu e
                // a chave só volta a valer com revogação (instância
                // nova, que agenda o checker dela no onStartCommand).
            } else {
                scheduleExpiryChecker()
            }
        }
    }

    /** Agenda o expiryChecker garantindo no máximo um agendado
     *  nesta instância (P1-3): remove qualquer post anterior do
     *  mesmo Runnable antes de postar. Handler.removeCallbacks
     *  remove TODAS as instâncias daquele Runnable da fila, então
     *  mesmo que algum caminho futuro poste duas vezes, o próximo
     *  schedule volta a um só. Só é chamado da main thread
     *  (onStartCommand e o próprio checker, que roda no Handler
     *  da main), então não há corrida de agendamento. */
    private fun scheduleExpiryChecker() {
        expiryHandler.removeCallbacks(expiryChecker)
        expiryHandler.postDelayed(expiryChecker, EXPIRY_CHECK_MS)
    }

    /** Observa a sessão de assistência: quando começa, avisa o Muse
     *  (assist-start, com session_id/goal/expiração) e troca a
     *  notificação persistente pela de sessão ativa (com PARAR);
     *  quando termina, avisa o Muse (assist-ended) e restaura a
     *  notificação normal. Se o canal E2E ainda não estava pronto no
     *  início, o assist-start é reenviado em sendMuseInstructions().
     *  O assist-ended do assist_end (comando) também passa por aqui:
     *  é a ÚNICA resposta daquele comando. */
    // Transparência da sessão (2026-12-21): reenvio do
    // assist-start até o Muse confirmar (ack/1º comando) e
    // avisos de espera em 30 s/90 s, uma vez cada. Ticker de
    // 2 s na main enquanto houver sessão sem confirmação;
    // para sozinho no ack/fim. Sem Muse na sala/canal pronto
    // não envia (o Worker descartaria o blob) — só avisa.
    @Volatile private var lastAssistStartSentAtMs = 0L
    @Volatile private var assistWarnedMask = 0
    private val assistTransparencyTicker = object : Runnable {
        override fun run() {
            if (!AssistSession.isActive || AssistSession.isAcked) return
            val now = System.currentTimeMillis()
            val elapsed = now - AssistSession.sessionStartedAtMs
            val level = AssistTransparencyPolicy.warningLevelDue(
                sessionActive = true, acked = false,
                elapsedMs = elapsed, warnedMask = assistWarnedMask
            )
            if (level > 0) {
                assistWarnedMask = assistWarnedMask or
                    if (level == 2) 2 else 1
                AssistSession.recordWaitingWarning(level)
                notifyFeedback(
                    "Aguardando o Muse",
                    AssistTransparencyPolicy.warningText(level)
                )
                ActivityLog.log(
                    this@RelayService,
                    "Sessão aguardando o Muse há ${elapsed / 1000}s " +
                        "(aviso $level na tela e notificação)."
                )
            }
            if (AssistTransparencyPolicy.shouldResendAssistStart(
                    sessionActive = true, acked = false,
                    museOnline = museOnline,
                    channelReady = crypto.ready,
                    lastSentAtMs = lastAssistStartSentAtMs,
                    nowMs = now
                )
            ) {
                sendAssistStart()
            }
            // 500 ms enquanto aguarda ack (2026-12-24): o
            // ticker é curto (para no ack) e cada ciclo a mais
            // é espera muda para o usuário.
            handler.postDelayed(this, 500L)
        }
    }

    /** Envia (ou reenvia) o assist-start da sessão ativa pelo
     *  canal cifrado e marca o instante para o intervalo de
     *  reenvio. Objetivo só aqui dentro, nunca ao Worker. */
    private fun sendAssistStart() {
        val id = AssistSession.sessionId ?: return
        val g = AssistSession.goal ?: return
        val sent = sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "assist-start")
            put("session_id", id)
            put("goal", g)
            put("expires_in_s", AssistSession.remainingMs() / 1000)
            put("next_seq", AssistSession.nextSeq())
            // Marco do pedido para o cliente medir pedido→ack
            // (latência, 2026-12-24). Só dentro do canal E2E.
            put("requested_at_ms", AssistSession.requestedAtMs())
            put("sent_at_ms", System.currentTimeMillis())
        })
        if (sent) {
            lastAssistStartSentAtMs = System.currentTimeMillis()
        }
    }

    private fun startAssistTransparencyTicker() {
        handler.removeCallbacks(assistTransparencyTicker)
        // Primeiro ciclo imediato: se o Muse já está na sala
        // com canal pronto, o assist-start sai agora, sem
        // esperar o primeiro intervalo do ticker.
        handler.post(assistTransparencyTicker)
    }

    private val assistListener = object : AssistSession.Listener {
        override fun onSessionStarted(sessionId: String, goal: String, expiresInMs: Long) {
            // Sinal sem conteúdo primeiro (ping imediato com
            // assist_active=true no registro de presença): é ele
            // que acorda o Muse sem o Jonathas avisar no chat. O
            // objetivo/id seguem só no assist-start E2E abaixo.
            // Sem cliente conectado, o próximo hello/ping carrega
            // o estado. O listener só é chamado depois de `active`
            // virar true, então o supplier lê o valor novo.
            relayClient?.signalAssistState()
            AssistSession.recordSignalSent()
            acquireScreenWakeLock()
            assistWarnedMask = 0
            lastAssistStartSentAtMs = 0L
            // Sem Muse na sala/canal pronto, sendBlobJson adia
            // com registro (DEFERRED_RESEND) e o ticker reenvia
            // quando der — até o Muse confirmar (ack).
            sendAssistStart()
            startAssistTransparencyTicker()
            setAssistNotification(true)
        }

        override fun onSessionEnded(reason: String) {
            // Mesmo sinal, agora false (`active` já é false quando
            // o listener é chamado): o registro de presença não
            // fica dizendo "sessão ativa" até o próximo ping.
            handler.removeCallbacks(assistTransparencyTicker)
            relayClient?.signalAssistState()
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "assist-ended")
                put("reason", reason)
            })
            setAssistNotification(false)
            releaseScreenWakeLock()
        }
    }

    /** Eventos do modo guiado → Muse + linha do tempo +
     *  notificação do passo (sem acessibilidade, a notificação
     *  e a aba Ajuda são o guia; com ela, o cartão overlay).
     *  Guia CONCLUÍDO encerra a sessão sozinho (pedido do
     *  Jonathas, 2026-12-22, após o teste do modo desenvolvedor
     *  passar: "encerrar a sessão automaticamente quando
     *  finalizar o processo uma vez que eu confirmei que deu
     *  certo"): devolutiva de conclusão + notificação + evento
     *  ao Muse e, em seguida, end("guide_completed") — que
     *  limpa timeline/caixa, tira a moldura e libera novo
     *  pedido na hora, sem depender de feedback done do Muse
     *  (se ele mandar depois, a sessão já acabou e o cliente
     *  trata como sucesso). Cancelar o guia NÃO encerra: o
     *  Muse pode oferecer outro caminho na mesma sessão. */
    private val guideListener = object : AssistGuideState.Listener {
        override fun onGuideEvent(event: String, index: Int, total: Int) {
            val current = AssistGuideState.current()
            val stepText = current?.let {
                AssistGuidePolicy.stepLabel(
                    it.second, it.first.steps.size,
                    it.first.steps[it.second].text
                )
            } ?: ""
            val timelineText = when (event) {
                "started" -> "Guia iniciado: $stepText"
                "advanced", "advanced_auto" -> "Guia: $stepText"
                "completed" -> "Guia concluído pelo Jonathas"
                "cancelled" -> "Guia cancelado pelo Jonathas"
                else -> "Guia: $event"
            }
            AssistSession.recordGuideEvent(timelineText)
            getSharedPreferences("assist_state", MODE_PRIVATE).edit()
                .putString("guide_json", AssistGuideState.mirrorJson())
                .apply()
            if (event == "started" || event == "advanced" ||
                event == "advanced_auto"
            ) {
                notifyFeedback("Guia do Muse", stepText)
            }
            if (event == "completed") {
                // Devolutiva de conclusão registrada ANTES do
                // fim: entra no resumo breve da aba Ajuda.
                val message = "Guia concluído: você confirmou " +
                    "que deu certo. Sessão encerrada, caixa " +
                    "limpa para um novo pedido."
                AssistSession.recordFeedback("done", message)
                ActivityLog.log(this@RelayService, "Muse concluiu: $message")
                notifyFeedback("Muse concluiu", message)
            }
            // Evento antes do encerramento: o cliente vê
            // completed e depois assist-ended, nessa ordem.
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "assist_guide_event")
                put("event", event)
                put("index", index)
                put("total", total)
                if (stepText.isNotEmpty()) put("step", stepText)
            })
            if (event == "completed") {
                AssistSession.end("guide_completed")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        diagServiceRunning = true
        // "Trabalhando"/progresso são fatos desta instância: se o
        // processo morreu no meio de um comando (HyperOS, Desligar),
        // as prefs ficaram true e a tela animava trabalho que não
        // existe mais — inclusive no snapshot ("executando: sim").
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("working", false)
            .putBoolean("progress_visible", false)
            .apply()
        AssistSession.addListener(assistListener)
        AssistGuideState.addListener(guideListener)
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                "bridge_connection", "Conexões do Muse",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        // Canal separado, com importância alta, para os avisos que
        // o usuário pediu para perceber (Muse conectou, upload
        // terminou/falhou): no canal da notificação persistente
        // eles competiam com o aviso fixo e podiam passar
        // despercebidos (observado em 2026-12-13). A persistente
        // continua no canal padrão, sem apitar a cada status.
        manager.createNotificationChannel(
            NotificationChannel(
                "bridge_alerts", "Avisos do Muse",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
        registerNetworkCallback()
        startForeground(
            2,
            withStopAction(
                museNotification()
                    .setContentTitle("Muse Bridge")
                    .setContentText("Muse Bridge ativo.")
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
        // Fila de saída herdada de uma instância anterior (P0-4):
        // se o pareamento foi revogado, o token mudou e o que
        // estava guardado é limpo com registro; se foi só um
        // Reconectar, a fila continua e a varredura volta a rodar.
        checkOutboundQueueToken()
        instanceQueueTokenHash = queueTokenHash
        if (outboundQueue.size > 0) scheduleOutboundSweep()
        // Verificação das cadeias de auditoria na abertura (F-07):
        // verifyChain já tinha o snapshot (P1-2) como chamador;
        // aqui a quebra aparece sem ninguém precisar gerar
        // diagnóstico. Registrar a quebra na própria auditoria
        // estende a cadeia a partir do estado encontrado (o meio
        // adulterado continua quebrando a verificação; um rabo
        // truncado passa a ser coberto pela âncora nova, mas o
        // evento audit_chain_broken fica como evidência).
        try {
            val sessionOk = SessionAuditLog.verifyChain(this)
            val assistOk = AssistAuditLog.verifyChain(this)
            if (!sessionOk || !assistOk) {
                audit(
                    "audit_chain_broken",
                    "session=$sessionOk assist=$assistOk"
                )
                ActivityLog.log(
                    this,
                    "Atenção: o registro de segurança não passou " +
                        "na verificação de integridade."
                )
            }
        } catch (_: Exception) { /* verificação é acessória */ }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Ação "Desligar" da notificação: fecha o Bridge e limpa o
        // app da memória. START_NOT_STICKY para o sistema não
        // ressuscitar o serviço depois do desligamento explícito.
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        // Toda partida (re)agenda o checker com unicidade (P1-3),
        // inclusive o PARAR da assistência: ele não reconecta,
        // mas a expiração da chave continua valendo durante a
        // sessão. scheduleExpiryChecker remove o post anterior,
        // então starts repetidos na mesma instância não empilham.
        scheduleExpiryChecker()
        // Botão PARAR da notificação de sessão ativa: encerra a
        // sessão sem reconectar (o serviço já está rodando).
        if (intent?.action == ACTION_STOP_ASSIST) {
            AssistSession.end("user_stop")
            return START_STICKY
        }
        // Reconectar manual (e revogação, que troca o token):
        // força socket novo mesmo se o atual constar conectado —
        // ele pode ser half-open pós-modo-avião e o connect()
        // idempotente retornaria sem fazer nada (defeito de
        // 2026-12-13). Transferência em curso é interrompida com
        // registro, como no stop+start antigo (F-10); a fila de
        // saída atravessa (P0-4), e se o token mudou
        // (revogação) checkOutboundQueueToken limpa com registro
        // dentro do connect(force = true).
        if (intent?.action == ACTION_RECONNECT) {
            cancelActiveTransfers("manual_reconnect")
            cancelScheduledReconnect(resetAttempt = true)
            ActivityLog.log(this, "Reconectar manual: nova conexão.")
            connect(force = true)
            return START_STICKY
        }
        connect()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Revogação e Reconectar passam por aqui (stop+start): a
        // transferência em execução na thread de comandos é
        // interrompida pela guarda (F-10) e pelo shutdownNow
        // abaixo; ela registra o aborto. Reconectar no meio de um
        // envio também interrompe — o canal estava caído de
        // qualquer forma, e o erro registrado diz o motivo.
        // Primeiro fato: instância morta não ressuscita por
        // callback/post tardio (ver serviceDestroyed).
        serviceDestroyed = true
        cancelActiveTransfers("service_restarted")
        unregisterNetworkCallback()
        handler.removeCallbacks(floodSummaryRunnable)
        floodSummaryScheduled.set(false)
        AssistSession.removeListener(assistListener)
        cancelKeyExchangeRetry(resetCount = true)
        cancelScheduledReconnect()
        // O checker de expiração desta instância morre com ela
        // (P1-3): antes ele ficava no Handler da main segurando a
        // instância morta e podendo cortar a conexão da instância
        // nova. A instância nova agenda o dela no onStartCommand.
        expiryHandler.removeCallbacks(expiryChecker)
        diagServiceRunning = false
        diagServerConnected = false
        diagMuseOnline = false
        diagChannelReady = false
        // A fila de saída NÃO morre com a instância (P0-4): ela é
        // estática e atravessa o Reconectar (stop+start). Quem a
        // limpa é a revogação (hash do token muda e a instância
        // nova limpa com registro), a chave expirada, o Muse fora
        // da sala e o desligar explícito. Aqui só a varredura
        // desta instância é cancelada, para ela não escrever
        // status por cima da instância nova.
        handler.removeCallbacks(outboundSweepRunnable)
        outboundSweepScheduled.set(false)
        if (outboundQueue.size > 0) {
            ActivityLog.log(
                this,
                "Serviço reiniciado com ${outboundQueue.size} " +
                    "mensagem(ns) na fila de saída; a entrega " +
                    "continua na nova conexão."
            )
        }
        // Fecha o socket: sem isso, cada reinício do serviço deixava
        // um socket órfão no relay (o gatilho do deadlock de
        // re-handshake de 2026-12-09). Anula ANTES do disconnect:
        // callback tardio do cliente velho falha na guarda de
        // identidade em vez de agendar reconnect nesta instância.
        val dyingClient = relayClient
        relayClient = null
        serverConnected = false
        museOnline = false
        connecting = false
        try { dyingClient?.disconnect() } catch (_: Exception) { /* já morto */ }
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
            // Alarme exato exige SCHEDULE_EXACT_ALARM concedida no
            // Android 12+ (targetSdk 34) e o manifest não a pede:
            // setExactAndAllowWhileIdle lançava SecurityException,
            // caía no catch e o reinício pós-Recentes nunca era
            // agendado. Sem a permissão, o inexato que acorda do
            // Doze agenda do mesmo jeito (pode atrasar minutos em
            // aparelho parado; o START_STICKY cobre o resto).
            val triggerAt = SystemClock.elapsedRealtime() + 1_000
            val canExact =
                android.os.Build.VERSION.SDK_INT < 31 ||
                    alarm.canScheduleExactAlarms()
            if (canExact) {
                alarm.setExactAndAllowWhileIdle(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pending
                )
            } else {
                alarm.setAndAllowWhileIdle(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pending
                )
            }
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
        serviceDestroyed = true
        // Desligar interrompe transferência em execução (F-10). O
        // processo morre logo abaixo, então o registro do que foi
        // interrompido é síncrono (logSync): com apply() ele
        // perderia a corrida com o killProcess.
        cancelActiveTransfers("user_shutdown")
        try {
            val active = activeTransferLabel
            if (active != null) {
                ActivityLog.logSync(
                    this,
                    "Transferência interrompida pelo desligamento " +
                        "($active)."
                )
            }
        } catch (_: Exception) { /* o log é acessório */ }
        // Encerra uma sessão de assistência ativa, se houver (o
        // listener tenta avisar o Muse com assist-ended; melhor
        // esforço — o socket fecha logo abaixo).
        try {
            AssistSession.end("user_shutdown")
        } catch (_: Exception) { /* sem sessão ativa */ }
        // Fila de saída limpa com registro (P0-4), antes de fechar
        // o socket e matar o processo: o assist-ended acima teve a
        // descarga imediata como melhor esforço; o resto fica
        // registrado como não entregue. Sem escrever status — o
        // processo morre logo abaixo.
        clearOutboundQueue(
            "shutdown", "Bridge desligado", updateStatus = false
        )
        // Última linha síncrona: o commit grava a lista inteira,
        // inclusive o registro da limpeza acima (apply), antes de
        // o killProcess — sem isso o Histórico perdia justamente
        // o desligamento e o que não foi entregue.
        try {
            ActivityLog.logSync(this, "Bridge desligado pelo usuário.")
        } catch (_: Exception) { /* o log é acessório */ }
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
        // Nenhum reconnect/expiry/reenvio pendente pode reacordar
        // o serviço. O cancelamento explícito do reenvio (P1-3)
        // marca o estado inativo no espelho de diagnóstico antes
        // de os handlers serem limpos de uma vez.
        cancelKeyExchangeRetry(resetCount = true)
        diagServiceRunning = false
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

    /** PendingIntent que abre o app ao tocar em qualquer
     *  notificação. Faltava em TODAS (defeito de 2026-12-13:
     *  tocar na notificação fixa não fazia nada) porque a base
     *  museNotification() nunca chamava setContentIntent.
     *  NEW_TASK + CLEAR_TOP + SINGLE_TOP traz a MainActivity
     *  existente para a frente sem empilhar outra E sem recriá-la:
     *  com launchMode standard, CLEAR_TOP sozinho destrói e recria
     *  a tela (perde aba/estado e repede a permissão de
     *  notificações a cada toque). IMMUTABLE porque o intent não
     *  precisa ser preenchido por ninguém (exigido no Android
     *  12+ de qualquer forma). requestCode 10, distinto das
     *  ações PARAR (0) e Desligar (1). */
    private fun openAppPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this, 10, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun museNotification(
        channelId: String = "bridge_connection"
    ): Notification.Builder {
        val builder = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_muse_notification)
            .setColor(android.graphics.Color.parseColor("#7E57C2"))
            .setContentIntent(openAppPendingIntent())
        if (channelId == "bridge_connection") {
            // Persistente: atualiza a cada status/comando e não
            // pode realertar (som/vibração) a cada atualização nem
            // ser dispensada como aviso avulso. Os avisos do canal
            // bridge_alerts ficam de fora de propósito: cada
            // conexão/upload precisa alertar de novo.
            builder.setOngoing(true)
            builder.setOnlyAlertOnce(true)
        }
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
            ?: "Muse Bridge ativo."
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
        // Espelho de diagnóstico (P1-2): toda escrita de status
        // passa por aqui, então os fatos vivos são republicados
        // junto — o snapshot nunca lê um estado mais velho que o
        // último status que a tela viu.
        diagStatusKey = status
        diagStatusDetail = detail
        diagStatusUpdatedWallMs = System.currentTimeMillis()
        diagServerConnected = serverConnected
        diagMuseOnline = museOnline
        diagChannelReady = crypto.ready
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putString("status", status)
            .putString("detail", detail)
            .putLong("updated_at", diagStatusUpdatedWallMs)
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

    /**
     * Detalhe transitório (upload iniciado/concluído/recusado, erro
     * de comando) sem mentir o estado (P0-4). Antes, esses avisos
     * chamavam setStatus("connected", ...) direto: um upload que
     * terminava com o canal caído fazia a tela dizer "Conectado ao
     * Muse" em verde. Agora a chave é a do estado derivado dos
     * fatos (ConnectionState.derive) e só o detalhe é o aviso —
     * inclusive com o sufixo da fila, se houver mensagem aguardando
     * envio, para o aviso transitório não esconder a fila.
     */
    private fun setTransientDetail(detail: String) {
        val state = BridgeConnectionState.derive(
            serverConnected, museOnline, crypto.ready
        )
        val queued = outboundQueue.size
        val text = if (queued > 0) {
            val noun = if (queued == 1) "mensagem" else "mensagens"
            "$detail • $queued $noun aguardando envio"
        } else {
            detail
        }
        setStatus(state.statusKey, text)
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
                    .setContentText("Assistência remota ativa — PARAR encerra")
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

    private fun connect(force: Boolean = false) {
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
        // [force] (Reconectar manual, revogação, volta da rede)
        // ignora o guarda: quem pede sabe que o socket atual não
        // presta — half-open ainda não declarado pelo watchdog ou
        // preso à rede anterior. O corpo abaixo já fecha o
        // cliente velho com guarda de identidade, cancela o
        // reenvio de troca de chaves e zera o canal (F-13).
        if (serviceDestroyed) return
        if (!force && serverConnected && relayClient != null) return
        if (force) {
            // Fatos da época velha não vazam para a nova: sem
            // isto, museOnline=true residual faria o status
            // dizer "Preparando canal" com socket ainda abrindo.
            serverConnected = false
            museOnline = false
            wasServerConnected = false
            // Revogação passa por aqui com token novo: a fila do
            // pareamento antigo é limpa com registro (P0-4/F-10)
            // e o hash desta instância acompanha.
            checkOutboundQueueToken()
            instanceQueueTokenHash = queueTokenHash
        }
        // Um reconnect agendado não pode matar a conexão nova.
        cancelScheduledReconnect()
        // Fecha o cliente anterior antes de criar o novo: sem isso os
        // sockets órfãos se acumulam (cada connect() criava um
        // RelayClient novo sem fechar o anterior). relayClient é
        // anulado ANTES do disconnect: qualquer callback tardio do
        // cliente velho (onClosed/onFailure/watchdog) falha na
        // guarda de identidade e é ignorado, em vez de derrubar o
        // estado da conexão que está nascendo.
        val previousClient = relayClient
        relayClient = null
        // Abort, não close limpo: o cliente substituído pode ser
        // half-open (é o motivo da troca) e o close(1000) o
        // deixava zumbi esperando um eco que nunca vem.
        try { previousClient?.disconnect(abort = true) } catch (_: Exception) { /* já morto */ }
        // Cancela o reenvio de troca de chaves da época anterior
        // (P1-3): canal novo, contagem nova — o reenvio só volta
        // quando o Muse entrar na sala nesta época. Cobre também
        // o ramo de chave expirada logo abaixo.
        cancelKeyExchangeRetry(resetCount = true)
        // Zera as chaves da época anterior no ato (F-13): o canal
        // substituído não fica com material de chave vivo na memória.
        crypto.discard()
        crypto = CryptoChannel()
        if (PairingStore(this).isExpired()) {
            // Mesma limpeza dos outros caminhos de expiração
            // (P0-4): nada guardado na fila pode sair sob uma
            // chave nova. Um connect() comum (reconnect, manual)
            // NÃO limpa a fila — ela é justamente o que atravessa
            // a queda do socket e sai na reconexão, dentro do TTL.
            // connecting=false: sem isso, um Reconectar durante uma
            // tentativa deixava o flag ligado para sempre e o
            // próximo updateConnectionStatus dizia "Conectando..."
            // com a chave expirada e nenhum socket.
            connecting = false
            clearOutboundQueue("key_expired", "chave expirada")
            setStatus(
                "disconnected",
                "Chave expirada. Revogue o pareamento para gerar uma nova."
            )
            return
        }
        val token = PairingStore(this).token()
        val url = "wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id=$token"
        connecting = true
        setStatus("connecting", "Conectando ao servidor...")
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
                        // A conexão voltou: um reconnect agendado não
                        // pode derrubá-la depois. O backoff NÃO zera
                        // aqui (2026-12-23): hello-ok não é
                        // estabilidade; o reset espera 60 s de
                        // conexão viva (scheduleReconnectBackoffReset)
                        // para flapping não reconectar a cada 5 s
                        // em loop gerando época E2E nova por ciclo.
                        cancelScheduledReconnect()
                        scheduleReconnectBackoffReset(clientRef)
                        connecting = false
                        serverConnected = true
                        if (!wasServerConnected) {
                            ActivityLog.log(this, "Conectado ao servidor.")
                        }
                        wasServerConnected = true
                        updateConnectionStatus()
                    }
                    status.startsWith("disconnected") || status == "closed" -> {
                        // Caiu antes de estabilizar: o reset do
                        // backoff agendado no "connected" não pode
                        // zerar a contagem de um socket morto.
                        cancelReconnectBackoffReset()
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
                                // Nome amigável, sem jargão: as
                                // razões internas do cliente falam
                                // em relay/watchdog/hello/ping; o
                                // Histórico é do usuário.
                                val friendly = when {
                                    "sem confirmação" in masked ->
                                        "servidor não confirmou a conexão"
                                    "watchdog" in masked ||
                                        "half-open" in masked ->
                                        "sem resposta do servidor"
                                    "hello" in masked || "ping" in masked ->
                                        "falha de comunicação com o servidor"
                                    else -> masked.replace("relay", "servidor")
                                }
                                " ($friendly)"
                            }
                            // A fila de saída NÃO é limpa na queda
                            // do socket (P0-4): o Muse continua
                            // esperando do outro lado, e o que
                            // está guardado sai na reconexão,
                            // dentro do TTL. O registro diz quantas
                            // mensagens ficaram aguardando, para a
                            // espera não ser invisível.
                            val queued = outboundQueue.size
                            val queueNote = if (queued > 0) {
                                val noun = if (queued == 1) {
                                    "mensagem aguardando"
                                } else {
                                    "mensagens aguardando"
                                }
                                " $queued $noun envio na fila de saída."
                            } else {
                                ""
                            }
                            ActivityLog.log(
                                this,
                                "Conexão com o servidor perdida$safeDetail. Tentando reconectar...$queueNote"
                            )
                        }
                        wasServerConnected = false
                        connecting = false
                        serverConnected = false
                        museOnline = false
                        // Socket caiu: o reenvio da troca de chaves
                        // para junto (P1-3) — reenviar para um
                        // socket morto só gastaria tentativas. A
                        // contagem fica para o snapshot; quando o
                        // Muse voltar à sala, o reenvio recomeça
                        // do zero na época nova.
                        cancelKeyExchangeRetry(resetCount = false)
                        updateConnectionStatus()
                        scheduleReconnect()
                        // Durante o backoff a tela diz que está
                        // tentando reconectar — não "Aguardando o
                        // Muse" (defeito de 2026-12-13: ciclos de
                        // socket morto se disfarçavam de espera
                        // saudável). O estado continua o derivado
                        // (disconnected) e o sufixo da fila entra
                        // pelo setTransientDetail.
                        setTransientDetail(
                            "Conexão com o servidor perdida. Tentando reconectar..."
                        )
                    }
                    else -> setStatus("connecting", "Conexão: $status")
                }
            },
            onPeer = onPeer@{ online ->
                if (relayClient !== clientRef) return@onPeer
                val wasOnline = museOnline
                museOnline = online
                if (online) {
                    // O countdown da chave começa na primeira conexão do Muse.
                    PairingStore(this).startCountdownIfNeeded()
                    // Aviso a cada conexão = a cada TRANSIÇÃO para
                    // online. Peer-online duplicado no mesmo socket
                    // não é conexão nova e não pode realertar com
                    // importância alta (a troca de chaves abaixo
                    // continua, é idempotente).
                    if (!wasOnline) {
                        ActivityLog.log(this, "Muse conectou.")
                        notifyConnection("O Muse conectou ao app.")
                        AssistSession.recordMuseConnected()
                    }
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
                    // Muse saiu da sala: é um dos dois fins
                    // legítimos do reenvio com backoff (P1-3) — o
                    // outro é o canal completar. A contagem fica
                    // para o snapshot mostrar quantas tentativas
                    // houve antes de ele sair.
                    cancelKeyExchangeRetry(resetCount = false)
                    // O Muse saiu da sala: a fila é limpa com
                    // registro (P0-4). Resultado guardado não vai
                    // para um processo Muse novo que entre depois
                    // como se fosse resposta ao que ele pediu — ele
                    // nem sabe que o comando existiu. (Se uma
                    // descarga estiver em andamento neste instante,
                    // o que já entrou no socket não tem volta; a
                    // limpeza cobre o que ainda está na fila.)
                    clearOutboundQueue("peer_offline", "Muse desconectou")
                    ActivityLog.log(this, "Muse desconectou.")
                }
                updateConnectionStatus()
            },
            watchId = WatchId.get(this),
            // Só o booleano vai ao Worker (hello/ping); objetivo e
            // id da sessão ficam no canal E2E. Ver RelayClient.
            assistActive = { AssistSession.isActive }
        )
        clientRef = client
        relayClient = client
        try {
            client.connect()
        } catch (_: Exception) {
            // Falha síncrona ao abrir o socket não pode derrubar o
            // serviço nem deixar connecting preso: trata como
            // queda e o backoff tenta de novo.
            if (relayClient === client) relayClient = null
            connecting = false
            serverConnected = false
            museOnline = false
            updateConnectionStatus()
            scheduleReconnect()
        }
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
    // Tentativa de conexão em curso (P0-4): o derive() não tem
    // estado "connecting" (ele deriva de fatos, e "tentando" é um
    // fato do momento), mas sem este flag um enqueue durante a
    // tentativa sobrescrevia "Conectando ao Muse..." por
    // "Desconectado" até o callback do socket corrigir. Ligado no
    // connect(), desligado nos callbacks connected/disconnected.
    @Volatile
    private var connecting = false
    // Hash do token desta instância (P0-4), capturado no onCreate.
    // Se o pareamento for revogado, a instância nova atualiza o
    // queueTokenHash estático; uma thread desta instância antiga
    // ainda executando um comando do pareamento anterior é
    // recusada ao enfileirar o resultado, porque o hash dela não
    // confere mais com o da fila.
    @Volatile
    private var instanceQueueTokenHash: String? = null

    /**
     * Status honesto (P0-4): o estado é derivado dos três fatos
     * (socket, Muse na sala, canal pronto) pela política pura de
     * ConnectionState.kt, e o detalhe carrega o tamanho da fila de
     * saída. "Conectado ao Muse" só sai no estado READY — Muse na
     * sala com o canal ainda não pronto é "Preparando canal
     * seguro...", não "conectado". Chamado em toda mudança de fato
     * ou de tamanho da fila: conexão/queda do socket, peer
     * online/offline, conclusão do canal, enqueue, descarga,
     * expiração e limpeza da fila.
     */
    private fun updateConnectionStatus() {
        if (connecting && !serverConnected) {
            val queued = outboundQueue.size
            val suffix = if (queued > 0) {
                val noun = if (queued == 1) "mensagem" else "mensagens"
                " • $queued $noun aguardando envio"
            } else {
                ""
            }
            setStatus("connecting", "Conectando ao servidor...$suffix")
            return
        }
        val state = BridgeConnectionState.derive(
            serverConnected, museOnline, crypto.ready
        )
        // Detalhe com fila + reenvio (P1-3): no canal pendente a
        // tela diz que a troca de chaves está sendo reenviada
        // automaticamente e em que tentativa vai, em vez de um
        // "Preparando..." sem sinal de vida.
        val (retryAttempt, retryActive, nextDelayMs) =
            keyExchangeRetrySnapshot()
        setStatus(
            state.statusKey,
            BridgeConnectionState.detail(
                state, outboundQueue.size,
                retryAttempt, retryActive, nextDelayMs
            )
        )
    }

    private fun scheduleReconnect() {
        if (serviceDestroyed) return
        // Sob o lock: main (onLost) e OkHttp (onStatus) podem
        // agendar ao mesmo tempo; sem serializar, sobravam dois
        // runnables pendentes e um órfão derrubava a conexão nova.
        synchronized(reconnectLock) {
            reconnectAttempt++
            val delayMs = minOf(30_000L, 5_000L * reconnectAttempt)
            // Guardado para cancelar se uma conexão nova voltar
            // antes (um reconnect velho não pode derrubar a
            // conexão nova). Cancela o anterior: dois desconectes
            // seguidos não podem deixar dois reconnects pendentes.
            reconnectRunnable?.let { handler.removeCallbacks(it) }
            val runnable = Runnable { connect() }
            reconnectRunnable = runnable
            handler.postDelayed(runnable, delayMs)
        }
    }

    /** Reenvio da troca de chaves E2E com backoff, sem desistência
     *  enquanto o Muse estiver na sala (P1-3, política em
     *  KeyExchangeRetryPolicy.kt). Se o Muse não responder à
     *  primeira troca (blob perdido, cliente ocupado, rede
     *  trocando), o canal nunca completa e nada sai — foi o
     *  assist-start perdido de 2026-12-09 (hoje a fila de saída
     *  segura o que pode esperar e o resto falha com registro,
     *  P0-4, mas sem canal nada é entregue). O cliente Python
     *  responde a cada troca que recebe e reenvia a própria no
     *  re-handshake, então reenviar converge sem mudar o
     *  protocolo (sem flag day): a mensagem reenviada é a mesma
     *  troca de chaves de sempre, com a mesma chave pública desta
     *  época.
     *
     *  Antes eram 3 tentativas em 15 s e depois só o Reconectar
     *  manual recuperava. Agora: 5 s, 5 s, 10 s, 20 s, teto de
     *  30 s, até o canal completar ou o Muse sair da sala. A
     *  fila de saída pode expirar no caminho (TTL 30 s/120 s) —
     *  decisão consciente do P0-4, registrada na expiração; o
     *  reenvio continua porque o canal ainda precisa voltar para
     *  os comandos seguintes.
     *
     *  Cancelado (cancelKeyExchangeRetry) quando: o canal
     *  completa, o Muse sai da sala, o socket cai, um novo
     *  connect() começa, a chave expira (checker, handleCommand
     *  ou connect expirado), o pareamento é revogado (hash da
     *  fila muda ou a instância é destruída no stop+start) e no
     *  desligar/onDestroy. Nenhum cancelamento deixa a tela em
     *  "Preparando canal seguro..." sem reenvio atrás: ou o
     *  estado derivado muda, ou o detalhe pede Reconectar
     *  (ConnectionState.detail). */
    private fun scheduleKeyExchangeRetry() {
        if (serviceDestroyed) return
        // Canal já pronto (peer-online duplicado): nada a reenviar;
        // agendar deixaria o snapshot dizendo "reenvio ativo" com
        // o canal estabelecido até o primeiro tick.
        if (crypto.ready) {
            cancelKeyExchangeRetry(resetCount = true)
            return
        }
        synchronized(keyExchangeLock) {
            keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
            keyExchangeGeneration++
            val generation = keyExchangeGeneration
            keyExchangeRetryCount = 0
            keyExchangeRetryActive = true
            keyExchangeNextDelayMs =
                KeyExchangeRetryPolicy.delayBeforeRetryMs(1)
            val retry = object : Runnable {
                override fun run() {
                    // Decide sob o lock, age fora dele: envio, log
                    // e status nunca seguram o lock (eles podem
                    // chamar de volta para cá via callbacks).
                    // -2 = geração velha (não faz nada); -1 = os
                    // fatos mudaram (para e republica o status);
                    // >= 1 = número desta tentativa.
                    val attempt: Int = synchronized(keyExchangeLock) {
                        if (generation != keyExchangeGeneration ||
                            !keyExchangeRetryActive
                        ) {
                            -2
                        } else if (!museOnline || !serverConnected ||
                            crypto.ready
                        ) {
                            // Os fatos mudaram sem passar por um
                            // cancelamento explícito (ex.: canal
                            // completou por outro caminho): o
                            // reenvio para e o status derivado diz
                            // o estado real.
                            keyExchangeRetryActive = false
                            keyExchangeRetryRunnable = null
                            publishRetryDiagnosticLocked()
                            -1
                        } else {
                            keyExchangeRetryCount++
                            keyExchangeNextDelayMs =
                                KeyExchangeRetryPolicy.delayBeforeRetryMs(
                                    keyExchangeRetryCount + 1
                                )
                            publishRetryDiagnosticLocked()
                            keyExchangeRetryCount
                        }
                    }
                    if (attempt == -2) return
                    if (attempt < 0) {
                        updateConnectionStatus()
                        return
                    }
                    val sent = try {
                        sendPlainBlobJson(
                            crypto.keyExchangeMessage(
                                PairingStore(this@RelayService).token()
                            )
                        )
                    } catch (_: Exception) {
                        false
                    }
                    if (KeyExchangeRetryPolicy.shouldLogRetry(attempt)) {
                        ActivityLog.log(
                            this@RelayService,
                            if (sent) {
                                "Troca de chaves sem resposta; " +
                                    "reenviando (tentativa $attempt)."
                            } else {
                                "Troca de chaves sem resposta e o " +
                                    "reenvio não saiu (conexão " +
                                    "indisponível); tentando de novo " +
                                    "(tentativa $attempt)."
                            }
                        )
                    }
                    // Reagenda só se a época continua a mesma: um
                    // cancelamento durante o envio (canal
                    // completou, Muse saiu) incrementou a geração
                    // e este runnable não pode ressuscitar. Um
                    // reenvio que saiu a mais nessa corrida é
                    // inofensivo: mesma chave pública, o Muse
                    // responde e os dois lados completam de novo
                    // com as mesmas chaves derivadas.
                    var rescheduled = false
                    synchronized(keyExchangeLock) {
                        if (generation == keyExchangeGeneration &&
                            keyExchangeRetryActive && museOnline &&
                            serverConnected && !crypto.ready
                        ) {
                            keyExchangeRetryRunnable = this
                            handler.postDelayed(
                                this, keyExchangeNextDelayMs
                            )
                            rescheduled = true
                        } else if (generation == keyExchangeGeneration) {
                            keyExchangeRetryActive = false
                            keyExchangeRetryRunnable = null
                            publishRetryDiagnosticLocked()
                        }
                    }
                    if (rescheduled) updateConnectionStatus()
                }
            }
            keyExchangeRetryRunnable = retry
            handler.postDelayed(retry, keyExchangeNextDelayMs)
            publishRetryDiagnosticLocked()
        }
    }

    /** Cancela o reenvio da troca de chaves (P1-3). Incrementa a
     *  geração para um runnable já em execução não se reagendar,
     *  remove o post pendente e marca inativo no espelho de
     *  diagnóstico. [resetCount] zera a contagem quando a época
     *  morre de vez (novo connect, expiração, revogação,
     *  desligar); quando o Muse só saiu da sala ou o socket caiu,
     *  a contagem fica para o snapshot mostrar quantas tentativas
     *  houve. Seguro de qualquer thread. */
    private fun cancelKeyExchangeRetry(resetCount: Boolean) {
        synchronized(keyExchangeLock) {
            keyExchangeGeneration++
            keyExchangeRetryRunnable?.let { handler.removeCallbacks(it) }
            keyExchangeRetryRunnable = null
            keyExchangeRetryActive = false
            if (resetCount) keyExchangeRetryCount = 0
            publishRetryDiagnosticLocked()
        }
    }

    /** (tentativa, ativo, próximo intervalo) sob o lock, para o
     *  detalhe do status não ler campos no meio de uma transição. */
    private fun keyExchangeRetrySnapshot(): Triple<Int, Boolean, Long> =
        synchronized(keyExchangeLock) {
            Triple(
                keyExchangeRetryCount,
                keyExchangeRetryActive,
                keyExchangeNextDelayMs
            )
        }

    /** Publica o estado do reenvio no espelho de diagnóstico.
     *  Chamado sempre com keyExchangeLock segurado (daí o nome):
     *  só escreve @Volatile, nunca chama para fora. */
    private fun publishRetryDiagnosticLocked() {
        diagRetryActive = keyExchangeRetryActive
        diagRetryAttempt = keyExchangeRetryCount
        diagRetryNextDelayMs = keyExchangeNextDelayMs
    }

    /** Aviso de conexão do Muse (requisito do Jonathas: toda
     *  conexão avisa). Canal de avisos (importância alta) para
     *  ser percebido; tocar abre o app (contentIntent da base)
     *  e dispensa o aviso (autoCancel). Chamado no peer-online,
     *  ou seja, a cada entrada do Muse na sala — inclusive
     *  quando o próprio telefone reconecta com o Muse já lá,
     *  que também é uma conexão nova de verdade. Se a permissão
     *  POST_NOTIFICATIONS estiver negada, o sistema descarta em
     *  silêncio e a tela inicial diz isso (MainActivity). */
    private fun notifyConnection(text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            1,
            museNotification("bridge_alerts")
                .setContentTitle("Muse Bridge")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    /** Avisa quando um upload ao Drive termina (ou falha), para o
     *  usuário não precisar ficar olhando o app. ID 3, próprio:
     *  antes era 2, o MESMO da notificação persistente do
     *  serviço — o aviso de upload substituía a fixa (e o
     *  próximo setStatus substituía o aviso), e dispensar o
     *  aviso podia levar a persistente junto. */
    private fun notifyUpload(title: String, text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            3,
            museNotification("bridge_alerts")
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    /** Devolutiva da sessão (assist_feedback, regra de
     *  2026-12-20): "O app tem que receber uma notificação e
     *  limpar o caixa de pedido". Canal bridge_alerts (importância
     *  alta, como conexão/upload), ID 7 próprio para não
     *  substituir a persistente (2) nem os avisos (1/3), texto
     *  completo em BigText (a mensagem é curta, mas a linha
     *  única cortaria o fim), autoCancel e toque abre o app já
     *  na aba Ajuda (extra open_tab; MainActivity trata em
     *  onCreate/onNewIntent). O conteúdo é só a mensagem que o
     *  próprio Muse escreveu para o Jonathas — nada de objetivo,
     *  session_id ou dado da tela. POST_NOTIFICATIONS negada: o
     *  sistema descarta em silêncio e a devolutiva continua na
     *  aba Ajuda (cartão/detalhe), como nos demais avisos. */
    private fun notifyFeedback(title: String, message: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_tab", "ajuda")
        }
        val pending = PendingIntent.getActivity(
            this, 11, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            7,
            museNotification("bridge_alerts")
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
        )
    }

    private fun onRelayBlob(base64Data: String) {
        // Limite de blob: 1 MB decodificado (V-J). O base64 tem ~4/3
        // do tamanho decodificado; 1.400.000 caracteres cobrem 1 MB.
        // Blob inválido em inundação não gera linha por blob
        // (F-08): primeiro da janela registra, o resto conta e
        // vira resumo com contador (reportRepeatedEvent).
        if (base64Data.length > 1_400_000) {
            reportRepeatedEvent(
                "blob_oversize",
                "chars=${base64Data.length}",
                "Mensagem ignorada: maior que 1 MB."
            )
            return
        }
        val envelope = try {
            CryptoChannel.b64decode(base64Data)
        } catch (_: Exception) {
            reportRepeatedEvent(
                "blob_bad_base64", "",
                "Mensagem ignorada: formato ilegível."
            )
            return
        }
        // Troca de chaves: o único blob em texto. Qualquer outro blob
        // em texto (protocolo antigo, sem E2E) é recusado — a Fase 0 é
        // flag day: app e scripts mudam juntos para o protocolo v2.
        val asText = String(envelope, Charsets.UTF_8)
        // Parse separado do tratamento: exceção DEPOIS de tratar a
        // troca de chaves (descarga, instruções, registro) não pode
        // cair no decrypt abaixo e virar "decrypt_failed" falso.
        val obj = try {
            org.json.JSONObject(asText)
        } catch (_: Exception) {
            null
        }
        if (obj != null && obj.optString("type") == "key-exchange") {
            try {
                // Re-handshake (F-03): época nova deriva chaves
                // novas e só então os contadores zeram; reenvio da
                // época vigente é no-op idempotente (não zera nada)
                // e época antiga capturada é recusada. Ver
                // CryptoChannel (protocolo v3 com legado v2
                // explícito para a transição da build #194).
                val wasReady = crypto.ready
                if (crypto.completeKeyExchange(
                        obj,
                        PairingStore(this).token(),
                        SystemClock.elapsedRealtime(),
                        System.currentTimeMillis()
                    )
                ) {
                    if (wasReady) {
                        // Registro agregado (F-08): troca de chaves
                        // repetida (replay ou reconexão em rajada)
                        // não inunda auditoria/Histórico; o efeito
                        // (canal, descarga, instruções) acontece
                        // sempre, só o registro é resumido.
                        reportRepeatedEvent(
                            "e2e_rehandshake", "",
                            "Canal seguro renovado com o Muse."
                        )
                    }
                    // Canal completo é um dos fins legítimos do
                    // reenvio com backoff (P1-3). O instante da
                    // conclusão vai para o espelho de diagnóstico
                    // (P1-2): "última troca de chaves completa"
                    // sem tocar na criptografia.
                    cancelKeyExchangeRetry(resetCount = true)
                    diagLastKeyExchangeWallMs = crypto.lastCompletedWallMs
                        .takeIf { it > 0 }
                    reportRepeatedEvent(
                        "e2e_established",
                        // Legado v2 explícito (transição #194):
                        // nunca silencioso, para o diagnóstico não
                        // fingir o protocolo novo (F-03).
                        if (crypto.negotiatedVersion == 2) {
                            "protocolo legado v2 (par antigo)"
                        } else {
                            "protocolo v3"
                        },
                        "Canal seguro estabelecido com o Muse."
                    )
                    if (crypto.lastCompleteWasDuplicate) {
                        // Reenvio da época vigente (retry/replay da
                        // troca): canal e contadores intactos; não
                        // descarrega fila nem reenvia instruções de
                        // novo (amplificação sem ganho).
                        updateConnectionStatus()
                        return
                    }
                    // Descarga da fila ANTES das instruções (P0-4):
                    // um assist-ended ou resultado guardado durante
                    // a queda sai antes de instructions/device-info
                    // e de um eventual assist-start novo, na ordem
                    // em que os fatos aconteceram. Vale também para
                    // o re-handshake (wasReady): os contadores
                    // zeraram, e a fila em texto puro é cifrada com
                    // o seq da época nova. O retry de troca de
                    // chaves converge por este mesmo caminho, então
                    // a descarga espera o retry também. A guarda
                    // única de tryFlushOutbound faz conclusão
                    // duplicada (retry + re-handshake) não entregar
                    // nada duas vezes.
                    tryFlushOutbound()
                    updateConnectionStatus()
                    sendMuseInstructions()
                } else {
                    reportRepeatedEvent(
                        "key_exchange_rejected",
                        // Motivo real (hmac/downgrade/replay_epoch/
                        // papel…), não "hmac inválido" genérico:
                        // diagnóstico falso esconde ataque (F-03).
                        crypto.lastRejectReason ?: "recusada",
                        "Tentativa de conexão recusada: sem a chave certa."
                    )
                }
            } catch (_: Exception) {
                // Troca de chaves já tratada (ou recusada) acima;
                // falha acessória de registro/descarga não vira
                // decrypt_failed nem derruba a thread do socket.
            }
            return
        }
        val inner = crypto.decrypt(envelope)
        if (inner == null) {
            reportRepeatedEvent(
                "decrypt_failed", "",
                "Mensagem ignorada: não passou na verificação " +
                    "de segurança."
            )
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
                    val index = obj.optInt("index", -1)
                    val ackTransferId =
                        obj.optString("transfer_id").ifEmpty { null }
                    // Ack sem transfer_id continua aceito (cliente
                    // antigo), mas só para bloco já enviado desta
                    // transferência e dentro da faixa: ack
                    // espúrio/atrasado não declara bloco recebido.
                    val valid = index in 0 until activeSendTotalChunks &&
                        index in activeSentIndices &&
                        (ackTransferId == null ||
                            ackTransferId == activeSendId)
                    if (valid) ackedIndices.add(index)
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
                put("version", 14)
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
                // Identidade do aparelho (2026-12-21): o Muse
                // adapta o caminho guiado ao modelo/HyperOS e
                // sabe se pode tocar (acessibilidade) ou só guiar.
                put("device_manufacturer", android.os.Build.MANUFACTURER)
                put("device_model", android.os.Build.MODEL)
                put("android_version", android.os.Build.VERSION.RELEASE)
                put("android_sdk", android.os.Build.VERSION.SDK_INT)
                put("accessibility_enabled", AssistBridge.isAlive())
            })
            ActivityLog.log(this, "Instruções enviadas ao Muse.")
            // Se uma sessão já estava ativa quando o canal E2E ficou
            // pronto (o usuário começou antes do Muse conectar), o
            // assist-start do onSessionStarted não saiu (DEFERRED_
            // RESEND na fila de saída, P0-4: registrado, não
            // enfileirado); reenvia agora para o Muse conhecer a
            // sessão (session_id + goal) e poder assinar comandos.
            if (AssistSession.isActive && !AssistSession.isAcked) {
                AssistSession.recordMuseConnected()
                sendAssistStart()
                startAssistTransparencyTicker()
            }
            if (AssistSession.isActive) {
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

    /**
     * Envia um JSON pelo canal E2E (envelope v2 cifrado), ou guarda
     * na fila de saída até o canal voltar (P0-4). Nada sai em texto
     * depois do handshake, e nada some em silêncio: ou a mensagem é
     * entregue ao transporte, ou espera na fila com TTL, ou a falha
     * é registrada no audit e no Histórico. Antes, canal não pronto
     * descartava a mensagem (foi o assist-start perdido de
     * 2026-12-09) e cliente null/send() false descartava sem rastro
     * nenhum.
     *
     * Devolve true se a mensagem foi enviada ou enfileirada (quem
     * chama pode seguir como se ela fosse chegar, dentro do TTL) e
     * false se não foi entregue nem guardada — sempre com registro.
     * O sendFile usa o false do send-chunk para abortar a
     * transferência em vez de girar no loop de ack para sempre.
     *
     * O destino depende da classificação por cmd (OutboundQueue):
     * QUEUE/SUPERSEDE enfileiram em texto puro e tentam descarregar
     * já (com o canal pronto, a descarga é imediata e a fila é só
     * um desvio de microssegundos); REGENERABLE/DEFERRED_RESEND/
     * NEVER_QUEUE tentam envio direto e, se não der, falham com
     * registro próprio — enfileirar qualquer um deles duplicaria
     * dado regenerado, duplicaria o assist-start ou quebraria o
     * fluxo de chunks com ack.
     */
    private fun sendBlobJson(obj: org.json.JSONObject): Boolean {
        val cmd = obj.optString("cmd")
        val text = obj.toString()
        when (OutboundQueue.classify(cmd)) {
            OutboundKind.QUEUE, OutboundKind.SUPERSEDE -> {
                checkOutboundQueueToken()
                if (instanceQueueTokenHash != queueTokenHash) {
                    // Instância antiga executando comando do
                    // pareamento anterior: o resultado não entra na
                    // fila do pareamento novo.
                    audit("send_queue_rejected", "cmd=${safeCmd(cmd)} reason=pairing_changed")
                    registerUndelivered(this, 1, "pairing_changed")
                    ActivityLog.log(
                        this,
                        "Mensagem não entregue: o pareamento foi revogado (${safeCmd(cmd)})."
                    )
                    return false
                }
                val result = outboundQueue.offer(
                    text = text,
                    cmd = cmd,
                    name = obj.optString("name").ifEmpty { null },
                    nowMs = SystemClock.elapsedRealtime()
                )
                if (result.expired.isNotEmpty()) {
                    registerExpiredOutbound(result.expired)
                }
                if (result.superseded.isNotEmpty()) {
                    supersededProgressCount.addAndGet(result.superseded.size)
                }
                if (!result.accepted) {
                    // Fila cheia ou entrada grande demais: a nova é
                    // rejeitada e as antigas ficam — nunca o
                    // contrário em silêncio.
                    audit(
                        "send_queue_rejected",
                        "cmd=${safeCmd(cmd)} reason=${result.rejectReason}"
                    )
                    registerUndelivered(
                        this, 1, result.rejectReason ?: "queue_rejected"
                    )
                    ActivityLog.log(
                        this,
                        if (result.rejectReason == "entry_too_large") {
                            "Mensagem não entregue: grande demais para a fila de saída ($cmd)."
                        } else {
                            "Mensagem não entregue: fila de saída cheia ($cmd)."
                        }
                    )
                    updateConnectionStatus()
                    return false
                }
                scheduleOutboundSweep()
                updateConnectionStatus()
                tryFlushOutbound()
                return true
            }
            OutboundKind.REGENERABLE,
            OutboundKind.DEFERRED_RESEND,
            OutboundKind.NEVER_QUEUE -> {
                if (trySendDirect(text)) return true
                val kind = OutboundQueue.classify(cmd)
                audit(
                    when (kind) {
                        OutboundKind.REGENERABLE -> "send_dropped_regenerable"
                        OutboundKind.DEFERRED_RESEND -> "send_deferred"
                        else -> "send_failed_no_queue"
                    },
                    "cmd=${safeCmd(cmd)}"
                )
                // Só o chunk conta como não entregue (P1-2):
                // regenerável/adiado volta na conclusão do canal,
                // não é perda.
                if (kind == OutboundKind.NEVER_QUEUE) {
                    registerUndelivered(this, 1, "send_failed_no_queue")
                }
                ActivityLog.log(
                    this,
                    when (kind) {
                        OutboundKind.REGENERABLE ->
                            "Mensagem não enviada agora ($cmd): ela é regenerada quando o canal completar."
                        OutboundKind.DEFERRED_RESEND ->
                            "Assistência iniciada com o canal ainda não pronto; o aviso ao Muse sai quando o canal completar."
                        else ->
                            "Parte do arquivo não enviada: conexão indisponível; a transferência será interrompida."
                    }
                )
                return false
            }
        }
    }

    /**
     * Envio direto, sem fila: cifra com o canal da época atual e
     * entrega ao transporte. False se o canal não está pronto, se
     * não há cliente, se a cifra falhar ou se o send() do socket
     * recusar — todos os caminhos que antes descartavam em
     * silêncio. Uma exceção da cifra depois de o seq avançar deixa
     * um buraco na sequência, o que o anti-replay do outro lado
     * aceita (ele rejeita seq <= último visto, não exige seq
     * contíguo); a mensagem em si é responsabilidade de quem
     * chamou registrar.
     */
    /** encrypt() devolveu null com o canal pronto e vigente: não
     *  é "canal trocado", é teto da época (seq/hashes de envelope,
     *  CryptoChannel). Sem registro, a fila reenfileirava para
     *  sempre em silêncio. Registra agregado e pede troca de
     *  chaves nova — a resposta do Muse abre época nova e a
     *  descarga da fila acontece na conclusão. */
    private fun requestRehandshakeIfCap(channel: CryptoChannel) {
        if (!channel.ready || channel !== crypto ||
            !serverConnected || !museOnline
        ) {
            return
        }
        val first = reportRepeatedEvent(
            "encrypt_cap",
            "",
            "Canal seguro no limite de mensagens; " +
                "renovando a troca de chaves com o Muse."
        )
        if (first) {
            sendPlainBlobJson(
                channel.keyExchangeMessage(PairingStore(this).token())
            )
        }
    }

    private fun trySendDirect(text: String): Boolean {
        val channel = crypto
        val client = relayClient ?: return false
        // Sem Muse na sala o relay descarta o blob em silêncio:
        // falhar aqui faz o chamador registrar/adiar, em vez de o
        // send() aceitar e a mensagem sumir no relay.
        if (!channel.ready || !serverConnected || !museOnline) {
            return false
        }
        // Cifrar+enviar sob o mesmo lock: ordem de seq = ordem no
        // socket (ver sendLock).
        var encryptNull = false
        val sent = synchronized(sendLock) {
            val envelope = try {
                channel.encrypt(text)
            } catch (_: Exception) {
                null
            }
            if (envelope == null) {
                encryptNull = true
                return@synchronized false
            }
            try {
                client.sendBlob(CryptoChannel.b64encode(envelope))
            } catch (_: Exception) {
                false
            }
        }
        if (encryptNull) requestRehandshakeIfCap(channel)
        return sent
    }

    /**
     * Descarrega a fila de saída, na ordem, cifrando cada entrada
     * com as chaves e o seq da época atual — é aqui que o texto
     * puro guardado vira envelope, então um re-handshake no meio da
     * espera não invalida nada do que estava guardado.
     *
     * Guarda única por CAS: conclusão do canal, retry, re-handshake
     * e enqueue podem pedir descarga ao mesmo tempo, de threads
     * diferentes; só um descarrega. Quem perde o CAS retorna sem
     * fazer nada — seguro porque quem ganhou drena a fila inteira
     * e, ao liberar a guarda, reverifica: se algo entrou durante a
     * descarga (o enqueue dessa entrada tentou descarregar e
     * perdeu o CAS), descarrega de novo. A corrida fecha dos dois
     * lados: ou a reverificação enxerga a entrada nova, ou o
     * enqueue enxerga a guarda livre e descarrega ele mesmo.
     * Conclusão duplicada do canal, portanto, não entrega nada
     * duas vezes: a segunda descarga encontra a fila vazia (ou
     * perde o CAS para a primeira).
     *
     * A reverificação só repete quando a descarga anterior drenou
     * a fila (poll devolveu null com o canal pronto). Se ela parou
     * por falha de transporte ou canal caído, repetir na hora só
     * martelaria um socket morto; a próxima tentativa vem do
     * próximo gatilho (enqueue, conclusão do canal ou a varredura
     * de 15 s).
     *
     * Falha no meio: a entrada volta para a cabeça da fila (ordem
     * preservada) e a descarga para — as seguintes não podem passar
     * na frente dela. O registro da falha é por episódio
     * (flushFailureLogged), não por tentativa. Entrada vencida
     * encontrada na descarga é registrada e pulada; as demais
     * continuam. Entrega de rotina (canal pronto, espera de
     * microssegundos) não gera registro de descarga — ver
     * OUTBOUND_FLUSH_LOG_MIN_WAIT_MS.
     *
     * Nunca lança para quem chamou: a conclusão do canal chama a
     * descarga antes de sendMuseInstructions, e uma exceção aqui
     * não pode pular as instruções. Por isso cifra e send têm
     * try/catch próprios e a guarda é liberada em finally.
     */
    private fun tryFlushOutbound() {
        var delivered = 0
        var longestWaitMs = 0L
        val expired = mutableListOf<OutboundQueue.Entry>()
        var failureReason: String? = null
        // Entrada retirada da fila e alcançada por uma limpeza
        // (peer-offline/expiração/revogação/Desligar) no meio da
        // descarga: não é entregue nem devolvida à cabeça — a
        // limpeza não a contou (ela já estava fora da fila), então
        // o não-entregue é registrado aqui.
        fun dropClearedInflight(entry: OutboundQueue.Entry) {
            audit(
                "send_queue_cleared_inflight",
                "cmd=${safeCmd(entry.cmd)}"
            )
            registerUndelivered(this, 1, "queue_cleared_inflight")
        }
        while (true) {
            if (!flushingOutbound.compareAndSet(false, true)) return
            var drained = false
            try {
                while (true) {
                    val channel = crypto
                    val client = relayClient
                    // Sem Muse na sala, o relay descarta o blob
                    // (não há outro lado): descarregar agora seria
                    // o descarte silencioso de volta. A fila espera
                    // peer-online + conclusão do canal.
                    if (!channel.ready || client == null ||
                        !serverConnected || !museOnline
                    ) break
                    val generation = outboundClearGeneration.get()
                    val entry = outboundQueue.poll()
                    if (entry == null) {
                        drained = true
                        break
                    }
                    if (generation != outboundClearGeneration.get()) {
                        dropClearedInflight(entry)
                        continue
                    }
                    val nowMs = SystemClock.elapsedRealtime()
                    if (entry.isExpired(nowMs)) {
                        expired.add(entry)
                        continue
                    }
                    // Cifrar+enviar sob o sendLock: ordem de seq
                    // = ordem no socket, também contra envio
                    // direto de outra thread (ver sendLock).
                    var encryptThrew = false
                    var envelopeNull = false
                    var sent = false
                    synchronized(sendLock) {
                        val envelope = try {
                            channel.encrypt(entry.text)
                        } catch (_: Exception) {
                            encryptThrew = true
                            null
                        }
                        if (envelope == null) {
                            envelopeNull = true
                        } else if (generation ==
                            outboundClearGeneration.get()
                        ) {
                            sent = try {
                                client.sendBlob(
                                    CryptoChannel.b64encode(envelope)
                                )
                            } catch (_: Exception) {
                                false
                            }
                        }
                    }
                    if (encryptThrew) {
                        // Cifra lançou (não deveria): a entrada volta
                        // para a cabeça e a falha é registrada como
                        // episódio, igual à de transporte. O seq pode
                        // ter avançado; buraco de seq é aceito pelo
                        // outro lado (ver trySendDirect).
                        if (generation != outboundClearGeneration.get()) {
                            dropClearedInflight(entry)
                        } else {
                            outboundQueue.requeueHead(entry)?.let {
                                supersededProgressCount.incrementAndGet()
                            }
                        }
                        failureReason = "encrypt_error"
                        break
                    }
                    if (envelopeNull) {
                        if (generation != outboundClearGeneration.get()) {
                            dropClearedInflight(entry)
                        } else {
                            outboundQueue.requeueHead(entry)?.let {
                                supersededProgressCount.incrementAndGet()
                            }
                            // Canal pronto e vigente + encrypt null
                            // = teto da época, não "canal trocado":
                            // registra e pede época nova em vez de
                            // reenfileirar em silêncio para sempre.
                            requestRehandshakeIfCap(channel)
                        }
                        break
                    }
                    if (!sent) {
                        if (generation != outboundClearGeneration.get()) {
                            // Limpeza venceu enquanto cifrava/enviava:
                            // não entrega nem devolve o que ela
                            // mandou descartar.
                            dropClearedInflight(entry)
                            continue
                        }
                        // Transporte recusou (socket morrendo/fechado
                        // ou fila do OkHttp cheia): volta para a
                        // cabeça, ordem preservada, e para aqui.
                        outboundQueue.requeueHead(entry)?.let {
                            supersededProgressCount.incrementAndGet()
                        }
                        failureReason = "transport"
                        break
                    }
                    delivered++
                    val waitedMs = nowMs - entry.enqueuedAtMs
                    if (waitedMs > longestWaitMs) longestWaitMs = waitedMs
                }
            } finally {
                flushingOutbound.set(false)
            }
            if (!drained) break
            if (outboundQueue.size == 0 || !crypto.ready ||
                relayClient == null || !serverConnected || !museOnline
            ) {
                break
            }
            // Entrou mensagem durante a descarga e o canal segue
            // pronto: descarrega de novo (ver o cabeçalho).
        }
        // Registro é acessório diante da entrega: se o audit ou o
        // Histórico lançarem, a exceção não pode subir para a
        // conclusão do canal e pular o sendMuseInstructions (ver o
        // cabeçalho). Não há como registrar a falha do registro.
        try {
            registerFlushOutcome(
                delivered, longestWaitMs, expired, failureReason
            )
        } catch (_: Exception) { /* registro é acessório */ }
        // Se sobrou fila (falha, canal caído, entrada devolvida à
        // cabeça), a varredura precisa estar agendada para expirar
        // e tentar de novo — a varredura anterior pode ter rodado
        // com a fila momentaneamente vazia durante esta descarga.
        if (outboundQueue.size > 0) scheduleOutboundSweep()
        try {
            updateConnectionStatus()
        } catch (_: Exception) { /* status é acessório aqui */ }
    }

    /** Registro do resultado de uma descarga: expiradas, entregues
     *  e falha (por episódio). Separado de tryFlushOutbound para a
     *  exceção de registro ficar contida num try/catch só. */
    private fun registerFlushOutcome(
        delivered: Int,
        longestWaitMs: Long,
        expired: List<OutboundQueue.Entry>,
        failureReason: String?
    ) {
        if (expired.isNotEmpty()) registerExpiredOutbound(expired)
        if (delivered > 0) {
            // Só registra a descarga se algo esperou de verdade
            // (ver OUTBOUND_FLUSH_LOG_MIN_WAIT_MS); o episódio de
            // falha e a contagem de substituídos zeram de qualquer
            // forma, porque a fila voltou a andar.
            if (longestWaitMs >= OUTBOUND_FLUSH_LOG_MIN_WAIT_MS) {
                val noun = if (delivered == 1) {
                    "mensagem entregue"
                } else {
                    "mensagens entregues"
                }
                ActivityLog.log(
                    this,
                    "Fila de saída: $delivered $noun ao Muse."
                )
                audit("send_queue_flushed", "count=$delivered")
            }
            flushFailureLogged.set(false)
            auditSupersededProgress()
        } else if (outboundQueue.size == 0) {
            flushFailureLogged.set(false)
            auditSupersededProgress()
        }
        if (failureReason != null &&
            flushFailureLogged.compareAndSet(false, true)
        ) {
            audit("send_flush_failed", "reason=$failureReason")
            ActivityLog.log(
                this,
                "Falha ao enviar mensagem da fila de saída; ela continua aguardando a próxima tentativa."
            )
        }
    }

    /**
     * Confere se a fila de saída ainda pertence ao pareamento
     * atual (P0-4). A fila é estática e atravessa o stop+start do
     * serviço: no Reconectar o token é o mesmo e ela continua; na
     * revogação o token muda e o que estava guardado sob a chave
     * velha é limpo com registro, nunca entregue sob a nova. Só o
     * HASH do token é guardado (nunca o token). Devolve false se
     * o pareamento trocou nesta conferência — quem enfileira usa
     * isso para recusar mensagem de uma instância antiga que
     * ainda esteja executando um comando do pareamento anterior.
     */
    private fun checkOutboundQueueToken(): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(PairingStore(this).token().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val stored = queueTokenHash
        if (stored == null) {
            queueTokenHash = hash
            return true
        }
        if (stored == hash) return true
        queueTokenHash = hash
        // Pareamento trocou (revogação): transferência da época
        // antiga para aqui também (F-10), mesmo se a thread dela
        // ainda estiver viva nesta ou na instância anterior.
        cancelActiveTransfers("pairing_revoked")
        // O reenvio da troca de chaves da época antiga para aqui
        // também (P1-3), mesmo se esta instância ainda estiver
        // viva executando um comando do pareamento anterior.
        cancelKeyExchangeRetry(resetCount = true)
        clearOutboundQueue("pairing_revoked", "pareamento revogado")
        return false
    }

    /** Agenda a varredura da fila, se ela não estiver vazia e já
     *  não houver uma agendada. A varredura se reagenda enquanto a
     *  fila não esvaziar e para sozinha quando esvazia. */
    private fun scheduleOutboundSweep() {
        // Instância morta não agenda varredura: ela escreveria
        // status por cima da nova e bloquearia o agendamento dela
        // (flag estática). A instância nova agenda no onCreate /
        // próximo enqueue.
        if (serviceDestroyed) return
        if (outboundQueue.size == 0) return
        if (outboundSweepScheduled.compareAndSet(false, true)) {
            handler.postDelayed(outboundSweepRunnable, OUTBOUND_SWEEP_MS)
        }
    }

    /**
     * Limpa a fila de saída com registro do que não foi entregue:
     * contagem e cmds no audit (sem payload, nunca conteúdo) e uma
     * linha no Histórico com o motivo em linguagem do usuário.
     * Fila vazia não registra nada — limpar o nada não é evento.
     *
     * Quem limpa: Muse saiu da sala (peer-offline), chave expirada
     * (expiryChecker, handleCommand, connect expirado), shutdown e
     * revogação (hash do token muda; checkOutboundQueueToken). Quem
     * NÃO limpa: queda do socket/watchdog, reconnect/connect
     * comum, Reconectar manual (stop+start do serviço; a fila é
     * estática) e re-handshake — a fila atravessa esses eventos e
     * sai na reconexão, dentro do TTL.
     */
    private fun clearOutboundQueue(
        auditReason: String,
        humanReason: String,
        updateStatus: Boolean = true
    ) {
        // Geração primeiro: descarga em andamento enxerga a
        // limpeza antes de enviar/devolver a entrada em voo.
        outboundClearGeneration.incrementAndGet()
        val cleared = outboundQueue.clear()
        handler.removeCallbacks(outboundSweepRunnable)
        outboundSweepScheduled.set(false)
        flushFailureLogged.set(false)
        auditSupersededProgress()
        if (cleared.isEmpty()) return
        audit(
            "send_queue_cleared",
            "reason=$auditReason count=${cleared.size} " +
                "cmds=${outboundCmdsSummary(cleared)}"
        )
        registerUndelivered(this, cleared.size, "queue_cleared_$auditReason")
        val noun = if (cleared.size == 1) {
            "mensagem não entregue"
        } else {
            "mensagens não entregues"
        }
        ActivityLog.log(
            this,
            "Fila de saída limpa ($humanReason): ${cleared.size} $noun."
        )
        if (updateStatus) updateConnectionStatus()
    }

    /** Registra, agrupado, o que venceu na fila sem ser entregue:
     *  uma linha no Histórico e um evento de audit por lote, não um
     *  por mensagem. */
    private fun registerExpiredOutbound(expired: List<OutboundQueue.Entry>) {
        audit(
            "send_queue_expired",
            "count=${expired.size} cmds=${outboundCmdsSummary(expired)}"
        )
        registerUndelivered(this, expired.size, "queue_expired")
        val text = if (expired.size == 1) {
            "Fila de saída: 1 mensagem expirou sem ser entregue " +
                "(${outboundCmdsSummary(expired)})."
        } else {
            "Fila de saída: ${expired.size} mensagens expiraram sem " +
                "ser entregues (${outboundCmdsSummary(expired)})."
        }
        ActivityLog.log(this, text)
    }

    /** Audita a contagem agregada de progressos substituídos e
     *  zera o contador. Chamado quando a fila drena, esvazia ou é
     *  limpa — nunca a cada substituição, que é o comportamento
     *  normal do upload-progress e inundaria o audit. */
    private fun auditSupersededProgress() {
        val count = supersededProgressCount.getAndSet(0)
        if (count > 0) audit("send_queue_superseded", "count=$count")
    }

    /** Resumo "cmd=quantidade" de um lote da fila, para audit e
     *  Histórico — só nomes de comando e contagens, nunca payload.
     *  O cmd é filtrado para [A-Za-z0-9_-]: ele pode vir do campo
     *  "cmd" de um comando recebido (resultado e rate_limited
     *  ecoam a ação), e nome estranho não pode injetar texto no
     *  registro. */
    /** Nome de comando seguro para audit/Histórico: só
     *  [A-Za-z0-9_-]. O cmd pode ecoar a ação de um comando
     *  recebido (resultado e rate_limited fazem isso), e nome
     *  estranho não pode injetar texto no registro. */
    private fun safeCmd(cmd: String): String =
        cmd.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            .ifEmpty { "outro" }

    private fun outboundCmdsSummary(entries: List<OutboundQueue.Entry>): String {
        val counts = linkedMapOf<String, Int>()
        for (entry in entries) {
            val safe = safeCmd(entry.cmd)
            counts[safe] = (counts[safe] ?: 0) + 1
        }
        return counts.entries.joinToString(",") { "${it.key}=${it.value}" }
    }

    /** Envia um JSON em texto, sem cifrar. Só para a troca de chaves:
     *  antes dela não há chave com que cifrar, e o conteúdo (chave
     *  pública + HMAC) é público por natureza. Devolve se o
     *  transporte aceitou (P1-3): o reenvio com backoff usa isso
     *  para registrar "o reenvio nem saiu" em vez de fingir que
     *  tentou; a troca inicial ignora o retorno porque o reenvio
     *  cobre a falha dela. */
    private fun sendPlainBlobJson(obj: org.json.JSONObject): Boolean {
        return try {
            val encoded = CryptoChannel.b64encode(
                obj.toString().toByteArray(Charsets.UTF_8)
            )
            relayClient?.sendBlob(encoded) ?: false
        } catch (_: Exception) {
            false
        }
    }

    /** Envia um arquivo ao Muse em blocos de 320 KB, janela de 5
     *  em voo, cada bloco confirmado (ack) pelo Muse.
     *
     *  F-09 (Fase B): os blocos são lidos SOB DEMANDA e só a janela
     *  fica em memória (no máximo SEND_WINDOW blocos codificados),
     *  nunca o arquivo inteiro — antes, um arquivo de vários GB
     *  estourava a memória antes do primeiro bloco sair. A leitura
     *  preenche o bloco inteiro (read pode devolver parcial; o
     *  cliente grava por índice × 320 KB, então bloco curto no
     *  meio corromperia o arquivo recebido).
     *
     *  Prazos: sem ack novo por SEND_ACK_TIMEOUT_MS ou estourado o
     *  prazo total proporcional ao tamanho, o envio aborta com
     *  send-error registrado e a fila de comandos destrava — antes
     *  esperava para sempre. F-10: a guarda de transferência é
     *  conferida a cada volta do laço (expiração/revogação/
     *  Desligar interrompem no bloco seguinte). [file] é o File
     *  canonicalizado validado (F-12); [rawPath] só ecoa no
     *  protocolo de resposta, nunca em registro. */
    private fun sendFile(file: java.io.File, rawPath: String) {
        val name = LogNames.reduced(file.name)
        if (!file.isFile || !BridgeCommandExecutor.stillValid(file)) {
            auditFileCommand("send", "error:not_a_file", name = name)
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "send-error")
                put("path", rawPath)
                put("error", "not a file")
            })
            return
        }
        val size = file.length()
        val totalChunks =
            ((size + SEND_CHUNK_BYTES - 1) / SEND_CHUNK_BYTES).toInt()
        val startGeneration = transferCancelGeneration.get()
        val startMs = SystemClock.elapsedRealtime()
        val totalTimeoutMs =
            SEND_TOTAL_BASE_MS + totalChunks * SEND_TOTAL_PER_CHUNK_MS
        activeTransferLabel = "envio de $name ao Muse"
        // Identidade da transferência: vai no send-start/send-chunk
        // para o cliente poder ecoar no ack; ack com outro id é de
        // transferência anterior e é ignorado. Cliente antigo, que
        // não ecoa, continua válido pela faixa+enviado.
        val transferId = java.util.UUID.randomUUID().toString()
        val acked = mutableSetOf<Int>()
        synchronized(ackLock) {
            ackedIndices = acked
            activeSendTotalChunks = totalChunks
            activeSendId = transferId
            activeSentIndices = mutableSetOf()
        }
        try {
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "send-start")
                put("name", file.name)
                put("size", size)
                put("chunks", totalChunks)
                put("transfer_id", transferId)
            })
            // Janela em memória: só blocos ainda não confirmados,
            // dentro de [base, base + SEND_WINDOW).
            val buffered = mutableMapOf<Int, String>()
            val lastSentMs = mutableMapOf<Int, Long>()
            var nextToRead = 0
            var lastProgressMs = startMs
            var lastAckedCount = 0

            fun fail(reason: String, historyText: String) {
                clearActionProgress()
                auditFileCommand(
                    "send", "error:$reason",
                    sizeBytes = size, name = name
                )
                ActivityLog.log(this, historyText)
                sendBlobJson(org.json.JSONObject().apply {
                    put("cmd", "send-error")
                    put("path", rawPath)
                    put("error", reason)
                })
            }

            java.io.FileInputStream(file).use { input ->
                val buf = ByteArray(SEND_CHUNK_BYTES)
                while (true) {
                    val ackedCount = synchronized(ackLock) { acked.size }
                    if (ackedCount >= totalChunks) break
                    val now = SystemClock.elapsedRealtime()
                    if (ackedCount > lastAckedCount) {
                        lastAckedCount = ackedCount
                        lastProgressMs = now
                    }
                    transferAbortReason(startGeneration)?.let { reason ->
                        fail(
                            reason,
                            "Envio interrompido ($name): " +
                                transferAbortLabel(reason)
                        )
                        return
                    }
                    if (now - lastProgressMs > SEND_ACK_TIMEOUT_MS) {
                        fail(
                            "ack_timeout",
                            "Envio interrompido ($name): o Muse " +
                                "parou de confirmar o recebimento."
                        )
                        return
                    }
                    if (now - startMs > totalTimeoutMs) {
                        fail(
                            "total_timeout",
                            "Envio interrompido ($name): demorou " +
                                "demais para o tamanho do arquivo."
                        )
                        return
                    }
                    // Base da janela: primeiro bloco não confirmado.
                    val base = synchronized(ackLock) {
                        (0 until totalChunks).firstOrNull { it !in acked }
                    } ?: break
                    buffered.keys.retainAll { it >= base }
                    // Lê sob demanda até encher a janela.
                    while (nextToRead < totalChunks &&
                        nextToRead < base + SEND_WINDOW
                    ) {
                        var filled = 0
                        while (filled < SEND_CHUNK_BYTES) {
                            val read = input.read(
                                buf, filled, SEND_CHUNK_BYTES - filled
                            )
                            if (read <= 0) break
                            filled += read
                        }
                        // Bloco curto também é arquivo mudado: o
                        // cliente grava por index×320KB, então bloco
                        // não-final menor que o cheio (ou final menor
                        // que o resto declarado) viraria buraco/
                        // truncamento com send-done no fim.
                        val expectedBytes = minOf(
                            SEND_CHUNK_BYTES.toLong(),
                            size - nextToRead.toLong() *
                                SEND_CHUNK_BYTES
                        ).toInt()
                        if (filled != expectedBytes) {
                            fail(
                                "file_changed",
                                "Envio interrompido ($name): o " +
                                    "arquivo mudou durante o envio."
                            )
                            return
                        }
                        buffered[nextToRead] =
                            android.util.Base64.encodeToString(
                                buf.copyOf(filled),
                                android.util.Base64.URL_SAFE or
                                    android.util.Base64.NO_WRAP
                            )
                        nextToRead++
                    }
                    // Envia os não confirmados da janela; reenvia
                    // quem está sem confirmação há SEND_RESEND_MS.
                    for (i in base until minOf(
                        base + SEND_WINDOW, totalChunks
                    )) {
                        val isAcked = synchronized(ackLock) { i in acked }
                        if (isAcked) continue
                        val data = buffered[i] ?: continue
                        val lastSent = lastSentMs[i]
                        if (lastSent != null &&
                            now - lastSent < SEND_RESEND_MS
                        ) {
                            continue
                        }
                        val chunkSent = sendBlobJson(
                            org.json.JSONObject().apply {
                                put("cmd", "send-chunk")
                                put("index", i)
                                put("data", data)
                                put("transfer_id", transferId)
                            }
                        )
                        if (chunkSent) {
                            synchronized(ackLock) {
                                activeSentIndices.add(i)
                            }
                        }
                        if (!chunkSent) {
                            // Bloco nunca enfileira (P0-4): canal
                            // caiu no meio; o send-error enfileira
                            // e avisa o Muse quando voltar.
                            fail(
                                "channel_lost",
                                "Envio interrompido ($name): a " +
                                    "conexão caiu no meio da " +
                                    "transferência."
                            )
                            return
                        }
                        lastSentMs[i] = now
                    }
                    if (totalChunks > 0) {
                        setActionProgress(
                            "Enviando ${file.name} ao Muse",
                            ackedCount * 100 / totalChunks
                        )
                    }
                    synchronized(ackLock) { ackLock.wait(SEND_POLL_MS) }
                }
            }
            // Corte detectado depois do último ack: não declara
            // sucesso sob chave vencida/revogada (F-10).
            transferAbortReason(startGeneration)?.let { reason ->
                clearActionProgress()
                auditFileCommand(
                    "send", "error:$reason",
                    sizeBytes = size, name = name
                )
                ActivityLog.log(
                    this,
                    "Envio interrompido ($name): " +
                        transferAbortLabel(reason)
                )
                sendBlobJson(org.json.JSONObject().apply {
                    put("cmd", "send-error")
                    put("path", rawPath)
                    put("error", reason)
                })
                return
            }
            clearActionProgress()
            auditFileCommand(
                "send", "ok", sizeBytes = size, name = name
            )
            ActivityLog.log(this, "Arquivo enviado ao Muse: $name.")
            triggerCelebration()
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "send-done")
                put("name", file.name)
                put("size", size)
            })
        } catch (_: InterruptedException) {
            // shutdownNow (destruição do serviço/revogação) durante
            // a espera de ack: registra e destrava a fila.
            clearActionProgress()
            auditFileCommand(
                "send", "error:interrupted",
                sizeBytes = size, name = name
            )
            ActivityLog.log(
                this, "Envio interrompido ($name): serviço reiniciado."
            )
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "send-error")
                put("path", rawPath)
                put("error", "interrupted")
            })
        } finally {
            activeTransferLabel = null
            // Sem transferência ativa, ack atrasado não conta para
            // nada (nem para a próxima, que nasce com estado novo).
            synchronized(ackLock) {
                if (activeSendId == transferId) {
                    activeSendId = null
                    activeSendTotalChunks = -1
                    activeSentIndices = mutableSetOf()
                }
            }
        }
    }

    /** Rótulo amigável do motivo de corte de transferência. */
    private fun transferAbortLabel(reason: String): String =
        when (reason) {
            "key_expired" -> "a chave de acesso expirou."
            "pairing_revoked" -> "o pareamento foi revogado."
            "user_shutdown" -> "o Bridge foi desligado."
            "service_restarted" -> "o serviço foi reiniciado."
            "no_network" -> "ficou sem rede."
            "mobile_data_not_allowed" ->
                "a rede caiu para dados móveis, que estão " +
                    "bloqueados para uploads."
            "path_changed" -> "o caminho do arquivo mudou."
            else -> "transferência cancelada."
        }

    /** Transportes da rede ativa para a política de upload
     *  (F-14). Conjunto vazio = sem rede detectável. */
    private fun activeTransports(): Set<String> {
        val cm = getSystemService(CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            ?: return emptySet()
        val transports = mutableSetOf<String>()
        if (caps.hasTransport(
                android.net.NetworkCapabilities.TRANSPORT_WIFI
            )
        ) transports.add("wifi")
        if (caps.hasTransport(
                android.net.NetworkCapabilities.TRANSPORT_CELLULAR
            )
        ) transports.add("cellular")
        if (caps.hasTransport(
                android.net.NetworkCapabilities.TRANSPORT_ETHERNET
            )
        ) transports.add("ethernet")
        if (caps.hasTransport(
                android.net.NetworkCapabilities.TRANSPORT_VPN
            )
        ) transports.add("vpn")
        if (transports.isEmpty()) transports.add("other")
        return transports
    }

    /** Bloqueio de rede do upload ao Drive (F-14): política pura
     *  em DriveUpload.networkBlockReason. Conferido no início E
     *  durante o upload (guarda do stream). */
    private fun uploadNetworkBlockReason(): String? {
        val prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
        val allowMobile = prefs.getBoolean("allow_mobile_uploads", false)
        return DriveUpload.networkBlockReason(
            allowMobile, activeTransports()
        )
    }

    /** Uploads a file straight from the phone to a Drive folder.
     *  Muse names the source file and the destination folder over the
     *  relay; the file never travels through Muse. Needs the Google
     *  Drive account connected in the app menu. Progress and the
     *  result go back to Muse over the relay.
     *
     *  F-10/F-14 (Fase B): destino validado (formato + pasta
     *  acessível quando verificável), rede conferida durante todo
     *  o upload e guarda de transferência (expiração/revogação/
     *  Desligar) no stream de leitura — nenhum upload conclui
     *  após o corte detectado; se concluir no servidor antes da
     *  detecção, o arquivo criado é apagado e o fato registrado.
     *  [file] é o canonicalizado validado (F-12). */
    private fun uploadToDrive(
        file: java.io.File,
        rawPath: String,
        driveFolderId: String
    ) {
        val name = LogNames.reduced(file.name)
        fun refuse(error: String, historyText: String) {
            auditFileCommand(
                "upload_to_drive", "error:$error", name = name
            )
            ActivityLog.log(this, historyText)
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", rawPath)
                put("error", error)
            })
        }
        if (!file.isFile || !BridgeCommandExecutor.stillValid(file)) {
            refuse(
                "not a file",
                "Upload recusado: arquivo não encontrado ($name)."
            )
            return
        }
        if (!DriveUpload.isValidFolderId(driveFolderId)) {
            refuse(
                "invalid_drive_folder_id",
                "Upload recusado: pasta de destino inválida ($name)."
            )
            return
        }
        uploadNetworkBlockReason()?.let { reason ->
            if (reason == "no_network") {
                setTransientDetail(
                    "Upload recusado: sem rede. Conecte ao Wi-Fi " +
                        "e tente de novo."
                )
                refuse(
                    reason,
                    "Upload recusado: sem rede ($name)."
                )
            } else {
                setTransientDetail(
                    "Upload recusado: sem Wi-Fi. Libere os dados " +
                        "móveis na aba Drive ou conecte ao Wi-Fi."
                )
                refuse(
                    reason,
                    "Upload recusado: só Wi-Fi (dados móveis " +
                        "bloqueados para uploads)."
                )
            }
            return
        }
        val drive = DriveAccount.driveService(this)
        if (drive == null) {
            setTransientDetail("Drive não conectado: conecte no menu do app.")
            refuse(
                "drive_not_connected",
                "Upload recusado: Drive não conectado."
            )
            return
        }
        val uploader = DriveUpload(this)
        when (uploader.verifyDestination(drive, driveFolderId)) {
            DriveUpload.DestinationCheck.NOT_A_FOLDER -> {
                refuse(
                    "destination_not_folder",
                    "Upload recusado: o destino no Drive não é " +
                        "uma pasta acessível ($name)."
                )
                return
            }
            DriveUpload.DestinationCheck.UNVERIFIABLE -> {
                // Escopo DRIVE_FILE pode não deixar ler a pasta
                // mesmo aceitando-a como destino: prossegue, mas
                // registrado (nunca o ID da pasta no registro).
                audit("drive_destination_unverifiable", "name=$name")
            }
            DriveUpload.DestinationCheck.OK -> { /* segue */ }
        }
        val size = file.length()
        val startGeneration = transferCancelGeneration.get()
        activeTransferLabel = "upload de $name ao Drive"
        ActivityLog.log(this, "Upload iniciado: $name ($size bytes).")
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "upload-start")
            put("name", file.name)
            put("size", size)
        })
        setTransientDetail("Enviando ${file.name} ao Drive...")
        setActionProgress("Enviando ${file.name} ao Drive", 0)
        // Guarda conferida pelo stream a cada bloco, com a
        // resposta reaproveitada por UPLOAD_GUARD_CHECK_MS.
        var guardCheckedMs = 0L
        var guardReason: String? = null
        val abortReason: () -> String? = {
            val now = SystemClock.elapsedRealtime()
            if (guardReason == null &&
                now - guardCheckedMs >= UPLOAD_GUARD_CHECK_MS
            ) {
                guardCheckedMs = now
                guardReason = transferAbortReason(startGeneration)
                    ?: uploadNetworkBlockReason()
            }
            guardReason
        }
        try {
            var lastSent = -1
            val driveFileId = uploader.uploadFile(
                drive, file, driveFolderId, abortReason
            ) { progress ->
                val pct = if (progress.totalBytes > 0) {
                    (100 * progress.uploadedBytes /
                        progress.totalBytes).toInt()
                } else {
                    100
                }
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
            // Corte detectado depois de concluir no servidor:
            // apaga o arquivo criado e registra — o upload não
            // "conclui" sob chave vencida/revogada (F-10).
            val lateAbort = transferAbortReason(startGeneration)
                ?: uploadNetworkBlockReason()
            if (lateAbort != null) {
                val deleted = uploader.deleteFile(drive, driveFileId)
                clearActionProgress()
                auditFileCommand(
                    "upload_to_drive",
                    "error:${lateAbort}_after_upload " +
                        "deleted=$deleted",
                    sizeBytes = size, name = name
                )
                ActivityLog.log(
                    this,
                    "Upload interrompido ($name): " +
                        transferAbortLabel(lateAbort) +
                        if (deleted) {
                            " O arquivo criado no Drive foi apagado."
                        } else {
                            " Não foi possível apagar o arquivo " +
                                "criado no Drive; confira lá."
                        }
                )
                notifyUpload(
                    "Upload interrompido",
                    "$name não foi enviado ao Drive."
                )
                sendBlobJson(org.json.JSONObject().apply {
                    put("cmd", "upload-error")
                    put("path", rawPath)
                    put("error", lateAbort)
                })
                return
            }
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-done")
                put("name", file.name)
                put("size", size)
                put("drive_file_id", driveFileId)
            })
            clearActionProgress()
            auditFileCommand(
                "upload_to_drive", "ok",
                sizeBytes = size, name = name
            )
            ActivityLog.log(this, "Upload concluído: $name.")
            notifyUpload("Upload concluído", "${file.name} foi enviado ao Drive.")
            triggerCelebration()
            setTransientDetail("Upload concluído: ${file.name}")
        } catch (e: UploadAbortedException) {
            clearActionProgress()
            auditFileCommand(
                "upload_to_drive", "error:${e.reason}",
                sizeBytes = size, name = name
            )
            ActivityLog.log(
                this,
                "Upload interrompido ($name): " +
                    transferAbortLabel(e.reason)
            )
            notifyUpload(
                "Upload interrompido",
                "$name não foi enviado ao Drive."
            )
            setTransientDetail(
                "Upload interrompido: " + transferAbortLabel(e.reason)
            )
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", rawPath)
                put("error", e.reason)
            })
        } catch (e: Exception) {
            clearActionProgress()
            auditFileCommand(
                "upload_to_drive", "error:upload_failed",
                sizeBytes = size, name = name
            )
            ActivityLog.log(this, "Upload falhou: $name (${e.message}).")
            notifyUpload("Upload falhou", "Não foi possível enviar ${file.name} ao Drive.")
            setTransientDetail("Erro no upload: ${e.message}")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", rawPath)
                put("error", e.message ?: "upload failed")
            })
        } finally {
            activeTransferLabel = null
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
        "assist_flashlight" -> "lanterna (comando direto)"
        "assist_volume" -> "volume (comando direto)"
        "assist_ringer" -> "modo de toque (comando direto)"
        "assist_media" -> "mídia (comando direto)"
        "assist_brightness" -> "brilho (comando direto)"
        "assist_auto_rotate" -> "rotação automática (comando direto)"
        "assist_dnd" -> "não perturbe (comando direto)"
        "assist_open_settings" -> "abrir Configurações (comando direto)"
        "assist_vibrate" -> "vibrar (comando direto)"
        "assist_screen" -> "ler a tela (assistência)"
        "assist_tap" -> "tocar na tela (assistência)"
        "assist_swipe" -> "arrastar na tela (assistência)"
        "assist_type" -> "digitar na tela (assistência)"
        "assist_open" -> "abrir app/tela (assistência)"
        "assist_feedback" -> "devolutiva da sessão (assistência)"
        "assist_ack" -> "confirmação de recebimento (assistência)"
        "assist_back", "assist_home", "assist_recents",
        "assist_notifications", "assist_quick_settings",
        "assist_lock", "assist_end" -> "ação de assistência"
        // Ação vem do peer: nunca crua no Histórico (injeção de
        // texto/linha falsa), só o nome seguro e truncado.
        else -> "comando ${safeCmd(action).take(40)}"
    }

    private fun handleCommand(plaintextJson: String) {
        // Hash do pareamento na RECEPÇÃO: comando enfileirado atrás
        // de um upload longo e executado depois da revogação (com
        // a instância já no token novo) executava sob a chave nova
        // um pedido autorizado pela velha — apagar/mover inclusive.
        // Na execução, se o hash mudou, o comando morre registrado.
        val capturedQueueTokenHash = instanceQueueTokenHash
        val receivedAction = try {
            org.json.JSONObject(plaintextJson).optString("cmd")
        } catch (_: Exception) {
            ""
        }
        // Rate limit na RECEPÇÃO, antes de enfileirar (revisão
        // 2026-12-13): dentro da tarefa, uma inundação enfileirava
        // tudo (memória) e cada recusa custava audit+Histórico sem
        // agregação. Agora recusa é agregada (F-08) e a resposta ao
        // Muse só sai na primeira da janela — responder a cada um
        // amplificaria a inundação na fila de saída.
        if (rateLimited()) {
            val first = reportRepeatedEvent(
                "rate_limited",
                "cmd=${safeCmd(receivedAction)}",
                "Comando recusado: muitos comandos seguidos " +
                    "(${safeCmd(receivedAction)})."
            )
            if (first && receivedAction.isNotEmpty()) {
                sendBlobJson(org.json.JSONObject().apply {
                    put("cmd", receivedAction)
                    put("error", "rate_limited")
                })
            }
            return
        }
        try {
            commandExecutor.execute {
            checkOutboundQueueToken()
            if (capturedQueueTokenHash != null &&
                capturedQueueTokenHash != queueTokenHash
            ) {
                audit("command_rejected", "reason=pairing_revoked")
                ActivityLog.log(
                    this,
                    "Comando recusado: o pareamento foi revogado " +
                        "antes de ele executar."
                )
                return@execute
            }
            if (PairingStore(this).isExpired()) {
                cancelActiveTransfers("key_expired")
                cancelKeyExchangeRetry(resetCount = true)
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
                // Fila limpa com registro (P0-4), como no
                // expiryChecker: nada guardado sai sob chave nova.
                clearOutboundQueue("key_expired", "chave expirada")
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
            var actionForError = receivedAction
            try {
                val cmd = org.json.JSONObject(plaintextJson)
                val action = cmd.optString("cmd")
                actionForError = action
                val path = cmd.optString("path")
                // Histórico com nome reduzido, nunca caminho
                // completo (F-07). A redação central do
                // ActivityLog é a segunda camada.
                val display = when {
                    action == "move" ->
                        "${LogNames.reduced(cmd.optString("src"))} -> " +
                            LogNames.reduced(cmd.optString("dest"))
                    path.isNotEmpty() -> LogNames.reduced(path)
                    else -> ""
                }
                ActivityLog.log(
                    this,
                    if (display.isEmpty()) {
                        "Comando recebido: ${commandLabel(action)}."
                    } else {
                        "Comando recebido: " +
                            "${commandLabel(action)} ($display)."
                    }
                )
                if (action.startsWith("assist_")) {
                    handleAssistCommand(cmd, action)
                    return@execute
                }
                if (action == "send") {
                    // Opera no File canonicalizado validado, nunca
                    // reabre o caminho cru (F-12).
                    val file = BridgeCommandExecutor.safeFile(path)
                    if (file == null) {
                        auditFileCommand(
                            "send", "error:path_not_allowed"
                        )
                        ActivityLog.log(this, "Comando recusado: caminho fora da área permitida.")
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", "send-error")
                            put("path", path)
                            put("error", "path_not_allowed")
                        })
                        return@execute
                    }
                    getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                        .putString(
                            "last_command",
                            "send ${LogNames.reduced(path)}"
                        )
                        .putLong("updated_at", System.currentTimeMillis())
                        .apply()
                    sendFile(file, path)
                    return@execute
                }
                if (action == "upload_to_drive") {
                    val file = BridgeCommandExecutor.safeFile(path)
                    if (file == null) {
                        auditFileCommand(
                            "upload_to_drive",
                            "error:path_not_allowed"
                        )
                        ActivityLog.log(this, "Comando recusado: caminho fora da área permitida.")
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", "upload-error")
                            put("path", path)
                            put("error", "path_not_allowed")
                        })
                        return@execute
                    }
                    val driveFolderId = cmd.optString("drive_folder_id")
                    getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                        .putString(
                            "last_command",
                            "upload_to_drive ${LogNames.reduced(path)}"
                        )
                        .putLong("updated_at", System.currentTimeMillis())
                        .apply()
                    uploadToDrive(file, path, driveFolderId)
                    return@execute
                }
                val executor = BridgeCommandExecutor(this)
                val result = org.json.JSONObject()
                // Auditoria do comando de arquivo (F-07): resultado
                // + tamanho/contagem + nome reduzido. O tamanho é
                // lido antes da operação (apagar/mover mudam o
                // estado); caminho fora da área permitida não
                // registra nome nenhum.
                var auditResult = "ok"
                var auditSize: Long? = null
                var auditCount: Int? = null
                val auditTarget = if (action == "move") {
                    BridgeCommandExecutor.safeFile(cmd.optString("src"))
                } else {
                    BridgeCommandExecutor.safeFile(path)
                }
                if (auditTarget != null && auditTarget.isFile) {
                    auditSize = auditTarget.length()
                }
                val auditName = auditTarget?.name
                when (action) {
                    "count" -> {
                        val n = executor.count(path)
                        result.put("count", n)
                        auditCount = n
                        if (auditTarget == null) {
                            auditResult = "error:path_not_allowed"
                        }
                    }
                    "exists" -> {
                        val found = executor.exists(path)
                        result.put("exists", found)
                        auditCount = if (found) 1 else 0
                        if (auditTarget == null) {
                            auditResult = "error:path_not_allowed"
                        }
                    }
                    "mkdir" -> {
                        val r = executor.mkdir(path)
                        result.put("ok", r.ok)
                        if (!r.ok) {
                            result.put("error", r.error)
                            auditResult = "error:${r.error}"
                        }
                    }
                    "move" -> {
                        val r = executor.move(cmd.optString("src"), cmd.optString("dest"))
                        result.put("ok", r.ok)
                        if (!r.ok) {
                            result.put("error", r.error)
                            auditResult = "error:${r.error}"
                        }
                        result.put("src", cmd.optString("src"))
                        result.put("dest", cmd.optString("dest"))
                    }
                    "delete" -> {
                        val r = executor.delete(path)
                        result.put("ok", r.ok)
                        if (!r.ok) {
                            result.put("error", r.error)
                            auditResult = "error:${r.error}"
                        }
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
                        auditCount = files.size
                        if (auditTarget == null) {
                            auditResult = "error:path_not_allowed"
                        }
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
                        auditCount = files.size
                        if (auditTarget == null) {
                            auditResult = "error:path_not_allowed"
                        }
                    }
                    else -> {
                        result.put("error", "unknown cmd: $action")
                        auditResult = "error:unknown_cmd"
                    }
                }
                auditFileCommand(
                    action, auditResult,
                    sizeBytes = auditSize,
                    count = auditCount,
                    name = if (auditResult == "error:path_not_allowed") {
                        null
                    } else {
                        auditName
                    }
                )
                result.put("cmd", action)
                result.put("path", path)
                sendBlobJson(result)
                getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                    .putString(
                        "last_command",
                        "${safeCmd(action)} ${LogNames.reduced(path)}"
                    )
                    .putLong("updated_at", System.currentTimeMillis())
                    .apply()
            } catch (e: Exception) {
                // Exceção não some (revisão 2026-12-13): audit,
                // Histórico e resposta ao Muse — sem e.message,
                // que pode conter caminho/dado do aparelho. O tipo
                // da exceção basta para diagnosticar com o snapshot.
                audit(
                    "command_failed",
                    "cmd=${safeCmd(actionForError)} " +
                        "error=${e.javaClass.simpleName}"
                )
                try {
                    ActivityLog.log(
                        this,
                        "Erro ao executar comando " +
                            "(${commandLabel(actionForError)})."
                    )
                } catch (_: Exception) { /* histórico acessório */ }
                setTransientDetail("Erro no comando. Tente de novo.")
                if (actionForError.isNotEmpty()) {
                    try {
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", actionForError)
                            put("error", "command_failed")
                        })
                    } catch (_: Exception) { /* já registrado acima */ }
                }
            } finally {
                setWorking(false)
            }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Fila cheia (inundação) ou executor encerrado no
            // onDestroy: recusa agregada, sem derrubar a thread do
            // socket e sem uma resposta por comando recusado.
            val first = reportRepeatedEvent(
                "command_queue_full",
                "cmd=${safeCmd(receivedAction)}",
                "Comando recusado: muitos comandos aguardando " +
                    "(${safeCmd(receivedAction)})."
            )
            if (first && receivedAction.isNotEmpty() &&
                !serviceDestroyed
            ) {
                sendBlobJson(org.json.JSONObject().apply {
                    put("cmd", receivedAction)
                    put("error", "queue_full")
                })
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
                put("next_seq", AssistSession.nextSeq())
            })
        }
        // 0. Ack de recebimento do assist-start (transparência
        // 2026-12-21): envelope assinado, sem rate limit/ação —
        // para o reenvio e começa o idle. Resposta confirma.
        if (action == "assist_ack") {
            when (val v = AssistSession.validateAck(cmd)) {
                is AssistSession.Validation.Err -> {
                    AssistAuditLog.log(
                        this, sessionId, action, fgPackage,
                        "", "error:${v.code}"
                    )
                    if (v.code == "bad_session_hmac" ||
                        v.code == "replayed_seq"
                    ) {
                        audit("assist_${v.code}", action)
                    }
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", action)
                        put("error", v.code)
                        if (v.detail.isNotEmpty()) put("detail", v.detail)
                        put("next_seq", AssistSession.nextSeq())
                    })
                }
                is AssistSession.Validation.Ok -> {
                    handler.removeCallbacks(assistTransparencyTicker)
                    AssistAuditLog.log(
                        this, sessionId, action, fgPackage, "", "ok"
                    )
                    ActivityLog.log(
                        this, "Muse confirmou que recebeu o pedido. " +
                            "Latência: " +
                            AssistSession.latencySummary() + "."
                    )
                    // Moldura só agora: Muse conectado E pedido
                    // confirmado (2026-12-21).
                    AssistBridge.showControlFrame()
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", action)
                        put("session_id", sessionId)
                        put("ok", true)
                        put("next_seq", AssistSession.nextSeq())
                    })
                }
            }
            return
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
                    put("next_seq", AssistSession.nextSeq())
                })
                return
            }
            is AssistSession.Validation.Ok -> {
                // Primeiro comando validado também é ack: moldura.
                AssistBridge.showControlFrame()
            }
        }
        // 1b. Devolutiva (assist_feedback, regras de 2026-12-20):
        // só exibição/notificação, nenhuma ação na tela — por
        // isso vem ANTES da checagem de tela desbloqueada: se a
        // tela travou no meio, a devolutiva ("não consegui,
        // tela bloqueada") ainda precisa chegar e notificar.
        // Envelope já validado acima (sessão ativa + HMAC + seq
        // + rate limit); status/mensagem passam pela política
        // pura (sanitiza, limita, decide terminal). done/failed
        // encerram a sessão DEPOIS da resposta: o listener tira
        // a moldura, restaura a notificação persistente, avisa
        // assist-ended e o fim grava goal_box_clear_pending —
        // caixa limpa e reabilitada para novo pedido.
        // info/needs_tap mantêm a sessão aberta (needs_tap
        // aguarda o toque dele numa tela do sistema), com a
        // explicação visível na notificação e na aba Ajuda.
        if (action == "assist_feedback") {
            val decision = AssistFeedbackPolicy.resolve(
                cmd.optString("status", ""),
                cmd.optString("message", "")
            )
            if (decision == null) {
                refuse("action_blocked", "invalid_feedback")
                return
            }
            AssistSession.recordFeedback(decision.status, decision.message)
            AssistAuditLog.log(
                this, sessionId, action, fgPackage,
                decision.status, "ok"
            )
            ActivityLog.log(
                this, "${decision.title}: ${decision.message}"
            )
            notifyFeedback(decision.title, decision.message)
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", action)
                put("session_id", sessionId)
                put("ok", true)
                put("status", decision.status)
                put("terminal", decision.terminal)
                put("next_seq", AssistSession.nextSeq())
            })
            if (decision.terminal) {
                AssistSession.end(
                    if (decision.status == "done") "muse_done"
                    else "muse_failed"
                )
            }
            return
        }
        // 1c. Modo guiado (assist_guide, 2026-12-21): exibição
        // passo a passo, como feedback vem antes da checagem de
        // tela/acessibilidade — guiar é justamente o caminho
        // quando o Muse não pode tocar. Com acessibilidade, o
        // overlay mostra cartão+destaque; sem ela, notificação +
        // aba Ajuda (degradação declarada na resposta).
        if (action == "assist_guide") {
            val guide = AssistGuidePolicy.parse(cmd)
            if (guide == null) {
                refuse("action_blocked", "invalid_guide")
                return
            }
            AssistAuditLog.log(
                this, sessionId, action, fgPackage,
                "steps=${guide.steps.size}", "ok"
            )
            AssistGuideState.start(guide)
            val overlay = AssistBridge.refreshGuide()
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", action)
                put("session_id", sessionId)
                put("ok", true)
                put("steps", guide.steps.size)
                put("overlay", overlay)
                put("accessibility", AssistBridge.isAlive())
                put("next_seq", AssistSession.nextSeq())
            })
            return
        }
        // 2. Tela desbloqueada e acesa. Se travou/apagou, a sessão
        // morre aqui mesmo (o receiver de ACTION_SCREEN_OFF já
        // deveria tê-la encerrado; esta é a segunda checagem).
        if (!AssistSession.isUnlocked(this) || !AssistSession.isScreenOn(this)) {
            AssistSession.end("screen_locked")
            refuse("session_not_active", "screen_locked")
            return
        }
        // 2b. Comandos diretos do sistema (AssistDirectActions,
        // registro fechado): configurações/atividades do Android
        // por API pública, sem depender da tela em primeiro plano
        // (o painel rápido é ilegível pela acessibilidade — foi o
        // que travou a lanterna em 2026-12-13). Mesmo envelope
        // validado acima, audit encadeado, pulso da moldura como
        // sinal visual e SEM dump de tela na resposta (não há
        // tela envolvida; despejar a atual só vazaria conteúdo).
        if (AssistDirectActions.isDirect(action)) {
            val result = AssistDirectActions.execute(this, action, cmd)
            val ok = result.optBoolean("ok", false)
            val error = result.optString("error", "")
            AssistAuditLog.log(
                this, sessionId, action, fgPackage,
                result.optString("state", result.optString("screen", "")),
                if (ok) "ok" else "error:$error"
            )
            if (ok) {
                AssistBridge.flashControlFrame()
                ActivityLog.log(
                    this,
                    "Comando direto executado: ${commandLabel(action)}."
                )
            }
            val response = org.json.JSONObject().apply {
                put("cmd", action)
                put("session_id", sessionId)
            }
            val keys = result.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                response.put(k, result.get(k))
            }
            response.put("next_seq", AssistSession.nextSeq())
            sendBlobJson(response)
            return
        }
        // 2c. Ação de assistência desconhecida (cliente mais novo
        // que o app): recusa clara, sessão intacta — nunca cai no
        // serviço de acessibilidade nem devolve dump.
        if (action !in KNOWN_ASSIST_ACTIONS) {
            refuse("unknown_action", action.take(40))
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
                    .ifEmpty { cmd.optString("app", "") }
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
            // Abrir app confirma primeiro plano e pode cair para
            // o launcher (HOME + ícone): precisa de folga.
            "assist_open" -> 12_000L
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
        response.put("next_seq", AssistSession.nextSeq())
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
