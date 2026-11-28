package si.uzorcic.trenazer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Horizontal +/- bar centred at 0: left = cadence too low, right = too high. No allocations in onDraw. */
class CadenceBarView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val dp = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2F36.toInt() }
    private val okZone = Paint().apply { color = 0x3327AE60 }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val center = Paint().apply { color = 0xFFFFFFFF.toInt(); strokeWidth = 3 * dp }
    private val tick = Paint().apply { color = 0x55FFFFFF; strokeWidth = 1 * dp }
    private val r = RectF()
    private val range = 25f
    private var value = 0f
    private var halfOk = 5f
    private var level = 0
    private var active = false

    /** @param dev rpm (cadence - target), @param half half width of prescribed range, @param lvl 0 green 1 amber 2 red */
    fun set(dev: Float, half: Float, lvl: Int, hasData: Boolean) {
        if (dev == value && half == halfOk && lvl == level && hasData == active) return
        value = dev; halfOk = half; level = lvl; active = hasData
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2
        val rad = h / 2
        r.set(0f, 0f, w, h); c.drawRoundRect(r, rad, rad, track)
        val scale = (w / 2 - rad) / range
        c.drawRect(cx - halfOk * scale, 0f, cx + halfOk * scale, h, okZone)
        var t = -20
        while (t <= 20) { val x = cx + t * scale; c.drawLine(x, h * 0.75f, x, h, tick); t += 5 }
        if (active) {
            val v = value.coerceIn(-range, range)
            bar.color = when (level) { 0 -> 0xFF27AE60.toInt(); 1 -> 0xFFF2C94C.toInt(); else -> 0xFFEB5757.toInt() }
            val x = cx + v * scale
            if (Math.abs(x - cx) < 4 * dp) r.set(cx - 4 * dp, h * 0.15f, cx + 4 * dp, h * 0.85f)
            else if (x > cx) r.set(cx, h * 0.15f, x, h * 0.85f) else r.set(x, h * 0.15f, cx, h * 0.85f)
            c.drawRoundRect(r, 6 * dp, 6 * dp, bar)
        }
        c.drawLine(cx, 0f, cx, h, center)
    }
}
