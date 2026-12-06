package si.uzorcic.trenazer.core

/**
 * Training state machine, independent of Android so it can be unit-tested.
 * Call [tick] about once per second with fresh sensor values.
 */
class TrainingSession(
    workout: Workout,
    val ftp: Int,
    /** HR zone bounds (bpm) when HR mode is used, else null. */
    hrRange: IntRange?,
    val cadenceAssist: Boolean = true
) {
    val hrMode = hrRange != null
    val hrCtl: HrController? = hrRange?.let {
        val firstHr = workout.segments.firstOrNull { s -> s.hrControlled }
        val nominal = (firstHr?.startPct ?: 0.65f) * ftp
        val floor = HrController.FLOOR_PCT * ftp
        HrController(it.first, it.last, nominal, floor, 1.25f * ftp, nominalW = nominal)
    }
    private val assist = CadenceAssist()

    /** Current plan; replaced when the warm-up is extended or ended early. */
    var workout: Workout = workout
        private set

    var elapsed = 0f
        private set
    var paused = false
    val finished: Boolean get() = elapsed >= workout.totalSec
    var targetW = 0
        private set
    var segIndex = 0
        private set

    // Per-second recordings for chart and summary.
    var powerRec = ShortArray(workout.totalSec + 2)
        private set
    var hrRec = ShortArray(workout.totalSec + 2)
        private set
    var cadRec = ShortArray(workout.totalSec + 2)
        private set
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

    /** Effective cadence range: HR cue (75–85 when above the zone) overrides the segment. */
    val cadLo: Int get() = hrCtl?.let { if (segment.hrControlled) it.cadLo else segment.cadLo } ?: segment.cadLo
    val cadHi: Int get() = hrCtl?.let { if (segment.hrControlled) it.cadHi else segment.cadHi } ?: segment.cadHi
    val cadTarget: Int get() = (cadLo + cadHi) / 2

    val inWarmup: Boolean get() = !finished && segment.warmup

    /** +[sec] to the warm-up (only while warming up). Returns true if the plan changed. */
    fun extendWarmup(sec: Int = 60): Boolean {
        if (!inWarmup) return false
        workout = workout.extendWarmup(sec)
        ensureCapacity()
        computeTarget(0f, -1, -1f)
        return true
    }

    /** Skip the rest of the warm-up and start the main set now. Returns true if the plan changed. */
    fun endWarmup(): Boolean {
        if (!inWarmup) return false
        val t = elapsed.toInt()
        val w = workout.endWarmupAt(t)
        if (w === workout) return false
        workout = w
        elapsed = elapsed.coerceAtMost(w.totalSec.toFloat())
        computeTarget(0f, -1, -1f)
        return true
    }

    private fun ensureCapacity() {
        val need = workout.totalSec + 2
        if (powerRec.size < need) { powerRec = powerRec.copyOf(need); hrRec = hrRec.copyOf(need); cadRec = cadRec.copyOf(need) }
    }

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
            // Start from the power already being ridden (end of warm-up), never jump to startPct.
            if (!hrStarted) { ctl.reset(workout.pctAt(elapsed) * ftp); hrStarted = true }
            ctl.update(hr, dt)
        }
        // In HR mode the HR controller owns power; cadence assist would fight it and can trap watts low.
        val cadLo = cadLo
        val f = if (cadenceAssist && !hrMode) assist.update(cadence, cadLo, dt) else 1f
        targetW = Math.round(plannedW() * f)
    }

    val assistFactor: Float get() = assist.factor

    /** Summary values. */
    val avgPower: Int get() = if (recCount == 0) 0 else Math.round(sumPower / recCount).toInt()
    val avgHr: Int get() = if (nHr == 0) 0 else Math.round(sumHr / nHr).toInt()
    val kJ: Int get() = Math.round(sumPower / 1000.0).toInt()
}
