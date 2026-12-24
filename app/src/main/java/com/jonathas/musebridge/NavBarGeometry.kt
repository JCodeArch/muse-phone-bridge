package com.jonathas.musebridge

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Geometria pura da barra de navegação animada (referência enviada
 * pelo Jonathas em 2026-12-23: barra escura arredondada, item ativo
 * em círculo elevado que desliza, recorte/curva — notch — na barra
 * acompanhando o círculo, ícones inativos em cinza claro).
 *
 * Adaptada às 5 abas do app e à paleta roxa: círculo #7E57C2 com
 * ícone branco; barra em roxo bem escuro #241A33 (a referência é
 * preta; o roxo escuro mantém o contraste dela sem sair da paleta
 * lavanda/roxo do Bridge). Sem Android aqui: a view desenha e a
 * MainActivity anima; esta política decide posições e é testável.
 *
 * Unidade: dp (a view converte). Posição é contínua: 0f = primeira
 * aba, 4f = última; durante a animação ela interpola e o círculo,
 * o notch e a elevação dos ícones derivam dela.
 */
object NavBarGeometry {

    const val TAB_COUNT = 5

    /** Altura total do contêiner (círculo elevado + barra). */
    const val CONTAINER_HEIGHT_DP = 88f

    /** Topo da barra escura; o centro do círculo fica nesta linha,
     *  metade do círculo acima da barra, como na referência. */
    const val BAR_TOP_DP = 30f

    /** Raio do círculo do item ativo. 24 dp (48 de diâmetro) para
     *  caber 5 itens sem o notch encostar no vizinho. */
    const val CIRCLE_RADIUS_DP = 24f

    /** Folga entre o círculo e a curva do notch. */
    const val NOTCH_GAP_DP = 6f

    /** Meia-largura do recorte na borda superior da barra. */
    const val NOTCH_HALF_WIDTH_DP = CIRCLE_RADIUS_DP + 10f

    /** Profundidade do recorte abaixo do topo da barra. */
    const val NOTCH_DEPTH_DP = CIRCLE_RADIUS_DP + 4f

    const val BAR_CORNER_RADIUS_DP = 24f

    /** Quanto o ícone ativo sobe (dp) para o centro do círculo. */
    const val ICON_LIFT_DP = 16f

    /** Centro vertical do ícone em repouso (paddingTop 34 + 12). */
    const val ICON_REST_CENTER_Y_DP = BAR_TOP_DP + ICON_LIFT_DP

    /** Centro vertical do círculo (linha do topo da barra). */
    const val CIRCLE_CENTER_Y_DP = BAR_TOP_DP

    const val ANIMATION_MS = 350L

    /** Posição válida sempre dentro das abas existentes. */
    fun clampPosition(position: Float, count: Int = TAB_COUNT): Float =
        position.coerceIn(0f, max(0, count - 1).toFloat())

    /** Centro horizontal da aba [index] numa barra de [widthDp]. */
    fun centerX(index: Int, widthDp: Float, count: Int = TAB_COUNT): Float {
        if (count <= 0 || widthDp <= 0f) return 0f
        val i = index.coerceIn(0, count - 1)
        return widthDp * (i + 0.5f) / count
    }

    /** Centro do círculo para uma posição contínua (animação). */
    fun circleCenterX(position: Float, widthDp: Float, count: Int = TAB_COUNT): Float {
        if (count <= 0 || widthDp <= 0f) return 0f
        val p = clampPosition(position, count)
        return widthDp * (p + 0.5f) / count
    }

    /**
     * Meia-largura efetiva do notch: nunca passa das bordas da
     * barra (na primeira/última aba o recorte encosta no canto,
     * como na referência, sem sair da barra).
     */
    fun notchHalfWidth(centerXDp: Float, widthDp: Float): Float =
        min(NOTCH_HALF_WIDTH_DP, min(centerXDp, widthDp - centerXDp))
            .coerceAtLeast(0f)

    /**
     * Elevação do ícone [index] para a posição contínua: 1 quando
     * é o ativo (dentro do círculo), 0 quando vizinho ou além.
     * Durante o deslize o antigo desce e o novo sobe ao mesmo tempo.
     */
    fun elevation(position: Float, index: Int): Float =
        (1f - abs(position - index)).coerceIn(0f, 1f)

    /**
     * Centro horizontal do ícone [index]: em repouso é o centro da
     * aba; ao ativar, ele acompanha o círculo que desliza (no meio
     * do deslize os dois ícones envolvidos convergem para o
     * círculo, um subindo e o outro descendo). Em repouso no
     * ativo, é exatamente o centro do círculo.
     */
    fun iconCenterX(
        position: Float, index: Int, widthDp: Float,
        count: Int = TAB_COUNT
    ): Float = lerp(
        centerX(index, widthDp, count),
        circleCenterX(position, widthDp, count),
        elevation(position, index)
    )

    /**
     * Centro vertical do ícone [index]: repouso na barra
     * ([ICON_REST_CENTER_Y_DP]) e, ativo, exatamente o centro do
     * círculo ([CIRCLE_CENTER_Y_DP]) — ícone inteiro e
     * centralizado dentro do círculo, sem corte.
     */
    fun iconCenterY(position: Float, index: Int): Float = lerp(
        ICON_REST_CENTER_Y_DP,
        CIRCLE_CENTER_Y_DP,
        elevation(position, index)
    )

    fun lerp(from: Float, to: Float, fraction: Float): Float =
        from + (to - from) * fraction.coerceIn(0f, 1f)

    /** Interpolação de cor ARGB canal a canal (ícone cinza→branco). */
    fun lerpColor(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun channel(shift: Int): Int {
            val a = (from shr shift) and 0xFF
            val b = (to shr shift) and 0xFF
            return (a + (b - a) * f).toInt().coerceIn(0, 255)
        }
        return (channel(24) shl 24) or (channel(16) shl 16) or
            (channel(8) shl 8) or channel(0)
    }
}
