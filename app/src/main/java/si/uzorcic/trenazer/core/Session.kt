package si.uzorcic.trenazer.core

/**
 * Training state machine, independent of Android so it can be unit-tested.
 * Call [tick] about once per second with fresh sensor values.
 */
class TrainingSession(
    val workout: Workout,
    val ftp: Int,
    /** HR zone bounds (bpm) when HR mode is used, else null. */
    hrRange: IntRange?,
    val cadenceAssist: Boolean = true
) {
    val hrMode = hrRange != null
    val hrCtl: HrController? = hrRange?.let {
        val firstHr = workout.segments.firstOrNull { s -> s.hrControlled }
        HrController(it.first, it.last, (firstHr?.startPct ?: 0.65f) * ftp, 0.35f * ftp, 1.25f * ftp)
    }
    private val assist = CadenceAssist()

    var elapsed = 0f
        private set
    var paused = false
    val finished: Boolean get() = elapsed >= workout.totalSec
    var targetW = 0
        private set
    var segIndex = 0
        private set

    // Per-second recordings for chart and summary.
    val powerRec = ShortArray(workout.totalSec + 2)
    val hrRec = ShortArray(workout.totalSec + 2)
    val cadRec = ShortArray(workout.totalSec + 2)
    var recCount = 0
        private set
    private var sumPower = 0.0
    private var sumHr = 0.0
    private var nHr = 0
    private var nPow = 0
    private var hrStarted = false

    init { computeTarget(0f, -1, 0f) }

    val segment: Segment get() = workout.segments[segIndex]
    val segRemaining: Int get() = (workout.startOf(segIndex) + segment.durationSec - elapsed.toInt()).coerceAtLeast(0)
    val remaining: Int get() = (workout.totalSec - elapsed.toInt()).coerceAtLeast(0)
    val nextSegment: Segment? get() = workout.segments.getOrNull(segIndex + 1)

    /** Planned (or HR-controlled) power ignoring cadence assist, in watts. */
    fun plannedW(): Int = if (segment.hrControlled && hrCtl != null) Math.round(hrCtl.powerW) else Math.round(workout.pctAt(elapsed) * ftp)

    /**
     * @param dt seconds since last tick (clamped to 0..5)
     * @param power measured power or <0, @param cadence measured cadence or <0, @param hr bpm or <0
     */
    fun tick(dt: Float, power: Int, cadence: Float, hr: Int) {
        if (finished) return
        val d = dt.coerceIn(0f, 5f)
        if (paused) return
        val before = elapsed.toInt()
        elapsed = (elapsed + d).coerceAtMost(workout.totalSec.toFloat())
        computeTarget(d, hr, cadence)
        // record each whole second crossed
        var s = before
        while (s < elapsed.toInt() && recCount < powerRec.size) {
            powerRec[recCount] = (if (power > 0) power else 0).coerceAtMost(Short.MAX_VALUE.toInt()).toShort()
            hrRec[recCount] = (if (hr > 0) hr else 0).toShort()
            cadRec[recCount] = (if (cadence > 0) Math.round(cadence) else 0).toShort()
            if (power > 0) { sumPower += power; nPow++ }
            if (hr > 0) { sumHr += hr; nHr++ }
            recCount++; s++
        }
    }

    private fun computeTarget(dt: Float, hr: Int, cadence: Float) {
        segIndex = workout.indexAt(elapsed.toInt())
        val seg = segment
        val ctl = hrCtl
        if (seg.hrControlled && ctl != null) {
            if (!hrStarted) { ctl.reset(seg.startPct * ftp); hrStarted = true }
            ctl.update(hr, dt)
        }
        val f = if (cadenceAssist) assist.update(cadence, seg.cadLo, dt) else 1f
        targetW = Math.round(plannedW() * f)
    }

    val assistFactor: Float get() = assist.factor

    /** Summary values. */
    val avgPower: Int get() = if (recCount == 0) 0 else Math.round(sumPower / recCount).toInt()
    val avgHr: Int get() = if (nHr == 0) 0 else Math.round(sumHr / nHr).toInt()
    val kJ: Int get() = Math.round(sumPower / 1000.0).toInt()
}
