package si.uzorcic.trenazer.core

/**
 * Closed-loop power controller for HR mode.
 *
 * Target is the middle of the zone, with a dead band. When HR sits in the lower half
 * (or power has been cut below the nominal guess), power climbs back slowly.
 * Floor is typically 50 % FTP so the trainer cannot get stuck at coasting watts (the 53 W bug).
 *
 * When HR goes above the zone, the first response is a lower cadence cue (75–85 rpm)
 * at the same watts. Power is reduced only after [CUE_HOLD] seconds if HR is still high.
 * When HR returns to the zone, the cadence cue goes back to 85–95.
 */
class HrController(
    var lowBpm: Int,
    var highBpm: Int,
    initialW: Float,
    var minW: Float,
    var maxW: Float,
    /** Typical power for this zone (startPct × FTP); used as the climb-back target. */
    var nominalW: Float = initialW
) {
    var powerW: Float = initialW.coerceIn(minW, maxW)
        private set

    /** Prescribed cadence range shown on the bar and in the cue. */
    var cadLo: Int = CAD_LO_NORMAL
        private set
    var cadHi: Int = CAD_HI_NORMAL
        private set
    /** True while asking the rider to spin slower because HR is above the zone. */
    var cueLowCadence: Boolean = false
        private set

    private var aboveFor = 0f
    private var inZoneFor = 0f

    fun reset(initialW: Float) {
        powerW = initialW.coerceIn(minW, maxW)
        cueLowCadence = false
        cadLo = CAD_LO_NORMAL
        cadHi = CAD_HI_NORMAL
        aboveFor = 0f
        inZoneFor = 0f
    }

    val targetBpm: Float get() = if (highBpm - lowBpm <= 0) lowBpm.toFloat() else lowBpm + (highBpm - lowBpm) * 0.5f

    /** @param hr current heart rate (<=0 means no data) @param dt seconds since previous update */
    fun update(hr: Int, dt: Float): Float {
        if (hr <= 0 || dt <= 0f) return powerW
        val mid = targetBpm
        val above = hr > highBpm
        if (above) {
            aboveFor += dt
            inZoneFor = 0f
            cueLowCadence = true
        } else {
            if (hr >= lowBpm) inZoneFor += dt else inZoneFor = 0f
            // Hysteresis: leave the low-cadence cue only after a few seconds back in (or below) the zone.
            if (inZoneFor >= CUE_RELEASE) {
                cueLowCadence = false
                aboveFor = 0f
            } else if (aboveFor > 0f) {
                aboveFor = (aboveFor - dt).coerceAtLeast(0f)
            }
        }
        cadLo = if (cueLowCadence) CAD_LO_LOW else CAD_LO_NORMAL
        cadHi = if (cueLowCadence) CAD_HI_LOW else CAD_HI_NORMAL

        val allowCut = above && aboveFor >= CUE_HOLD
        var rate = 0f
        when {
            allowCut -> {
                val over = (hr - highBpm).toFloat()
                rate = -(if (over > 5f) FAST_DOWN else MAX_RATE)
            }
            above -> { /* cue-only window: hold watts */ }
            hr < mid - DEADBAND || (powerW + 1f < nominalW && hr <= mid + DEADBAND) -> {
                // Lower half, below the zone, or mid-zone but still below nominal after a cut: climb back.
                val err = (mid - hr).coerceAtLeast(2f)
                rate = (KI * err).coerceIn(0f, MAX_RATE)
            }
            hr > mid + DEADBAND -> {
                // Upper half of the zone: ease down slowly, never below the floor.
                rate = (KI * (mid - hr) * 0.4f).coerceIn(-MAX_RATE * 0.5f, 0f)
            }
        }
        powerW = (powerW + rate * dt).coerceIn(minW, maxW)
        return powerW
    }

    companion object {
        const val KI = 0.08f
        const val MAX_RATE = 0.5f   // W/s  (5 W / 10 s)
        const val FAST_DOWN = 1.0f  // W/s when clearly above zone, after the cadence cue
        const val DEADBAND = 3f     // bpm around mid-zone
        const val CUE_HOLD = 30f    // seconds of high HR before watts are reduced
        const val CUE_RELEASE = 8f  // seconds back in zone before the cadence cue is dropped
        const val CAD_LO_NORMAL = 85
        const val CAD_HI_NORMAL = 95
        const val CAD_LO_LOW = 75
        const val CAD_HI_LOW = 85
        /** Floor as a fraction of FTP. */
        const val FLOOR_PCT = 0.50f
    }
}

/**
 * Modest power adjustment that helps the rider hold the prescribed cadence in ERG mode.
 * In ERG the trainer keeps power constant, so a cadence that is too low means a very heavy
 * gear feel. If cadence stays more than [LOW_MARGIN] rpm below the target range for
 * [HOLD_SEC] seconds, power is reduced by 1 %/s down to -[MAX_CUT]; once cadence is back
 * in range the reduction recovers at 0.5 %/s. Too-high cadence never changes power
 * (the indicator just asks to spin slower).
 */
class CadenceAssist {
    /** Multiplier applied to planned power, 1.0 = no change. */
    var factor = 1f
        private set
    private var lowFor = 0f

    fun reset() { factor = 1f; lowFor = 0f }

    fun update(cadence: Float, cadLo: Int, dt: Float): Float {
        if (cadence <= 0f) { // not pedalling / no data: do not touch, slowly recover
            lowFor = 0f
            factor = (factor + RECOVER * dt).coerceAtMost(1f)
            return factor
        }
        if (cadence < cadLo - LOW_MARGIN) {
            lowFor += dt
            if (lowFor >= HOLD_SEC) factor = (factor - CUT * dt).coerceAtLeast(1f - MAX_CUT)
        } else {
            lowFor = 0f
            if (cadence >= cadLo) factor = (factor + RECOVER * dt).coerceAtMost(1f)
        }
        return factor
    }

    companion object {
        const val LOW_MARGIN = 8f
        const val HOLD_SEC = 8f
        const val CUT = 0.01f
        const val MAX_CUT = 0.10f
        const val RECOVER = 0.005f
    }
}

/** Cadence deviation shown on the +/- bar: 0 inside the prescribed range, signed rpm outside it. */
object CadenceDeviation {
    fun of(cadence: Float, lo: Int, hi: Int): Float = when {
        cadence < lo -> cadence - lo
        cadence > hi -> cadence - hi
        else -> 0f
    }
    /** 0 = green (in range or within ±3 rpm of it), 1 = amber (≤8 rpm off), 2 = red. */
    fun level(dev: Float): Int {
        val a = Math.abs(dev)
        return when { a <= 3f -> 0; a <= 8f -> 1; else -> 2 }
    }
}

/** 8-second trailing average for chart traces (skips missing samples). */
object MovingAverage {
    const val WINDOW = 8
    fun at(rec: ShortArray, count: Int, i: Int, window: Int = WINDOW): Float {
        var s = 0
        var n = 0
        val from = (i - window + 1).coerceAtLeast(0)
        val to = i.coerceAtMost(count - 1)
        var k = from
        while (k <= to) {
            val v = rec[k].toInt()
            if (v > 0) { s += v; n++ }
            k++
        }
        return if (n == 0) 0f else s.toFloat() / n
    }
}
