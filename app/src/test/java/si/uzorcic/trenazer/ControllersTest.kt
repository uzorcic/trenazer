package si.uzorcic.trenazer

import org.junit.Assert.*
import org.junit.Test
import si.uzorcic.trenazer.core.*

class ControllersTest {
    @Test fun hrControllerRateLimitedAndClamped() {
        val c = HrController(120, 135, 150f, 100f, 250f, nominalW = 150f)
        // HR far below zone for 10 s -> at most +5 W
        repeat(10) { c.update(90, 1f) }
        assertEquals(155f, c.powerW, 0.01f)
        // First 30 s above the zone: cadence cue only, watts hold
        val held = c.powerW
        repeat(29) { c.update(180, 1f) }
        assertEquals(held, c.powerW, 0.01f)
        assertTrue(c.cueLowCadence)
        assertEquals(75, c.cadLo)
        // After the cue window, power drops, clamped at the floor
        repeat(1000) { c.update(180, 1f) }
        assertEquals(100f, c.powerW, 0.01f)
        // no HR -> hold
        val p = c.powerW; c.update(-1, 1f); assertEquals(p, c.powerW, 0f)
    }

    @Test fun hrControllerClimbsBackFromFloorInZone() {
        // The 53 W bug: after a cut to the floor, mid-zone HR must not pin watts at the floor.
        val c = HrController(120, 140, 53f, 100f, 250f, nominalW = 150f)
        c.reset(53f) // even if somehow below the floor, reset coerces up
        assertEquals(100f, c.powerW, 0.01f)
        // HR in the lower half of the zone (122) -> climb toward nominal
        repeat(60) { c.update(122, 1f) }
        assertTrue("power should climb, was ${c.powerW}", c.powerW >= 125f)
        // Mid-zone but still below nominal: keep climbing slowly
        val mid = c.powerW
        repeat(40) { c.update(130, 1f) }
        assertTrue("still climbing toward nominal from $mid to ${c.powerW}", c.powerW > mid + 5f)
    }

    @Test fun hrControllerCadenceCueThenCutThenRestore() {
        val c = HrController(120, 140, 150f, 100f, 250f, nominalW = 150f)
        repeat(5) { c.update(150, 1f) }
        assertTrue(c.cueLowCadence)
        assertEquals(75, c.cadLo); assertEquals(85, c.cadHi)
        assertEquals(150f, c.powerW, 0.01f) // still holding
        repeat(30) { c.update(150, 1f) }
        assertTrue(c.powerW < 150f) // now cutting
        // Back in the zone for 8 s -> cue returns to 85–95
        repeat(10) { c.update(128, 1f) }
        assertFalse(c.cueLowCadence)
        assertEquals(85, c.cadLo); assertEquals(95, c.cadHi)
    }

    /** Simple first-order HR plant: HR -> 60 + 0.5*P with 40 s time constant. Controller should settle in zone. */
    @Test fun hrControllerConvergesOnPlant() {
        val c = HrController(130, 145, 100f, 50f, 300f)
        var hr = 80f
        for (t in 0 until 1800) {
            val p = c.update(Math.round(hr), 1f)
            hr += ((60f + 0.5f * p) - hr) / 40f
        }
        assertTrue("hr=$hr", hr in 128f..147f)
    }

    @Test fun cadenceAssistReducesOnlyWhenTooSlowForLong() {
        val a = CadenceAssist()
        repeat(5) { a.update(70f, 85, 1f) }
        assertEquals(1f, a.factor, 0f) // not yet (hold 8 s)
        repeat(30) { a.update(70f, 85, 1f) }
        assertEquals(0.9f, a.factor, 1e-4f) // max cut 10 %
        repeat(200) { a.update(90f, 85, 1f) }
        assertEquals(1f, a.factor, 0f)
        repeat(60) { a.update(120f, 85, 1f) } // too fast never changes power
        assertEquals(1f, a.factor, 0f)
    }

    @Test fun cadenceDeviation() {
        assertEquals(0f, CadenceDeviation.of(90f, 85, 95), 0f)
        assertEquals(-5f, CadenceDeviation.of(80f, 85, 95), 0f)
        assertEquals(3f, CadenceDeviation.of(98f, 85, 95), 0f)
        assertEquals(0, CadenceDeviation.level(-2f)); assertEquals(1, CadenceDeviation.level(6f)); assertEquals(2, CadenceDeviation.level(-12f))
    }

    @Test fun sessionRecordsAndSummarises() {
        val s = TrainingSession(WorkoutGenerator.generate(20, Intensity.LAHKA), 200, null)
        assertEquals(90, s.targetW) // 45 % of 200
        repeat(20 * 60 * 4) { s.tick(0.25f, 150, 90f, 120) }
        assertTrue(s.finished)
        assertEquals(1200, s.recCount)
        assertEquals(150, s.avgPower); assertEquals(120, s.avgHr); assertEquals(180, s.kJ)
    }

    @Test fun pausedSessionDoesNotAdvance() {
        val s = TrainingSession(WorkoutGenerator.generate(20, Intensity.LAHKA), 200, null)
        s.paused = true; repeat(100) { s.tick(1f, 100, 90f, -1) }
        assertEquals(0f, s.elapsed, 0f)
    }
}

class DynamicWarmupTest {
    @Test fun plusOneMinuteExtendsWarmupOnly() {
        val s = TrainingSession(WorkoutGenerator.generate(45, Intensity.ZMERNA), 200, null)
        val main0 = s.workout.mainSec; val wu0 = s.workout.warmupSec; val total0 = s.workout.totalSec
        repeat(60) { s.tick(1f, 100, 90f, -1) }
        assertTrue(s.inWarmup)
        assertTrue(s.extendWarmup(60))
        assertEquals(wu0 + 60, s.workout.warmupSec)
        assertEquals(main0, s.workout.mainSec)
        assertEquals(total0 + 60, s.workout.totalSec)
        // the last warm-up block got longer
        assertTrue(s.workout.segments.last { it.warmup }.durationSec == 120)
        // whole workout still completes and records every second
        repeat(total0 + 60 + 10) { s.tick(1f, 100, 90f, -1) }
        assertTrue(s.finished); assertEquals(total0 + 60, s.recCount)
        assertFalse(s.extendWarmup(60))
    }

    @Test fun endWarmupJumpsToMainSet() {
        val s = TrainingSession(WorkoutGenerator.generate(60, Intensity.TEZKA), 250, null)
        val main0 = s.workout.mainSec
        repeat(150) { s.tick(1f, 120, 90f, -1) }
        assertTrue(s.endWarmup())
        assertFalse(s.inWarmup)
        assertEquals(150, s.workout.warmupSec)
        assertEquals(main0, s.workout.mainSec)
        assertEquals(150 + main0, s.workout.totalSec)
        assertFalse(s.segment.warmup)
        assertEquals("Priprava", s.segment.name)
        assertEquals(Math.round(0.75f * 250), s.targetW)
        assertFalse(s.endWarmup())
        assertFalse(s.extendWarmup())
    }

    @Test fun endWarmupKeepsRampValueAtCut() {
        val w = WorkoutGenerator.generate(45, Intensity.LAHKA)
        val cut = w.endWarmupAt(60)
        assertEquals(60, cut.warmupSec)
        // The cut warm-up block ends at the intensity that was planned at t=60.
        val lastWu = cut.segments.last { it.warmup }
        assertEquals(w.segments[0].pctAt(60f), lastWu.endPct, 1e-3f)
        // Well before the 15 s join, the profile is unchanged.
        assertEquals(w.pctAt(40f), cut.pctAt(40f), 1e-3f)
    }
}
