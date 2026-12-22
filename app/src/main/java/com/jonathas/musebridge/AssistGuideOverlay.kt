package com.jonathas.musebridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Cartão + destaque do modo guiado (coach marks, 2026-12-21),
 * desenhados pelo serviço de acessibilidade via
 * TYPE_ACCESSIBILITY_OVERLAY — mesma rota da moldura, sem
 * permissão nova (SYSTEM_ALERT_WINDOW não é pedida).
 *
 * - Destaque: anel pulsante ao redor do alvo (texto encontrado na
 *   tela ou bounds do dump), FLAG_NOT_TOUCHABLE — o toque do
 *   usuário passa direto; quem toca é ele, conforme a indicação.
 * - Cartão inferior: "Passo i de n: <instrução>" + botões
 *   "Já fiz / Próximo" e "Cancelar guia". Cobre só o próprio
 *   retângulo, no rodapé, para não esconder o alvo no meio da
 *   tela. Sem alvo localizado, o cartão aparece sozinho (a
 *   instrução continua valendo — degradação honesta).
 *
 * Sem serviço de acessibilidade não há overlay: o guia degrada
 * para notificação + cartão na aba Ajuda com os mesmos botões
 * (limite declarado; nenhuma permissão nova é pedida).
 */
class AssistGuideOverlay(context: Context) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val ctx = context

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics
    )

    private val highlight = HighlightView(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var highlightShown = false

    private val stepText = TextView(context).apply {
        textSize = 16f
        setTextColor(Color.parseColor("#2D2338"))
    }
    private val titleText = TextView(context).apply {
        textSize = 13f
        setTextColor(Color.parseColor("#7E57C2"))
    }
    private val nextButton = Button(context).apply {
        text = "Já fiz — próximo"
        textSize = 15f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(24f)
            setColor(Color.parseColor("#7E57C2"))
        }
        setOnClickListener { AssistGuideState.next() }
    }
    private val cancelButton = Button(context).apply {
        text = "Cancelar guia"
        textSize = 14f
        setTextColor(Color.parseColor("#6E6480"))
        setBackgroundColor(Color.TRANSPARENT)
        setOnClickListener { AssistGuideState.cancel() }
    }
    private val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(20f)
            setColor(Color.WHITE)
            setStroke(dp(1.5f).toInt(), Color.parseColor("#D1C4E9"))
        }
        val pad = dp(16f).toInt()
        setPadding(pad, pad, pad, pad)
        addView(titleText)
        addView(stepText)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(cancelButton)
            addView(nextButton)
        })
    }
    private var cardShown = false

    /** Mostra/atualiza o passo. [target] = retângulo do alvo na
     *  tela (null = sem destaque, só cartão). Idempotente. */
    fun show(
        title: String, index: Int, total: Int, text: String,
        target: Rect?
    ) {
        titleText.text = if (title.isNotEmpty()) {
            "Guia do Muse — $title"
        } else {
            "Guia do Muse"
        }
        stepText.text = AssistGuidePolicy.stepLabel(index, total, text)
        nextButton.text = if (index >= total - 1) {
            "Já fiz — concluir"
        } else {
            "Já fiz — próximo"
        }
        if (!cardShown) {
            val margin = dp(16f).toInt()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM
                x = margin
                y = margin + dp(56f).toInt()
                width = ctx.resources.displayMetrics.widthPixels -
                    margin * 2
            }
            try {
                windowManager.addView(card, params)
                cardShown = true
            } catch (_: Exception) {
                cardShown = false
            }
        }
        if (target != null) {
            highlight.target = RectF(target)
            highlight.invalidate()
            if (!highlightShown) {
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.TOP or Gravity.START }
                try {
                    windowManager.addView(highlight, params)
                    highlightShown = true
                    highlight.startPulse()
                } catch (_: Exception) {
                    highlightShown = false
                }
            }
        } else if (highlightShown) {
            hideHighlight()
        }
    }

    fun hide() {
        hideHighlight()
        if (cardShown) {
            cardShown = false
            try {
                windowManager.removeView(card)
            } catch (_: Exception) { /* já removida */ }
        }
    }

    private fun hideHighlight() {
        highlight.stopPulse()
        if (highlightShown) {
            highlightShown = false
            try {
                windowManager.removeView(highlight)
            } catch (_: Exception) { /* já removida */ }
        }
    }

    /** Anel roxo pulsante ao redor do alvo + seta curta acima.
     *  Desenha no retângulo expandido; o pulso é do alfa da view
     *  (sem redesenho por frame). */
    private class HighlightView(context: Context) : View(context) {
        var target: RectF? = null
        private var pulse: android.animation.ObjectAnimator? = null
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 3.5f,
                context.resources.displayMetrics
            )
            color = Color.parseColor("#7E57C2")
        }
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 10f,
                context.resources.displayMetrics
            )
            color = Color.parseColor("#7E57C2")
            alpha = 60
        }

        fun startPulse() {
            pulse?.cancel()
            pulse = android.animation.ObjectAnimator.ofFloat(
                this, View.ALPHA, 0.55f, 1f
            ).apply {
                duration = 900
                repeatCount =
                    android.animation.ObjectAnimator.INFINITE
                repeatMode =
                    android.animation.ObjectAnimator.REVERSE
                start()
            }
        }

        fun stopPulse() {
            pulse?.cancel()
            pulse = null
        }

        override fun onDraw(canvas: Canvas) {
            val t = target ?: return
            val pad = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 8f,
                context.resources.displayMetrics
            )
            val rect = RectF(
                t.left - pad, t.top - pad,
                t.right + pad, t.bottom + pad
            )
            val radius = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 14f,
                context.resources.displayMetrics
            )
            canvas.drawRoundRect(rect, radius, radius, halo)
            canvas.drawRoundRect(rect, radius, radius, ring)
        }
    }
}
