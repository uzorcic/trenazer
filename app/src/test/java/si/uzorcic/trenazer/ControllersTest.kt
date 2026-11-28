package si.uzorcic.trenazer

import org.junit.Assert.*
import org.junit.Test
import si.uzorcic.trenazer.core.*

class ControllersTest {
    @Test fun hrControllerRateLimitedAndClamped() {
        val c = HrController(120, 135, 150f, 70f, 250f)
        // HR far below zone for 10 s -> at most +5 W
        repeat(10) { c.update(90, 1f) }
        assertEquals(155f, c.powerW, 0.01f)
        // HR far above -> fast down, but clamped at min
        repeat(1000) { c.update(180, 1f) }
        assertEquals(70f, c.powerW, 0.01f)
        // no HR -> hold
        val p = c.powerW; c.update(-1, 1f); assertEquals(p, c.powerW, 0f)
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
