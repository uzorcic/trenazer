package si.uzorcic.trenazer.ble

/** Pure byte parsers for the BLE characteristics we use (no Android deps -> unit-testable). */
object Parsers {
    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
    private fun s16(b: ByteArray, i: Int) = (u16(b, i) shl 16) shr 16

    /** Result holder reused to avoid allocations. Fields < 0 mean "not present". */
    class BikeData {
        var speedKmh = -1f
        var cadence = -1f
        var power = -1
        var hr = -1
        fun clear() { speedKmh = -1f; cadence = -1f; power = -1; hr = -1 }
    }

    /** FTMS Indoor Bike Data 0x2AD2. Returns false on malformed data. */
    fun indoorBikeData(b: ByteArray, out: BikeData): Boolean {
        out.clear()
        if (b.size < 2) return false
        val f = u16(b, 0)
        var i = 2
        try {
            if (f and 0x0001 == 0) { out.speedKmh = u16(b, i) / 100f; i += 2 } // "More data" = 0 -> speed present
            if (f and 0x0002 != 0) i += 2            // avg speed
            if (f and 0x0004 != 0) { out.cadence = u16(b, i) / 2f; i += 2 }
            if (f and 0x0008 != 0) i += 2            // avg cadence
            if (f and 0x0010 != 0) i += 3            // total distance uint24
            if (f and 0x0020 != 0) i += 2            // resistance level
            if (f and 0x0040 != 0) { out.power = s16(b, i); i += 2 }
            if (f and 0x0080 != 0) i += 2            // avg power
            if (f and 0x0100 != 0) i += 5            // energy total/h/min
            if (f and 0x0200 != 0) { out.hr = u8(b, i); i += 1 }
            return true
        } catch (e: IndexOutOfBoundsException) {
            return out.cadence >= 0 || out.power >= 0 || out.speedKmh >= 0
        }
    }

    /** Heart Rate Measurement 0x2A37 -> bpm or -1. */
    fun heartRate(b: ByteArray): Int {
        if (b.size < 2) return -1
        val f = u8(b, 0)
        return if (f and 0x01 != 0) { if (b.size < 3) -1 else u16(b, 1) } else u8(b, 1)
    }

    fun hex(b: ByteArray): String { val sb = StringBuilder(); for (x in b) { if (sb.isNotEmpty()) sb.append(' '); sb.append(String.format("%02X", x.toInt() and 0xFF)) }; return sb.toString() }

    /** Battery Level 0x2A19 -> 0..100 or -1. */
    fun batteryLevel(b: ByteArray): Int = if (b.isEmpty()) -1 else (b[0].toInt() and 0xFF).let { if (it > 100) -1 else it }

    /** Cycling Power Measurement 0x2A63: returns instantaneous power; crank data into [crank] if present. */
    fun cyclingPower(b: ByteArray, crank: CrankState): Int {
        if (b.size < 4) return -1
        val f = u16(b, 0)
        val power = s16(b, 2)
        var i = 4
        try {
            if (f and 0x0001 != 0) i += 1          // pedal power balance
            if (f and 0x0004 != 0) i += 2          // accumulated torque
            if (f and 0x0010 != 0) i += 6          // wheel revs (u32) + time (u16)
            if (f and 0x0020 != 0) crank.add(u16(b, i), u16(b, i + 2), 1024)
        } catch (_: IndexOutOfBoundsException) { }
        return power
    }

    /** CSC Measurement 0x2A5B: crank data into [crank]. */
    fun csc(b: ByteArray, crank: CrankState) {
        if (b.isEmpty()) return
        val f = u8(b, 0)
        var i = 1
        try {
            if (f and 0x01 != 0) i += 6
            if (f and 0x02 != 0) crank.add(u16(b, i), u16(b, i + 2), 1024)
        } catch (_: IndexOutOfBoundsException) { }
    }

    /** Computes cadence from cumulative crank revolutions + last event time (1/1024 s). */
    class CrankState {
        private var lastRevs = -1
        private var lastTime = 0
        private var staleCount = 0
        var cadence = -1f
            private set
        fun add(revs: Int, time: Int, @Suppress("UNUSED_PARAMETER") unit: Int) {
            if (lastRevs >= 0) {
                val dr = (revs - lastRevs) and 0xFFFF
                val dt = (time - lastTime) and 0xFFFF
                if (dr > 0 && dt > 0) { cadence = dr * 60f * 1024f / dt; staleCount = 0 }
                else if (dr == 0 && ++staleCount >= 8) cadence = 0f // ~2 s without a new crank event at 4 Hz
            }
            lastRevs = revs; lastTime = time
        }
    }

    /** FTMS control point opcodes. */
    const val OP_REQUEST_CONTROL: Byte = 0x00
    const val OP_SET_TARGET_POWER: Byte = 0x05
    const val OP_START: Byte = 0x07
    const val OP_STOP_PAUSE: Byte = 0x08

    fun targetPowerCmd(watts: Int, into: ByteArray = ByteArray(3)): ByteArray {
        val w = watts.coerceIn(0, 2000)
        into[0] = OP_SET_TARGET_POWER; into[1] = (w and 0xFF).toByte(); into[2] = ((w shr 8) and 0xFF).toByte()
        return into
    }
}
