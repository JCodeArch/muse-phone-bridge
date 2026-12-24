package com.jonathas.musebridge

/**
 * Política pura da pílula PARAR dinâmica (pedido do Jonathas,
 * 2026-12-24, print da Shopee: "Esse botão parar tem que ser
 * dinâmico e não estático. Pois aqui por exemplo, ele
 * atrapalha" — a pílula fixa no canto inferior direito cobria
 * a aba Eu do app alvo e bloqueava o toque nela, inclusive o
 * toque do Muse).
 *
 * Regras:
 * - Arrastável para qualquer posição; ao soltar, gruda na
 *   borda mais próxima (esquerda/direita/topo/base), mantendo
 *   o outro eixo — borda cobre menos área interativa que o
 *   meio da tela, e a posição escolhida é lembrada na sessão.
 * - Ociosa, encolhe (só "■") e fica semitransparente; qualquer
 *   toque/arrasto nela restaura tamanho e opacidade. Parar
 *   continua sendo UM toque a qualquer momento (segurança):
 *   encolhida ela continua tocável e identificável.
 * - Se o Muse vai tocar perto dela (dentro do retângulo +
 *   folga), ela se desloca temporariamente para o candidato
 *   válido mais longe do toque e depois volta à posição que o
 *   usuário escolheu. Nunca cobre permanentemente o alvo.
 *
 * Geometria em px, coordenadas físicas da tela (as mesmas dos
 * comandos tap/swipe), sem dependência de Android — testável
 * por espelho (test_stop_pill.py).
 */
object StopPillPolicy {

    /** Tempo sem interação até encolher/ficar translúcida. */
    const val IDLE_SHRINK_MS = 4_000L

    /** Tempo deslocada antes de voltar à posição do usuário. */
    const val DODGE_RETURN_MS = 2_500L

    /** Folga (dp) ao redor da pílula que dispara o desvio. */
    const val DODGE_CLEARANCE_DP = 24f

    /** Movimento mínimo (dp) para virar arrasto (não clique). */
    const val DRAG_SLOP_DP = 12f

    /** Alfa da pílula ociosa (encolhida). */
    const val IDLE_ALPHA = 0.62f

    data class Pos(val x: Int, val y: Int)

    /** Mantém a pílula inteira dentro da tela, com margem. */
    fun clamp(
        pos: Pos, pillW: Int, pillH: Int,
        screenW: Int, screenH: Int, margin: Int
    ): Pos {
        val maxX = maxOf(margin, screenW - pillW - margin)
        val maxY = maxOf(margin, screenH - pillH - margin)
        return Pos(
            pos.x.coerceIn(margin, maxX),
            pos.y.coerceIn(margin, maxY)
        )
    }

    /**
     * Gruda na borda mais próxima ao soltar o arrasto: compara a
     * distância do retângulo a cada borda e encosta nela,
     * mantendo o outro eixo (limitado pela margem).
     */
    fun snapToEdge(
        pos: Pos, pillW: Int, pillH: Int,
        screenW: Int, screenH: Int, margin: Int
    ): Pos {
        val p = clamp(pos, pillW, pillH, screenW, screenH, margin)
        val distLeft = p.x - margin
        val distRight = (screenW - pillW - margin) - p.x
        val distTop = p.y - margin
        val distBottom = (screenH - pillH - margin) - p.y
        val nearest = minOf(distLeft, distRight, distTop, distBottom)
        return when (nearest) {
            distLeft -> p.copy(x = margin)
            distRight -> p.copy(x = screenW - pillW - margin)
            distTop -> p.copy(y = margin)
            else -> p.copy(y = screenH - pillH - margin)
        }
    }

    /** O toque cai na pílula (com folga)? Então ela desvia. */
    fun needsDodge(
        tapX: Int, tapY: Int, pos: Pos,
        pillW: Int, pillH: Int, clearance: Int
    ): Boolean =
        tapX >= pos.x - clearance && tapX <= pos.x + pillW + clearance &&
            tapY >= pos.y - clearance && tapY <= pos.y + pillH + clearance

    /**
     * Para onde desviar quando o Muse vai tocar em (tapX, tapY):
     * null se o toque está longe (não mexe). Senão, o candidato
     * válido (dentro da tela, sem cobrir o toque com folga) mais
     * longe do toque — espelho horizontal, acima, abaixo e os
     * cantos opostos. Se nenhum candidato libera o toque (tela
     * minúscula), devolve o mais longe mesmo assim: melhor sair
     * da frente o máximo possível que ficar sobre o alvo.
     */
    fun dodgeTarget(
        tapX: Int, tapY: Int, pos: Pos,
        pillW: Int, pillH: Int,
        screenW: Int, screenH: Int,
        margin: Int, clearance: Int
    ): Pos? {
        if (!needsDodge(tapX, tapY, pos, pillW, pillH, clearance)) {
            return null
        }
        val candidates = listOf(
            // Espelho horizontal (mesma altura, outro lado).
            Pos(screenW - pillW - margin, pos.y),
            Pos(margin, pos.y),
            // Acima / abaixo do toque, mesmo x.
            Pos(pos.x, tapY - pillH - clearance - margin),
            Pos(pos.x, tapY + clearance + margin),
            // Cantos.
            Pos(margin, margin),
            Pos(screenW - pillW - margin, margin),
            Pos(margin, screenH - pillH - margin),
            Pos(screenW - pillW - margin, screenH - pillH - margin)
        ).map { clamp(it, pillW, pillH, screenW, screenH, margin) }
            .distinct()
        fun distanceToTap(p: Pos): Long {
            val cx = (p.x + pillW / 2 - tapX).toLong()
            val cy = (p.y + pillH / 2 - tapY).toLong()
            return cx * cx + cy * cy
        }
        val clearing = candidates.filter {
            !needsDodge(tapX, tapY, it, pillW, pillH, clearance)
        }
        return (clearing.ifEmpty { candidates })
            .maxByOrNull { distanceToTap(it) }
    }
}
