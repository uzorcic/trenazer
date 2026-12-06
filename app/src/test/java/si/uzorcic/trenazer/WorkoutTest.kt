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

    @Test fun warmupLengthDependsOnDurationAndIntensity() {
        fun wu(m: Int, i: Intensity) = WorkoutGenerator.generate(m, i).warmupSec / 60
        assertEquals(5, wu(20, Intensity.LAHKA)); assertEquals(5, wu(25, Intensity.TEZKA))
        assertEquals(7, wu(45, Intensity.LAHKA)); assertEquals(9, wu(45, Intensity.ZMERNA)); assertEquals(11, wu(45, Intensity.TEZKA))
        assertEquals(9, wu(90, Intensity.LAHKA)); assertEquals(11, wu(120, Intensity.ZMERNA)); assertEquals(13, wu(90, Intensity.TEZKA))
        fun hr(m: Int, z: Int) = WorkoutGenerator.generateHr(m, z).warmupSec / 60
        assertEquals(7, hr(60, 2)); assertEquals(9, hr(60, 3)); assertEquals(9, hr(60, 4)); assertEquals(11, hr(60, 5)); assertEquals(5, hr(20, 5))
    }

    @Test fun warmupStructure() {
        for (i in Intensity.values()) {
            val w = WorkoutGenerator.generate(45, i)
            val warm = w.segments.takeWhile { it.warmup }
            assertTrue(warm.first().startPct < warm.first().endPct) // gradual ramp first
            assertTrue(warm.any { it.cadLo >= 100 })                  // spin-up
            assertTrue(warm.last().name.contains("pred glavnim"))     // block close to main power
            assertTrue(w.segments.drop(warm.size).none { it.warmup })
            assertEquals(i == Intensity.TEZKA, warm.any { it.name.contains("pospešek") })
            assertEquals("Ohlajanje", w.segments.last().name)
            assertEquals(300, w.segments.last().durationSec)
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
        // The last 15 s of a block blend into the next, so the junction is continuous.
        val tJoin = w.segments[0].durationSec.toFloat()
        assertEquals(w.segments[1].startPct, w.pctAt(tJoin), 1e-3f)
        val before = tJoin - Workout.RAMP_SEC - 1f
        if (before > 0) assertTrue(Math.abs(w.pctAt(before) - w.segments[1].startPct) > 0.01f)
        assertEquals(w.segments.size - 1, w.indexAt(w.totalSec + 10))
        for (i in w.segments.indices) assertEquals(i, w.indexAt(w.startOf(i)))
    }

    @Test fun hrWorkoutMainIsHrControlled() {
        val w = WorkoutGenerator.generateHr(60, 2)
        val main = w.segments.filter { it.hrControlled }.sumOf { it.durationSec }
        assertEquals(60 * 60 - 7 * 60 - 5 * 60, main) // Z2 -> 7 min warm-up
    }

    @Test fun zones() {
        assertEquals(111..130, HrZones.range(2, 185))
        assertEquals(167..185, HrZones.range(5, 185))
    }

    @Test fun segmentJoinsAreRamped() {
        val w = Workout(listOf(
            Segment("A", 60, 0.90f, 0.90f, 85, 95),
            Segment("B", 60, 0.50f, 0.50f, 85, 95)
        ))
        assertEquals(0.90f, w.pctAt(40f), 1e-3f)
        val mid = w.pctAt(60f - Workout.RAMP_SEC / 2f)
        assertTrue("mid ramp $mid", mid in 0.60f..0.80f)
        assertEquals(0.50f, w.pctAt(60f), 1e-3f)
    }
}
