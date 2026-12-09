package com.jonathas.musebridge

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator

/**
 * Indicador visual do toque do Muse (Frente A — prioridade do
 * Jonathas: ele quer VER onde o Muse vai clicar).
 *
 * Overlay TYPE_ACCESSIBILITY_OVERLAY desenhado pelo MuseAssistService:
 * a janela NÃO intercepta toque (FLAG_NOT_FOCUSABLE |
 * FLAG_NOT_TOUCHABLE | FLAG_NOT_TOUCH_MODAL), então o indicador nunca
 * rouba um toque do usuário nem do próprio gesto que vem depois.
 *
 * Um círculo com ponto no centro (roxo #7E57C2, anel + ponto), de
 * ~96dp. O serviço mostra o indicador ~400 ms ANTES de executar o
 * toque (para o Jonathas ver onde o Muse vai clicar), ele pulsa
 * (escala 1 → 1.3) durante o toque e some ~300 ms depois. Também vale
 * para o ponto de início de um swipe (x1, y1). Coordenadas em pixels
 * de tela. Removido ao fim da sessão (o serviço chama hide() no
 * onSessionEnded e no onDestroy).
 */
class AssistTouchIndicator(context: Context) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val sizePx: Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, 96f, context.resources.displayMetrics
    ).toInt()
    private val view = IndicatorView(context)
    private var pulse: ObjectAnimator? = null
    private var shown = false

    /** Mostra o indicador centrado em (x, y) em pixels de tela e
     *  começa a pulsar. Chamar de novo move o indicador. */
    fun show(x: Int, y: Int) {
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            this.x = x - sizePx / 2
            this.y = y - sizePx / 2
        }
        try {
            if (shown) {
                windowManager.updateViewLayout(view, params)
            } else {
                windowManager.addView(view, params)
                shown = true
            }
            startPulse()
        } catch (_: Exception) {
            // Se o overlay falhar (ex.: serviço sem janela ativa), o
            // toque continua sem indicador — nunca travar a ação.
            shown = false
        }
    }

    /** Esconde o indicador e para o pulso. Idempotente. */
    fun hide() {
        stopPulse()
        if (!shown) return
        shown = false
        try {
            windowManager.removeView(view)
        } catch (_: Exception) { /* já removido */ }
    }

    private fun startPulse() {
        stopPulse()
        pulse = ObjectAnimator.ofPropertyValuesHolder(
            view,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.3f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.3f)
        ).apply {
            duration = 350
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        view.scaleX = 1f
        view.scaleY = 1f
    }

    /** Anel roxo + ponto central. O anel é oco para o Jonathas ver o
     *  alvo por baixo; o ponto marca o pixel exato do toque. */
    private class IndicatorView(context: Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.parseColor("#7E57C2")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#7E57C2")
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#337E57C2")
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f) - 6f
            canvas.drawCircle(cx, cy, r, haloPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawCircle(cx, cy, r * 0.18f, dotPaint)
        }
    }
}
