package com.jonathas.musebridge

/**
 * Devolutiva da sessão de assistência (regras do Jonathas,
 * 2026-12-20, depois de pedir "desligar meus dados móveis" e
 * ficar esperando sem resposta):
 *
 * 1. "Ao invés de deixar o usuário lá esperando. Você fazer uma
 *    devolutiva informando. E não deixar lá e não fazer nada"
 * 2. "Se o comando não pode ser executado, devolva uma mensagem
 *    amigável ao usuário"
 * 3. "O app tem que receber uma notificação e limpar o caixa
 *    de pedido"
 *
 * O Muse envia `assist_feedback` pelo mesmo envelope assinado
 * da sessão (session_id + seq + HMAC, validado em
 * AssistSession.validate) com um status e uma mensagem curta
 * em pt-BR:
 *
 * - "info": progresso ("recebi o pedido, vou abrir a tela…").
 *   A sessão continua; caixa segue desabilitada; notificação e
 *   texto na aba Ajuda informam o que está acontecendo.
 * - "needs_tap": a ação é só do sistema (dados móveis, Wi-Fi,
 *   modo avião…) e precisa do toque do Jonathas. A sessão
 *   continua aberta aguardando (ele toca e o Muse confere),
 *   mas a notificação/mensagem aparece na hora — a caixa não
 *   fica travada sem explicação: a explicação está na tela e
 *   na notificação.
 * - "done": concluído. Terminal: notificação, devolutiva no
 *   cartão da última sessão, sessão encerrada (moldura some),
 *   caixa de pedido limpa e reabilitada.
 * - "failed": não foi possível (com o motivo amigável e o
 *   caminho possível). Terminal, igual ao "done".
 *
 * A mensagem é TEXTO PARA EXIBIÇÃO (notificação + aba Ajuda),
 * nunca instrução: nada no app interpreta o conteúdo. Ela é
 * sanitizada aqui (espaços/controles colapsados) e limitada a
 * MAX_MESSAGE_CHARS — devolutiva é frase curta, não relatório;
 * o resumo longo vai para o chat. Status desconhecido ou
 * mensagem vazia são recusados sem tocar na sessão.
 *
 * Política pura, sem Android, para a tabela-verdade ser
 * testável fora do aparelho (test_assist_feedback.py espelha
 * estes casos e confere a fiação).
 */
object AssistFeedbackPolicy {

    const val MAX_MESSAGE_CHARS = 280

    val STATUSES = setOf("info", "needs_tap", "done", "failed")

    data class Decision(
        val status: String,
        /** Mensagem sanitizada, pronta para exibir/notificar. */
        val message: String,
        /** done/failed: encerra a sessão (moldura some, caixa
         *  limpa e reabilita). info/needs_tap: sessão continua. */
        val terminal: Boolean,
        /** Título da notificação e do cartão, por status. */
        val title: String
    )

    /** null = recusar (status desconhecido ou mensagem vazia
     *  depois de sanitizar); a sessão fica intacta. */
    fun resolve(rawStatus: String, rawMessage: String): Decision? {
        val status = rawStatus.trim().lowercase()
        if (status !in STATUSES) return null
        val message = sanitize(rawMessage)
        if (message.isEmpty()) return null
        return Decision(
            status = status,
            message = message,
            terminal = status == "done" || status == "failed",
            title = titleFor(status)
        )
    }

    fun titleFor(status: String): String = when (status) {
        "done" -> "Muse concluiu"
        "failed" -> "Muse não conseguiu"
        "needs_tap" -> "Muse precisa do seu toque"
        else -> "Muse está trabalhando"
    }

    /** Colapsa qualquer sequência de espaços/controles (inclui
     *  quebras de linha e caracteres de controle) num espaço
     *  só, apara as pontas e corta no teto. Notificação e
     *  cartão mostram uma frase limpa, sem truque de layout. */
    fun sanitize(raw: String): String {
        val collapsed = raw.replace(Regex("[\\s\\p{Cc}]+"), " ").trim()
        return if (collapsed.length <= MAX_MESSAGE_CHARS) collapsed
        else collapsed.take(MAX_MESSAGE_CHARS - 1).trimEnd() + "…"
    }
}
