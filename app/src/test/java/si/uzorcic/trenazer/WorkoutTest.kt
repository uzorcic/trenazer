package si.uzorcic.trenazer

import org.junit.Assert.*
import org.junit.Test
import si.uzorcic.trenazer.core.*

class WorkoutTest {
    @Test fun totalDurationMatchesForAllCombos() {
        for (m in 15..180 step 5) for (i in Intensity.values()) {
            val w = WorkoutGenerator.generate(m, i)
            assertEquals("$m min $i", m * 60, w.totalSec)
            assertTrue(w.segments.all { it.durationSec > 0 && it.cadLo < it.cadHi })
        }
        for (m in 15..180 step 5) for (z in 1..5) assertEquals(m * 60, WorkoutGenerator.generateHr(m, z).totalSec)
    }

    @Test fun startsWithSevenMinuteWarmupAndEndsWithCooldown() {
        for (i in Intensity.values()) {
            val w = WorkoutGenerator.generate(45, i)
            val warm = w.segments.takeWhile { it.name.startsWith("Ogrevanje") }.sumOf { it.durationSec }
            assertEquals(7 * 60, warm)
            assertEquals("Ohlajanje", w.segments.last().name)
            assertEquals(300, w.segments.last().durationSec)
            assertTrue(w.segments.first().startPct < w.segments.first().endPct) // ramp
        }
    }

    @Test fun intensityOrdering() {
        fun avg(w: Workout): Double { var s = 0.0; for (t in 0 until w.totalSec) s += w.pctAt(t.toFloat()); return s / w.totalSec }
        val l = avg(WorkoutGenerator.generate(60, Intensity.LAHKA))
        val z = avg(WorkoutGenerator.generate(60, Intensity.ZMERNA))
        val t = WorkoutGenerator.generate(60, Intensity.TEZKA)
        assertTrue(l < z)
        assertTrue(t.segments.any { it.startPct >= 1.05f })
        assertTrue(WorkoutGenerator.generate(60, Intensity.LAHKA).segments.all { it.startPct <= 0.75f })
    }

    @Test fun indexAtAndPct() {
        val w = WorkoutGenerator.generate(30, Intensity.ZMERNA)
        assertEquals(0, w.indexAt(0))
        assertEquals(0.45f, w.pctAt(0f), 1e-4f)
        assertEquals(0.60f, w.pctAt(179.999f), 1e-3f)
        assertEquals(w.segments.size - 1, w.indexAt(w.totalSec + 10))
        for (i in w.segments.indices) assertEquals(i, w.indexAt(w.startOf(i)))
    }

    @Test fun hrWorkoutMainIsHrControlled() {
        val w = WorkoutGenerator.generateHr(60, 2)
        val main = w.segments.filter { it.hrControlled }.sumOf { it.durationSec }
        assertEquals(60 * 60 - 7 * 60 - 5 * 60, main)
    }

    @Test fun zones() {
        assertEquals(111..130, HrZones.range(2, 185))
        assertEquals(167..185, HrZones.range(5, 185))
    }
}
