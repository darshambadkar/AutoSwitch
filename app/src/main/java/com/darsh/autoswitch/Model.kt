package com.darsh.autoswitch

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Things the app can switch. */
enum class Toggle(val label: String) {
    MOBILE_DATA("Mobile data"),
    BLUETOOTH("Bluetooth"),
    WIFI("Wi-Fi"),
    BATTERY_SAVER("Battery saver"),
    LOCATION("Location"),
}

enum class Mode { ON, OFF, SKIP }

/** A paired Bluetooth device. */
data class BtDevice(val address: String, val name: String)

/** Where the app thinks you are. */
enum class Presence { UNKNOWN, HOME, AWAY }

data class Settings(
    val enabled: Boolean = false,
    val ssids: List<String> = emptyList(),
    val wifiLeaveEnabled: Boolean = true,
    val leaveDelaySec: Int = 30,
    val locationEnabled: Boolean = false,
    val lat: Double? = null,
    val lng: Double? = null,
    val radiusM: Int = 200,
    val leaveActions: Map<Toggle, Mode> = mapOf(Toggle.MOBILE_DATA to Mode.ON),
    val returnActions: Map<Toggle, Mode> = mapOf(
        Toggle.MOBILE_DATA to Mode.OFF,
        Toggle.BLUETOOTH to Mode.OFF,
    ),
    /** Connected when you leave, and only then. */
    val leaveDevice: BtDevice? = null,
    val notifyOnRun: Boolean = true,
    // Sleep time: a nightly window where AutoSwitch shuts down completely.
    val sleepEnabled: Boolean = false,
    val sleepStartMin: Int = 23 * 60,
    val sleepEndMin: Int = 7 * 60,
    val sleepActions: Map<Toggle, Mode> = mapOf(
        Toggle.MOBILE_DATA to Mode.OFF,
        Toggle.BLUETOOTH to Mode.OFF,
        Toggle.BATTERY_SAVER to Mode.ON,
    ),
    val wakeActions: Map<Toggle, Mode> = mapOf(Toggle.BATTERY_SAVER to Mode.OFF),
) {
    val hasPlace get() = lat != null && lng != null

    /** The watcher notices Wi-Fi connecting and disconnecting, so it runs whenever there are networks to watch. */
    val needsWatcher get() = enabled && ssids.isNotEmpty()

    /** A device can only be connected with Bluetooth on, so leaving turns it on if one is chosen. */
    val effectiveLeaveActions: Map<Toggle, Mode>
        get() = if (leaveDevice != null) leaveActions + (Toggle.BLUETOOTH to Mode.ON) else leaveActions

    /** If bedtime turns Wi-Fi off, it always comes back on when sleep time ends. */
    val effectiveWakeActions: Map<Toggle, Mode>
        get() = if (sleepActions[Toggle.WIFI] == Mode.OFF) wakeActions + (Toggle.WIFI to Mode.ON) else wakeActions

    /** Location can't be switched off at bedtime or when you're back home. */
    fun sanitized() = copy(
        returnActions = returnActions.filterNot { it.key == Toggle.LOCATION && it.value == Mode.OFF },
        sleepActions = sleepActions.filterNot { it.key == Toggle.LOCATION && it.value == Mode.OFF },
    )

    fun isTrusted(ssid: String?): Boolean =
        ssid != null && ssids.any { it == ssid }
}

data class StateInfo(
    val presence: Presence = Presence.UNKNOWN,
    val since: Long = 0L,
    val detail: String = "",
)

/** Switching that couldn't be done because nothing was there to do it, or that waits for the charger. */
enum class Missed { BEDTIME, WAKE, HOME, AWAY, UNPLUG }

data class LogEntry(val time: Long, val title: String, val detail: String, val ok: Boolean)

/** Settings, presence state and the activity log, kept in SharedPreferences
 *  so the receivers can read them synchronously after a cold start. */
object Store {
    private lateinit var prefs: SharedPreferences
    private val _settings = MutableStateFlow(Settings())
    private val _state = MutableStateFlow(StateInfo())
    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    private val _sleepActive = MutableStateFlow(false)
    private val _wifiOffAtHome = MutableStateFlow(false)

    /** You're home but Wi-Fi is switched off, so your place is used to tell when you leave. */
    val wifiOffAtHome: StateFlow<Boolean> = _wifiOffAtHome.asStateFlow()

    fun setWifiOffAtHome(on: Boolean) {
        _wifiOffAtHome.value = on
    }

    /** True between the start and end of sleep time, once bedtime has been handled. */
    val sleepActive: StateFlow<Boolean> = _sleepActive.asStateFlow()

    val settings: StateFlow<Settings> = _settings.asStateFlow()
    val state: StateFlow<StateInfo> = _state.asStateFlow()
    val log: StateFlow<List<LogEntry>> = _log.asStateFlow()

    private val _switcher = MutableStateFlow(Switcher.SHIZUKU)

    /** What you chose under How it switches. */
    val switcher: StateFlow<Switcher> = _switcher.asStateFlow()

    private val _standIn = MutableStateFlow(false)

    /** Wireless debugging is chosen but didn't work, so Shizuku does the switching until it does. */
    val standIn: StateFlow<Boolean> = _standIn.asStateFlow()

    @Synchronized
    fun setSwitcher(s: Switcher) {
        prefs.edit().putString("switcher", s.name).remove("stand_in").commit()
        _standIn.value = false
        _switcher.value = s
    }

    /** Returns whether that's a change. */
    @Synchronized
    fun setStandIn(on: Boolean): Boolean {
        if (on == _standIn.value) return false
        prefs.edit().putBoolean("stand_in", on).commit()
        _standIn.value = on
        return true
    }

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.getSharedPreferences("autoswitch", Context.MODE_PRIVATE)
        _settings.value = readSettings()
        _state.value = StateInfo(
            presence = runCatching { Presence.valueOf(prefs.getString("presence", null)!!) }
                .getOrDefault(Presence.UNKNOWN),
            since = prefs.getLong("presence_since", 0L),
            detail = prefs.getString("presence_detail", "") ?: "",
        )
        _log.value = readLog()
        _sleepActive.value = prefs.getBoolean("sleep_active", false)
        _standIn.value = prefs.getBoolean("stand_in", false)
        val chosen = prefs.getString("switcher", null)?.let { runCatching { Switcher.valueOf(it) }.getOrNull() }
        if (chosen != null) _switcher.value = chosen else setSwitcher(Shell.firstChoice(context))
    }

    // ---------- settings ----------

    @Synchronized
    fun update(transform: (Settings) -> Settings): Settings {
        val next = transform(_settings.value).sanitized()
        writeSettings(next)
        _settings.value = next
        return next
    }

    private fun readSettings(): Settings {
        val d = Settings()
        if (!prefs.contains("enabled")) return d
        return Settings(
            enabled = prefs.getBoolean("enabled", d.enabled),
            ssids = prefs.getString("ssids", null)?.let { jsonList(it) } ?: d.ssids,
            wifiLeaveEnabled = prefs.getBoolean("wifi_leave", d.wifiLeaveEnabled),
            leaveDelaySec = prefs.getInt("leave_delay", d.leaveDelaySec).coerceAtLeast(5),
            locationEnabled = prefs.getBoolean("loc_enabled", d.locationEnabled),
            lat = prefs.getString("lat", null)?.toDoubleOrNull(),
            lng = prefs.getString("lng", null)?.toDoubleOrNull(),
            radiusM = prefs.getInt("radius", d.radiusM),
            leaveActions = prefs.getString("leave_actions", null)?.let { decodeActions(it) } ?: d.leaveActions,
            returnActions = prefs.getString("return_actions", null)?.let { decodeActions(it) } ?: d.returnActions,
            leaveDevice = prefs.getString("leave_device", null)?.let { BtDevice(it, prefs.getString("leave_device_name", null) ?: it) },
            notifyOnRun = prefs.getBoolean("notify", d.notifyOnRun),
            sleepEnabled = prefs.getBoolean("sleep_enabled", d.sleepEnabled),
            sleepStartMin = prefs.getInt("sleep_start", d.sleepStartMin),
            sleepEndMin = prefs.getInt("sleep_end", d.sleepEndMin),
            sleepActions = prefs.getString("sleep_actions", null)?.let { decodeActions(it) } ?: d.sleepActions,
            wakeActions = prefs.getString("wake_actions", null)?.let { decodeActions(it) } ?: d.wakeActions,
        ).sanitized()
    }

    private fun writeSettings(s: Settings) {
        prefs.edit()
            .putBoolean("enabled", s.enabled)
            .putString("ssids", JSONArray(s.ssids).toString())
            .putBoolean("wifi_leave", s.wifiLeaveEnabled)
            .putInt("leave_delay", s.leaveDelaySec)
            .putBoolean("loc_enabled", s.locationEnabled)
            .putString("lat", s.lat?.toString())
            .putString("lng", s.lng?.toString())
            .putInt("radius", s.radiusM)
            .putString("leave_actions", encodeActions(s.leaveActions))
            .putString("return_actions", encodeActions(s.returnActions))
            .putString("leave_device", s.leaveDevice?.address)
            .putString("leave_device_name", s.leaveDevice?.name)
            .putBoolean("notify", s.notifyOnRun)
            .putBoolean("sleep_enabled", s.sleepEnabled)
            .putInt("sleep_start", s.sleepStartMin)
            .putInt("sleep_end", s.sleepEndMin)
            .putString("sleep_actions", encodeActions(s.sleepActions))
            .putString("wake_actions", encodeActions(s.wakeActions))
            .commit()
    }

    private fun encodeActions(a: Map<Toggle, Mode>) =
        a.filterValues { it != Mode.SKIP }.entries.joinToString(",") { "${it.key.name}=${it.value.name}" }

    private fun decodeActions(s: String): Map<Toggle, Mode> =
        s.split(',').mapNotNull { part ->
            val kv = part.split('=')
            if (kv.size != 2) return@mapNotNull null
            val t = runCatching { Toggle.valueOf(kv[0]) }.getOrNull() ?: return@mapNotNull null
            val m = runCatching { Mode.valueOf(kv[1]) }.getOrNull() ?: return@mapNotNull null
            t to m
        }.toMap()

    private fun jsonList(s: String): List<String> = runCatching {
        val arr = JSONArray(s)
        List(arr.length()) { arr.getString(it) }
    }.getOrDefault(emptyList())

    // ---------- presence ----------

    @Synchronized
    fun setPresence(p: Presence, detail: String) {
        val info = StateInfo(p, System.currentTimeMillis(), detail)
        prefs.edit()
            .putString("presence", p.name)
            .putLong("presence_since", info.since)
            .putString("presence_detail", detail)
            .commit()
        _state.value = info
    }

    @Synchronized
    fun setSleepActive(on: Boolean) {
        prefs.edit().putBoolean("sleep_active", on).commit()
        _sleepActive.value = on
    }

    // ---------- missed switching ----------

    /** What to do once the helper or Shizuku is back. Forgotten after 12 hours, so it never surprises you days later. */
    val missed: Set<Missed>
        @Synchronized get() {
            val age = System.currentTimeMillis() - prefs.getLong("missed_at", 0L)
            if (age !in 0..MISSED_TTL_MS) return emptySet()
            val names = prefs.getStringSet("missed", null).orEmpty()
            return Missed.entries.filterTo(mutableSetOf()) { it.name in names }
        }

    @Synchronized
    fun setMissed(m: Set<Missed>) {
        if (m.isEmpty() && !prefs.contains("missed")) return
        prefs.edit().apply {
            if (m.isEmpty()) remove("missed").remove("missed_at")
            else putStringSet("missed", m.mapTo(mutableSetOf()) { it.name }).putLong("missed_at", System.currentTimeMillis())
        }.commit()
    }

    private const val MISSED_TTL_MS = 12 * 60 * 60 * 1_000L

    // ---------- Battery Saver waiting for the charger to be unplugged ----------

    var saverWaiting: Boolean
        get() = prefs.getBoolean("saver_waiting", false)
        set(on) {
            if (on != saverWaiting) prefs.edit().putBoolean("saver_waiting", on).commit()
        }

    /** Which try at connecting the device chosen for leaving comes next (1 to 3). 0: nothing to do. */
    var connectTry: Int
        get() = prefs.getInt("connect_try", 0)
        set(n) {
            if (n != connectTry) prefs.edit().putInt("connect_try", n).commit()
        }

    /** You went through your phone maker's own background settings (Android can't tell us if you did). */
    var makerDone: Boolean
        get() = prefs.getBoolean("maker_done", false)
        set(on) = prefs.edit().putBoolean("maker_done", on).apply()

    // ---------- activity log ----------

    private const val LOG_LIMIT = 60

    @Synchronized
    fun log(title: String, detail: String = "", ok: Boolean = true) {
        val entry = LogEntry(System.currentTimeMillis(), title, detail, ok)
        val next = (listOf(entry) + _log.value).take(LOG_LIMIT)
        val arr = JSONArray()
        next.forEach {
            arr.put(JSONObject().put("t", it.time).put("h", it.title).put("d", it.detail).put("ok", it.ok))
        }
        prefs.edit().putString("log", arr.toString()).commit()
        _log.value = next
    }

    @Synchronized
    fun clearLog() {
        prefs.edit().remove("log").commit()
        _log.value = emptyList()
    }

    private fun readLog(): List<LogEntry> = runCatching {
        val arr = JSONArray(prefs.getString("log", "[]"))
        List(arr.length()) {
            val o = arr.getJSONObject(it)
            LogEntry(o.getLong("t"), o.getString("h"), o.optString("d"), o.optBoolean("ok", true))
        }
    }.getOrDefault(emptyList())
}
