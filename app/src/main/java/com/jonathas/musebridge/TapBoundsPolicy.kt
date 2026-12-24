package com.jonathas.musebridge

/**
 * Limites tocáveis da tela para tap/swipe por coordenada.
 *
 * Causa do defeito (2026-12-24, Shopee): `resources.displayMetrics`
 * num AccessibilityService devolve a altura ÚTIL da janela do
 * serviço (sem status bar e sem barra de navegação do sistema),
 * menor que a tela física. No aparelho do Jonathas: dump até
 * y=2545, tela física 1280x2772 e a barra inferior do app alvo
 * (aba "Eu" da Shopee, centro ~y=2620) caía fora do limite —
 * todo tap nela voltava action_blocked/out_of_bounds, e tap
 * dentro do limite acertava o produto acima da barra.
 *
 * Correção: limites = tela FÍSICA menos os insets das barras do
 * sistema (status bar no topo, barra de navegação/gestos embaixo).
 * Assim a barra inferior do app alvo é alcançável, mas toque nas
 * system bars (abrir notificações, gesto de voltar/home) continua
 * recusado. Insets negativos ou maiores que a tela são tratados
 * como 0 / tela inteira, nunca invertendo o retângulo.
 */
object TapBoundsPolicy {

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun contains(x: Int, y: Int): Boolean =
            x >= left && x < right && y >= top && y < bottom
    }

    fun tappableBounds(
        physicalWidth: Int,
        physicalHeight: Int,
        statusBarInset: Int,
        navigationBarInset: Int
    ): Bounds {
        val w = physicalWidth.coerceAtLeast(0)
        val h = physicalHeight.coerceAtLeast(0)
        val top = statusBarInset.coerceIn(0, h)
        val bottom = (h - navigationBarInset.coerceAtLeast(0)).coerceIn(top, h)
        return Bounds(left = 0, top = top, right = w, bottom = bottom)
    }
}
