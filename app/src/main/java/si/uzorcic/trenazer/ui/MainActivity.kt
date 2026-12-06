package si.uzorcic.trenazer.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.*
import si.uzorcic.trenazer.Prefs
import si.uzorcic.trenazer.R
import si.uzorcic.trenazer.ble.BleHub
import si.uzorcic.trenazer.ble.LinkState
import si.uzorcic.trenazer.ble.Live
import si.uzorcic.trenazer.ble.ScanItem
import si.uzorcic.trenazer.core.ChartLayout
import si.uzorcic.trenazer.core.HrZones
import si.uzorcic.trenazer.core.Intensity
import si.uzorcic.trenazer.core.WorkoutGenerator

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private lateinit var trainerStatus: TextView
    private lateinit var hrStatus: TextView
    private lateinit var preview: ProfileChartView
    private lateinit var desc: TextView
    private lateinit var modeHr: RadioButton
    private lateinit var zoneGroup: RadioGroup
    private lateinit var intensityGroup: RadioGroup
    private var lastTrainerState: LinkState? = null
    private var lastHrState: LinkState? = null
    private var lastHrAvail: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep the screen on while the app is in the foreground (start screen too, not only training).
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        trainerStatus = findViewById(R.id.trainerStatus)
        hrStatus = findViewById(R.id.hrStatus)
        preview = findViewById(R.id.preview)
        preview.setKind(ChartLayout.KIND_INTENSITY)
        desc = findViewById(R.id.desc)
        modeHr = findViewById(R.id.modeHr)
        zoneGroup = findViewById(R.id.zone)
        intensityGroup = findViewById(R.id.intensity)

        val ftp = findViewById<EditText>(R.id.ftp)
        val maxHr = findViewById<EditText>(R.id.maxHr)
        ftp.setText(prefs.ftp.toString())
        maxHr.setText(prefs.maxHr.toString())
        ftp.addTextChangedListener(watch { v -> if (v in 50..999) { prefs.ftp = v; refreshPreview() } })
        maxHr.addTextChangedListener(watch { v -> if (v in 100..230) { prefs.maxHr = v; refreshPreview() } })

        val dur = findViewById<SeekBar>(R.id.duration)
        val durLabel = findViewById<TextView>(R.id.durLabel)
        dur.progress = (prefs.minutes - 15) / 5
        durLabel.text = "TRAJANJE: ${prefs.minutes} min"
        dur.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                val m = 15 + p * 5; durLabel.text = "TRAJANJE: $m min"
                if (fromUser) { prefs.minutes = m; refreshPreview() }
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })

        val intIds = intArrayOf(R.id.iL, R.id.iZ, R.id.iT)
        intensityGroup.check(intIds[prefs.intensity.coerceIn(0, 2)])
        intensityGroup.setOnCheckedChangeListener { _, id -> prefs.intensity = intIds.indexOf(id).coerceAtLeast(0); refreshPreview() }
        val zIds = intArrayOf(R.id.z1, R.id.z2, R.id.z3, R.id.z4, R.id.z5)
        zoneGroup.check(zIds[(prefs.zone - 1).coerceIn(0, 4)])
        zoneGroup.setOnCheckedChangeListener { _, id -> prefs.zone = zIds.indexOf(id) + 1; refreshPreview() }
        val modeGroup = findViewById<RadioGroup>(R.id.mode)
        modeGroup.check(if (prefs.hrMode) R.id.modeHr else R.id.modePower)
        modeGroup.setOnCheckedChangeListener { _, id -> prefs.hrMode = id == R.id.modeHr; refreshPreview() }

        findViewById<View>(R.id.scanTrainer).setOnClickListener { scan(true) }
        findViewById<View>(R.id.scanHr).setOnClickListener { scan(false) }
        findViewById<View>(R.id.start).setOnClickListener { start(false) }
        // Hidden demo mode (simulated sensors) for testing without a trainer.
        findViewById<View>(R.id.title).setOnLongClickListener { start(true); true }

        ensurePermissions()
        refreshPreview()
        // Test hook: `am start -n si.uzorcic.trenazer/.ui.MainActivity -e demo 1 [-e speed 30]`
        if (savedInstanceState == null && intent.getStringExtra("demo") == "1") launch(true, intent.getStringExtra("speed"))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun watch(f: (Int) -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) { s?.toString()?.toIntOrNull()?.let(f) }
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    }

    private fun hrAvailable() = Live.hrState == LinkState.READY || Live.freshHr()
    private fun useHrMode() = prefs.hrMode && hrAvailable()

    private fun refreshPreview() {
        val hrMode = useHrMode()
        modeHr.isEnabled = hrAvailable()
        zoneGroup.visibility = if (prefs.hrMode && hrAvailable()) View.VISIBLE else View.GONE
        intensityGroup.visibility = if (hrMode) View.GONE else View.VISIBLE
        val w = if (hrMode) WorkoutGenerator.generateHr(prefs.minutes, prefs.zone)
        else WorkoutGenerator.generate(prefs.minutes, Intensity.values()[prefs.intensity])
        val range = if (hrMode) HrZones.range(prefs.zone, prefs.maxHr) else null
        preview.setWorkout(w, prefs.ftp, range)
        val wu = w.warmupSec / 60
        desc.text = if (hrMode) {
            "$wu min ogrevanje, nato moč samodejno uravnavam, da utrip ostane v coni ${HrZones.names[prefs.zone - 1]} (${range!!.first}–${range.last} /min). Kadenca 85–95, vsakih 10 min 1 min hitrega vrtenja. ${WorkoutGenerator.cooldownSec(prefs.minutes) / 60} min ohlajanja."
        } else when (Intensity.values()[prefs.intensity]) {
            Intensity.LAHKA -> "Lahka: $wu min ogrevanje, vzdržljivost 65–70 % FTP (85–95 rpm) z bloki nizke kadence (70–75) in 1-min hitrim vrtenjem (100–110). ${WorkoutGenerator.cooldownSec(prefs.minutes) / 60} min ohlajanja."
            Intensity.ZMERNA -> "Zmerna: $wu min ogrevanje, bloki 8 min sweet spot 89 % FTP s 4 min počitka, vmes blok moči pri nizki kadenci (65–75). ${WorkoutGenerator.cooldownSec(prefs.minutes) / 60} min ohlajanja."
            Intensity.TEZKA -> "Težka: $wu min ogrevanje s pospeški, priprava, intervali 4 min @ 106 % FTP / 4 min počitka (90–100 rpm), pri daljših še 30/30 s. ${WorkoutGenerator.cooldownSec(prefs.minutes) / 60} min ohlajanja."
        }
        if (prefs.hrMode && !hrAvailable()) desc.append("\n(Srčna cona bo na voljo, ko bo merilnik srčnega utripa povezan.)")
    }

    private val statusTick = object : Runnable {
        override fun run() {
            val ts = Live.trainerState; val hs = Live.hrState; val hrA = hrAvailable()
            if (ts != lastTrainerState || ts == LinkState.READY) {
                lastTrainerState = ts
                var t = "Trenažer: ${prefs.trainerName ?: "ni izbran"}" + if (prefs.trainerAddr != null) " – ${ts.label}" else ""
                if (ts == LinkState.READY) {
                    // live diagnostics: which services deliver what
                    val fresh = Live.freshTrainer()
                    if (Live.trainerBattery >= 0) t += " · 🔋 ${Live.trainerBattery} %"
                    t += "\n${Live.sources}" + if (fresh) " · ${Live.power} W · ${if (Live.cadence >= 0) Math.round(Live.cadence).toString() else "–"} rpm" else " · ni podatkov"
                }
                trainerStatus.text = t
            }
            if (hs != lastHrState || hs == LinkState.READY) {
                lastHrState = hs
                var t = "Srčni utrip: ${prefs.hrName ?: "ni izbran"}" + if (prefs.hrAddr != null) " – ${hs.label}" else ""
                if (hs == LinkState.READY) {
                    t += "\n" + (if (Live.freshHr()) "♥ ${Live.hr}" else "♥ –")
                    if (Live.hrBattery >= 0) t += " · 🔋 ${Live.hrBattery} %"
                }
                hrStatus.text = t
            }
            if (hrA != lastHrAvail) { lastHrAvail = hrA; refreshPreview() }
            main.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        lastTrainerState = null; lastHrState = null
        main.post(statusTick)
        connectSaved()
    }

    override fun onPause() { super.onPause(); main.removeCallbacks(statusTick); BleHub.stopScan() }

    private fun hasLocation() = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions(): Boolean {
        if (!hasLocation()) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
            return false
        }
        val a = BleHub.adapter()
        if (a == null) { Toast.makeText(this, "Ta naprava nima Bluetootha.", Toast.LENGTH_LONG).show(); return false }
        if (!a.isEnabled) { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2); return false }
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 1) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) { if (ensurePermissions()) connectSaved() }
            else AlertDialog.Builder(this).setMessage("Android za iskanje Bluetooth naprav zahteva dovoljenje za lokacijo. Aplikacija lokacije ne uporablja.")
                .setPositiveButton("Ponovno") { _, _ -> ensurePermissions() }.setNegativeButton("Prekliči", null).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2 && resultCode == RESULT_OK) connectSaved()
    }

    private fun connectSaved() {
        if (!hasLocation() || BleHub.adapter()?.isEnabled != true) return
        // diagnostics: am start ... -e diag hronly  -> connect only the HR sensor
        intent.getStringExtra("hrprio")?.toIntOrNull()?.let { si.uzorcic.trenazer.ble.GattLink.hrPriority = it }
        if (intent.getStringExtra("hrauto") == "1") si.uzorcic.trenazer.ble.GattLink.hrAutoConnect = true
        if (intent.getStringExtra("diag") == "hronly") BleHub.trainer.disconnect()
        else prefs.trainerAddr?.let { BleHub.trainer.connect(it) }
        prefs.hrAddr?.let { BleHub.hrm.connect(it) }
    }

    private fun locationOn(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    @SuppressLint("SetTextI18n")
    private fun scan(trainer: Boolean) {
        if (!ensurePermissions()) return
        if (!locationOn()) {
            AlertDialog.Builder(this).setMessage("Za iskanje Bluetooth naprav mora biti na Androidu vklopljena Lokacija.")
                .setPositiveButton("Nastavitve") { _, _ -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                .setNegativeButton("Prekliči", null).show()
            return
        }
        val items = ArrayList<ScanItem>()
        val adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(i: Int) = items[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, parent: ViewGroup): View {
                val tv = (v as? TextView) ?: TextView(this@MainActivity).apply { textSize = 18f; setPadding(32, 24, 32, 24) }
                val it = items[i]
                val kind = if (it.trainer) " · trenažer" else if (it.hr) " · srčni utrip" else ""
                tv.text = "${if (it.name.isEmpty()) it.address else it.name}$kind   (${it.rssi} dBm)"
                return tv
            }
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (trainer) "Izberi trenažer (pedaliraj, da se zbudi)" else "Izberi merilnik srčnega utripa (nadeni ga)")
            .setAdapter(adapter) { _, which ->
                val it = items[which]
                val name = if (it.name.isEmpty()) it.address else it.name
                if (trainer) { prefs.trainerAddr = it.address; prefs.trainerName = name; BleHub.trainer.connect(it.address) }
                else { prefs.hrAddr = it.address; prefs.hrName = name; BleHub.hrm.connect(it.address) }
                lastTrainerState = null; lastHrState = null
            }
            .setNegativeButton("Prekliči", null)
            .setNeutralButton("Pozabi napravo") { _, _ ->
                if (trainer) { prefs.trainerAddr = null; prefs.trainerName = null; BleHub.trainer.disconnect() }
                else { prefs.hrAddr = null; prefs.hrName = null; BleHub.hrm.disconnect() }
                lastTrainerState = null; lastHrState = null
            }
            .create()
        dlg.setOnDismissListener { BleHub.stopScan() }
        dlg.show()
        val ok = BleHub.startScan { item ->
            if (!items.contains(item)) {
                items.add(item)
                // recognised devices of the wanted kind first
                items.sortWith(compareByDescending<ScanItem> { if (trainer) it.trainer else it.hr }.thenByDescending { it.name.isNotEmpty() })
            }
            adapter.notifyDataSetChanged()
        }
        if (!ok) Toast.makeText(this, "Iskanje ni uspelo – je Bluetooth vklopljen?", Toast.LENGTH_LONG).show()
        main.postDelayed({ BleHub.stopScan() }, 25_000)
    }

    private fun start(demo: Boolean) {
        if (!demo && Live.trainerState != LinkState.READY) {
            AlertDialog.Builder(this).setMessage("Trenažer ni povezan. Začnem vseeno? (moč se ne bo uravnavala)")
                .setPositiveButton("Začni") { _, _ -> launch(false) }.setNegativeButton("Prekliči", null).show()
            return
        }
        launch(demo)
    }

    private fun launch(demo: Boolean, speed: String? = null) {
        val i = Intent(this, TrainingActivity::class.java)
        i.putExtra("minutes", prefs.minutes)
        i.putExtra("intensity", prefs.intensity)
        i.putExtra("hrMode", if (demo) prefs.hrMode else useHrMode())
        i.putExtra("zone", prefs.zone)
        i.putExtra("ftp", prefs.ftp)
        i.putExtra("maxHr", prefs.maxHr)
        if (demo && intent.getStringExtra("hr") == "1") i.putExtra("hrMode", true)
        if (demo) { i.putExtra("demo", "1"); speed?.let { i.putExtra("speed", it) }; intent.getStringExtra("perf")?.let { i.putExtra("perf", it) } }
        startActivity(i)
    }
}
