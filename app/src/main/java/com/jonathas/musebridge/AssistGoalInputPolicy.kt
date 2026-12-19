package com.jonathas.musebridge

/**
 * Estado da caixa de objetivo da aba Ajuda (pedido do Jonathas,
 * 2026-12-19, depois do teste real na #233):
 *
 * - ao iniciar a sessão, a caixa limpa e fica DESABILITADA
 *   (junto com o botão de microfone) enquanto o Muse trabalha —
 *   o objetivo em execução aparece no cartão "OBJETIVO", a caixa
 *   não é lugar de digitar o próximo pedido no meio da sessão;
 * - ao finalizar (PARAR, expiração, idle, qualquer fim), a
 *   caixa continua limpa e volta HABILITADA para um novo pedido.
 *
 * Política pura, sem Android, para a tabela-verdade ser
 * testável fora do aparelho (test_assist_goal_input_ui.py
 * espelha estes casos e confere a fiação na MainActivity).
 * Quem aplica é refreshAssistSection(), que roda a cada 500 ms:
 * por isso limpar é idempotente — durante a sessão qualquer
 * texto que apareça na caixa (ex.: estado restaurado após
 * rotação) é limpo de novo, e a transição rodando -> encerrada
 * limpa uma última vez antes de reabilitar.
 */
object AssistGoalInputPolicy {

    data class State(
        /** Limpar o texto da caixa agora (só aplica se houver texto). */
        val clearText: Boolean,
        /** Caixa editável (false durante a sessão). */
        val inputEnabled: Boolean,
        /** Botão de microfone tocável (false durante a sessão). */
        val micEnabled: Boolean
    )

    fun resolve(sessionRunning: Boolean, wasRunning: Boolean): State =
        State(
            clearText = sessionRunning || wasRunning,
            inputEnabled = !sessionRunning,
            micEnabled = !sessionRunning
        )
}
