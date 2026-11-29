package si.uzorcic.trenazer.ble

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic log of raw BLE packets: logcat (tag Trenazer.Raw) + file
 * /sdcard/Android/data/si.uzorcic.trenazer/files/ble.log (max ~2 MB, rotated to ble.log.1).
 * Every packet is logged for the first 120 s after a connection, then 1 per 2 s per characteristic,
 * so the overhead stays negligible. File writes run on their own thread.
 */
object BleLog {
    private val thread = HandlerThread("blelog").apply { start() }
    private val h = Handler(thread.looper)
    private var file: File? = null
    private var writer: FileWriter? = null
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    @Volatile var connectedAt = 0L
    private val lastAt = HashMap<String, Long>()

    fun init(ctx: Context) {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        file = File(dir, "ble.log")
    }

    fun line(msg: String) {
        Log.i("Trenazer.Raw", msg)
        val t = System.currentTimeMillis()
        h.post {
            try {
                val f = file ?: return@post
                if (writer == null) writer = FileWriter(f, true)
                writer!!.write(fmt.format(Date(t))); writer!!.write(' '.code); writer!!.write(msg); writer!!.write('\n'.code)
                writer!!.flush()
                if (f.length() > 2_000_000) { writer!!.close(); writer = null; f.renameTo(File(f.parentFile, "ble.log.1")) }
            } catch (_: Exception) { writer = null }
        }
    }

    fun packet(name: String, v: ByteArray, decoded: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lastAt) {
            if (now - connectedAt > 120_000) {
                val last = lastAt[name] ?: 0L
                if (now - last < 2000) return
            }
            lastAt[name] = now
        }
        val sb = StringBuilder(name.length + v.size * 3 + decoded.length + 8)
        sb.append(name).append(' ')
        for (b in v) { val x = b.toInt() and 0xFF; sb.append(HEX[x shr 4]).append(HEX[x and 15]).append(' ') }
        sb.append("| ").append(decoded)
        line(sb.toString())
    }

    private val HEX = "0123456789ABCDEF".toCharArray()
}
