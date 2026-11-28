package si.uzorcic.trenazer.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import si.uzorcic.trenazer.core.TrainingSession
import si.uzorcic.trenazer.core.Workout

/**
 * Whole-workout chart: x = time (entire timeline, left to right), y = intensity (% FTP / watts).
 * Performance: the view lives in its own hardware layer, so it is only re-rendered when it is
 * invalidated (≈1×/s when a new sample arrives); other UI updates just composite the cached layer.
 * All geometry (planned blocks, grid, labels) is precomputed on size/workout change; measured
 * power/HR are appended incrementally to float arrays drawn with drawLines(). onDraw allocates nothing.
 */
class ProfileChartView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var workout: Workout? = null
    private var ftp = 200
    private var session: TrainingSession? = null
    private var hrLo = 0
    private var hrHi = 0

    // precomputed planned-profile geometry
    private var rects = FloatArray(0); private var rectColors = IntArray(0); private var nRects = 0
    private val ramps = ArrayList<Path>(); private val rampColors = ArrayList<Int>()
    private var gridPts = FloatArray(0); private var nGrid = 0
    private val labels = ArrayList<String>(); private var labelPos = FloatArray(0)
    private var bandTop = 0f; private var bandBottom = 0f
    // Measured lines as pre-built segment arrays for drawLines(): at most one segment per pixel
    // column, appended incrementally (no bitmap re-uploads, no per-frame allocation).
    private var pw = FloatArray(0); private var pwN = 0
    private var hw = FloatArray(0); private var hwN = 0
    private var lastPx = -1f; private var lastPy = -1f; private var lastHx = -1f; private var lastHy = -1f
    private var drawnCount = 0

    private val dp = resources.displayMetrics.density
    private val padL = 44 * dp
    private val padR = 8 * dp
    private val padT = 6 * dp
    private val padB = 20 * dp
    private var maxPct = 1.3f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grid = Paint().apply { color = 0x33FFFFFF; strokeWidth = 1f }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFFFFF.toInt(); textSize = 11 * dp }
    private val powerLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 2 * dp; strokeCap = Paint.Cap.ROUND }
    private val hrLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF4D6D.toInt(); strokeWidth = 1.5f * dp; strokeCap = Paint.Cap.ROUND }
    private val pastDim = Paint().apply { color = 0x66000000 }
    private val cursor = Paint().apply { color = 0xFFFFFFFF.toInt(); strokeWidth = 3 * dp }
    private val cursorHead = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val hrBand = Paint().apply { color = 0x26FF4D6D }

    init { setLayerType(LAYER_TYPE_HARDWARE, null) }

    private var lastCursorPx = -1
    private var lastTargetW = -1
    private val bgPaint = Paint().apply { color = 0xFF101318.toInt() }
    override fun isOpaque() = true

    /** Re-render (the layer) only when something visible changed: new line segment or cursor moved ≥1 px. */
    private fun invalidateProgress(newSegments: Boolean) {
        val s = session ?: return
        val px = xOf(s.elapsed, s.workout.totalSec).toInt()
        if (newSegments || px != lastCursorPx || s.targetW != lastTargetW) { lastCursorPx = px; lastTargetW = s.targetW; invalidate() }
    }

    /** test-only profiling switches: 8 = no hardware layer, 16 = no anti-aliasing */
    fun perf(bits: Int) {
        if (bits and 8 != 0) setLayerType(LAYER_TYPE_NONE, null)
        if (bits and 16 != 0) { fill.isAntiAlias = false; powerLine.isAntiAlias = false; hrLine.isAntiAlias = false; cursorHead.isAntiAlias = false }
    }

    fun setWorkout(w: Workout, ftp: Int, hrZone: IntRange? = null) {
        workout = w; this.ftp = ftp
        hrLo = hrZone?.first ?: 0; hrHi = hrZone?.last ?: 0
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
        pw = FloatArray((w + 4) * 4); hw = FloatArray((w + 4) * 4)
        renderBase()
        clearOverlay()
        appendSamples()
    }

    private fun clearOverlay() { pwN = 0; hwN = 0; lastPx = -1f; lastHx = -1f; drawnCount = 0 }

    private fun plotW() = width - padL - padR
    private fun plotH() = height - padT - padB
    private fun xOf(t: Float, total: Int) = padL + plotW() * (t / total)
    private fun yOfPct(p: Float) = padT + plotH() * (1f - p / maxPct)
    private fun yOfHr(hr: Int) = padT + plotH() * (1f - ((hr - 50f) / 150f).coerceIn(0f, 1f))

    private fun renderBase() {
        val w = workout ?: return
        if (width <= 0 || height <= 0) return
        val total = w.totalSec
        val gridList = ArrayList<Float>()
        labels.clear()
        val lp = ArrayList<Float>()
        val gStep = if (plotH() / maxPct * 0.25f >= 16 * dp) 0.25f else 0.5f
        var p = gStep
        while (p < maxPct) {
            val y = yOfPct(p)
            gridList.add(padL); gridList.add(y); gridList.add(width - padR); gridList.add(y)
            labels.add("${Math.round(p * ftp)}"); lp.add(2 * dp); lp.add(y + 4 * dp)
            p += gStep
        }
        val totalMin = total / 60
        val step = when { totalMin <= 30 -> 5; totalMin <= 75 -> 10; else -> 15 }
        var m = 0
        while (m <= totalMin) {
            val x = xOf(m * 60f, total)
            gridList.add(x); gridList.add(padT); gridList.add(x); gridList.add(height - padB)
            val txt = "$m′"
            val tw = label.measureText(txt)
            labels.add(txt); lp.add((x - tw / 2).coerceIn(0f, width - tw)); lp.add(height - 5 * dp)
            m += step
        }
        gridPts = gridList.toFloatArray(); nGrid = gridPts.size
        labelPos = lp.toFloatArray()
        if (hrHi > 0) { bandTop = yOfHr(hrHi); bandBottom = yOfHr(hrLo) }
        // planned blocks: rectangles for steady blocks, paths only for ramps
        rects = FloatArray(w.segments.size * 4); rectColors = IntArray(w.segments.size); nRects = 0
        ramps.clear(); rampColors.clear()
        for (i in w.segments.indices) {
            val s = w.segments[i]
            val t0 = w.startOf(i).toFloat()
            val x0 = xOf(t0, total); val x1 = xOf(t0 + s.durationSec, total)
            val col = zoneColor((s.startPct + s.endPct) / 2f, s.hrControlled)
            if (s.startPct == s.endPct) {
                val k = nRects * 4
                rects[k] = x0; rects[k + 1] = yOfPct(s.startPct); rects[k + 2] = x1; rects[k + 3] = yOfPct(0f)
                rectColors[nRects++] = col
            } else {
                val path = Path()
                path.moveTo(x0, yOfPct(0f)); path.lineTo(x0, yOfPct(s.startPct)); path.lineTo(x1, yOfPct(s.endPct)); path.lineTo(x1, yOfPct(0f)); path.close()
                ramps.add(path); rampColors.add(col)
            }
        }
    }

    private fun drawBase(c: Canvas) {
        if (hrHi > 0) c.drawRect(padL, bandTop, width - padR, bandBottom, hrBand)
        var i = 0
        while (i < nRects) {
            val k = i * 4
            fill.color = rectColors[i]
            c.drawRect(rects[k], rects[k + 1], rects[k + 2], rects[k + 3], fill)
            i++
        }
        i = 0
        while (i < ramps.size) { fill.color = rampColors[i]; c.drawPath(ramps[i], fill); i++ }
        if (nGrid > 0) c.drawLines(gridPts, 0, nGrid, grid)
        i = 0
        while (i < labels.size) { c.drawText(labels[i], labelPos[i * 2], labelPos[i * 2 + 1], label); i++ }
    }

    /** Append newly recorded seconds as line segments; only adds a segment when x moved ≥ 1 px. */
    fun appendSamples() {
        val s = session ?: return
        if (pw.isEmpty()) return
        val total = s.workout.totalSec
        val n = s.recCount
        if (n <= drawnCount) return
        val segBefore = pwN; val hrSegBefore = hwN
        var i = drawnCount
        while (i < n) {
            val x = xOf(i + 0.5f, total)
            val p = s.powerRec[i].toInt()
            if (p > 0) {
                val y = yOfPct(p.toFloat() / ftp)
                if (lastPx < 0f) { lastPx = x; lastPy = y }
                else if (x - lastPx >= 1f && pwN + 4 <= pw.size) {
                    pw[pwN] = lastPx; pw[pwN + 1] = lastPy; pw[pwN + 2] = x; pw[pwN + 3] = y; pwN += 4
                    lastPx = x; lastPy = y
                }
            } else lastPx = -1f
            val h = s.hrRec[i].toInt()
            if (h > 0) {
                val y = yOfHr(h)
                if (lastHx < 0f) { lastHx = x; lastHy = y }
                else if (x - lastHx >= 1f && hwN + 4 <= hw.size) {
                    hw[hwN] = lastHx; hw[hwN + 1] = lastHy; hw[hwN + 2] = x; hw[hwN + 3] = y; hwN += 4
                    lastHx = x; lastHy = y
                }
            } else lastHx = -1f
            i++
        }
        val added = pwN != segBefore || hwN != hrSegBefore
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
            c.drawRect(padL, padT, x, height - padB, pastDim)
            if (hwN > 0) c.drawLines(hw, 0, hwN, hrLine)
            if (pwN > 0) c.drawLines(pw, 0, pwN, powerLine)
            c.drawLine(x, padT, x, height - padB, cursor)
            c.drawCircle(x, yOfPct(s.targetW.toFloat() / ftp), 5 * dp, cursorHead)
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

