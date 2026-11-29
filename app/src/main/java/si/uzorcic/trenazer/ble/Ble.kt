package si.uzorcic.trenazer.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.ArrayDeque
import java.util.UUID

/** Latest sensor values. Written on the BLE thread, read by the UI/session at a fixed rate. */
object Live {
    @Volatile var power = -1
    @Volatile var cadence = -1f
    @Volatile var speedKmh = -1f
    @Volatile var hr = -1
    @Volatile var trainerDataAt = 0L
    @Volatile var hrAt = 0L
    @Volatile var trainerState = LinkState.NONE
    @Volatile var hrState = LinkState.NONE
    @Volatile var ergAvailable = false
    // per-source diagnostics (shown on the main screen)
    @Volatile var ftmsCadence = -1f
    @Volatile var ftmsCadAt = 0L
    @Volatile var crankCadence = -1f
    @Volatile var crankAt = 0L
    @Volatile var ftmsPowerAt = 0L
    @Volatile var sources = ""

    /** Effective cadence: FTMS cadence if it is reported and non-zero, otherwise crank-derived (CPS/CSC). */
    fun updateCadence(now: Long) {
        val ftmsFresh = now - ftmsCadAt < 3000
        val crankFresh = now - crankAt < 3000
        cadence = when {
            ftmsFresh && ftmsCadence > 0f -> ftmsCadence
            crankFresh && crankCadence >= 0f -> crankCadence
            ftmsFresh -> ftmsCadence
            else -> cadence
        }
    }

    fun freshTrainer(now: Long = SystemClock.elapsedRealtime()) = now - trainerDataAt < 4000
    fun freshHr(now: Long = SystemClock.elapsedRealtime()) = now - hrAt < 5000
}

enum class LinkState(val label: String) {
    NONE("ni izbran"), CONNECTING("povezujem…"), READY("povezan"), LOST("izgubljen – ponovno povezujem…")
}

object Uuids {
    private fun u(s: Int): UUID = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", s))
    val FTMS = u(0x1826); val BIKE_DATA = u(0x2AD2); val FTMS_CP = u(0x2AD9); val FTMS_STATUS = u(0x2ADA)
    val CPS = u(0x1818); val CP_MEAS = u(0x2A63)
    val CSC = u(0x1816); val CSC_MEAS = u(0x2A5B)
    val HRS = u(0x180D); val HR_MEAS = u(0x2A37)
    val CCCD = u(0x2902)
}

@SuppressLint("MissingPermission")
class GattLink(
    private val ctx: Context,
    private val handler: Handler,
    private val isTrainer: Boolean
) {
    private val tag = if (isTrainer) "Trenazer.Trainer" else "Trenazer.HR"
    private var gatt: BluetoothGatt? = null
    @Volatile var address: String? = null
        private set
    private var wanted = false
    private val ops = ArrayDeque<Op>()
    private var busy = false
    private var cp: BluetoothGattCharacteristic? = null
    private val bike = Parsers.BikeData()
    private val crank = Parsers.CrankState()
    private val crank2 = Parsers.CrankState()
    private var pendingPower = -1
    private var lastSentPower = -1
    private var lastSentAt = 0L
    private var controlReady = false

    private sealed class Op {
        var retries = 0
        class Notify(val c: BluetoothGattCharacteristic, val indicate: Boolean) : Op()
        class Write(val c: BluetoothGattCharacteristic, val data: ByteArray, val isPower: Boolean = false) : Op()
    }

    private fun setState(s: LinkState) { if (isTrainer) Live.trainerState = s else Live.hrState = s }

    fun connect(addr: String) = handler.post {
        if (address == addr && gatt != null) return@post
        closeInternal()
        address = addr; wanted = true
        openInternal()
    }

    fun disconnect() = handler.post { wanted = false; closeInternal(); address = null; setState(LinkState.NONE) }

    /** (Re)take control of the trainer: Request Control + Start/Resume. */
    fun startControl() = handler.post {
        cp?.let { enqueue(Op.Write(it, byteArrayOf(Parsers.OP_REQUEST_CONTROL))); enqueue(Op.Write(it, byteArrayOf(Parsers.OP_START))) }
    }

    /** Stop ERG at the end of a workout (FTMS Stop). */
    fun stopControl() = handler.post {
        pendingPower = -1
        cp?.let { enqueue(Op.Write(it, byteArrayOf(Parsers.OP_STOP_PAUSE, 0x01))) }
    }

    /** ERG target power; coalesced so only the newest value is ever queued. */
    fun setTargetPower(w: Int) = handler.post {
        pendingPower = w
        maybeSendPower(false)
    }

    private fun maybeSendPower(force: Boolean) {
        val c = cp ?: return
        if (!controlReady || pendingPower < 0) return
        val now = SystemClock.elapsedRealtime()
        if (!force && pendingPower == lastSentPower && now - lastSentAt < 10_000) return
        if (ops.any { it is Op.Write && it.isPower }) return // will pick up pendingPower when executed
        enqueue(Op.Write(c, ByteArray(3), isPower = true))
    }

    private fun openInternal() {
        val a = address ?: return
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) { setState(LinkState.LOST); scheduleReconnect(); return }
        setState(LinkState.CONNECTING)
        val dev = adapter.getRemoteDevice(a)
        gatt = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        else dev.connectGatt(ctx, false, cb)
    }

    private fun closeInternal() {
        handler.removeCallbacks(reconnect); handler.removeCallbacks(watchdog)
        ops.clear(); busy = false; cp = null; controlReady = false; lastSentPower = -1
        gatt?.let { try { it.disconnect(); it.close() } catch (_: Exception) {} }
        gatt = null
    }

    private var lastResub = 0L
    /** If a connected trainer sends no data for 6 s, enable its notifications again. */
    private val watchdog = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - Live.trainerDataAt > 6000 && now - lastResub > 6000) {
                lastResub = now
                BleLog.line("$tag no data for 6 s, re-enabling notifications")
                g.getService(Uuids.FTMS)?.getCharacteristic(Uuids.BIKE_DATA)?.let { enqueue(Op.Notify(it, false)) }
                g.getService(Uuids.CPS)?.getCharacteristic(Uuids.CP_MEAS)?.let { enqueue(Op.Notify(it, false)) }
                g.getService(Uuids.CSC)?.getCharacteristic(Uuids.CSC_MEAS)?.let { enqueue(Op.Notify(it, false)) }
            }
            handler.postDelayed(this, 3000)
        }
    }

    private val reconnect = Runnable { if (wanted && gatt == null) openInternal() }
    private fun scheduleReconnect() { handler.removeCallbacks(reconnect); if (wanted) handler.postDelayed(reconnect, 3000) }

    private fun enqueue(op: Op) { ops.add(op); pump() }

    private fun pump() {
        if (busy) return
        val g = gatt ?: return
        val op = ops.poll() ?: return
        busy = true
        val ok = when (op) {
            is Op.Notify -> {
                g.setCharacteristicNotification(op.c, true)
                val d = op.c.getDescriptor(Uuids.CCCD)
                if (d == null) false else {
                    d.value = if (op.indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(d)
                }
            }
            is Op.Write -> {
                if (op.isPower) {
                    Parsers.targetPowerCmd(pendingPower, op.data)
                    lastSentPower = pendingPower; lastSentAt = SystemClock.elapsedRealtime()
                }
                op.c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                op.c.value = op.data
                g.writeCharacteristic(op.c)
            }
        }
        if (!ok) {
            busy = false
            if (op.retries < 3) { op.retries++; ops.addFirst(op); BleLog.line("$tag op start failed, retry ${op.retries}"); handler.postDelayed({ pump() }, 300) }
            else { BleLog.line("$tag op dropped after retries"); handler.post { pump() } }
        }
        else handler.postDelayed(opTimeout, 3000)
    }

    private val opTimeout = Runnable { if (busy) { Log.w(tag, "op timeout"); busy = false; pump() } }
    private fun opDone() { handler.removeCallbacks(opTimeout); busy = false; pump() }

    private fun onReady(g: BluetoothGatt) {
        BleLog.connectedAt = SystemClock.elapsedRealtime()
        val sb = StringBuilder("services ${address}:")
        for (sv in g.services) {
            sb.append("\n  svc ").append(sv.uuid.toString().substring(4, 8))
            for (c in sv.characteristics) sb.append(" [").append(c.uuid.toString().substring(4, 8)).append(" p=").append(Integer.toHexString(c.properties)).append(']')
        }
        BleLog.line(sb.toString())
        if (isTrainer) {
            val ftms = g.getService(Uuids.FTMS)
            val src = StringBuilder()
            if (ftms != null) {
                src.append("FTMS")
                ftms.getCharacteristic(Uuids.BIKE_DATA)?.let { enqueue(Op.Notify(it, false)) }
                ftms.getCharacteristic(Uuids.FTMS_STATUS)?.let { enqueue(Op.Notify(it, false)) }
                val c = ftms.getCharacteristic(Uuids.FTMS_CP)
                if (c != null) {
                    cp = c
                    enqueue(Op.Notify(c, true))
                    enqueue(Op.Write(c, byteArrayOf(Parsers.OP_REQUEST_CONTROL)))
                    enqueue(Op.Write(c, byteArrayOf(Parsers.OP_START)))
                }
                Live.ergAvailable = c != null
            } else Live.ergAvailable = false
            // Cadence may come only via crank data (Cycling Power / CSC): subscribe in parallel.
            val cps = g.getService(Uuids.CPS)?.getCharacteristic(Uuids.CP_MEAS)
            val csc = g.getService(Uuids.CSC)?.getCharacteristic(Uuids.CSC_MEAS)
            if (cps != null) { enqueue(Op.Notify(cps, false)); src.append(" CPS") }
            if (csc != null) { enqueue(Op.Notify(csc, false)); src.append(" CSC") }
            Live.sources = src.toString()
            BleLog.line("trainer sources: $src erg=${Live.ergAvailable}")
        } else {
            g.getService(Uuids.HRS)?.getCharacteristic(Uuids.HR_MEAS)?.let { enqueue(Op.Notify(it, false)) }
        }
        setState(LinkState.READY)
        if (isTrainer) { lastResub = SystemClock.elapsedRealtime(); handler.removeCallbacks(watchdog); handler.postDelayed(watchdog, 6000) }
        // Some trainers do not indicate control-point responses: assume control after a short delay.
        if (isTrainer && cp != null) handler.postDelayed({ if (gatt === g && !controlReady) { controlReady = true; maybeSendPower(true) } }, 2500)
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    BleLog.line("$tag connected $address, discovering")
                    g.discoverServices()
                } else {
                    BleLog.line("$tag disconnected status=$status")
                    closeInternal()
                    setState(if (wanted) LinkState.LOST else LinkState.NONE)
                    scheduleReconnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { if (g === gatt) { if (status == BluetoothGatt.GATT_SUCCESS) onReady(g) else { closeInternal(); scheduleReconnect() } } }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            BleLog.line("$tag CCCD ${d.characteristic.uuid.toString().substring(4, 8)} status=$status")
            handler.post { opDone() }
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { handler.post { opDone() } }

        // Called on a binder thread: parse in place, no UI work, minimal allocation.
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            val now = SystemClock.elapsedRealtime()
            when (c.uuid) {
                Uuids.BIKE_DATA -> {
                    val ok = Parsers.indoorBikeData(v, bike)
                    BleLog.packet("2AD2", v, "ok=$ok cad=${bike.cadence} pow=${bike.power} spd=${bike.speedKmh}")
                    if (ok) {
                        if (bike.cadence >= 0) { Live.ftmsCadence = bike.cadence; Live.ftmsCadAt = now }
                        if (bike.power >= 0) { Live.power = bike.power; Live.ftmsPowerAt = now }
                        if (bike.speedKmh >= 0) Live.speedKmh = bike.speedKmh
                        Live.updateCadence(now)
                        Live.trainerDataAt = now
                    }
                }
                Uuids.HR_MEAS -> { val h = Parsers.heartRate(v); if (h > 0) { Live.hr = h; Live.hrAt = now } }
                Uuids.CP_MEAS -> {
                    val p = Parsers.cyclingPower(v, crank)
                    BleLog.packet("2A63", v, "pow=$p crankCad=${crank.cadence}")
                    if (p >= 0 && now - Live.ftmsPowerAt > 3000) Live.power = p // FTMS power preferred
                    if (crank.cadence >= 0) { Live.crankCadence = crank.cadence; Live.crankAt = now }
                    Live.updateCadence(now)
                    Live.trainerDataAt = now
                }
                Uuids.CSC_MEAS -> {
                    Parsers.csc(v, crank2)
                    BleLog.packet("2A5B", v, "crankCad=${crank2.cadence}")
                    if (crank2.cadence >= 0) { Live.crankCadence = crank2.cadence; Live.crankAt = now }
                    Live.updateCadence(now)
                    Live.trainerDataAt = now
                }
                Uuids.FTMS_CP -> handler.post { onControlResponse(v) }
                Uuids.FTMS_STATUS -> handler.post { onStatus(v) }
            }
        }
    }

    private fun onControlResponse(v: ByteArray) {
        if (v.size < 3 || v[0] != 0x80.toByte()) return
        val op = v[1]; val result = v[2].toInt()
        BleLog.line("2AD9 response op=$op result=$result")
        if (op == Parsers.OP_REQUEST_CONTROL && result == 1) { controlReady = true; maybeSendPower(true) }
        if (op == Parsers.OP_START) { controlReady = true; maybeSendPower(true) }
        if (op == Parsers.OP_SET_TARGET_POWER && result != 1) Log.w(tag, "target power rejected: $result")
    }

    private fun onStatus(v: ByteArray) {
        if (v.isEmpty()) return
        BleLog.packet("2ADA", v, "status")
        // 0xFF = control permission lost -> request again
        if (v[0] == 0xFF.toByte()) { controlReady = false; cp?.let { enqueue(Op.Write(it, byteArrayOf(Parsers.OP_REQUEST_CONTROL))); enqueue(Op.Write(it, byteArrayOf(Parsers.OP_START))) } }
    }
}

class ScanItem(val address: String, var name: String, var rssi: Int, var trainer: Boolean, var hr: Boolean)

@SuppressLint("MissingPermission")
object BleHub {
    private val thread = HandlerThread("ble").apply { start() }
    val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    lateinit var trainer: GattLink
    lateinit var hrm: GattLink
    private lateinit var app: Context
    private var scanCb: ScanCallback? = null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        BleLog.init(app)
        trainer = GattLink(app, handler, true)
        hrm = GattLink(app, handler, false)
    }

    fun adapter(): BluetoothAdapter? = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    fun startScan(onItem: (ScanItem) -> Unit): Boolean {
        val scanner = adapter()?.bluetoothLeScanner ?: return false
        stopScan()
        val seen = HashMap<String, ScanItem>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val uuids = r.scanRecord?.serviceUuids
                var isTrainer = false; var isHr = false
                if (uuids != null) for (p in uuids) {
                    val u = p.uuid
                    if (u == Uuids.FTMS || u == Uuids.CPS || u == Uuids.CSC) isTrainer = true
                    if (u == Uuids.HRS) isHr = true
                }
                val name = r.scanRecord?.deviceName ?: r.device.name ?: ""
                val up = name.uppercase()
                if (up.contains("SUITO") || up.contains("ELITE") || up.contains("DIRETO") || up.contains("KICKR")) isTrainer = true
                if (up.contains("HRM") || up.startsWith("HR") || up.contains("POLAR") || up.contains("TICKR") || up.contains("GARMIN")) isHr = isHr || !isTrainer
                if (name.isEmpty() && !isTrainer && !isHr) return
                val addr = r.device.address
                main.post {
                    val it = seen[addr]
                    if (it == null) { val n = ScanItem(addr, name, r.rssi, isTrainer, isHr); seen[addr] = n; onItem(n) }
                    else { it.rssi = r.rssi; if (name.isNotEmpty()) it.name = name; it.trainer = it.trainer || isTrainer; it.hr = it.hr || isHr; onItem(it) }
                }
            }
            override fun onScanFailed(errorCode: Int) { Log.w("Trenazer", "scan failed $errorCode") }
        }
        scanCb = cb
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, cb)
        Log.i("Trenazer", "scan started")
        return true
    }

    fun stopScan() {
        val cb = scanCb ?: return
        scanCb = null
        try { adapter()?.bluetoothLeScanner?.stopScan(cb) } catch (_: Exception) {}
    }
}
