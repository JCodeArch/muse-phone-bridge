package com.jonathas.musebridge

/**
 * Política de reenvio da troca de chaves E2E (P1-3): backoff até o
 * canal completar ou o Muse sair da sala, sem desistência
 * definitiva enquanto os dois lados estiverem presentes.
 *
 * O defeito que isto corrige: o reenvio antigo parava após 3
 * tentativas em 15 s (5 s fixos). Se a resposta do Muse se
 * perdesse por mais que isso — cliente ocupado, rede trocando,
 * blob descartado no caminho — o canal ficava morto com os dois
 * lados "presentes" e só o Reconectar manual recuperava. O
 * cliente Python responde a CADA troca de chaves que recebe e
 * reenvia a própria no re-handshake (muse_relay_e2e.py,
 * recv_obj), então reenviar continua convergindo: não há razão
 * de protocolo para desistir enquanto o Muse estiver na sala.
 * Desistir só criava um estado morto que o usuário tinha que
 * resolver na mão.
 *
 * Curva (intervalo antes de cada reenvio, contando a troca
 * inicial enviada quando o Muse entra na sala como t=0):
 *
 *   reenvio 1 em +5 s, 2 em +10 s, 3 em +20 s, 4 em +40 s,
 *   5 em +70 s, 6 em +100 s, 7 em +130 s, depois a cada 30 s.
 *
 * Por que assim:
 *  - Os três primeiros reenvios cabem em 20 s, dentro do menor
 *    TTL da fila de saída (30 s, respostas de assistência e
 *    progresso de upload — OutboundQueue.TTL_SHORT_MS): se a
 *    primeira resposta se perdeu, ainda há três chances de o
 *    canal voltar antes de uma resposta de assistência guardada
 *    expirar. Os dois primeiros intervalos são de 5 s (o ritmo
 *    antigo, que já provou convergir no caso comum de um blob
 *    perdido) porque nessa janela cada segundo conta para o TTL.
 *  - Até +100 s há seis reenvios dentro do TTL comum da fila
 *    (120 s, resultados de comando): um resultado guardado tem
 *    seis chances de sair antes de expirar com registro. Depois
 *    de 120 s a fila expira com registro (decisão consciente do
 *    P0-4: resultado velho não é entregue como se fosse atual),
 *    mas o reenvio CONTINUA — o canal ainda precisa voltar para
 *    os comandos seguintes, e parar de tentar não ressuscita a
 *    mensagem expirada.
 *  - O teto de 30 s é o mesmo teto do reconnect do socket e fica
 *    abaixo do watchdog de half-open (75 s de silêncio, P0-2):
 *    mesmo no ritmo mais lento há pelo menos dois reenvios por
 *    janela de watchdog, e o custo é um blob pequeno a cada
 *    30 s — nada perto de martelar o servidor. Intervalo maior
 *    (ex.: 5 min) deixaria o canal morto por minutos depois de o
 *    Muse voltar a responder, que é o defeito original com outro
 *    número.
 *  - Sem jitter: há um único telefone e um único cliente por
 *    sala; não existe manada para dessincronizar, e intervalo
 *    determinístico é o que permite ao status dizer "próximo
 *    reenvio em até X s" sem mentir.
 *
 * Quem cancela o reenvio (o RelayService, não esta política):
 * canal completou, Muse saiu da sala, socket caiu, novo
 * connect(), chave expirada, pareamento revogado, serviço
 * destruído ou desligado. Em todos esses casos o estado muda de
 * verdade e o status derivado diz o que aconteceu — nunca sobra
 * um "Preparando canal seguro..." sem reenvio ativo atrás dele.
 *
 * Como RelayWatchdog.kt e ConnectionState.kt, é política pura:
 * sem Android, sem relógio, sem I/O. Quem agenda no Handler,
 * envia e registra é o RelayService.
 */
object KeyExchangeRetryPolicy {

    /** Intervalo dos dois primeiros reenvios (janela do TTL de
     *  30 s da fila: cada segundo conta). */
    const val FIRST_DELAY_MS = 5_000L

    /** Teto do intervalo entre reenvios: mesmo teto do reconnect
     *  do socket, abaixo do watchdog de 75 s. Ver o cabeçalho. */
    const val MAX_DELAY_MS = 30_000L

    /**
     * Intervalo a esperar ANTES do reenvio número [retryNumber]
     * (1 = primeiro reenvio, 5 s depois da troca inicial).
     * [retryNumber] <= 0 não deveria acontecer (a troca inicial
     * não é reenvio); devolve o primeiro intervalo, que é o
     * comportamento seguro de "tentar logo".
     */
    fun delayBeforeRetryMs(retryNumber: Int): Long = when {
        retryNumber <= 2 -> FIRST_DELAY_MS
        retryNumber == 3 -> 10_000L
        retryNumber == 4 -> 20_000L
        else -> MAX_DELAY_MS
    }

    /**
     * Este reenvio merece linha no Histórico? Os três primeiros,
     * sim: são a evidência de que a primeira resposta se perdeu e
     * o app está reagindo. Depois disso, um a cada dez (10, 20,
     * 30...): no teto de 30 s, registrar todos encheria o
     * Histórico (100 entradas) em 50 min de canal morto e
     * empurraria para fora justamente os registros do começo do
     * problema. O contador exato de tentativas vai no snapshot de
     * diagnóstico (P1-2) e no detalhe do status, então nada se
     * perde com o registro espaçado.
     */
    fun shouldLogRetry(retryNumber: Int): Boolean =
        retryNumber in 1..3 || (retryNumber > 0 && retryNumber % 10 == 0)
}
