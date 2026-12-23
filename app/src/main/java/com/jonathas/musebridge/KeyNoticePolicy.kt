package com.jonathas.musebridge

/**
 * Aviso "envie a chave nova" (pedido do Jonathas, 2026-12-23:
 * "Não tem como avisar que e necessário o envio da chave para
 * entrar na sala?").
 *
 * Causa do episódio: a chave tinha mudado, o Muse tentava
 * conectar com a antiga (sala errada — celular "fora da sala")
 * e as sessões falhavam em silêncio; ele ficou aguardando sem
 * saber que precisava enviar a chave nova no chat.
 *
 * Regras:
 * - Revogar/trocar a chave mostra na hora o aviso com copiar/
 *   compartilhar (MainActivity.revokePairing): a chave antiga
 *   morre e o Muse só entra na sala nova com a chave nova.
 * - Sessão aguardando Muse sem ack há >= 30 s mostra a dica
 *   na tela (com atalho copiar) e o aviso de espera da linha
 *   do tempo/notificação carrega a mesma dica — sem o valor
 *   da chave, nunca: notificação e log não levam segredo.
 * - A aba Chave explica permanentemente que cada troca exige
 *   reenviar.
 *
 * Política pura, sem Android (test_key_notice.py espelha a
 * tabela-verdade e confere a fiação).
 */
object KeyNoticePolicy {

    /** Espera sem ack a partir da qual a dica aparece (mesmo
     *  marco do primeiro aviso de espera, WARN1). */
    const val WAITING_HINT_MS = 30_000L

    /** Aviso imediato ao gerar/trocar/revogar a chave. */
    const val NEW_KEY_NOTICE =
        "Chave nova gerada — envie esta chave para o Muse no " +
            "chat para ele conseguir conectar. A chave antiga " +
            "não vale mais: sem a nova, ele entra na sala " +
            "errada e a sessão fica aguardando."

    /** Explicação permanente na aba Chave. */
    const val KEY_TAB_EXPLANATION =
        "Esta chave é a porta da sala de conexão: o Muse só " +
            "conecta com a chave atual. Toda vez que você " +
            "revogar/trocar a chave, envie a nova para o Muse " +
            "no chat — senão ele tenta a antiga e a sessão " +
            "fica aguardando sem conectar."

    /** Dica na sessão aguardando (tela, linha do tempo e
     *  notificação — sem o valor da chave). */
    const val WAITING_HINT =
        "Se você trocou a chave, envie a chave atual para o " +
            "Muse no chat: com a chave antiga ele não entra " +
            "nesta sala."

    /** Mostrar a dica de chave na espera? Só com sessão ativa,
     *  sem ack do Muse e espera >= WAITING_HINT_MS. Depois do
     *  ack a dica some — ele já entrou na sala certa. */
    fun shouldShowWaitingHint(
        sessionActive: Boolean,
        acked: Boolean,
        elapsedMs: Long
    ): Boolean =
        sessionActive && !acked && elapsedMs >= WAITING_HINT_MS
}
