package si.uzorcic.trenazer.core

/** One block of the workout. Power is in % of FTP (linear ramp from startPct to endPct). */
class Segment(
    val name: String,
    val durationSec: Int,
    val startPct: Float,
    val endPct: Float,
    val cadLo: Int,
    val cadHi: Int,
    /** HR-controlled block (power comes from HrController, pct values are only the initial guess/plot). */
    val hrControlled: Boolean = false,
    /** Part of the warm-up (can be extended / ended early from the training screen). */
    val warmup: Boolean = false
) {
    fun withDuration(sec: Int, endPct: Float = this.endPct) = Segment(name, sec, startPct, endPct, cadLo, cadHi, hrControlled, warmup)

    val cadTarget: Int get() = (cadLo + cadHi) / 2
    fun pctAt(tInSeg: Float): Float {
        if (durationSec <= 0) return endPct
        val f = (tInSeg / durationSec).coerceIn(0f, 1f)
        return startPct + (endPct - startPct) * f
    }
}

class Workout(val segments: List<Segment>) {
    val totalSec: Int = segments.sumOf { it.durationSec }
    private val starts = IntArray(segments.size).also {
        var acc = 0
        for (i in segments.indices) { it[i] = acc; acc += segments[i].durationSec }
    }

    fun startOf(index: Int): Int = starts[index]

    /** Index of the segment active at time t (seconds). Returns last index when t >= total. */
    fun indexAt(t: Int): Int {
        if (segments.isEmpty()) return -1
        var lo = 0
        var hi = segments.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (starts[mid] <= t) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun pctAt(t: Float): Float {
        if (segments.isEmpty()) return 0f
        val tC = t.coerceIn(0f, totalSec.toFloat())
        val i = indexAt(tC.toInt().coerceAtMost((totalSec - 1).coerceAtLeast(0)))
        val raw = segments[i].pctAt(tC - starts[i])
        if (i + 1 >= segments.size) return raw
        val next = segments[i + 1].startPct
        val junction = starts[i] + segments[i].durationSec
        val span = minOf(RAMP_SEC, segments[i].durationSec / 2f, segments[i + 1].durationSec / 2f).coerceAtLeast(1f)
        val dist = junction - tC
        if (dist < 0 || dist > span) return raw
        val fromT = (junction - span - starts[i]).coerceAtLeast(0f)
        val from = segments[i].pctAt(fromT)
        val u = (1f - dist / span).coerceIn(0f, 1f)
        return from + (next - from) * u
    }

    companion object {
        /** Seconds over which a step change in planned intensity is blended. */
        const val RAMP_SEC = 15f
    }

    val warmupSec: Int get() = segments.filter { it.warmup }.sumOf { it.durationSec }
    val mainSec: Int get() = totalSec - warmupSec

    /** Warm-up extended by [sec]: the last warm-up block gets longer, everything after shifts right. */
    fun extendWarmup(sec: Int): Workout {
        val last = segments.indexOfLast { it.warmup }
        if (last < 0 || sec <= 0) return this
        val list = segments.toMutableList()
        list[last] = list[last].withDuration(list[last].durationSec + sec)
        return Workout(list)
    }

    /** Warm-up ended at time [t]: the current warm-up block is cut at t, remaining warm-up blocks dropped. */
    fun endWarmupAt(t: Int): Workout {
        val list = ArrayList<Segment>()
        for (i in segments.indices) {
            val s = segments[i]
            if (!s.warmup) { list += s; continue }
            val st = starts[i]
            if (st + s.durationSec <= t) list += s
            else if (st < t) list += s.withDuration(t - st, s.pctAt((t - st).toFloat()))
        }
        return if (list.size == segments.size && list.zip(segments).all { it.first === it.second }) this else Workout(list)
    }
}

enum class Intensity(val label: String) { LAHKA("Lahka"), ZMERNA("Zmerna"), TEZKA("Težka") }

/** HR zones as fraction of max HR. */
object HrZones {
    val lo = floatArrayOf(0.50f, 0.60f, 0.70f, 0.80f, 0.90f)
    val hi = floatArrayOf(0.60f, 0.70f, 0.80f, 0.90f, 1.00f)
    /** Starting guess of power (% FTP) that usually lands in each zone. */
    val startPct = floatArrayOf(0.50f, 0.65f, 0.78f, 0.92f, 1.05f)
    val names = arrayOf("Z1 regeneracija", "Z2 vzdržljivost", "Z3 tempo", "Z4 prag", "Z5 VO2max")
    fun range(zone: Int, maxHr: Int): IntRange {
        val z = zone.coerceIn(1, 5) - 1
        return Math.round(lo[z] * maxHr)..Math.round(hi[z] * maxHr)
    }
}

object WorkoutGenerator {
    const val BASE_WARMUP_MIN = 7
    const val MIN_MINUTES = 15
    const val MAX_MINUTES = 180

    /**
     * Warm-up length in minutes. Base 7 min (Lahka / Z1–Z2); Zmerna / Z3–Z4 9 min; Težka / Z5 11 min;
     * short sessions (< 30 min) 5 min; long sessions (≥ 90 min) +2 min.
     */
    fun warmupMinutes(totalMinutes: Int, level: Int): Int {
        if (totalMinutes < 30) return 5
        val base = when (level) { 0 -> BASE_WARMUP_MIN; 1 -> 9; else -> 11 }
        return base + if (totalMinutes >= 90) 2 else 0
    }

    /** 0 = easy, 1 = moderate, 2 = hard */
    fun hrLevel(zone: Int) = when (zone) { 1, 2 -> 0; 3, 4 -> 1; else -> 2 }

    /**
     * Warm-up of [minutes]: gradual ramp, steady block, 1-min spin-up, for hard sessions 3 short
     * accelerations (15 s @ 105 % + 45 s easy), and a final minute close to the main-set power.
     */
    fun warmup(minutes: Int, level: Int, finalPct: Float): List<Segment> {
        val total = minutes * 60
        val accel = if (level >= 2 && minutes >= 8) 3 else 0
        val fixed = 60 + 60 + accel * 60
        val rest = total - fixed
        val ramp = (rest * 0.6f / 10).toInt() * 10
        val steady = rest - ramp
        val out = ArrayList<Segment>()
        out += Segment("Ogrevanje", ramp, 0.45f, 0.62f, 85, 90, warmup = true)
        if (steady > 0) out += Segment("Ogrevanje", steady, 0.65f, 0.65f, 88, 95, warmup = true)
        out += Segment("Ogrevanje – hitro vrtenje", 60, 0.55f, 0.55f, 100, 105, warmup = true)
        for (k in 0 until accel) {
            out += Segment("Ogrevanje – pospešek", 15, 1.05f, 1.05f, 95, 105, warmup = true)
            out += Segment("Ogrevanje", 45, 0.55f, 0.55f, 85, 95, warmup = true)
        }
        out += Segment("Ogrevanje – pred glavnim delom", 60, finalPct, finalPct, 88, 95, warmup = true)
        return out
    }

    fun cooldownSec(totalMin: Int) = if (totalMin >= 25) 300 else 180

    fun cooldown(sec: Int) = listOf(Segment("Ohlajanje", sec, 0.55f, 0.40f, 85, 90))

    fun generate(totalMinutes: Int, intensity: Intensity): Workout {
        val m = totalMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        val total = m * 60
        val level = intensity.ordinal
        val wu = warmupMinutes(m, level)
        val cd = cooldownSec(m)
        val main = total - wu * 60 - cd
        val segs = ArrayList<Segment>()
        segs += warmup(wu, level, when (intensity) { Intensity.LAHKA -> 0.68f; Intensity.ZMERNA -> 0.80f; Intensity.TEZKA -> 0.85f })
        segs += when (intensity) {
            Intensity.LAHKA -> endurance(main)
            Intensity.ZMERNA -> sweetSpot(main)
            Intensity.TEZKA -> intervals(main)
        }
        segs += cooldown(cd)
        return Workout(merge(segs))
    }

    fun generateHr(totalMinutes: Int, zone: Int): Workout {
        val m = totalMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        val total = m * 60
        val z = zone.coerceIn(1, 5)
        val level = hrLevel(z)
        val wu = warmupMinutes(m, level)
        val cd = cooldownSec(m)
        val main = total - wu * 60 - cd
        val p = HrZones.startPct[z - 1]
        val segs = ArrayList<Segment>()
        segs += warmup(wu, level, minOf(p, 0.85f))
        // One HR-controlled block; every 10 min a 1-min cadence spin-up (power still HR-controlled).
        var left = main
        var k = 0
        while (left > 0) {
            val block = if (left > 11 * 60) 9 * 60 else left
            segs += Segment("Cilj ${HrZones.names[z - 1]}", block, p, p, 85, 95, hrControlled = true)
            left -= block
            if (left >= 3 * 60 && k < 100) {
                segs += Segment("Hitro vrtenje (${HrZones.names[z - 1].substring(0, 2)})", 60, p, p, 100, 105, hrControlled = true)
                left -= 60
            }
            k++
        }
        segs += cooldown(cd)
        return Workout(merge(segs))
    }

    /** Lahka: aerobic endurance 65–70 % FTP, 85–95 rpm, short high-cadence drills. */
    private fun endurance(main: Int): List<Segment> {
        val out = ArrayList<Segment>()
        var left = main
        var n = 0
        while (left > 0) {
            if (left >= 9 * 60) {
                val steady = if (n % 2 == 0) Segment("Vzdržljivost", 7 * 60, 0.68f, 0.68f, 85, 95)
                else Segment("Vzdržljivost – nizka kadenca", 7 * 60, 0.70f, 0.70f, 70, 75)
                out += steady
                out += Segment("Hitro vrtenje", 60, 0.60f, 0.60f, 100, 110)
                out += Segment("Vzdržljivost", 60, 0.65f, 0.65f, 85, 95)
                left -= 9 * 60
                n++
            } else {
                out += Segment("Vzdržljivost", left, 0.66f, 0.66f, 85, 95)
                left = 0
            }
        }
        return out
    }

    /** Zmerna: sweet-spot blocks 88–90 % FTP with recoveries; one low-cadence strength block. */
    private fun sweetSpot(main: Int): List<Segment> {
        val out = ArrayList<Segment>()
        var left = main
        // Opener: 2 min tempo.
        if (left >= 14 * 60) { out += Segment("Tempo", 120, 0.75f, 0.75f, 88, 95); left -= 120 }
        var n = 0
        while (left >= 12 * 60) {
            out += if (n % 3 == 1) Segment("Moč – nizka kadenca", 8 * 60, 0.85f, 0.85f, 65, 75)
            else Segment("Sweet spot", 8 * 60, 0.89f, 0.89f, 85, 95)
            out += Segment("Počitek", 4 * 60, 0.55f, 0.55f, 85, 95)
            left -= 12 * 60
            n++
        }
        if (left >= 6 * 60) {
            val work = left - 3 * 60
            out += Segment("Tempo", work, 0.80f, 0.80f, 85, 95)
            out += Segment("Počitek", left - work, 0.55f, 0.55f, 85, 95)
        } else if (left > 0) {
            out += Segment("Vzdržljivost", left, 0.65f, 0.65f, 85, 95)
        }
        return out
    }

    /** Težka: 4-min VO2 intervals at 105–110 % FTP with equal recovery, then 30/30s if time allows. */
    private fun intervals(main: Int): List<Segment> {
        val out = ArrayList<Segment>()
        var left = main
        if (left < 16 * 60) {
            // Short session: 30/30s.
            out += Segment("Priprava", 120, 0.75f, 0.75f, 90, 95); left -= 120
            while (left >= 60) {
                out += Segment("30 s napor", 30, 1.15f, 1.15f, 95, 105)
                out += Segment("30 s počitek", 30, 0.50f, 0.50f, 85, 95)
                left -= 60
            }
            if (left > 0) out += Segment("Počitek", left, 0.50f, 0.50f, 85, 95)
            return out
        }
        out += Segment("Priprava", 180, 0.75f, 0.75f, 90, 95); left -= 180
        out += Segment("Počitek", 120, 0.55f, 0.55f, 85, 95); left -= 120
        var reps = 0
        val maxReps = 6
        while (left >= 8 * 60 && reps < maxReps) {
            out += Segment("Interval ${reps + 1}", 4 * 60, 1.06f, 1.06f, 90, 100)
            out += Segment("Počitek", 4 * 60, 0.50f, 0.50f, 85, 95)
            left -= 8 * 60
            reps++
        }
        if (left >= 13 * 60) {
            out += Segment("Vzdržljivost", 3 * 60, 0.65f, 0.65f, 85, 95); left -= 180
            var k = 0
            while (left >= 60 && k < 10) {
                out += Segment("30 s napor", 30, 1.20f, 1.20f, 95, 105)
                out += Segment("30 s počitek", 30, 0.50f, 0.50f, 85, 95)
                left -= 60; k++
            }
        }
        if (left > 0) out += Segment("Vzdržljivost", left, 0.62f, 0.62f, 85, 95)
        return out
    }

    /** Merge consecutive identical steady blocks so the UI shows sensible "time left in block". */
    private fun merge(list: List<Segment>): List<Segment> {
        val out = ArrayList<Segment>()
        for (s in list) {
            if (s.durationSec <= 0) continue
            val last = out.lastOrNull()
            if (last != null && last.name == s.name && last.startPct == last.endPct && s.startPct == s.endPct &&
                last.endPct == s.startPct && last.cadLo == s.cadLo && last.cadHi == s.cadHi && last.hrControlled == s.hrControlled && last.warmup == s.warmup
            ) {
                out[out.size - 1] = last.withDuration(last.durationSec + s.durationSec)
            } else out += s
        }
        return out
    }
}
