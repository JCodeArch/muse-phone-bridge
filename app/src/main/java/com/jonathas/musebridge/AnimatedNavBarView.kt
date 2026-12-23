package com.jonathas.musebridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Fundo da barra de navegação animada (referência do Jonathas,
 * 2026-12-23): barra roxo bem escuro arredondada com um recorte
 * curvo (notch) na borda superior e o círculo roxo do item ativo
 * elevado dentro do recorte. A MainActivity anima [position]
 * (0..4 contínuo) e esta view só desenha — círculo e notch
 * acompanham juntos, como na referência.
 *
 * Os botões das abas (ícone + rótulo, clicáveis e acessíveis)
 * ficam por cima, em views de verdade; aqui não há toque nem
 * texto, só o desenho. Redesenho é um Path + um círculo por
 * quadro: leve mesmo em aparelho fraco.
 */
class AnimatedNavBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Posição contínua do item ativo (0f..4f). */
    var position: Float = 0f
        set(value) {
            field = NavBarGeometry.clampPosition(value)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Roxo bem escuro: o preto da referência, na paleta do app.
        color = Color.parseColor("#241A33")
        style = Paint.Style.FILL
    }
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7E57C2")
        style = Paint.Style.FILL
        // Sombra suave para o círculo "flutuar" sobre a barra.
        setShadowLayer(dp(6f), 0f, dp(3f), Color.argb(90, 45, 35, 56))
    }
    private val barPath = Path()

    init {
        // Sombra do círculo exige camada de software neste desenho.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val widthDp = w / density
        val cx = dp(NavBarGeometry.circleCenterX(position, widthDp))
        val barTop = dp(NavBarGeometry.BAR_TOP_DP)
        val corner = dp(NavBarGeometry.BAR_CORNER_RADIUS_DP)
        val halfNotch = dp(
            NavBarGeometry.notchHalfWidth(cx / density, widthDp)
        )
        val depth = dp(NavBarGeometry.NOTCH_DEPTH_DP)
        val radius = dp(NavBarGeometry.CIRCLE_RADIUS_DP)

        // Barra: cantos arredondados e, na borda superior, a curva
        // côncava do notch descendo ao redor do círculo e voltando.
        barPath.reset()
        barPath.moveTo(0f, barTop + corner)
        barPath.quadTo(0f, barTop, corner, barTop)
        val notchLeft = (cx - halfNotch).coerceAtLeast(corner)
        val notchRight = (cx + halfNotch).coerceAtMost(w - corner)
        barPath.lineTo(notchLeft, barTop)
        // Curva de entrada: sai horizontal, desce abraçando o círculo.
        barPath.cubicTo(
            cx - halfNotch * 0.45f, barTop,
            cx - radius - dp(NavBarGeometry.NOTCH_GAP_DP),
            barTop + depth * 0.55f,
            cx, barTop + depth
        )
        // Curva de saída, espelhada.
        barPath.cubicTo(
            cx + radius + dp(NavBarGeometry.NOTCH_GAP_DP),
            barTop + depth * 0.55f,
            cx + halfNotch * 0.45f, barTop,
            notchRight, barTop
        )
        barPath.lineTo(w - corner, barTop)
        barPath.quadTo(w, barTop, w, barTop + corner)
        barPath.lineTo(w, h - corner)
        barPath.quadTo(w, h, w - corner, h)
        barPath.lineTo(corner, h)
        barPath.quadTo(0f, h, 0f, h - corner)
        barPath.close()
        canvas.drawPath(barPath, barPaint)

        // Círculo do item ativo, centro na linha do topo da barra:
        // metade acima, metade dentro do recorte.
        canvas.drawCircle(cx, barTop, radius, circlePaint)
    }
}
