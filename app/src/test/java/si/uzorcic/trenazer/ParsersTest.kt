package si.uzorcic.trenazer

import org.junit.Assert.*
import org.junit.Test
import si.uzorcic.trenazer.ble.Parsers

class ParsersTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun indoorBikeData() {
        // flags 0x0044: speed present (bit0=0), cadence, power. speed 30.00 km/h=3000, cadence 90 rpm=180, power 250
        val d = Parsers.BikeData()
        assertTrue(Parsers.indoorBikeData(b(0x44, 0x00, 0xB8, 0x0B, 0xB4, 0x00, 0xFA, 0x00), d))
        assertEquals(30f, d.speedKmh, 0.001f); assertEquals(90f, d.cadence, 0.001f); assertEquals(250, d.power)
        // with distance + resistance + hr: flags 0x0274
        assertTrue(Parsers.indoorBikeData(b(0x74, 0x02, 0x10, 0x27, 0xAA, 0x00, 1, 2, 3, 5, 0, 0x2C, 0x01, 140), d))
        assertEquals(85f, d.cadence, 0.001f); assertEquals(300, d.power); assertEquals(140, d.hr)
    }

    @Test fun heartRate() {
        assertEquals(72, Parsers.heartRate(b(0x00, 72)))
        assertEquals(300, Parsers.heartRate(b(0x01, 0x2C, 0x01)))
        assertEquals(-1, Parsers.heartRate(b(0x00)))
    }

    @Test fun cscCadence() {
        val c = Parsers.CrankState()
        Parsers.csc(b(0x02, 10, 0, 0x00, 0x00), c)
        Parsers.csc(b(0x02, 11, 0, 0x00, 0x02), c) // 1 rev in 512/1024 s -> 120 rpm
        assertEquals(120f, c.cadence, 0.01f)
    }

    @Test fun targetPower() {
        val cmd = Parsers.targetPowerCmd(260)
        assertArrayEquals(b(0x05, 0x04, 0x01), cmd)
    }
}
