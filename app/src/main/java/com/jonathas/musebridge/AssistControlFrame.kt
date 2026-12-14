package com.jonathas.musebridge

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button

/**
 * Indicador de controle da sessão de assistência (pedido do
 * Jonathas, 2026-12-14): moldura animada ao redor das bordas da
 * tela + notificação persistente, em vez da mensagem/banner sobre
 * o conteúdo.
 *
 * Duas janelas TYPE_ACCESSIBILITY_OVERLAY — a mesma rota do banner
 * antigo, SEM permissão nova: SYSTEM_ALERT_WINDOW exigiria uma
 * concessão especial nas Configurações (e é superfície de
 * tapjacking que o app não precisa); o serviço de acessibilidade
 * já vinculado pode desenhar overlay próprio, como já fazia com o
 * banner e com o indicador de toque. Trade-off declarado: a
 * moldura só existe enquanto o serviço de acessibilidade estiver
 * ativo — mas a sessão também só existe assim (start() exige o
 * serviço), e a notificação persistente com PARAR continua como
 * segunda camada.
 *
 * 1. Moldura: tela cheia, FLAG_NOT_TOUCHABLE — nunca intercepta
 *    toque do usuário nem do gesto do Muse. Pulso leve de alfa
 *    (animador de propriedade, GPU; sem redesenho por frame) e
 *    cancelada ao esconder; tela apagada encerra a sessão, então
 *    não há animação rodando com a tela desligada.
 * 2. Pílula PARAR mínima no canto inferior: o requisito de
 *    segurança continua — parar a sessão em UM toque a partir de
 *    qualquer tela, sem abrir shade nem voltar ao app. Ela cobre
 *    só o próprio retângulo; o resto da tela é do usuário.
 *
 * Limitação honesta (mesma do banner): nenhum overlay é à prova
 * de imitação por outro app; a defesa é a combinação moldura +
 * notificação persistente + ícone de acessibilidade do sistema +
 * log de sessão.
 */
class AssistControlFrame(context: Context, onStop: () -> Unit) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var frameShown = false
    private var pillShown = false
    private var pulse: ObjectAnimator? = null

    private val frameView = FrameView(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val stopPill = Button(context).apply {
        text = "■ PARAR"
        textSize = 13f
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor("#7E57C2"))
        contentDescription = "Parar a ajuda do Muse"
        setOnClickListener { onStop() }
    }

    /** Mostra moldura + pílula. Idempotente; cada janela tenta por
     *  si — se a moldura falhar, a pílula (e a notificação)
     *  continuam valendo, e vice-versa. */
    fun show() {
        if (!frameShown) {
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
                windowManager.addView(frameView, params)
                frameShown = true
                startPulse()
            } catch (_: Exception) {
                frameShown = false
            }
        }
        if (!pillShown) {
            val margin = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 16f,
                stopPill.resources.displayMetrics
            ).toInt()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                x = margin
                y = margin
            }
            try {
                windowManager.addView(stopPill, params)
                pillShown = true
            } catch (_: Exception) {
                pillShown = false
            }
        }
    }

    /** Esconde tudo e para a animação. Idempotente. Chamado em
     *  todo fim de sessão (PARAR, expiração, idle, tela
     *  bloqueada, revogação, serviço desligado) pelo listener do
     *  MuseAssistService e no onDestroy dele. */
    fun hide() {
        pulse?.cancel()
        pulse = null
        mainHandler.removeCallbacksAndMessages(null)
        if (frameShown) {
            frameShown = false
            try {
                windowManager.removeView(frameView)
            } catch (_: Exception) { /* já removida */ }
        }
        if (pillShown) {
            pillShown = false
            try {
                windowManager.removeView(stopPill)
            } catch (_: Exception) { /* já removida */ }
        }
    }

    /** Pulso breve e mais forte quando uma ação direta executa
     *  (ex.: lanterna): sinal visual de que o Muse agiu, mesmo
     *  sem toque na tela. Volta ao pulso normal sozinho. */
    fun flash() {
        if (!frameShown) return
        mainHandler.post {
            pulse?.cancel()
            frameView.alpha = 1f
            mainHandler.postDelayed({ if (frameShown) startPulse() }, 600)
        }
    }

    private fun startPulse() {
        pulse?.cancel()
        pulse = ObjectAnimator.ofFloat(frameView, View.ALPHA, 0.45f, 1f).apply {
            duration = 1400
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** Retângulo arredondado oco nas bordas, roxo do app. Desenha
     *  uma vez; quem anima é o alfa da view (sem invalidate por
     *  frame, sem custo de CPU contínuo). */
    private class FrameView(context: Context) : View(context) {
        private val strokePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 6f, context.resources.displayMetrics
        )
        private val insetPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 3f, context.resources.displayMetrics
        )
        private val radiusPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 24f, context.resources.displayMetrics
        )
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = Color.parseColor("#7E57C2")
        }

        override fun onDraw(canvas: Canvas) {
            val rect = RectF(
                insetPx + strokePx / 2, insetPx + strokePx / 2,
                width - insetPx - strokePx / 2,
                height - insetPx - strokePx / 2
            )
            canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
        }
    }
}
