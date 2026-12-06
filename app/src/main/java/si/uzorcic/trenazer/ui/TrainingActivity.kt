package si.uzorcic.trenazer.ui

import android.app.Activity
import android.app.AlertDialog
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import si.uzorcic.trenazer.Prefs
import si.uzorcic.trenazer.R
import si.uzorcic.trenazer.ble.BleHub
import si.uzorcic.trenazer.ble.LinkState
import si.uzorcic.trenazer.ble.Live
import si.uzorcic.trenazer.core.ChartLayout
import si.uzorcic.trenazer.core.*

/**
 * Training screen. One main-thread loop at 4 Hz: advances the session, pushes ERG power (≤1×/s,
 * only on change), updates text only when the shown value changes, appends one chart sample per
 * second. Sensor parsing happens on the BLE thread (see GattLink).
 */
class TrainingActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var session: TrainingSession
    private lateinit var chart: ProfileChartView
    private lateinit var bar: CadenceBarView
    private lateinit var tElapsed: TextView; private lateinit var tRemain: TextView
    private lateinit var tSegName: TextView; private lateinit var tSegLeft: TextView; private lateinit var tNext: TextView
    private lateinit var tPower: TextView; private lateinit var tPowerTarget: TextView
    private lateinit var tCad: TextView; private lateinit var tCadTarget: TextView
    private lateinit var tHr: TextView; private lateinit var tHrInfo: TextView
    private lateinit var tCue: TextView; private lateinit var tStatus: TextView
    private lateinit var bPause: Button
    private lateinit var warmupButtons: View
    private var sWarm: Boolean? = null
    private var hrRange: IntRange? = null
    private var hasHr = false
    private var demo = false
    private var speed = 1f
    private var ftp = 200
    private var lastTick = 0L
    private var lastPowerPush = 0L
    private var cadEma = -1f
    private var ended = false
    private var tone: ToneGenerator? = null

    // last shown values (avoid redundant setText / layout passes)
    private var sElapsed = -1; private var sRemain = -1; private var sSeg = -1; private var sSegLeft = -1
    private var sPower = Int.MIN_VALUE; private var sTarget = -1; private var sCad = Int.MIN_VALUE; private var sCadT = -1
    private var sHr = Int.MIN_VALUE; private var sCue = -9; private var sStatus: String? = null; private var sHrInfo = Int.MIN_VALUE
    private var lastRec = 0
    private var lastTrace = -5

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_training)
        val prefs = Prefs(this)
        val ex = intent
        demo = ex.getStringExtra("demo") == "1"
        speed = if (demo) (ex.getStringExtra("speed")?.toFloatOrNull() ?: 1f).coerceIn(1f, 120f) else 1f
        val minutes = ex.getIntExtra("minutes", ex.getStringExtra("min")?.toIntOrNull() ?: prefs.minutes)
        val intensity = ex.getIntExtra("intensity", ex.getStringExtra("int")?.toIntOrNull() ?: prefs.intensity).coerceIn(0, 2)
        val hrMode = ex.getBooleanExtra("hrMode", ex.getStringExtra("hr") == "1")
        val zone = ex.getIntExtra("zone", ex.getStringExtra("zone")?.toIntOrNull() ?: prefs.zone)
        ftp = ex.getIntExtra("ftp", prefs.ftp)
        val maxHr = ex.getIntExtra("maxHr", prefs.maxHr)

        val workout = if (hrMode) WorkoutGenerator.generateHr(minutes, zone) else WorkoutGenerator.generate(minutes, Intensity.values()[intensity])
        val range = if (hrMode) HrZones.range(zone, maxHr) else null
        hrRange = range
        session = TrainingSession(workout, ftp, range)

        chart = findViewById(R.id.chart); bar = findViewById(R.id.bar)
        chart.setKind(ChartLayout.trainingKind(resources.configuration.smallestScreenWidthDp))
        tElapsed = findViewById(R.id.tElapsed); tRemain = findViewById(R.id.tRemain)
        tSegName = findViewById(R.id.tSegName); tSegLeft = findViewById(R.id.tSegLeft); tNext = findViewById(R.id.tNext)
        tPower = findViewById(R.id.tPower); tPowerTarget = findViewById(R.id.tPowerTarget)
        tCad = findViewById(R.id.tCad); tCadTarget = findViewById(R.id.tCadTarget)
        tHr = findViewById(R.id.tHr); tHrInfo = findViewById(R.id.tHrInfo)
        tCue = findViewById(R.id.tCue); tStatus = findViewById(R.id.tStatus)
        bPause = findViewById(R.id.bPause)
        chart.setWorkout(workout, ftp, range)
        chart.attach(session)
        hasHr = prefs.hrAddr != null

        val perf = ex.getStringExtra("perf")?.toIntOrNull() ?: 0 // test-only: hide parts to profile rendering
        if (perf and 1 != 0) chart.visibility = View.INVISIBLE
        chart.perf(perf)
        if (perf and 2 != 0) bar.visibility = View.INVISIBLE
        if (perf and 4 != 0) (tElapsed.parent.parent as View).visibility = View.INVISIBLE
        warmupButtons = findViewById(R.id.warmupButtons)
        findViewById<View>(R.id.bWarmPlus).setOnClickListener { if (session.extendWarmup(60)) planChanged() }
        findViewById<View>(R.id.bWarmEnd).setOnClickListener { if (session.endWarmup()) planChanged() }
        bPause.setOnClickListener { togglePause() }
        findViewById<View>(R.id.bStop).setOnClickListener { confirmStop() }

        try { tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80) } catch (_: Exception) {}
        if (demo) Sim.start() else BleHub.trainer.startControl()
        Log.i("Trenazer", "training start demo=$demo speed=$speed min=$minutes int=$intensity hr=$hrMode")
        lastTick = SystemClock.elapsedRealtime()
        main.post(loop)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private val loop = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val dt = (now - lastTick) / 1000f * speed
            lastTick = now
            val fresh = Live.freshTrainer(now)
            val power = if (fresh) Live.power else -1
            val rawCad = if (fresh) Live.cadence else -1f
            cadEma = if (rawCad < 0) -1f else if (cadEma < 0) rawCad else cadEma + (rawCad - cadEma) * 0.5f
            val hr = if (Live.freshHr(now)) Live.hr else -1
            val prevSeg = session.segIndex
            session.tick(dt, power, cadEma, hr)
            if (session.segIndex != prevSeg) beep()
            if (!session.paused && now - lastPowerPush >= 1000) {
                lastPowerPush = now
                if (demo) { Sim.targetW = session.targetW; Sim.targetCad = session.cadTarget }
                else BleHub.trainer.setTargetPower(session.targetW)
            }
            render(power, hr)
            if (session.recCount != lastRec) { lastRec = session.recCount; chart.appendSamples() } // invalidates chart ~1×/s
            if (session.finished) { finishWorkout(); return }
            main.postDelayed(this, 250)
        }
    }

    /** Warm-up extended/ended: re-render the timeline (new x scale) and refresh texts immediately. */
    private fun planChanged() {
        chart.setWorkout(session.workout, ftp, hrRange)
        chart.attach(session)
        chart.appendSamples()
        sSeg = -1; sRemain = -1; sSegLeft = -1
        if (!demo) BleHub.trainer.setTargetPower(session.targetW) else Sim.targetW = session.targetW
        lastPowerPush = SystemClock.elapsedRealtime()
        render(if (Live.freshTrainer()) Live.power else -1, if (Live.freshHr()) Live.hr else -1)
        si.uzorcic.trenazer.ble.BleLog.line("warmup changed: warmup=${session.workout.warmupSec}s total=${session.workout.totalSec}s")
    }

    private val sb = StringBuilder(16)
    private fun mmss(sec: Int): String {
        sb.setLength(0)
        val h = sec / 3600; val m = (sec / 60) % 60; val s = sec % 60
        if (h > 0) { sb.append(h).append(':'); if (m < 10) sb.append('0') }
        sb.append(m).append(':'); if (s < 10) sb.append('0'); sb.append(s)
        return sb.toString()
    }

    private fun render(power: Int, hr: Int) {
        val e = session.elapsed.toInt()
        if (e != sElapsed) { sElapsed = e; tElapsed.text = mmss(e) }
        val r = session.remaining
        if (r != sRemain) { sRemain = r; tRemain.text = "še " + mmss(r) }
        val seg = session.segment
        val cadLo = session.cadLo
        val cadHi = session.cadHi
        val cadT = session.cadTarget
        if (session.segIndex != sSeg) {
            sSeg = session.segIndex
            tSegName.text = seg.name.uppercase()
            val n = session.nextSegment
            tNext.text = if (n == null) "zadnji blok" else "nato: ${n.name} ${Math.round(n.startPct * 100)} %"
        }
        if (cadT != sCadT) {
            sCadT = cadT
            tCadTarget.text = "cilj ${cadLo}–${cadHi}"
        }
        val warm = session.inWarmup
        if (warm != sWarm) { sWarm = warm; warmupButtons.visibility = if (warm) View.VISIBLE else View.GONE }
        val sl = session.segRemaining
        if (sl != sSegLeft) { sSegLeft = sl; tSegLeft.text = mmss(sl) }
        if (power != sPower) { sPower = power; tPower.text = if (power < 0) "–" else power.toString() }
        if (session.targetW != sTarget) { sTarget = session.targetW; tPowerTarget.text = "cilj ${session.targetW} W" }
        val cadI = if (cadEma < 0) -1 else Math.round(cadEma)
        if (cadI != sCad) { sCad = cadI; tCad.text = if (cadI < 0) "–" else cadI.toString() }
        if (hr != sHr) { sHr = hr; tHr.text = if (hr < 0) "–" else hr.toString() }
        // HR tile subtitle: link state / zone status + sensor battery
        val hs = Live.hrState
        val zoneSt = session.hrCtl?.let { c -> if (hr < 0) 0 else if (hr < c.lowBpm) -1 else if (hr > c.highBpm) 1 else 2 } ?: 3
        val bat = if (hs == LinkState.READY) Live.hrBattery else -1
        val key = when {
            !hasHr -> -1000
            hs == LinkState.LOST || hs == LinkState.CONNECTING -> -2000
            else -> (zoneSt + 2) * 1000 + bat + 1
        }
        if (key != sHrInfo) {
            sHrInfo = key
            val c = session.hrCtl
            val base = when {
                key == -1000 -> if (c != null) "cona ${c.lowBpm}–${c.highBpm}" else ""
                key == -2000 -> "ponovno povezujem…"
                zoneSt == -1 -> "▼ pod cono"
                zoneSt == 1 -> "▲ nad cono"
                zoneSt == 2 -> "v coni ✓"
                c != null -> "cona ${c.lowBpm}–${c.highBpm}"
                else -> ""
            }
            tHrInfo.text = if (bat >= 0) (if (base.isEmpty()) "🔋 $bat %" else "$base · 🔋 $bat %") else base
        }
        // cadence bar uses the effective range (75–85 when HR is above the zone)
        val has = cadEma >= 0
        val dev = if (has) cadEma - cadT else 0f
        val outDev = if (has) CadenceDeviation.of(cadEma, cadLo, cadHi) else 0f
        val lvl = CadenceDeviation.level(outDev)
        bar.set(Math.round(dev).toFloat(), (cadHi - cadLo) / 2f, lvl, has)
        val hrCue = session.hrCtl?.cueLowCadence == true
        val cue = when {
            !has -> -2
            hrCue && outDev > 3f -> 3
            outDev < -3f -> -1
            outDev > 3f -> 1
            else -> 0
        }
        if (cue != sCue) {
            sCue = cue
            tCue.text = when (cue) {
                -2 -> "pedaliraj…"
                -1 -> "VRTI HITREJE"
                3 -> "VRTI POČASNEJE (utrip visok)"
                1 -> "VRTI POČASNEJE"
                else -> "KADENCA OK ✓"
            }
        }
        val status = when {
            session.paused -> "PAVZA"
            demo -> "DEMO ×${speed.toInt()}"
            Live.trainerState != LinkState.READY -> "trenažer: ${Live.trainerState.label}"
            !Live.ergAvailable -> "trenažer brez ERG (FTMS)"
            session.assistFactor < 0.99f -> "lažje za kadenco −${Math.round((1 - session.assistFactor) * 100)} %"
            else -> ""
        }
        if (status != sStatus) { sStatus = status; tStatus.text = status }
        // diagnostic trace of what the screen shows (every 5 s)
        if (e - lastTrace >= 5) {
            lastTrace = e
            si.uzorcic.trenazer.ble.BleLog.line("ui t=$e pow=$power target=${session.targetW} cad=${if (has) Math.round(cadEma) else -1} range=${cadLo}-${cadHi} barDev=${Math.round(dev)} lvl=$lvl")
        }
    }

    private fun beep() { try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 200) } catch (_: Exception) {} }

    private fun togglePause() {
        session.paused = !session.paused
        bPause.text = if (session.paused) "Nadaljuj" else "Pavza"
        if (!demo) {
            if (session.paused) BleHub.trainer.setTargetPower(Math.round(ftp * 0.4f))
            else { BleHub.trainer.startControl(); BleHub.trainer.setTargetPower(session.targetW) }
        }
    }

    private fun confirmStop() {
        AlertDialog.Builder(this).setMessage("Končam trening?")
            .setPositiveButton("Končaj") { _, _ -> finishWorkout() }.setNegativeButton("Nadaljuj", null).show()
    }

    override fun onBackPressed() { confirmStop() }

    private fun finishWorkout() {
        if (ended) return
        ended = true
        main.removeCallbacks(loop)
        if (demo) Sim.stop() else BleHub.trainer.stopControl()
        beep()
        val msg = "Čas: ${mmss(session.elapsed.toInt())}\n" +
            "Povprečna moč: ${session.avgPower} W\n" +
            "Povprečni utrip: ${if (session.avgHr > 0) "${session.avgHr} /min" else "–"}\n" +
            "Delo: ${session.kJ} kJ"
        AlertDialog.Builder(this).setTitle("Trening končan").setMessage(msg).setCancelable(false)
            .setPositiveButton("V redu") { _, _ -> finish() }.show()
    }

    override fun onDestroy() {
        main.removeCallbacks(loop)
        if (demo) Sim.stop()
        tone?.release()
        super.onDestroy()
    }
}
