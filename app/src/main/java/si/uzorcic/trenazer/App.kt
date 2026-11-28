package si.uzorcic.trenazer

import android.app.Application
import android.content.Context
import si.uzorcic.trenazer.ble.BleHub

class App : Application() {
    override fun onCreate() { super.onCreate(); BleHub.init(this) }
}

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("trenazer", Context.MODE_PRIVATE)
    var ftp: Int get() = p.getInt("ftp", 200); set(v) = p.edit().putInt("ftp", v).apply()
    var maxHr: Int get() = p.getInt("maxHr", 185); set(v) = p.edit().putInt("maxHr", v).apply()
    var minutes: Int get() = p.getInt("minutes", 45); set(v) = p.edit().putInt("minutes", v).apply()
    var intensity: Int get() = p.getInt("intensity", 1); set(v) = p.edit().putInt("intensity", v).apply()
    var hrMode: Boolean get() = p.getBoolean("hrMode", false); set(v) = p.edit().putBoolean("hrMode", v).apply()
    var zone: Int get() = p.getInt("zone", 2); set(v) = p.edit().putInt("zone", v).apply()
    var trainerAddr: String? get() = p.getString("trainerAddr", null); set(v) = p.edit().putString("trainerAddr", v).apply()
    var trainerName: String? get() = p.getString("trainerName", null); set(v) = p.edit().putString("trainerName", v).apply()
    var hrAddr: String? get() = p.getString("hrAddr", null); set(v) = p.edit().putString("hrAddr", v).apply()
    var hrName: String? get() = p.getString("hrName", null); set(v) = p.edit().putString("hrName", v).apply()
}
