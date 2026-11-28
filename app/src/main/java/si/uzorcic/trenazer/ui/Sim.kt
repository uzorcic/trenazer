package si.uzorcic.trenazer.ui

import android.os.SystemClock
import si.uzorcic.trenazer.ble.BleHub
import si.uzorcic.trenazer.ble.Live
import java.util.Random

/**
 * Hidden demo mode: feeds plausible power/cadence/HR into [Live] from the BLE thread at 4 Hz,
 * exactly like the real sensors would. Rider "follows" the target power with some lag and
 * cadence wanders around the prescribed value; HR follows power with a ~40 s time constant.
 */
object Sim {
    @Volatile var targetW = 150
    @Volatile var targetCad = 90
    @Volatile var running = false
    private val rnd = Random(1)
    private var p = 100f; private var cad = 80f; private var hr = 95f
    private var t = 0f

    private val step = object : Runnable {
        override fun run() {
            if (!running) return
            t += 0.25f
            p += (targetW - p) * 0.25f + rnd.nextGaussian().toFloat() * 4f
            val wobble = (Math.sin(t / 9.0) * 6).toFloat()
            cad += (targetCad + wobble - cad) * 0.15f + rnd.nextGaussian().toFloat() * 0.8f
            val hrTarget = 70f + p * 0.45f
            hr += (hrTarget - hr) * (0.25f / 40f)
            val now = SystemClock.elapsedRealtime()
            Live.power = Math.round(p); Live.cadence = cad; Live.hr = Math.round(hr)
            Live.trainerDataAt = now; Live.hrAt = now
            BleHub.handler.postDelayed(this, 250)
        }
    }

    fun start() { if (running) return; running = true; BleHub.handler.post(step) }
    fun stop() { running = false; BleHub.handler.removeCallbacks(step) }
}
