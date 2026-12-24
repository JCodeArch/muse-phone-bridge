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
import android.view.MotionEvent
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
 * 2. Pílula PARAR DINÂMICA (2026-12-24, print da Shopee: "esse
 *    botão parar tem que ser dinâmico e não estático. Pois aqui
 *    por exemplo, ele atrapalha" — fixa no canto inferior
 *    direito, cobria a aba Eu do app alvo): arrastável para
 *    qualquer borda (gruda na mais próxima ao soltar, posição
 *    lembrada na sessão), ociosa encolhe para "■" translúcida
 *    e volta ao toque, e desvia temporariamente quando o Muse
 *    vai tocar perto dela (dodgeForTap). O requisito de
 *    segurança continua — parar a sessão em UM toque a partir
 *    de qualquer tela, sem abrir shade nem voltar ao app,
 *    inclusive encolhida. Geometria em StopPillPolicy.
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

    // Estado da pílula dinâmica (StopPillPolicy). userPos é a
    // posição que o Jonathas escolheu arrastando — lembrada na
    // sessão e restaurada depois de um desvio temporário.
    private var pillParams: WindowManager.LayoutParams? = null
    private var userPos: StopPillPolicy.Pos? = null
    private var currentPos = StopPillPolicy.Pos(0, 0)
    private var pillIdle = false
    private var pillDragging = false
    private var dragDownRawX = 0f
    private var dragDownRawY = 0f
    private var dragDownPos = StopPillPolicy.Pos(0, 0)
    private val idleRunnable = Runnable { shrinkPill() }
    private val dodgeReturnRunnable = Runnable {
        if (pillShown && !pillDragging) {
            val (sw, sh) = screenSizePx()
            val (pw, ph) = pillSizePx()
            userPos?.let {
                applyPillPos(
                    StopPillPolicy.clamp(it, pw, ph, sw, sh, marginPx())
                )
            }
            scheduleIdle()
        }
    }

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
        // Alvo de toque mínimo mesmo encolhida ("■" ociosa):
        // parar em um toque é requisito de segurança.
        val minTouch = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 48f, resources.displayMetrics
        ).toInt()
        minWidth = minTouch
        minimumWidth = minTouch
        minHeight = minTouch
        minimumHeight = minTouch
        contentDescription =
            "Parar a ajuda do Muse. Arraste para mover o botão."
        setOnClickListener { onStop() }
        setOnTouchListener { _, event -> onPillTouch(event) }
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
            val margin = marginPx()
            val (sw, sh) = screenSizePx()
            val (pw, ph) = pillSizePx()
            // Posição lembrada da sessão; na primeira vez, canto
            // inferior direito acima da navegação do sistema —
            // e o Jonathas arrasta para onde não atrapalhar.
            val start = userPos?.let {
                StopPillPolicy.clamp(it, pw, ph, sw, sh, margin)
            } ?: StopPillPolicy.Pos(
                sw - pw - margin,
                sh - ph - margin - dpPx(56f)
            )
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    // Coordenadas físicas da tela, as mesmas dos
                    // comandos tap/swipe (desvio compara direto).
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = start.x
                y = start.y
            }
            try {
                windowManager.addView(stopPill, params)
                pillParams = params
                currentPos = start
                pillShown = true
                scheduleIdle()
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
            pillDragging = false
            // Volta expandida na próxima sessão; a posição que
            // ele escolheu continua lembrada.
            setPillIdleVisual(false)
            try {
                windowManager.removeView(stopPill)
            } catch (_: Exception) { /* já removida */ }
        }
    }

    /**
     * O Muse vai tocar em (x, y) — coordenadas físicas, as dos
     * comandos tap/swipe. Se a pílula cobre o alvo (com folga),
     * ela sai da frente ANTES do gesto e volta sozinha à posição
     * do usuário depois de DODGE_RETURN_MS. Chamado pelo serviço
     * antes de despachar o gesto; o lead do indicador de toque
     * dá tempo da janela mover.
     */
    fun dodgeForTap(x: Int, y: Int) {
        mainHandler.post {
            if (!pillShown || pillDragging) return@post
            val (sw, sh) = screenSizePx()
            val (pw, ph) = pillSizePx()
            val target = StopPillPolicy.dodgeTarget(
                x, y, currentPos, pw, ph, sw, sh,
                marginPx(), dpPx(StopPillPolicy.DODGE_CLEARANCE_DP)
            ) ?: return@post
            if (userPos == null) userPos = currentPos
            applyPillPos(target)
            mainHandler.removeCallbacks(dodgeReturnRunnable)
            mainHandler.postDelayed(
                dodgeReturnRunnable, StopPillPolicy.DODGE_RETURN_MS
            )
        }
    }

    /** Arrasto da pílula: movimento além do slop vira arrasto
     *  (sem clique); toque curto continua parando a sessão. */
    private fun onPillTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                expandPill()
                mainHandler.removeCallbacks(dodgeReturnRunnable)
                dragDownRawX = event.rawX
                dragDownRawY = event.rawY
                dragDownPos = currentPos
                pillDragging = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - dragDownRawX
                val dy = event.rawY - dragDownRawY
                if (!pillDragging &&
                    kotlin.math.hypot(dx, dy) >
                    dpPx(StopPillPolicy.DRAG_SLOP_DP)
                ) {
                    pillDragging = true
                    mainHandler.removeCallbacks(idleRunnable)
                }
                if (pillDragging) {
                    val (sw, sh) = screenSizePx()
                    val (pw, ph) = pillSizePx()
                    applyPillPos(
                        StopPillPolicy.clamp(
                            StopPillPolicy.Pos(
                                dragDownPos.x + dx.toInt(),
                                dragDownPos.y + dy.toInt()
                            ),
                            pw, ph, sw, sh, marginPx()
                        )
                    )
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pillDragging) {
                    pillDragging = false
                    val (sw, sh) = screenSizePx()
                    val (pw, ph) = pillSizePx()
                    // Gruda na borda mais próxima e lembra.
                    userPos = StopPillPolicy.snapToEdge(
                        currentPos, pw, ph, sw, sh, marginPx()
                    )
                    applyPillPos(userPos!!)
                    scheduleIdle()
                    return true // arrasto não para a sessão
                }
                scheduleIdle()
                return false // toque curto: clique para
            }
        }
        return false
    }

    private fun scheduleIdle() {
        mainHandler.removeCallbacks(idleRunnable)
        mainHandler.postDelayed(
            idleRunnable, StopPillPolicy.IDLE_SHRINK_MS
        )
    }

    /** Ociosa: encolhe para "■" translúcida, ancorada na borda
     *  em que está (não pula de lugar ao mudar de tamanho). */
    private fun shrinkPill() {
        if (!pillShown || pillDragging || pillIdle) return
        setPillIdleVisual(true)
    }

    /** Toque/arrasto restaura tamanho e opacidade na hora. */
    private fun expandPill() {
        if (pillIdle) setPillIdleVisual(false)
        scheduleIdle()
    }

    private fun setPillIdleVisual(idle: Boolean) {
        val (oldW, oldH) = pillSizePx()
        pillIdle = idle
        stopPill.text = if (idle) "■" else "■ Parar"
        stopPill.alpha =
            if (idle) StopPillPolicy.IDLE_ALPHA else 1f
        if (!pillShown) return
        val (newW, newH) = pillSizePx()
        val (sw, sh) = screenSizePx()
        val margin = marginPx()
        // Ancorada: se encostada à direita/base, mantém a borda.
        var x = currentPos.x
        var y = currentPos.y
        if (x + oldW >= sw - margin - 2) x = sw - newW - margin
        if (y + oldH >= sh - margin - 2) y = sh - newH - margin
        applyPillPos(
            StopPillPolicy.clamp(
                StopPillPolicy.Pos(x, y), newW, newH, sw, sh, margin
            )
        )
    }

    private fun applyPillPos(pos: StopPillPolicy.Pos) {
        currentPos = pos
        val params = pillParams ?: return
        params.x = pos.x
        params.y = pos.y
        if (pillShown) {
            try {
                windowManager.updateViewLayout(stopPill, params)
            } catch (_: Exception) { /* janela já removida */ }
        }
    }

    private fun pillSizePx(): Pair<Int, Int> {
        // Mede sempre: após trocar o texto (encolher/expandir) o
        // tamanho em tela ainda é o do estado anterior.
        val unspecified = View.MeasureSpec.makeMeasureSpec(
            0, View.MeasureSpec.UNSPECIFIED
        )
        stopPill.measure(unspecified, unspecified)
        return stopPill.measuredWidth to stopPill.measuredHeight
    }

    private fun screenSizePx(): Pair<Int, Int> {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val dm = stopPill.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun marginPx(): Int = dpPx(16f)

    private fun dpPx(dp: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, dp,
        stopPill.resources.displayMetrics
    ).toInt()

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
