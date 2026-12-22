package com.jonathas.musebridge

/**
 * Limpeza da aba Ajuda ao encerrar a sessão (pedido do Jonathas,
 * 2026-12-22): "faltou remover o histórico depois que encerra a
 * sessão... quando termina de resolver alguma coisa tem que limpar
 * tudo pra que uma nova sessão ocorra".
 *
 * Desenho: a linha do tempo, a devolutiva e o objetivo são
 * apagados no fim da sessão (memória + espelho em prefs), em
 * qualquer caminho de encerramento. Só resta uma confirmação
 * breve do resultado, visível por [RESULT_VISIBLE_MS] para quem
 * está olhando a aba Ajuda no momento do fim; depois disso a
 * tela volta ao estado limpo, pronta para nova sessão. Quem
 * estava em outro app recebe a notificação do resultado, que
 * não depende desta janela. O Histórico geral (aba Início) e a
 * auditoria não são tocados: a limpeza é só da exibição da
 * sessão na aba Ajuda.
 */
object AssistSessionCleanupPolicy {

    /** Janela da confirmação breve do resultado após o fim.
     *  8 s (era 30 s): ela nunca bloqueia caixa/Iniciar, e 30 s
     *  lia como demora para a próxima sessão (2026-12-22).
     *  Tocar na caixa de novo pedido dispensa na hora. */
    const val RESULT_VISIBLE_MS = 8_000L

    /**
     * A confirmação breve aparece só sem sessão rodando e dentro
     * da janela após o encerramento. Sessão nova, app reaberto
     * no dia seguinte ou processo recriado depois da janela:
     * tela limpa, histórico antigo não ressuscita.
     */
    fun showResult(
        nowMs: Long,
        lastEndAtMs: Long,
        sessionRunning: Boolean
    ): Boolean {
        if (sessionRunning) return false
        if (lastEndAtMs <= 0L) return false
        val elapsed = nowMs - lastEndAtMs
        return elapsed in 0..RESULT_VISIBLE_MS
    }

    /**
     * A linha do tempo é exibição da sessão EM ANDAMENTO. Sem
     * sessão rodando ela nunca aparece, mesmo que um espelho
     * antigo ainda exista em prefs (build anterior/processo
     * morto): histórico encerrado não volta para a tela.
     */
    fun showTimeline(
        sessionRunning: Boolean,
        eventCount: Int
    ): Boolean = sessionRunning && eventCount > 0
}
