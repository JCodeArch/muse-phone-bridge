package com.jonathas.musebridge

/**
 * Latência da sessão (pedido do Jonathas, 2026-12-24: "o tempo
 * de resposta tem que ser mais rápido"). Política pura de
 * medição: formata os marcos ponta a ponta (pedido → sinal →
 * Muse conectou → ack → primeiro feedback) para a linha do
 * tempo da aba Ajuda e para o Histórico, de onde sai o p50
 * real em vez de achismo. Sem Android, sem relógio: quem marca
 * os instantes é AssistSession/RelayService.
 */
object LatencyPolicy {

    /** "850ms", "3,2s", "1min05s" — curto para a timeline. */
    fun formatElapsed(ms: Long): String {
        if (ms < 0) return "?"
        if (ms < 1_000) return "${ms}ms"
        if (ms < 60_000) {
            val tenths = (ms / 100).toInt()
            return "${tenths / 10},${tenths % 10}s"
        }
        val totalSec = ms / 1_000
        return "${totalSec / 60}min%02ds".format(totalSec % 60)
    }

    /**
     * Resumo de uma linha dos marcos conhecidos (0 = marco não
     * aconteceu). Ex.: "pedido→ack 4,1s · pedido→feedback 6,0s".
     * Vazio se nenhum marco além do pedido existe.
     */
    fun summary(
        startedAtMs: Long,
        signalAtMs: Long,
        museConnectedAtMs: Long,
        ackedAtMs: Long,
        firstFeedbackAtMs: Long
    ): String {
        if (startedAtMs <= 0) return ""
        val parts = mutableListOf<String>()
        if (signalAtMs > 0) {
            parts.add("pedido→sinal " +
                formatElapsed(signalAtMs - startedAtMs))
        }
        if (museConnectedAtMs > 0) {
            parts.add("pedido→Muse " +
                formatElapsed(museConnectedAtMs - startedAtMs))
        }
        if (ackedAtMs > 0) {
            parts.add("pedido→ack " +
                formatElapsed(ackedAtMs - startedAtMs))
        }
        if (firstFeedbackAtMs > 0) {
            parts.add("pedido→feedback " +
                formatElapsed(firstFeedbackAtMs - startedAtMs))
        }
        return parts.joinToString(" · ")
    }
}
