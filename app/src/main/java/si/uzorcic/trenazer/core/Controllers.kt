package si.uzorcic.trenazer.core

/**
 * Closed-loop power controller for HR mode. Heart rate lags power by 30–90 s, so this is a slow,
 * rate-limited integral controller with a dead band inside the zone.
 *  - target = middle of the zone (Z5: lower part)
 *  - dP/dt = KI * error  (W/s per bpm), limited to ±MAX_RATE W/s (= 5 W per 10 s)
 *  - if HR exceeds the zone top by more than 5 bpm, power drops faster (up to FAST_DOWN W/s)
 *  - output clamped to [minW, maxW]; no HR data -> hold power
 */
class HrController(
    var lowBpm: Int,
    var highBpm: Int,
    initialW: Float,
    var minW: Float,
    var maxW: Float
) {
    var powerW: Float = initialW.coerceIn(minW, maxW)
        private set

    fun reset(initialW: Float) { powerW = initialW.coerceIn(minW, maxW) }

    val targetBpm: Float get() = if (highBpm - lowBpm <= 0) lowBpm.toFloat() else lowBpm + (highBpm - lowBpm) * 0.5f

    /** @param hr current heart rate (<=0 means no data) @param dt seconds since previous update */
    fun update(hr: Int, dt: Float): Float {
        if (hr <= 0 || dt <= 0f) return powerW
        var err = targetBpm - hr
        val inZone = hr in (lowBpm + 2)..(highBpm - 2)
        if (inZone) err *= 0.3f
        var rate = KI * err
        val limitDown = if (hr > highBpm + 5) FAST_DOWN else MAX_RATE
        rate = rate.coerceIn(-limitDown, MAX_RATE)
        powerW = (powerW + rate * dt).coerceIn(minW, maxW)
        return powerW
    }

    companion object {
        const val KI = 0.06f       // W/s per bpm of error
        const val MAX_RATE = 0.5f  // W/s  (5 W / 10 s)
        const val FAST_DOWN = 2.0f // W/s when clearly above zone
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
