package com.cleanyourmobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Path
import android.graphics.LinearGradient
import android.util.AttributeSet
import android.view.View

/** A sculpted backdrop sampled by the glass panes. */
class GlassBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lights = emptyList<RadialGradient>()
    private val ribbon = Path()
    private var ribbonLight: LinearGradient? = null
    private val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        ribbon.reset()
        ribbon.moveTo(w * 1.2f, h * .08f)
        ribbon.cubicTo(-w * .5f, h * .28f, w * 1.6f, h * .58f, -w * .2f, h * .88f)
        ribbonLight = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(Color.TRANSPARENT, if (dark) 0x507C9DAA else 0x6095AEB8,
                if (dark) 0x70A6B5AA else 0xB0FFFFFF.toInt(), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP)
        lights = listOf(
            RadialGradient(w * .05f, h * .24f, w * .95f,
                Color.parseColor(if (dark) "#59625B" else "#C4CDC3"),
                Color.TRANSPARENT, Shader.TileMode.CLAMP),
            RadialGradient(w * 1.03f, h * .55f, w * .85f,
                Color.parseColor(if (dark) "#514A43" else "#DDD0BF"),
                Color.TRANSPARENT, Shader.TileMode.CLAMP),
            RadialGradient(w * .2f, h * .98f, w * .9f,
                Color.parseColor(if (dark) "#303E3C" else "#C1D0CA"),
                Color.TRANSPARENT, Shader.TileMode.CLAMP),
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.parseColor(if (dark) "#151716" else "#EEEDE9"))
        for (light in lights) {
            paint.style = Paint.Style.FILL
            paint.shader = light
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
        paint.shader = ribbonLight
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width * .14f
        canvas.drawPath(ribbon, paint)
        paint.strokeWidth = resources.displayMetrics.density
        canvas.drawPath(ribbon, paint)
    }
}
