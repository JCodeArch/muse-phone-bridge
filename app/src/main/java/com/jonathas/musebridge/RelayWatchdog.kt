package com.jonathas.musebridge

/**
 * Política de detecção de socket half-open do relay (P0-2).
 *
 * O problema: quando a rede cai sem aviso (modo avião, troca de
 * Wi-Fi para dados móveis, NAT que expira a tradução, torre que
 * some), o socket TCP continua "aberto" dos dois lados — nenhum
 * dos lados recebe FIN/RST. No OkHttp, sem pingInterval, isso
 * significa que onFailure/onClosed NUNCA disparam: o app acredita
 * estar conectado para sempre, o guarda de idempotência de
 * RelayService.connect() bloqueia qualquer reconnect e o Muse
 * nunca mais alcança o celular até o processo morrer.
 *
 * A prova de vida já existia no protocolo: o app manda
 * {"type":"ping"} a cada 25 s e o Worker responde {"type":"pong"}
 * (e renova a presença). O que faltava era o app PRESTAR ATENÇÃO
 * no pong — e em qualquer frame de entrada. Esta política decide,
 * a partir do silêncio de entrada, quando a conexão deve ser
 * declarada morta. Ela é pura (sem Android, sem relógio próprio:
 * recebe os instantes prontos) para poder ser testada isolada;
 * quem mede o tempo e age é o RelayClient.
 *
 * Por que 75 s de silêncio (3 ciclos de ping sem nenhum frame):
 *  - 1 ciclo (25 s) seria frágil: um pong atrasado por congestiona-
 *    mento, troca de rede rápida ou Doze curto derrubaria uma
 *    conexão saudável, e cada reconnect custa um novo handshake
 *    E2E completo.
 *  - 3 ciclos toleram dois pongs perdidos/atrasados seguidos e
 *    ainda detectam a morte em ~75 s, bem abaixo da expiração de
 *    presença do Worker (120 s sem ping/hello): o reconnect
 *    (backoff inicial de 5 s) + hello renovam a presença antes de
 *    o watcher de presença enxergar o celular offline — ou seja,
 *    uma queda de rede curta nem aparece como "celular offline".
 *  - Mais que isso (ex.: 5 min) deixaria o app surdo por tempo
 *    demais: comandos do Muse se perderiam em silêncio, que é
 *    exatamente o defeito que o P0-2 corrige.
 *
 * A exceção da suspensão: elapsedRealtime inclui o tempo de sono
 * profundo do aparelho. Se o processo/thread foi congelado
 * (Doze, HyperOS suspendendo o app em segundo plano), o tick do
 * watchdog atrasa junto — e o silêncio medido inclui tempo em que
 * NEM o ping saiu, quanto mais o pong pôde voltar. Declarar morto
 * nesse caso puniria uma conexão que talvez esteja viva. Por
 * isso: se o próprio tick atrasou mais de 2 intervalos (> 50 s
 * desde o tick anterior, quando o esperado é 25 s), a decisão é
 * "não declara morto"; o RelayClient reseta a linha de base do
 * silêncio, manda um ping na hora e os ciclos seguintes decidem
 * com evidência fresca. Se o socket estiver mesmo morto, ele é
 * declarado morto 75 s depois do despertar — tarde, mas nunca
 * errado por culpa do congelamento.
 */
object RelayWatchdogPolicy {

    /** Intervalo do ping de aplicação {"type":"ping"}: mantém a
     *  sala do relay acordada, renova a presença no Worker e gera
     *  o pong que prova que o caminho de volta está vivo. */
    const val PING_INTERVAL_MS = 25_000L

    /** Silêncio de entrada (nenhum frame: sem pong, sem blob, sem
     *  peer-online/offline, sem hello-ok) a partir do qual a
     *  conexão é declarada morta. 3 ciclos de ping — ver o
     *  cabeçalho do arquivo para a justificativa completa. */
    const val INBOUND_TIMEOUT_MS = 75_000L

    /** Atraso do próprio tick acima do qual se conclui que o
     *  processo/thread estava suspenso (Doze/HyperOS), e não que
     *  a rede morreu: 2 intervalos de ping. Um tick normal chega
     *  a cada ~25 s; passar de 50 s só acontece se a thread não
     *  pôde rodar — o silêncio medido nesse período não é
     *  evidência contra a conexão. */
    const val TICK_SUSPENSION_GAP_MS = 2 * PING_INTERVAL_MS

    /**
     * O tick atual atrasou a ponto de indicar suspensão do
     * processo? [nowMs] e [lastTickMs] são instantes de
     * SystemClock.elapsedRealtime() (monotônico, inclui sono
     * profundo). Estritamente maior que 2 intervalos: um atraso
     * de exatamente 50 s ainda é tratado como tick válido.
     */
    fun tickWasSuspended(nowMs: Long, lastTickMs: Long): Boolean =
        nowMs - lastTickMs > TICK_SUSPENSION_GAP_MS

    /**
     * A conexão deve ser declarada morta neste tick?
     *
     * Morta somente se as duas condições valem:
     *  1. o silêncio de entrada já dura pelo menos
     *     [INBOUND_TIMEOUT_MS] ([nowMs] - [lastInboundMs] >= 75 s;
     *     o limite é inclusivo para a detecção não escorregar um
     *     ciclo inteiro por um milissegundo); e
     *  2. o tick NÃO estava suspenso (ver [tickWasSuspended]) —
     *     silêncio medido com a thread congelada não prova nada.
     *
     * Instantes fora de ordem (lastInboundMs no futuro, o que o
     * relógio monotônico não produz) geram silêncio negativo e
     * portanto "não morto": na dúvida, não derruba.
     */
    fun shouldDeclareDead(
        nowMs: Long,
        lastInboundMs: Long,
        lastTickMs: Long
    ): Boolean {
        if (tickWasSuspended(nowMs, lastTickMs)) return false
        return nowMs - lastInboundMs >= INBOUND_TIMEOUT_MS
    }
}
