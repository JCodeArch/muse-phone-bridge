package com.jonathas.musebridge

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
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
 * 1. Moldura: tela cheia EDGE-TO-EDGE, na borda física do
 *    celular (pedido do Jonathas, 2026-12-22: "a borda que você
 *    coloca só ao redor do aplicativo, mas tem que colocar na
 *    borda do celular da pessoa"): FLAG_LAYOUT_NO_LIMITS +
 *    layoutInDisplayCutoutMode ALWAYS (API 28+) para a janela
 *    cobrir também barras do sistema/recorte, sobre qualquer
 *    app (Configurações inclusive), e núcleo flush na borda.
 *    FLAG_NOT_TOUCHABLE — nunca intercepta toque do usuário
 *    nem do gesto do Muse, nem os gestos de borda do sistema
 *    (a janela não recebe toque nenhum). Redesenho discreto
 *    (2026-12-21, "a moldura ainda está ridícula"): borda fina
 *    elegante com halo suave, sem a fumaça exagerada da #234,
 *    pulso suave animado (nada estático).
 *    E SÓ aparece quando o Muse realmente conectou E confirmou
 *    o pedido (ack) — durante a espera, nada de moldura, só o
 *    status na aba Ajuda. Ao finalizar, some (hide()).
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
        text = "■ Parar"
        textSize = 13f
        setTextColor(Color.WHITE)
        background = android.graphics.drawable.GradientDrawable()
            .apply {
                cornerRadius = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 20f,
                    resources.displayMetrics
                )
                setColor(Color.parseColor("#7E57C2"))
                alpha = 235
            }
        val padH = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 16f, resources.displayMetrics
        ).toInt()
        val padV = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 8f, resources.displayMetrics
        ).toInt()
        setPadding(padH, padV, padH, padV)
        minWidth = 0
        minimumWidth = 0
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
        // Brilho respirando: alfa sobe e desce devagar, o glow
        // esfumaçado acende e apaga junto (a view inteira pulsa,
        // sem redesenho por frame).
        pulse = ObjectAnimator.ofFloat(frameView, View.ALPHA, 0.78f, 1f).apply {
            duration = 2400
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** Moldura roxa com fumaça/brilho: camadas largas e
     *  translúcidas borradas (a "fumaça" que vaza para dentro e
     *  para fora da borda) sob um núcleo sólido fino, que mantém
     *  a borda legível como indicador de controle. Desenha uma
     *  vez; quem anima é o alfa da view (sem invalidate por
     *  frame, sem custo de CPU contínuo). Camada de software é
     *  requisito do BlurMaskFilter; o bitmap fica em cache. */
    private class FrameView(context: Context) : View(context) {
        private fun dp(value: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value,
            context.resources.displayMetrics
        )

        /** Borda fina e discreta, FLUSH na borda física do
         *  celular (2026-12-22): núcleo de 3 dp centrado a
         *  1,5 dp da borda (metade da largura: a borda externa
         *  do traço encosta no limite da tela) + halo suave de
         *  9 dp vazando para dentro. Sem fumaça: indicador
         *  elegante de controle, não decoração gritando. */
        private val centerInsetPx = dp(1.5f)
        private val radiusPx = dp(22f)

        /** (largura dp, alfa, borrão dp, cor): halo + núcleo. */
        private val layers = listOf(
            Layer(9f, 52, 6f, "#9575CD"),
            Layer(3f, 235, 0f, "#7E57C2")
        ).map { layer ->
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dp(layer.widthDp)
                color = Color.parseColor(layer.colorHex)
                alpha = layer.alpha
                if (layer.blurDp > 0f) {
                    maskFilter = BlurMaskFilter(
                        dp(layer.blurDp), BlurMaskFilter.Blur.NORMAL
                    )
                }
            }
        }

        private data class Layer(
            val widthDp: Float,
            val alpha: Int,
            val blurDp: Float,
            val colorHex: String
        )

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            val rect = RectF(
                centerInsetPx, centerInsetPx,
                width - centerInsetPx, height - centerInsetPx
            )
            for (paint in layers) {
                canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
            }
        }
    }
}
