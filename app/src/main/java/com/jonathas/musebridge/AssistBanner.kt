package com.jonathas.musebridge

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Banner da sessão de assistência remota (Frente A, Fase 2).
 *
 * Overlay TYPE_ACCESSIBILITY_OVERLAY no topo da tela, visível SÓ
 * durante a sessão: "Muse controlando a tela — toque para parar" +
 * botão PARAR, que chama AssistSession.end("user_stop").
 *
 * A janela não intercepta toques fora do botão
 * (FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL, sem FLAG_NOT_TOUCHABLE
 * — o botão precisa receber o toque; o resto da tela continua
 * tocável normalmente). O MuseAssistService observa o AssistSession
 * e mostra/esconde o banner nas mudanças de estado.
 *
 * Limitação honesta (§3.2 do documento de segurança): nenhum banner
 * é à prova de imitação por outro overlay; a defesa é a combinação
 * banner + notificação persistente + ícone de acessibilidade do
 * sistema + log de sessão.
 */
class AssistBanner(context: Context, onStop: () -> Unit) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var shown = false

    private val view = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#7E57C2"))
        val pad = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 12f, context.resources.displayMetrics
        ).toInt()
        setPadding(pad, pad, pad, pad)
        addView(TextView(context).apply {
            text = "Muse controlando a tela — toque para parar"
            setTextColor(Color.WHITE)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        addView(Button(context).apply {
            text = "PARAR"
            setTextColor(Color.parseColor("#7E57C2"))
            setBackgroundColor(Color.WHITE)
            setOnClickListener { onStop() }
        })
    }

    /** Mostra o banner. Idempotente. */
    fun show() {
        if (shown) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        try {
            windowManager.addView(view, params)
            shown = true
        } catch (_: Exception) {
            // Sem banner, a sessão continua: a notificação persistente
            // (RelayService) e o botão PARAR do app continuam valendo.
            shown = false
        }
    }

    /** Esconde o banner. Idempotente. */
    fun hide() {
        if (!shown) return
        shown = false
        try {
            windowManager.removeView(view)
        } catch (_: Exception) { /* já removido */ }
    }
}
