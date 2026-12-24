package com.jonathas.musebridge

/**
 * Transparência da sessão em tempo real (regra do Jonathas,
 * 2026-12-21): "já solicitei 2x e não consigo acompanhar o que
 * está fazendo ou se está fazendo algo quando inicia. Pois fico
 * vendo apenas o relógio andando os 15 minutos. O usuário quer
 * saber se o que ele solicitou está sendo feito. O que está
 * sendo feito. O momento que está fazendo e etc... e sem
 * demora. Se não houver uma conexão rápida o usuário quer
 * saber também. Quando dá certo e quando não. Não dá pra ficar
 * esperando 15 minutos."
 *
 * Causa raiz do assist-start perdido naquela noite: o idle de
 * 3 min começava no toque em Iniciar, antes de o Muse conectar
 * ou confirmar recebimento; o assist-start inicial não sai sem
 * Muse na sala (o Worker descarta blob sem par) e o reenvio só
 * acontecia na conclusão do canal — quando o Muse finalmente
 * conectou, a sessão já tinha morrido por idle e nada foi
 * reenviado. O usuário só via o relógio.
 *
 * Correção (esta política + fiação em AssistSession/RelayService):
 * - O assist-start é reenviado a cada RESEND_INTERVAL_MS
 *   enquanto a sessão estiver ativa, o Muse estiver na sala
 *   com canal pronto e ele ainda não tiver confirmado
 *   recebimento (ack assinado assist_ack ou primeiro comando
 *   validado). Objetivo continua só no canal cifrado.
 * - O idle de 3 min só começa depois da confirmação: antes
 *   disso quem limita a espera é a expiração de 15 min, com
 *   avisos visíveis em 30 s e 90 s (uma vez cada, sem spam).
 * - A aba Ajuda mostra fase + decorrido + linha do tempo com
 *   horário de cada fato; o relógio de 15 min vira secundário.
 *
 * Política pura, sem Android (test_assist_transparency.py
 * espelha a tabela-verdade e confere a fiação).
 */
object AssistTransparencyPolicy {

    /** Reenvio do assist-start até o Muse confirmar. */
    // 3 s (2026-12-24): com 10 s, um assist-start perdido no
    // instante da conexão custava até 10 s de espera muda. O
    // reenvio imediato na conexão continua sendo o caminho
    // normal; isto é só a rede de segurança.
    const val RESEND_INTERVAL_MS = 3_000L
    /** Primeiro aviso "Muse ainda não conectou". */
    const val WARN1_MS = 30_000L
    /** Segundo aviso (escalada, uma vez só). */
    const val WARN2_MS = 90_000L
    /** Teto de eventos na linha do tempo persistida. */
    const val MAX_TIMELINE_EVENTS = 40

    /**
     * Reenviar o assist-start agora? Só com sessão ativa, sem
     * confirmação do Muse, com Muse na sala e canal pronto
     * (sem par na sala o Worker descarta o blob — enviar seria
     * fingir entrega) e respeitado o intervalo desde o último
     * envio (lastSentAtMs = 0 significa nunca enviado).
     */
    fun shouldResendAssistStart(
        sessionActive: Boolean,
        acked: Boolean,
        museOnline: Boolean,
        channelReady: Boolean,
        lastSentAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (!sessionActive || acked) return false
        if (!museOnline || !channelReady) return false
        if (lastSentAtMs <= 0L) return true
        return nowMs - lastSentAtMs >= RESEND_INTERVAL_MS
    }

    /**
     * Nível de aviso de espera devido agora: 0 = nenhum,
     * 1 = aviso de 30 s, 2 = escalada de 90 s. Cada nível sai
     * uma vez só (warnedMask bit 0 = nível 1 já saiu, bit 1 =
     * nível 2). Depois da confirmação do Muse não há aviso de
     * espera — a devolutiva dele é quem informa.
     */
    fun warningLevelDue(
        sessionActive: Boolean,
        acked: Boolean,
        elapsedMs: Long,
        warnedMask: Int
    ): Int {
        if (!sessionActive || acked) return 0
        if (elapsedMs >= WARN2_MS && warnedMask and 2 == 0) return 2
        if (elapsedMs >= WARN1_MS && warnedMask and 1 == 0) return 1
        return 0
    }

    /** Fase visível da sessão, derivada de fatos (nunca chute). */
    enum class Phase {
        /** Pedido feito, Muse ainda não confirmou recebimento. */
        WAITING_MUSE,
        /** Muse confirmou e está trabalhando (sem devolutiva
         *  mais específica, ou última devolutiva info). */
        WORKING,
        /** Última devolutiva: precisa do toque do usuário. */
        NEEDS_TAP,
        /** Devolutiva terminal de sucesso (sessão encerrando). */
        DONE,
        /** Devolutiva terminal de falha (sessão encerrando). */
        FAILED,
        /** Sem sessão ativa. */
        IDLE
    }

    fun phase(
        sessionActive: Boolean,
        acked: Boolean,
        lastFeedbackStatus: String?
    ): Phase {
        if (!sessionActive) return Phase.IDLE
        return when (lastFeedbackStatus) {
            "needs_tap" -> Phase.NEEDS_TAP
            "done" -> Phase.DONE
            "failed" -> Phase.FAILED
            else -> if (acked) Phase.WORKING else Phase.WAITING_MUSE
        }
    }

    /** Manchete honesta da fase, com decorrido quando é espera. */
    fun headline(phase: Phase, elapsedMs: Long): String {
        val secs = (elapsedMs / 1000).coerceAtLeast(0)
        return when (phase) {
            Phase.WAITING_MUSE ->
                "Aguardando o Muse conectar… (${secs}s)"
            Phase.WORKING -> "Muse conectado e trabalhando"
            Phase.NEEDS_TAP -> "Aguardando seu toque"
            Phase.DONE -> "Concluído"
            Phase.FAILED -> "Não foi possível"
            Phase.IDLE -> "Pronto para começar"
        }
    }

    /** Texto do aviso de espera (tela + notificação), por nível.
     *  Carrega a dica da chave (2026-12-23): se ele trocou a
     *  chave e não enviou a nova, o Muse entra na sala errada
     *  e a espera nunca resolve — a dica diz isso sem expor o
     *  valor da chave na notificação. */
    fun warningText(level: Int): String = when (level) {
        2 -> "O Muse ainda não conectou (mais de 90 segundos). " +
            "Ele pode estar indisponível agora. " +
            KeyNoticePolicy.WAITING_HINT + " Você pode " +
            "continuar aguardando ou cancelar tocando em " +
            "\"Parar agora\" — seu pedido continua registrado " +
            "aqui e ele recebe assim que conectar."
        else -> "O Muse ainda não conectou. Verifique se ele " +
            "está disponível. " + KeyNoticePolicy.WAITING_HINT +
            " Você pode aguardar ou cancelar " +
            "tocando em \"Parar agora\"."
    }

    /** Rótulo genérico e honesto de uma ação executada, sem
     *  expor conteúdo de tela nem objetivo além do declarado. */
    fun actionEventText(action: String): String = when (action) {
        "assist_screen" -> "Muse leu a tela"
        "assist_tap" -> "Muse tocou na tela"
        "assist_swipe", "assist_scroll" -> "Muse rolou a tela"
        "assist_type" -> "Muse digitou num campo"
        "assist_speak" -> "Muse falou no celular"
        "assist_open", "assist_open_settings" ->
            "Muse abriu uma tela"
        "assist_flashlight" -> "Muse mexeu na lanterna"
        else -> "Muse executou uma ação no aparelho"
    }
}
