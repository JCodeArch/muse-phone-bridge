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
 * - Destaque: anel ao redor do alvo (texto encontrado na tela
 *   ou bounds do dump) + BOLINHA PISCANTE animada no centro do
 *   alvo (pedido do Jonathas, 2026-12-22: "ficasse piscando ali
 *   em cima do menu ou do ícone uma bolinha indicando onde eu
 *   tenho que tocar. Mas com efeito, nada estático"),
 *   FLAG_NOT_TOUCHABLE — o toque do usuário passa direto; quem
 *   toca é ele, conforme a indicação. Sem alvo conhecido,
 *   nenhuma bolinha é inventada: só o cartão.
 * - Janela do destaque EDGE-TO-EDGE (FLAG_LAYOUT_NO_LIMITS +
 *   cutout ALWAYS): coordenadas do alvo são da tela física
 *   inteira; sem isso a janela ficava dentro das barras do
 *   sistema e a bolinha deslocava do item real.
 * - Cartão posicionado a partir do indicador/alvo
 *   (AssistGuidePolicy.cardTop, 2026-12-22): nunca cobre o
 *   alvo nem a bolinha — alvo embaixo, cartão no topo; alvo
 *   em cima, cartão embaixo; reposiciona a cada passo/
 *   rolagem (show é chamado de novo com o alvo atualizado).
 *   Sem alvo: rodapé acima do PARAR.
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
        // Posição do cartão a partir do indicador/alvo: mede o
        // cartão, calcula o topo que não cobre alvo/bolinha nem
        // o PARAR e (re)posiciona — a cada passo e a cada
        // rolagem (show chamado com o alvo atualizado).
        val margin = dp(16f).toInt()
        val cardWidth =
            ctx.resources.displayMetrics.widthPixels - margin * 2
        card.measure(
            View.MeasureSpec.makeMeasureSpec(
                cardWidth, View.MeasureSpec.EXACTLY
            ),
            View.MeasureSpec.makeMeasureSpec(
                0, View.MeasureSpec.UNSPECIFIED
            )
        )
        val screenHeight = if (
            android.os.Build.VERSION.SDK_INT >= 30
        ) {
            windowManager.maximumWindowMetrics.bounds.height()
        } else {
            @Suppress("DEPRECATION")
            ctx.resources.displayMetrics.heightPixels
        }
        val cardY = AssistGuidePolicy.cardTop(
            screenHeight = screenHeight,
            cardHeight = card.measuredHeight,
            targetTop = target?.top,
            targetBottom = target?.bottom,
            safety = dp(AssistGuidePolicy.CARD_SAFETY_DP).toInt(),
            topMargin =
                dp(AssistGuidePolicy.CARD_TOP_MARGIN_DP).toInt(),
            bottomReserve =
                dp(AssistGuidePolicy.CARD_BOTTOM_RESERVE_DP).toInt()
        )
        val cardParams = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = margin
            y = cardY
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try {
            if (cardShown) {
                windowManager.updateViewLayout(card, cardParams)
            } else {
                windowManager.addView(card, cardParams)
                cardShown = true
            }
        } catch (_: Exception) {
            cardShown = false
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
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    // Borda física da tela, inclusive área do
                    // recorte (API 28+; abaixo, NO_LIMITS basta).
                    if (android.os.Build.VERSION.SDK_INT >= 28) {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    }
                }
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

    /** Anel roxo ao redor do alvo + bolinha piscante animada
     *  no centro dele (ponto de toque). A animação é um
     *  ValueAnimator de fase 0..1 (900 ms, repetindo): a
     *  bolinha pulsa de tamanho, um anel expansivo sai dela e
     *  esmaece, e o alfa do conjunto respira — nada estático.
     *  Redesenha por frame só enquanto o destaque está na
     *  tela (view pequena em custo: poucos círculos). */
    private class HighlightView(context: Context) : View(context) {
        var target: RectF? = null
        private var pulse: android.animation.ObjectAnimator? = null
        private var dotAnim: android.animation.ValueAnimator? = null
        private var phase = 0f

        private fun dp(v: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v,
            context.resources.displayMetrics
        )

        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3.5f)
            color = Color.parseColor("#7E57C2")
        }
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(10f)
            color = Color.parseColor("#7E57C2")
            alpha = 60
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#7E57C2")
        }
        private val dotBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.WHITE
        }
        private val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3f)
            color = Color.parseColor("#7E57C2")
        }

        fun startPulse() {
            pulse?.cancel()
            pulse = android.animation.ObjectAnimator.ofFloat(
                this, View.ALPHA, 0.75f, 1f
            ).apply {
                duration = 900
                repeatCount =
                    android.animation.ObjectAnimator.INFINITE
                repeatMode =
                    android.animation.ObjectAnimator.REVERSE
                start()
            }
            dotAnim?.cancel()
            dotAnim = android.animation.ValueAnimator.ofFloat(
                0f, 1f
            ).apply {
                duration = 900
                repeatCount =
                    android.animation.ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    phase = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopPulse() {
            pulse?.cancel()
            pulse = null
            dotAnim?.cancel()
            dotAnim = null
        }

        override fun onDraw(canvas: Canvas) {
            val t = target ?: return
            val pad = dp(8f)
            val rect = RectF(
                t.left - pad, t.top - pad,
                t.right + pad, t.bottom + pad
            )
            val radius = dp(14f)
            canvas.drawRoundRect(rect, radius, radius, halo)
            canvas.drawRoundRect(rect, radius, radius, ring)
            // Bolinha piscante no centro do alvo: anel expansivo
            // esmaecendo + bolinha pulsando com borda branca
            // (legível sobre qualquer fundo/menu/ícone).
            val center = AssistGuidePolicy.dotCenter(
                t.left, t.top, t.right, t.bottom
            ) ?: return
            val (cx, cy) = center
            val ringRadius = dp(AssistGuidePolicy.DOT_RADIUS_DP) +
                phase * dp(
                    AssistGuidePolicy.DOT_RING_MAX_DP -
                        AssistGuidePolicy.DOT_RADIUS_DP
                )
            dotRing.alpha = (200 * (1f - phase)).toInt()
            canvas.drawCircle(cx, cy, ringRadius, dotRing)
            val dotRadius = dp(AssistGuidePolicy.DOT_RADIUS_DP) *
                (0.85f + 0.3f * kotlin.math.sin(
                    phase * 2f * Math.PI.toFloat()
                ).let { (it + 1f) / 2f })
            canvas.drawCircle(cx, cy, dotRadius, dot)
            canvas.drawCircle(cx, cy, dotRadius, dotBorder)
        }
    }
}
