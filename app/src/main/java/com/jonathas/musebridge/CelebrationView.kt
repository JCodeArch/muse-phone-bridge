package com.jonathas.musebridge

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Chuva e explosão de confetes para comemorar uma tarefa concluída.
 * Dois efeitos: [burst] (fogos, partículas explodem do centro) e
 * [rain] (confetes caem do topo). As partículas são desenhadas no
 * canvas; nada de biblioteca externa.
 */
class CelebrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Particle(
        var x: Float, var y: Float,
        var vx: Float, var vy: Float,
        var size: Float, var color: Int,
        var circle: Boolean, var rotation: Float, var spin: Float
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var particles: List<Particle> = emptyList()
    private var animator: ValueAnimator? = null

    private val colors = intArrayOf(
        Color.parseColor("#7E57C2"),
        Color.parseColor("#FFD54F"),
        Color.parseColor("#FF7043"),
        Color.parseColor("#66BB6A"),
        Color.parseColor("#42A5F5"),
        Color.parseColor("#EC407A")
    )

    fun burst() {
        val cx = width / 2f
        val cy = height / 2f
        particles = List(90) {
            val angle = Random.nextFloat() * (2 * Math.PI).toFloat()
            val speed = 400f + Random.nextFloat() * 900f
            Particle(
                x = cx, y = cy,
                vx = cos(angle) * speed,
                vy = sin(angle) * speed - 300f,
                size = 10f + Random.nextFloat() * 14f,
                color = colors.random(),
                circle = Random.nextBoolean(),
                rotation = Random.nextFloat() * 360f,
                spin = -360f + Random.nextFloat() * 720f
            )
        }
        runAnimation(1800)
    }

    fun rain() {
        particles = List(80) {
            Particle(
                x = Random.nextFloat() * width,
                y = -40f - Random.nextFloat() * height / 2f,
                vx = -60f + Random.nextFloat() * 120f,
                vy = 300f + Random.nextFloat() * 500f,
                size = 10f + Random.nextFloat() * 14f,
                color = colors.random(),
                circle = Random.nextBoolean(),
                rotation = Random.nextFloat() * 360f,
                spin = -360f + Random.nextFloat() * 720f
            )
        }
        runAnimation(2200)
    }

    private fun runAnimation(durationMs: Long) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener {
                val dt = 0.016f
                for (p in particles) {
                    p.vy += 900f * dt
                    p.x += p.vx * dt
                    p.y += p.vy * dt
                    p.rotation += p.spin * dt
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (p in particles) {
            paint.color = p.color
            canvas.save()
            canvas.translate(p.x, p.y)
            canvas.rotate(p.rotation)
            if (p.circle) {
                canvas.drawCircle(0f, 0f, p.size / 2f, paint)
            } else {
                canvas.drawRect(
                    -p.size / 2f, -p.size / 4f,
                    p.size / 2f, p.size / 4f, paint
                )
            }
            canvas.restore()
        }
    }
}
