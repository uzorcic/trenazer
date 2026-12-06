package si.uzorcic.trenazer.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import si.uzorcic.trenazer.core.MovingAverage
import si.uzorcic.trenazer.core.TrainingSession
import si.uzorcic.trenazer.core.ChartLayout
import si.uzorcic.trenazer.core.Workout

/**
 * Two-row whole-workout chart.
 *  - Top: planned intensity (% FTP) for the entire timeline, past and future, with the cursor.
 *  - Bottom: smoothed cadence (white, scale on the left) and smoothed HR (red, scale on the right).
 * Hardware layer, precomputed geometry, no allocations in onDraw.
 */
class ProfileChartView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var workout: Workout? = null
    private var ftp = 200
    private var session: TrainingSession? = null
    private var kind = ChartLayout.KIND_COMBINED
    private var hrLo = 0
    private var hrHi = 0

    private val fillPaths = ArrayList<Path>()
    private val fillColors = ArrayList<Int>()
    private var gridPts = FloatArray(0); private var nGrid = 0
    private val labels = ArrayList<String>(); private var labelPos = FloatArray(0)
    private val labelPaints = ArrayList<Paint>()
    private var bandTop = 0f; private var bandBottom = 0f
    private var intTop = 0f; private var intBot = 0f; private var trTop = 0f; private var trBot = 0f

    private var cw = FloatArray(0); private var cwN = 0 // cadence (white)
    private var hw = FloatArray(0); private var hwN = 0 // HR (red)
    private var lastCx = -1f; private var lastCy = -1f; private var lastHx = -1f; private var lastHy = -1f
    private var drawnCount = 0

    private val dp = resources.displayMetrics.density
    private val padL = 44 * dp
    private val padR = 44 * dp
    private val padT = 14 * dp
    private val padB = 20 * dp
    private val gap = 10 * dp
    private var maxPct = 1.3f
    private var hrMin = 50f
    private var hrMax = 200f
    private val cadMin = 50f
    private val cadMax = 120f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grid = Paint().apply { color = 0x33FFFFFF; strokeWidth = 1f }
    private val labelW = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFFFFF.toInt(); textSize = 11 * dp }
    private val labelCad = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); textSize = 11 * dp }
    private val labelHr = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF4D6D.toInt(); textSize = 11 * dp }
    private val paneTitle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFFFFF.toInt(); textSize = 10 * dp }
    private val cadLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 2 * dp; strokeCap = Paint.Cap.ROUND }
    private val hrLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF4D6D.toInt(); strokeWidth = 2 * dp; strokeCap = Paint.Cap.ROUND }
    private val pastDim = Paint().apply { color = 0x66000000 }
    private val cursor = Paint().apply { color = 0xFFFFFFFF.toInt(); strokeWidth = 3 * dp }
    private val cursorHead = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val hrBand = Paint().apply { color = 0x26FF4D6D }
    private val divider = Paint().apply { color = 0x44FFFFFF; strokeWidth = 1f }
    private val bgPaint = Paint().apply { color = 0xFF101318.toInt() }

    init { setLayerType(LAYER_TYPE_HARDWARE, null) }

    private var lastCursorPx = -1
    private var lastTargetW = -1
    override fun isOpaque() = true

    private fun invalidateProgress(newSegments: Boolean) {
        val s = session ?: return
        val px = xOf(s.elapsed, s.workout.totalSec).toInt()
        if (newSegments || px != lastCursorPx || s.targetW != lastTargetW) { lastCursorPx = px; lastTargetW = s.targetW; invalidate() }
    }

    fun perf(bits: Int) {
        if (bits and 8 != 0) setLayerType(LAYER_TYPE_NONE, null)
        if (bits and 16 != 0) { fill.isAntiAlias = false; cadLine.isAntiAlias = false; hrLine.isAntiAlias = false; cursorHead.isAntiAlias = false }
    }

    fun setKind(k: Int) {
        if (k == kind) return
        kind = k
        drawnCount = 0
        if (width > 0) { renderBase(); clearOverlay(); appendSamples() }
        invalidate()
    }

    fun setWorkout(w: Workout, ftp: Int, hrZone: IntRange? = null) {
        workout = w; this.ftp = ftp
        hrLo = hrZone?.first ?: 0; hrHi = hrZone?.last ?: 0
        hrMin = 50f
        hrMax = maxOf(180f, (hrHi + 20).toFloat())
        var m = 1.3f
        for (s in w.segments) m = maxOf(m, s.startPct + 0.1f, s.endPct + 0.1f)
        maxPct = m
        drawnCount = 0
        renderBase()
        clearOverlay()
        invalidate()
    }

    fun attach(s: TrainingSession?) { session = s; drawnCount = 0; clearOverlay(); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) return
        cw = FloatArray((w + 4) * 4); hw = FloatArray((w + 4) * 4)
        renderBase()
        clearOverlay()
        appendSamples()
    }

    private fun clearOverlay() { cwN = 0; hwN = 0; lastCx = -1f; lastHx = -1f; drawnCount = 0 }

    private fun plotW() = width - padL - padR
    private fun xOf(t: Float, total: Int) = padL + plotW() * (t / total.coerceAtLeast(1))
    private fun yInt(p: Float) = intTop + (intBot - intTop) * (1f - (p / maxPct).coerceIn(0f, 1f))
    private fun yCad(c: Float) = trTop + (trBot - trTop) * (1f - ((c - cadMin) / (cadMax - cadMin)).coerceIn(0f, 1f))
    private fun yHr(hr: Float) = trTop + (trBot - trTop) * (1f - ((hr - hrMin) / (hrMax - hrMin)).coerceIn(0f, 1f))

    private fun layoutPanes() {
        val top = padT
        val bot = height - padB
        if (kind == ChartLayout.KIND_SPLIT) {
            val usable = (bot - top - gap).coerceAtLeast(8f)
            intTop = top
            intBot = top + usable * 0.42f
            trTop = intBot + gap
            trBot = bot
        } else {
            // Phone training (combined) and the start-screen preview (intensity only): one pane.
            intTop = top
            intBot = bot
            trTop = top
            trBot = bot
        }
    }

    private fun renderBase() {
        val w = workout ?: return
        if (width <= 0 || height <= 0) return
        layoutPanes()
        val total = w.totalSec
        val gridList = ArrayList<Float>()
        labels.clear(); labelPaints.clear()
        val lp = ArrayList<Float>()

        fun addGridH(y: Float, x0: Float, x1: Float) {
            gridList.add(x0); gridList.add(y); gridList.add(x1); gridList.add(y)
        }
        fun addLbl(txt: String, x: Float, y: Float, p: Paint) {
            labels.add(txt); lp.add(x); lp.add(y); labelPaints.add(p)
        }

        // Scales depend on kind: start screen is intensity-only; phone training overlays cad/HR
        // in one pane (cadence left, HR right); tablet keeps a separate lower pane.
        val traces = kind != ChartLayout.KIND_INTENSITY
        if (kind != ChartLayout.KIND_COMBINED) {
            val gStep = if ((intBot - intTop) / maxPct * 0.25f >= 14 * dp) 0.25f else 0.5f
            var p = gStep
            while (p < maxPct) {
                val y = yInt(p)
                addGridH(y, padL, width - padR)
                addLbl("${Math.round(p * ftp)}", 2 * dp, y + 4 * dp, labelW)
                p += gStep
            }
            addLbl("W", 2 * dp, intTop - 2 * dp, paneTitle)
        }
        addLbl("intenziteta", padL + 4 * dp, intTop - 2 * dp, paneTitle)

        if (traces) {
            var cad = 60
            while (cad <= 110) {
                val y = yCad(cad.toFloat())
                addGridH(y, padL, width - padR)
                addLbl("$cad", 2 * dp, y + 4 * dp, labelCad)
                cad += 20
            }
            addLbl("rpm", 2 * dp, trTop - 2 * dp, paneTitle)
            if (kind == ChartLayout.KIND_SPLIT) addLbl("kadenca", padL + 4 * dp, trTop - 2 * dp, paneTitle)

            var h = 60
            val hrStep = if (hrMax - hrMin > 120) 40 else 20
            while (h < hrMax) {
                val y = yHr(h.toFloat())
                if (y in trTop..trBot) {
                    addLbl("$h", width - padR + 4 * dp, y + 4 * dp, labelHr)
                }
                h += hrStep
            }
            addLbl("utrip", width - padR + 4 * dp, trTop - 2 * dp, labelHr)
        }

        val totalMin = total / 60
        val step = when { totalMin <= 30 -> 5; totalMin <= 75 -> 10; else -> 15 }
        var m = 0
        while (m <= totalMin) {
            val x = xOf(m * 60f, total)
            gridList.add(x); gridList.add(intTop); gridList.add(x); gridList.add(intBot)
            if (kind == ChartLayout.KIND_SPLIT) {
                gridList.add(x); gridList.add(trTop); gridList.add(x); gridList.add(trBot)
            }
            val txt = "$m′"
            val tw = labelW.measureText(txt)
            addLbl(txt, (x - tw / 2).coerceIn(0f, width - tw), height - 5 * dp, labelW)
            m += step
        }
        gridPts = gridList.toFloatArray(); nGrid = gridPts.size
        labelPos = lp.toFloatArray()

        if (traces && hrHi > 0) { bandTop = yHr(hrHi.toFloat()); bandBottom = yHr(hrLo.toFloat()) }
        else { bandTop = 0f; bandBottom = 0f }

        // Planned intensity: one path per segment, top edge follows pctAt (includes 15 s joins).
        fillPaths.clear(); fillColors.clear()
        for (i in w.segments.indices) {
            val s = w.segments[i]
            val t0 = w.startOf(i).toFloat()
            val t1 = t0 + s.durationSec
            val path = Path()
            path.moveTo(xOf(t0, total), intBot)
            val steps = maxOf(2, s.durationSec / 2)
            var k = 0
            while (k <= steps) {
                val t = t0 + (t1 - t0) * k / steps
                path.lineTo(xOf(t, total), yInt(w.pctAt(t)))
                k++
            }
            path.lineTo(xOf(t1, total), intBot)
            path.close()
            fillPaths.add(path)
            fillColors.add(zoneColor((s.startPct + s.endPct) / 2f, s.hrControlled))
        }
    }

    private fun drawBase(c: Canvas) {
        if (hrHi > 0 && bandBottom > bandTop) c.drawRect(padL, bandTop, width - padR, bandBottom, hrBand)
        var i = 0
        while (i < fillPaths.size) { fill.color = fillColors[i]; c.drawPath(fillPaths[i], fill); i++ }
        if (nGrid > 0) c.drawLines(gridPts, 0, nGrid, grid)
        if (kind == ChartLayout.KIND_SPLIT) c.drawLine(padL, intBot + gap / 2, width - padR, intBot + gap / 2, divider)
        i = 0
        while (i < labels.size) { c.drawText(labels[i], labelPos[i * 2], labelPos[i * 2 + 1], labelPaints[i]); i++ }
    }

    fun appendSamples() {
        val s = session ?: return
        if (cw.isEmpty()) return
        val total = s.workout.totalSec
        val n = s.recCount
        if (n <= drawnCount) return
        val cadBefore = cwN; val hrBefore = hwN
        var i = drawnCount
        while (i < n) {
            val x = xOf(i + 0.5f, total)
            val cad = MovingAverage.at(s.cadRec, n, i)
            if (cad > 0f) {
                val y = yCad(cad)
                if (lastCx < 0f) { lastCx = x; lastCy = y }
                else if (x - lastCx >= 1f && cwN + 4 <= cw.size) {
                    cw[cwN] = lastCx; cw[cwN + 1] = lastCy; cw[cwN + 2] = x; cw[cwN + 3] = y; cwN += 4
                    lastCx = x; lastCy = y
                }
            } else lastCx = -1f
            val hr = MovingAverage.at(s.hrRec, n, i)
            if (hr > 0f) {
                val y = yHr(hr)
                if (lastHx < 0f) { lastHx = x; lastHy = y }
                else if (x - lastHx >= 1f && hwN + 4 <= hw.size) {
                    hw[hwN] = lastHx; hw[hwN + 1] = lastHy; hw[hwN + 2] = x; hw[hwN + 3] = y; hwN += 4
                    lastHx = x; lastHy = y
                }
            } else lastHx = -1f
            i++
        }
        val added = cwN != cadBefore || hwN != hrBefore
        drawnCount = n
        invalidateProgress(added)
    }

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (workout == null) return
        drawBase(c)
        val s = session
        if (s != null && width > 0) {
            val x = xOf(s.elapsed, s.workout.totalSec)
            val traces = kind != ChartLayout.KIND_INTENSITY
            c.drawRect(padL, intTop, x, intBot, pastDim)
            if (kind == ChartLayout.KIND_SPLIT) c.drawRect(padL, trTop, x, trBot, pastDim)
            if (traces) {
                if (hwN > 0) c.drawLines(hw, 0, hwN, hrLine)
                if (cwN > 0) c.drawLines(cw, 0, cwN, cadLine)
            }
            c.drawLine(x, intTop, x, intBot, cursor)
            if (kind == ChartLayout.KIND_SPLIT) c.drawLine(x, trTop, x, trBot, cursor)
            c.drawCircle(x, yInt(s.targetW.toFloat() / ftp), 5 * dp, cursorHead)
        }
    }

    companion object {
        fun zoneColor(pct: Float, hr: Boolean): Int {
            val c = when {
                pct < 0.56f -> 0xFF5C7080.toInt()
                pct < 0.76f -> 0xFF2F80ED.toInt()
                pct < 0.91f -> 0xFF27AE60.toInt()
                pct < 1.06f -> 0xFFF2C94C.toInt()
                pct < 1.21f -> 0xFFF2994A.toInt()
                else -> 0xFFEB5757.toInt()
            }
            return if (hr) (c and 0x00FFFFFF) or 0x88000000.toInt() else c
        }
    }
}
