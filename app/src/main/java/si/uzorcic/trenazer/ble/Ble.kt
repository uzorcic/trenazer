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
    /** Battery level in % (Battery Service 0x180F), -1 = not supported / unknown. */
    @Volatile var hrBattery = -1
    @Volatile var trainerBattery = -1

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
    val BAS = u(0x180F); val BATTERY = u(0x2A19)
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
    private var busy = false // this link has the in-flight op
    @Volatile private var lastHrPacket = 0L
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
        class Read(val c: BluetoothGattCharacteristic) : Op()
    }

    companion object {
        /** One GATT operation at a time across BOTH devices (old Qualcomm stack misbehaves otherwise). */
        @JvmStatic var globalBusy: GattLink? = null
        /** Connection priority requested for the HR link right after connect (-1 = leave to Android). */
        @JvmStatic var hrPriority = -1
        @JvmStatic var hrAutoConnect = false
        val links = ArrayList<GattLink>()
        fun pumpAll() { for (l in links) { l.pump(); if (globalBusy != null) return } }
    }

    init { links.add(this) }

    private fun setState(s: LinkState) { if (isTrainer) Live.trainerState = s else Live.hrState = s }
    private fun setBattery(v: Int) { if (isTrainer) Live.trainerBattery = v else Live.hrBattery = v }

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
        val auto = !isTrainer && hrAutoConnect
        gatt = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, auto, cb, BluetoothDevice.TRANSPORT_LE)
        else dev.connectGatt(ctx, auto, cb)
        // If the link never becomes READY (stack lost the disconnect event, discovery hangs) start over.
        handler.removeCallbacks(setupTimeout); handler.postDelayed(setupTimeout, if (auto) 60_000L else 15_000L)
    }

    private val setupTimeout = Runnable {
        val st = if (isTrainer) Live.trainerState else Live.hrState
        if (wanted && gatt != null && st != LinkState.READY) {
            BleLog.line("$tag setup timeout, reconnecting")
            closeInternal(); setState(LinkState.LOST); scheduleReconnect()
        }
    }

    private fun closeInternal() {
        handler.removeCallbacks(reconnect); handler.removeCallbacks(watchdog)
        ops.clear(); cp = null; controlReady = false; lastSentPower = -1
        if (busy) { busy = false; if (globalBusy === this) globalBusy = null; handler.removeCallbacks(opTimeout); handler.post { pumpAll() } }
        gatt?.let { try { it.disconnect(); it.close() } catch (_: Exception) {} }
        gatt = null
    }

    private var lastResub = 0L
    private var resubTries = 0
    /**
     * Data watchdog. Trainer: no data for 6 s -> enable notifications again.
     * HR: sensors send ~1×/s but may pause (no skin contact), so only after 10 s, at most every 10 s.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            val now = SystemClock.elapsedRealtime()
            val last = if (isTrainer) Live.trainerDataAt else lastHrPacket
            val quiet = if (isTrainer) 6000 else 10_000
            if (!isTrainer && now - last > quiet && resubTries >= 1 && now - lastResub > 5000) {
                BleLog.line("$tag still no HR data after re-subscribe, reconnecting")
                resubTries = 0
                closeInternal(); setState(LinkState.LOST); scheduleReconnect(); return
            }
            if (now - last <= quiet) resubTries = 0
            if (now - last > quiet && now - lastResub > quiet) {
                resubTries++
                lastResub = now
                BleLog.line("$tag no data for ${quiet / 1000} s, re-enabling notifications")
                if (isTrainer) {
                    g.getService(Uuids.FTMS)?.getCharacteristic(Uuids.BIKE_DATA)?.let { enqueue(Op.Notify(it, false)) }
                    g.getService(Uuids.CPS)?.getCharacteristic(Uuids.CP_MEAS)?.let { enqueue(Op.Notify(it, false)) }
                    g.getService(Uuids.CSC)?.getCharacteristic(Uuids.CSC_MEAS)?.let { enqueue(Op.Notify(it, false)) }
                } else g.getService(Uuids.HRS)?.getCharacteristic(Uuids.HR_MEAS)?.let { enqueue(Op.Notify(it, false)) }
            }
            handler.postDelayed(this, 3000)
        }
    }

    private var failCount = 0
    private val reconnect = Runnable { if (wanted && gatt == null) openInternal() }
    private fun scheduleReconnect() {
        handler.removeCallbacks(reconnect)
        if (wanted) handler.postDelayed(reconnect, if (failCount++ == 0) 1000L else 3000L)
    }

    private fun enqueue(op: Op) { ops.add(op); pump() }

    private fun pump() {
        if (busy || globalBusy != null) return
        val g = gatt ?: return
        val op = ops.poll() ?: return
        busy = true; globalBusy = this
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
            is Op.Read -> g.readCharacteristic(op.c)
        }
        if (!ok) {
            busy = false; globalBusy = null
            if (op.retries < 3) { op.retries++; ops.addFirst(op); BleLog.line("$tag op start failed, retry ${op.retries}"); handler.postDelayed({ pumpAll() }, 300) }
            else { BleLog.line("$tag op dropped after retries"); handler.post { pumpAll() } }
        }
        else handler.postDelayed(opTimeout, 3000)
    }

    private val opTimeout = Runnable { if (busy) { BleLog.line("$tag op timeout"); busy = false; if (globalBusy === this) globalBusy = null; pumpAll() } }
    private fun opDone() {
        if (!busy) return
        handler.removeCallbacks(opTimeout); busy = false
        if (globalBusy === this) globalBusy = null
        pumpAll()
    }

    private fun onReady(g: BluetoothGatt) {
        BleLog.connectedAt = SystemClock.elapsedRealtime()
        failCount = 0
        val sb = StringBuilder("services ${address}:")
        for (sv in g.services) {
            sb.append("\n  svc ").append(sv.uuid.toString().substring(4, 8))
            for (c in sv.characteristics) sb.append(" [").append(c.uuid.toString().substring(4, 8)).append(" p=").append(Integer.toHexString(c.properties)).append(']')
        }
        BleLog.line(sb.toString())
        // Battery level (0x180F/0x2A19): read first (cheap, gives a value even on a flaky link), notify later.
        val bat = g.getService(Uuids.BAS)?.getCharacteristic(Uuids.BATTERY)
        if (bat != null) {
            enqueue(Op.Read(bat))
        } else setBattery(-1)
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
        if (bat != null && bat.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) enqueue(Op.Notify(bat, false))
        setState(LinkState.READY)
        lastHrPacket = SystemClock.elapsedRealtime()
        handler.removeCallbacks(watchdog); handler.postDelayed(watchdog, 6000)
        lastResub = SystemClock.elapsedRealtime()
        // Some trainers do not indicate control-point responses: assume control after a short delay.
        if (isTrainer && cp != null) handler.postDelayed({ if (gatt === g && !controlReady) { controlReady = true; maybeSendPower(true) } }, 2500)
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    BleLog.line("$tag connected $address, discovering")
                    if (!isTrainer && hrPriority >= 0) {
                        val ok = g.requestConnectionPriority(hrPriority)
                        BleLog.line("$tag requestConnectionPriority($hrPriority)=$ok")
                    }
                    g.discoverServices()
                } else {
                    BleLog.line("$tag disconnected status=$status (${statusName(status)})")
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

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val v = c.value
            if (c.uuid == Uuids.BATTERY && status == BluetoothGatt.GATT_SUCCESS && v != null) {
                val b = Parsers.batteryLevel(v)
                setBattery(b)
                BleLog.line("$tag battery $b % (read, raw ${Parsers.hex(v)}, ${c.service.uuid.toString().substring(4, 8)}/${c.uuid.toString().substring(4, 8)} handle ${c.instanceId})")
            }
            handler.post { opDone() }
        }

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
                Uuids.HR_MEAS -> {
                    val h = Parsers.heartRate(v)
                    lastHrPacket = now
                    BleLog.packet("2A37", v, "hr=$h")
                    if (h > 0) { Live.hr = h; Live.hrAt = now }
                }
                Uuids.BATTERY -> { val b = Parsers.batteryLevel(v); setBattery(b); BleLog.line("$tag battery $b % (notify, raw ${Parsers.hex(v)})") }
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

fun statusName(s: Int) = when (s) {
    0 -> "ok"; 8 -> "supervision timeout"; 19 -> "remote disconnect"; 22 -> "local disconnect"
    34 -> "LMP timeout"; 62 -> "failed to establish"; 133 -> "GATT_ERROR"; else -> "?"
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
