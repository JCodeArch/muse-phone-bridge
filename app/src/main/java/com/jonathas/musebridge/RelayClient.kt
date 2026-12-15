package com.jonathas.musebridge

import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.atomic.AtomicBoolean

/**
 * V3 relay client (phone side). Connects out over WSS to the relay,
 * says hello with its device_id, and forwards opaque blobs to/from
 * Muse. The payloads are end-to-end encrypted by CryptoChannel
 * (protocol v2: ECDH + AES-256-GCM + HMAC + anti-replay) before they
 * reach this class — the relay and this transport never see
 * plaintext, except the key-exchange blob, which carries only a
 * public key and an HMAC.
 *
 * The relay URL must be wss:// (TLS). Plain ws:// is refused here.
 *
 * Detecção de half-open (P0-2): um socket cuja rede morreu sem
 * FIN/RST (modo avião, troca de rede, NAT expirado) nunca dispara
 * onFailure/onClosed no OkHttp — sem vigilância, o app se julga
 * conectado para sempre e nenhum reconnect acontece. Por isso
 * este cliente trata TODO frame de entrada (hello-ok, pong, blob,
 * peer-online/offline, até frame malformado/binário) como prova
 * de vida e, a cada tick do ping de 25 s, pergunta à
 * RelayWatchdogPolicy se o silêncio já prova a morte. Declarada a
 * morte: cancela o timer, aborta o socket com cancel() (close()
 * esperaria um handshake que um socket half-open nunca responde)
 * e avisa onStatus("disconnected: ...") uma única vez, para o
 * RelayService agendar o reconnect. Ver RelayWatchdog.kt para a
 * justificativa dos 75 s e da exceção de suspensão (Doze).
 *
 * Threads: os callbacks do WebSocketListener rodam nas threads do
 * OkHttp (reader/dispatcher do socket), nunca na main; o tick do
 * watchdog roda na thread própria do Timer. Os campos
 * compartilhados entre essas threads e quem chama
 * connect()/disconnect()/sendBlob() são @Volatile ou
 * AtomicBoolean — sem isso, uma escrita numa thread pode nunca
 * ficar visível para outra (o defeito original do P0-2 incluía
 * estado sem @Volatile lido na main).
 */
class RelayClient(
    private val relayUrl: String,
    private val deviceId: String,
    private val onBlob: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onPeer: (Boolean) -> Unit = {},
    // ID de monitoramento (não secreto): o Worker usa-o só para a
    // consulta de presença (GET /presence/<watch_id>). O UUID tem
    // só hexadecimais e hífens, então é seguro no JSON sem escape.
    private val watchId: String = "",
    // Sessão de assistência ativa? (2026-12-14) Supplier injetado
    // pelo RelayService ({ AssistSession.isActive }): este cliente
    // não conhece a sessão, só carrega o booleano no hello e nos
    // pings para o Worker gravar no registro de presença — é assim
    // que o Muse descobre que há uma sessão esperando sem o
    // Jonathas precisar avisar no chat. Só o booleano sai por aqui:
    // objetivo e id da sessão continuam só no canal E2E
    // (assist-start), nunca neste transporte em claro. Lido a cada
    // hello/ping, então o estado se autocorrige no próximo ciclo
    // mesmo se um sinal imediato se perder.
    private val assistActive: () -> Boolean = { false }
) {
    private val client = OkHttpClient()

    companion object {
        /** Prazo para o hello-ok do Worker depois do onOpen
         *  (defeito de 2026-12-13 à noite, build #217): socket
         *  aberto + hello enfileirado NÃO é conexão — sem nenhum
         *  frame de volta (hello-ok/pong/peer-online), o app se
         *  julgava conectado, o status dizia "Aguardando o
         *  Muse...", a presença era renovada pelo hello de cada
         *  ciclo e só o watchdog de 75 s declarava a morte, com o
         *  backoff zerado a cada onOpen: ciclo de ~80 s para
         *  sempre, presença online e Muse dando timeout na troca
         *  de chaves. O hello-ok é a primeira prova de que o
         *  caminho de volta existe; 10 s é folgado para uma
         *  resposta imediata do Durable Object depois do upgrade
         *  já concluído, e curto o bastante para o ciclo não
         *  fingir saúde. "connected" só é anunciado depois dele. */
        const val HELLO_OK_TIMEOUT_MS = 10_000L
    }

    // Escrito em connect() (main) e lido em disconnect()/sendBlob()
    // (main, thread de comandos, handler de expiração): @Volatile
    // para a referência nova ser visível sem sincronização extra.
    @Volatile
    private var socket: WebSocket? = null

    // Criado na thread do OkHttp (onOpen), cancelado de várias
    // threads (disconnect, watchdog, onFailure/onClosed).
    @Volatile
    private var pingTimer: java.util.Timer? = null

    // Prazo do hello-ok (ver HELLO_OK_TIMEOUT_MS): timer de um
    // disparo só, criado no onOpen e cancelado quando o hello-ok
    // chega, no aviso terminal e no disconnect.
    @Volatile
    private var helloTimer: java.util.Timer? = null

    // O hello-ok já chegou (e "connected" já foi anunciado)?
    // CAS garante anúncio único mesmo se o Worker repetir o
    // hello-ok num re-hello.
    private val helloOkReceived = AtomicBoolean(false)

    // O hello já entrou na fila do OkHttp? O ping imediato do
    // sinal de assistência (signalAssistState) só pode sair depois
    // dele: o socket existe desde connect(), antes do onOpen, e um
    // ping enfileirado antes do hello chegaria ao Worker sem papel
    // e fecharia o socket com 1008 "no hello". Escrito na thread
    // do OkHttp (onOpen), lido de qualquer thread que inicie/encerre
    // uma sessão: @Volatile.
    @Volatile
    private var helloSent = false

    // Último frame de entrada (elapsedRealtime, monotônico e
    // imune a troca de relógio de parede/NTP — currentTimeMillis
    // poderia saltar e declarar morto um socket vivo, ou o
    // contrário). Escrito na thread reader do OkHttp a cada frame
    // e lido na thread do Timer a cada tick: @Volatile é o que
    // garante que o tick enxergue a escrita mais recente.
    @Volatile
    private var lastInboundAtMs: Long = 0L

    // Último tick do watchdog, para detectar suspensão do
    // processo (ver RelayWatchdogPolicy.tickWasSuspended).
    // Inicializado em onOpen, antes de o Timer existir, e depois
    // só tocado pela thread do Timer; @Volatile por clareza e
    // porque a inicialização vem de outra thread.
    @Volatile
    private var lastTickAtMs: Long = 0L

    // Guarda única do aviso terminal: watchdog, onFailure e
    // onClosed disputam o mesmo compareAndSet, então o
    // RelayService recebe NO MÁXIMO um "disconnected"/"closed"
    // por cliente — onFailure seguido de onClosed (sequência
    // comum no OkHttp) não agenda dois reconnects, e o cancel()
    // do watchdog, que provoca um onFailure tardio, não avisa de
    // novo. Antes do P0-2 cada callback avisava por si e o timer
    // de ping nem era cancelado: ele pingava um socket morto
    // para sempre.
    private val terminalNotified = AtomicBoolean(false)

    // disconnect() intencional (desligar, expiração da chave,
    // troca de cliente num novo connect): a partir daqui nenhum
    // aviso terminal pode sair deste cliente — em especial, o
    // watchdog não pode declarar "morto" um socket que o próprio
    // app fechou, o que agendaria um reconnect indesejado (ex.:
    // ressuscitar a conexão depois de o usuário desligar o app).
    private val intentionallyClosed = AtomicBoolean(false)

    // Serializa a decisão terminal (watchdog/onFailure/onClosed)
    // contra o disconnect() intencional: ou o disconnect marca
    // intentionallyClosed primeiro e nenhum aviso sai, ou o aviso
    // terminal completa (inclusive a chamada a onStatus) antes de
    // o disconnect prosseguir. Sem o lock haveria uma janela de
    // microssegundos em que o watchdog passaria nas checagens e
    // avisaria DEPOIS de o disconnect começar. Contrato: onStatus
    // é chamado sob este lock e não deve chamar disconnect()
    // deste cliente de forma síncrona (o RelayService só agenda o
    // reconnect via Handler, o que é seguro).
    private val stateLock = Any()

    fun connect() {
        require(relayUrl.startsWith("wss://")) { "Relay URL must be wss:// (TLS)" }
        val request = Request.Builder().url(relayUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // disconnect() pode ter vencido a corrida enquanto
                // o handshake acontecia: não anuncia conexão, não
                // manda hello e não liga o watchdog num cliente já
                // descartado — só fecha o socket que acabou de abrir.
                if (intentionallyClosed.get()) {
                    try { webSocket.close(1000, "done") } catch (_: Exception) { /* já morto */ }
                    return
                }
                // Linha de base do watchdog: a abertura conta como
                // prova de vida. Se nem o hello-ok voltar, o
                // silêncio a partir daqui declara a morte em 75 s.
                val now = SystemClock.elapsedRealtime()
                lastInboundAtMs = now
                lastTickAtMs = now
                // WebSocket.send devolve Boolean: false = a mensagem
                // não entrou na fila (socket fechando/fechado/
                // falhado, ou fila acima de 16 MiB). O hello é
                // minúsculo e o socket acabou de abrir, então false
                // aqui só pode ser socket morto — declara na hora
                // em vez de esperar o watchdog. (Antes do P0-2 o
                // retorno era ignorado em todos os sends.)
                val helloQueued = try {
                    webSocket.send("""{"type":"hello","role":"phone","device_id":"$deviceId","watch_id":"$watchId","assist_active":${assistActive()}}""")
                } catch (_: Exception) {
                    false
                }
                if (!helloQueued) {
                    notifyTerminal(
                        "disconnected: falha ao enviar hello ao relay (socket morto)",
                        abortSocket = webSocket
                    )
                    return
                }
                // A partir daqui um ping imediato pode sair: ele
                // entra na fila do OkHttp DEPOIS do hello (FIFO) e
                // o Worker já terá o papel deste socket.
                helloSent = true
                // Sob o stateLock, contra um disconnect() que
                // chegue no meio da abertura: ou ele marcou
                // intentionallyClosed antes (e aqui nada é anunciado
                // nem o timer nasce — um timer criado depois do
                // cancelamento do disconnect pingaria para sempre),
                // ou o anúncio completa antes de o disconnect
                // prosseguir. O timer nasce ANTES do onStatus para o
                // watchdog existir mesmo se o callback lançar.
                synchronized(stateLock) {
                    if (intentionallyClosed.get()) {
                        try { webSocket.close(1000, "done") } catch (_: Exception) { /* já morto */ }
                        return
                    }
                    // Heartbeat every 25 s: keeps the relay room awake and
                    // re-registers this socket if the relay restarted. O
                    // pong de resposta é a prova de vida do watchdog
                    // (P0-2) e o ping renova a presença no Worker.
                    // Timer daemon e com nome: a thread não segura o
                    // processo vivo por si só (no Android quem manda é o
                    // ciclo de vida do serviço) e aparece identificada
                    // num thread dump. scheduleAtFixedRate pode disparar
                    // ticks atrasados em rajada ao sair de uma suspensão
                    // longa; é inofensivo — o primeiro tick da rajada
                    // detecta a suspensão e reseta a linha de base, os
                    // demais só mandam pings extras minúsculos, cada um
                    // respondido com um pong que renova a prova de vida.
                    pingTimer = java.util.Timer("muse-relay-ping", true).apply {
                        scheduleAtFixedRate(object : java.util.TimerTask() {
                            override fun run() = onPingTick(webSocket)
                        }, RelayWatchdogPolicy.PING_INTERVAL_MS, RelayWatchdogPolicy.PING_INTERVAL_MS)
                    }
                    // Sem hello-ok no prazo, o socket é declarado
                    // morto com razão própria — nunca vira
                    // "connected" (ver HELLO_OK_TIMEOUT_MS). O
                    // RelayService mantém "Conectando..." e o
                    // backoff NÃO zera, porque o reset acontece no
                    // anúncio de "connected", que só sai no
                    // hello-ok.
                    helloTimer = java.util.Timer("muse-relay-hello", true).apply {
                        schedule(object : java.util.TimerTask() {
                            override fun run() {
                                if (!helloOkReceived.get()) {
                                    notifyTerminal(
                                        "disconnected: sem confirmação do servidor (hello-ok não chegou)",
                                        abortSocket = webSocket
                                    )
                                }
                            }
                        }, HELLO_OK_TIMEOUT_MS)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // QUALQUER frame de entrada prova que o caminho de
                // volta está vivo — inclusive um frame malformado
                // ou de tipo desconhecido. Por isso a marcação vem
                // antes do parse e fora de qualquer branch: o pong
                // que o Worker sempre respondeu era ignorado aqui,
                // e era essa a cegueira do half-open.
                lastInboundAtMs = SystemClock.elapsedRealtime()
                if (intentionallyClosed.get()) return
                // Parse properly: blob payloads are base64 JSON commands.
                try {
                    val json = org.json.JSONObject(text)
                    when (json.optString("type")) {
                        "blob" -> onBlob(json.getString("data"))
                        // O relay avisa quando o Muse entra ou sai da sala:
                        // é isso que diz se o Muse está mesmo conectado.
                        "peer-online" -> onPeer(true)
                        "peer-offline" -> onPeer(false)
                        // hello-ok é a confirmação de que o Worker
                        // processou o hello e o caminho de volta
                        // existe: só aqui a conexão é anunciada
                        // (ver HELLO_OK_TIMEOUT_MS). Pong não
                        // carrega estado: o papel dele é ser a
                        // prova de vida registrada acima. Branches
                        // explícitos para ninguém "limpar" o que
                        // parece código morto.
                        "hello-ok" -> onHelloOk()
                        "pong" -> Unit
                    }
                } catch (_: Exception) { /* ignore malformed frames */ }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // O relay só manda texto, mas um frame binário
                // também provaria vida do caminho de volta.
                lastInboundAtMs = SystemClock.elapsedRealtime()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // t.message nunca contém o token (são mensagens de
                // rede/TLS/HTTP do OkHttp), mas o RelayService ainda
                // mascara o token antes de registrar o detalhe no
                // histórico, por defesa em profundidade.
                notifyTerminal("disconnected: ${t.message}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                notifyTerminal("closed")
            }
        })
    }

    /**
     * Tick do watchdog (thread do Timer, a cada 25 s): decide se o
     * silêncio de entrada já prova que o socket está half-open e,
     * se não, manda o ping que gera o próximo pong.
     */
    private fun onPingTick(webSocket: WebSocket) {
        // Timer já deveria estar cancelado nestes estados; a
        // checagem cobre um tick que já estava rodando quando o
        // cancelamento aconteceu (Timer.cancel não interrompe a
        // tarefa em execução).
        if (intentionallyClosed.get() || terminalNotified.get()) return
        val now = SystemClock.elapsedRealtime()
        val lastTick = lastTickAtMs
        lastTickAtMs = now
        if (RelayWatchdogPolicy.tickWasSuspended(now, lastTick)) {
            // O processo/thread estava congelado (Doze/HyperOS): o
            // silêncio medido inclui tempo em que nem o ping pôde
            // sair, logo não prova morte. Reseta a linha de base e
            // pinga já: se o socket estiver vivo, o pong confirma;
            // se estiver morto, os próximos 75 s de silêncio — com
            // a thread acordada — declaram a morte com evidência.
            lastInboundAtMs = now
        } else if (RelayWatchdogPolicy.shouldDeclareDead(now, lastInboundAtMs, lastTick)) {
            // 3 ciclos de ping sem nenhum frame de volta: socket
            // half-open. cancel() aborta na hora; close(1000)
            // esperaria o eco do handshake de um peer que não
            // responde mais, e o socket (e a sala no relay)
            // ficaria pendurado.
            notifyTerminal(
                "disconnected: sem resposta do relay (watchdog de half-open)",
                abortSocket = webSocket
            )
            return
        }
        // send() false num ping minúsculo = fila cheia (16 MiB de
        // blobs enfileirados sem escoar) ou socket fechado/falhado:
        // nos dois casos o caminho está morto na prática, mesmo
        // que ainda chegue algum frame atrasado. Declara já, sem
        // esperar o timeout de silêncio.
        val sent = try {
            webSocket.send("""{"type":"ping","assist_active":${assistActive()}}""")
        } catch (_: Exception) {
            false
        }
        if (!sent) {
            notifyTerminal(
                "disconnected: falha ao enviar ping ao relay (socket morto)",
                abortSocket = webSocket
            )
        }
    }

    /**
     * Aviso terminal único deste cliente: cancela o timer de ping
     * (ele não pode continuar pingando um socket morto — era um
     * dos vazamentos do defeito original), aborta o socket se
     * pedido e chama onStatus. Só o primeiro chamador (watchdog,
     * onFailure ou onClosed) passa; os demais retornam em
     * silêncio. Se disconnect() intencional já aconteceu, ninguém
     * avisa.
     */
    private fun notifyTerminal(status: String, abortSocket: WebSocket? = null) {
        synchronized(stateLock) {
            if (intentionallyClosed.get()) return
            if (!terminalNotified.compareAndSet(false, true)) return
            cancelPingTimer()
            cancelHelloTimer()
            if (abortSocket != null) {
                // cancel() faz o OkHttp descartar a fila e chamar
                // onFailure na thread reader; essa chamada disputa
                // este mesmo lock e depois perde no compareAndSet
                // acima, sem segundo aviso. cancel() não espera o
                // listener, então não há deadlock com o lock preso.
                try { abortSocket.cancel() } catch (_: Exception) { /* já morto */ }
            }
            onStatus(status)
        }
    }

    private fun cancelPingTimer() {
        try { pingTimer?.cancel() } catch (_: Exception) { /* já cancelado */ }
        pingTimer = null
    }

    private fun cancelHelloTimer() {
        try { helloTimer?.cancel() } catch (_: Exception) { /* já cancelado */ }
        helloTimer = null
    }

    /** Hello-ok recebido (thread reader do OkHttp): cancela o
     *  prazo e anuncia "connected" uma única vez, sob o mesmo
     *  lock da decisão terminal — um disconnect() ou morte
     *  simultâneos não podem ser seguidos de um "connected"
     *  atrasado ressuscitando o estado no RelayService. */
    private fun onHelloOk() {
        if (!helloOkReceived.compareAndSet(false, true)) return
        cancelHelloTimer()
        synchronized(stateLock) {
            if (intentionallyClosed.get() || terminalNotified.get()) return
            onStatus("connected")
        }
    }

    /**
     * Ping imediato com o estado atual da sessão de assistência
     * (assist_active lido do supplier na hora da chamada), para o
     * sinal não esperar o ciclo de 25 s quando uma sessão começa
     * ou termina. Chamado pelo RelayService a partir do listener
     * da sessão, que só é notificado DEPOIS de o estado mudar —
     * o supplier já lê o valor novo.
     *
     * Devolve true somente se o ping entrou na fila do OkHttp.
     * false (sem socket, hello ainda não enfileirado, cliente
     * fechado/morto, fila cheia) NÃO é erro nem enfileira nada
     * especial: o próximo hello/ping periódico carrega o estado
     * (≤25 s, ou na reconexão). Diferente do tick do watchdog, um
     * false aqui não declara o socket morto — fila cheia durante
     * uma transferência grande não pode derrubar a conexão por
     * causa de um sinal; quem declara morte é o watchdog, com
     * evidência de silêncio. E true também não é "o Worker
     * gravou": num socket half-open o ping entra na fila e some;
     * o hello da reconexão (após o watchdog) corrige o registro.
     *
     * O pong de resposta é prova de vida como qualquer outro
     * (onMessage marca lastInboundAtMs antes do parse).
     */
    fun signalAssistState(): Boolean {
        if (intentionallyClosed.get() || terminalNotified.get()) return false
        if (!helloSent) return false
        val ws = socket ?: return false
        return try {
            ws.send("""{"type":"ping","assist_active":${assistActive()}}""")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Entrega um blob (base64) ao socket. Devolve true somente se
     * o OkHttp aceitou a mensagem na fila de escrita dele —
     * send() false significa socket fechando/fechado/falhado ou
     * fila acima de 16 MiB, e cliente intencionalmente fechado ou
     * já declarado morto nem tenta. Antes do P0-4 o retorno era
     * ignorado e a mensagem sumia sem rastro (metade do defeito
     * da fila de saída); quem chama agora decide o que fazer com
     * o false — o RelayService enfileira, registra ou aborta,
     * conforme o tipo da mensagem.
     *
     * true NÃO é "o Muse recebeu": é "entrou na fila do
     * transporte". Não há ack de blob no protocolo; quem prova
     * que o caminho de volta está vivo é o watchdog (pong), e
     * quem prova entrega de chunk é o ack do sendFile.
     */
    fun sendBlob(base64Data: String): Boolean {
        if (intentionallyClosed.get() || terminalNotified.get()) return false
        val ws = socket ?: return false
        return try {
            ws.send("""{"type":"blob","device_id":"$deviceId","data":"$base64Data"}""")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Descarta este cliente (instâncias nunca são reusadas: cada
     * connect() do RelayService cria um RelayClient novo).
     * [abort] = o socket presumivelmente não responde (troca de
     * cliente, rede perdida): cancel() aborta na hora, sem
     * esperar o eco do handshake de fechamento que um socket
     * half-open nunca manda — com close(1000) ele ficava zumbi
     * no aparelho e na sala até o próximo hello despejá-lo.
     * Sem [abort] (desligar, expiração): close limpo (1000), o
     * relay marca presença offline e o Muse recebe peer-offline.
     *
     * Nos dois casos o OkHttpClient próprio é desligado: cada
     * cliente tem dispatcher e pool só dele, e sem shutdown as
     * threads/conexões ociosas de cada ciclo de reconnect se
     * acumulavam no processo (defeito de 2026-12-13: ciclos de
     * ~80 s por horas). shutdown() deixa a tarefa reader em
     * curso terminar sozinha; evictAll fecha o pool ocioso — a
     * conexão WebSocket ativa não está no pool.
     */
    fun disconnect(abort: Boolean = false) {
        // Marca ANTES de fechar, sob o mesmo lock da decisão
        // terminal: depois daqui, watchdog/onFailure/onClosed não
        // avisam mais nada (ver intentionallyClosed/stateLock).
        synchronized(stateLock) {
            intentionallyClosed.set(true)
        }
        cancelPingTimer()
        cancelHelloTimer()
        try {
            if (abort) socket?.cancel() else socket?.close(1000, "done")
        } catch (_: Exception) { /* já morto */ }
        try { client.dispatcher.executorService.shutdown() } catch (_: Exception) { /* já desligado */ }
        try { client.connectionPool.evictAll() } catch (_: Exception) { /* já vazio */ }
    }
}
