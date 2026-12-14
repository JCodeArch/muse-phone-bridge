package com.jonathas.musebridge

/**
 * Estado honesto da conexão com o Muse (P0-4): política pura que
 * traduz os três fatos que o RelayService conhece — socket com o
 * servidor aberto, Muse presente na sala, canal criptografado
 * pronto — no status que a tela e a notificação mostram.
 *
 * O defeito que isto corrige: updateConnectionStatus() dizia
 * "Conectado ao Muse" só com museOnline=true, mesmo com o canal
 * E2E caído (troca de chaves sem resposta, re-handshake no meio).
 * Nesse estado o app NÃO consegue trocar mensagem nenhuma com o
 * Muse — tudo que ele mandava era descartado (ver OutboundQueue) —
 * mas a tela afirmava o contrário. Regra do Jonathas: "Conectado
 * ao Muse" só quando o Muse está na sala E o canal está pronto;
 * os demais estados dizem exatamente o que falta, sem jargão
 * ("relay" não aparece para o usuário).
 *
 * Como RelayWatchdog.kt, este arquivo é política pura (sem
 * Android, sem relógio, sem I/O): recebe os fatos prontos e
 * devolve o estado. Quem mede os fatos e escreve o status é o
 * RelayService; quem desenha é a MainActivity, a partir da
 * [statusKey] gravada em SharedPreferences "relay_state".
 *
 * As chaves ("disconnected", "waiting", "connected") são as
 * mesmas de antes do P0-4 — a tela e qualquer leitura antiga
 * continuam valendo. A única chave nova é "channel_pending", o
 * estado que antes era mentido como "connected".
 */
enum class BridgeConnectionState(
    /** Chave gravada em "relay_state"/status e lida pela tela. */
    val statusKey: String,
    /** Rótulo grande da tela (relayStatusBig). */
    val bigLabel: String,
    /** Detalhe base (relayStatusDetail e notificação), antes do
     *  sufixo da fila de saída de [detailWithQueue]. */
    val detailBase: String
) {
    // Sem socket com o servidor: nada chega nem sai. É também o
    // estado durante o backoff de reconnect (o "connecting" da
    // tentativa em si é escrito direto pelo connect(), porque
    // "tentando" é um fato do momento, não um estado derivável
    // dos três booleanos).
    // Sem socket: ou ainda tentando (backoff de reconnect) ou
    // caiu. O detalhe diz "tentando reconectar" para distinguir
    // do WAITING_PEER (conectado ao servidor, falta o Muse) —
    // ambiguidade relatada em 2026-12-14: o toast do Reconectar
    // sumia e o "Aguardando o Muse..." parecia desconectado.
    // Causas definitivas (chave expirada) escrevem detalhe
    // próprio por cima, sem passar pelo derive.
    DISCONNECTED(
        statusKey = "disconnected",
        bigLabel = "Desconectado do Muse",
        detailBase = "Tentando reconectar ao servidor..."
    ),

    // Socket aberto, mas o Muse não entrou na sala: o caminho
    // até o servidor está vivo, falta o outro lado.
    WAITING_PEER(
        statusKey = "waiting",
        bigLabel = "Aguardando o Muse...",
        detailBase = "Conectado ao servidor. Aguardando o Muse conectar."
    ),

    // Muse na sala, mas a troca de chaves ainda não completou
    // (ou um re-handshake está no meio): os dois estão "presentes"
    // e mesmo assim nenhuma mensagem cifrada pode sair. Antes do
    // P0-4 este estado era mostrado como "Conectado ao Muse".
    CHANNEL_PENDING(
        statusKey = "channel_pending",
        bigLabel = "Preparando canal seguro...",
        detailBase = "Muse na sala, mas o canal criptografado ainda não está pronto."
    ),

    // Muse na sala E canal pronto: o único estado em que
    // "Conectado ao Muse" é verdade.
    READY(
        statusKey = "connected",
        bigLabel = "Conectado ao Muse",
        detailBase = "Conectado ao Muse"
    );

    companion object {

        /**
         * Deriva o estado dos três fatos, na ordem em que cada um
         * é pré-requisito do seguinte:
         *
         *  1. sem socket ([serverConnected] falso), os outros dois
         *     fatos são resíduo de uma época anterior (museOnline e
         *     crypto.ready podem continuar true depois de uma queda
         *     até os callbacks limparem) — o estado é DISCONNECTED;
         *  2. com socket e sem Muse na sala, WAITING_PEER — mesmo
         *     que um canal de uma época anterior ainda conste
         *     pronto, não há com quem falar;
         *  3. com Muse na sala e canal não pronto,
         *     CHANNEL_PENDING;
         *  4. só com os três, READY.
         */
        fun derive(
            serverConnected: Boolean,
            museOnline: Boolean,
            channelReady: Boolean
        ): BridgeConnectionState = when {
            !serverConnected -> DISCONNECTED
            !museOnline -> WAITING_PEER
            !channelReady -> CHANNEL_PENDING
            else -> READY
        }

        /**
         * Detalhe a mostrar: o [detailBase] do estado mais, quando
         * há mensagens na fila de saída (OutboundQueue), o sufixo
         * " • N mensagem(ns) aguardando envio". A fila faz parte do
         * status honesto: se um resultado de comando está esperando
         * o canal voltar, a tela diz isso em vez de deixar o
         * usuário achar que já foi entregue. Com a fila vazia, o
         * detalhe é só a base — nada de "0 mensagens aguardando".
         * [queuedCount] negativo (não deveria acontecer: é o
         * tamanho de uma fila) é tratado como zero.
         */
        fun detailWithQueue(
            state: BridgeConnectionState,
            queuedCount: Int
        ): String {
            if (queuedCount <= 0) return state.detailBase
            val noun = if (queuedCount == 1) "mensagem" else "mensagens"
            return "${state.detailBase} • $queuedCount $noun aguardando envio"
        }

        /**
         * Detalhe completo do status (P1-3): o de [detailWithQueue]
         * mais, no estado CHANNEL_PENDING, o que o reenvio
         * automático da troca de chaves está fazendo. Antes do
         * P1-3 o reenvio desistia após 3 tentativas e o detalhe
         * pedia Reconectar; agora ele não desiste enquanto o Muse
         * estiver na sala (KeyExchangeRetryPolicy), então o texto
         * precisa dizer que está tentando — e quantas vezes já
         * tentou — em vez de um "Preparando..." eterno sem sinal
         * de vida, ou de pedir uma ação manual que não é mais
         * necessária.
         *
         * [retryAttempt] é quantos reenvios já saíram nesta época
         * (0 = só a troca inicial, aguardando a primeira resposta);
         * [nextRetryDelayMs] é o intervalo até o próximo reenvio
         * agendado. O texto diz "em até X s" porque o Handler pode
         * atrasar (Doze/HyperOS) e o detalhe não é reescrito a
         * cada segundo — prometer o instante exato seria mentir.
         *
         * Se [retryActive] for falso com o canal ainda não pronto,
         * algo parou o reenvio sem mudar os fatos (não deveria
         * acontecer: todo cancelamento muda o estado derivado) —
         * aí o detalhe volta a pedir o Reconectar, porque um
         * canal pendente sem reenvio ativo é um beco sem saída e a
         * tela tem que dizer isso em vez de fingir progresso.
         *
         * Fora de CHANNEL_PENDING o reenvio não aparece: nos
         * outros estados ele ou já completou (READY) ou não faz
         * sentido (sem socket/sem Muse), e o detalhe continua o
         * de sempre — inclusive "Conectado ao Muse" seco no READY,
         * sem contador grudado depois da recuperação.
         */
        fun detail(
            state: BridgeConnectionState,
            queuedCount: Int,
            retryAttempt: Int,
            retryActive: Boolean,
            nextRetryDelayMs: Long
        ): String {
            val base = detailWithQueue(state, queuedCount)
            if (state != CHANNEL_PENDING) return base
            if (!retryActive) {
                return "$base O reenvio automático parou. " +
                    "Toque em Reconectar."
            }
            val nextSeconds = (nextRetryDelayMs / 1000).coerceAtLeast(1)
            return if (retryAttempt <= 0) {
                "$base Aguardando a resposta do Muse; se ela não " +
                    "vier, a troca de chaves é reenviada " +
                    "automaticamente em até ${nextSeconds}s."
            } else {
                "$base Reenviando a troca de chaves " +
                    "automaticamente (tentativa $retryAttempt; " +
                    "próxima em até ${nextSeconds}s)."
            }
        }
    }
}
