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

class CadenceSourceTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun crankCadenceFromCyclingPower() {
        val c = Parsers.CrankState()
        // flags 0x0020 crank data present; power 200 W; revs 100 @ t=0, then 101 @ t=683/1024 s (~90 rpm)
        assertEquals(200, Parsers.cyclingPower(b(0x20, 0x00, 0xC8, 0x00, 100, 0, 0, 0), c))
        Parsers.cyclingPower(b(0x20, 0x00, 0xC8, 0x00, 101, 0, 0xAB, 0x02), c)
        assertEquals(90f, c.cadence, 0.2f)
        // a few repeated packets without a new revolution keep the value (no flicker to 0)
        repeat(3) { Parsers.cyclingPower(b(0x20, 0x00, 0xC8, 0x00, 101, 0, 0xAB, 0x02), c) }
        assertEquals(90f, c.cadence, 0.2f)
        repeat(8) { Parsers.cyclingPower(b(0x20, 0x00, 0x00, 0x00, 101, 0, 0xAB, 0x02), c) }
        assertEquals(0f, c.cadence, 0f)
    }

    @Test fun effectiveCadencePrefersNonZeroFtmsElseCrank() {
        val L = si.uzorcic.trenazer.ble.Live
        L.cadence = -1f; L.ftmsCadAt = 0; L.crankAt = 0
        val now = 100_000L
        L.ftmsCadence = 0f; L.ftmsCadAt = now; L.crankCadence = 88f; L.crankAt = now
        L.updateCadence(now); assertEquals(88f, L.cadence, 0f)
        L.ftmsCadence = 92f; L.updateCadence(now); assertEquals(92f, L.cadence, 0f)
        L.ftmsCadAt = 0; L.updateCadence(now); assertEquals(88f, L.cadence, 0f)
    }
}

class BatteryTest {
    @Test fun batteryLevel() {
        assertEquals(87, Parsers.batteryLevel(byteArrayOf(87)))
        assertEquals(100, Parsers.batteryLevel(byteArrayOf(100)))
        assertEquals(-1, Parsers.batteryLevel(byteArrayOf(0xC8.toByte())))
        assertEquals(-1, Parsers.batteryLevel(ByteArray(0)))
        assertEquals(49, Parsers.batteryLevel(byteArrayOf(0x31)))
        assertEquals(80, Parsers.batteryLevel(byteArrayOf(0x50, 0x00))) // only the first byte counts
        assertEquals("31 FF", Parsers.hex(byteArrayOf(0x31, 0xFF.toByte())))
    }

    @Test fun disconnectStatusNames() {
        assertEquals("supervision timeout", si.uzorcic.trenazer.ble.statusName(8))
        assertEquals("GATT_ERROR", si.uzorcic.trenazer.ble.statusName(133))
    }

    @Test fun heartRateWithRrIntervals() {
        // flags 0x10 (RR present), hr 142, two RR values
        assertEquals(142, Parsers.heartRate(byteArrayOf(0x10, 142.toByte(), 0x10, 0x03, 0x20, 0x03)))
    }
}
