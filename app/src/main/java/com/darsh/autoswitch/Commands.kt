package com.darsh.autoswitch

/**
 * Every shell command AutoSwitch runs. The built-in helper refuses anything that isn't listed here,
 * so even a stolen helper secret could only flip these switches and give AutoSwitch what its setup asks for.
 *
 * Kept free of Android classes: the helper loads this from the APK inside a plain app_process.
 */
object Commands {
    private const val APP = "com.darsh.autoswitch"

    /** Ways to switch [t], tried in order until one works. */
    fun forToggle(t: Toggle, on: Boolean): List<List<String>> {
        val enable = if (on) "enable" else "disable"
        return when (t) {
            Toggle.MOBILE_DATA -> listOf(
                listOf("svc", "data", enable),
                listOf("cmd", "phone", "data", enable),
            )
            Toggle.BLUETOOTH -> listOf(
                listOf("svc", "bluetooth", enable),
                listOf("cmd", "bluetooth_manager", enable),
            )
            Toggle.WIFI -> listOf(
                listOf("svc", "wifi", enable),
                listOf("cmd", "wifi", "set-wifi-enabled", if (on) "enabled" else "disabled"),
            )
            Toggle.BATTERY_SAVER -> listOf(
                listOf("cmd", "power", "set-mode", if (on) "1" else "0"),
                listOf("settings", "put", "global", "low_power", if (on) "1" else "0"),
            )
            Toggle.LOCATION -> listOf(
                listOf("cmd", "location", "set-location-enabled", if (on) "true" else "false"),
                listOf("settings", "put", "secure", "location_mode", if (on) "3" else "0"),
            )
        }
    }

    // Android lets the shell user connect Bluetooth devices, not apps. See BtMain.
    private fun bluetooth(what: String) = listOf(
        "sh", "-c",
        "CLASSPATH=\"\$(pm path $APP | head -n 1 | cut -d: -f2)\" exec app_process /system/bin $APP.helper.BtMain $what",
    )

    /** The paired Bluetooth devices. */
    val BLUETOOTH_LIST = bluetooth("list")

    private val ADDRESS = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

    /** Connects the paired Bluetooth device with this [address], like tapping it in Android's settings. */
    fun bluetoothConnect(address: String): List<String> {
        require(ADDRESS.matches(address)) { "Not a Bluetooth address" }
        return bluetooth("connect $address")
    }

    /** How long a command may take. Connecting waits for the other device to answer. */
    fun timeoutMs(cmd: List<String>) = if (cmd.lastOrNull()?.contains("$APP.helper.BtMain") == true) 45_000L else 10_000L

    /** Reads the connected Wi-Fi name when Android hides it from apps (for example with Location off). */
    val WIFI_STATUS = listOf("cmd", "wifi", "status")
    val WIFI_DUMPSYS = listOf("sh", "-c", "dumpsys wifi | grep -m 3 'mWifiInfo SSID'")

    /** Says APPLY_RESTRICTION if the app that installed AutoSwitch kept "Allow all the time" (location) from it. */
    val LOCATION_FLAGS = listOf("sh", "-c", "dumpsys package $APP | grep -m 1 'ACCESS_BACKGROUND_LOCATION: granted'")

    private fun grant(permission: String) = listOf("pm", "grant", APP, "android.permission.$permission")

    // What the setup card's Allow buttons run once there's something to run them with.
    val ALLOW_LOCATION = listOf(grant("ACCESS_FINE_LOCATION"), grant("ACCESS_COARSE_LOCATION"), grant("ACCESS_BACKGROUND_LOCATION"))
    val ALLOW_NOTIFICATIONS = listOf(grant("POST_NOTIFICATIONS"))
    val ALLOW_BATTERY = listOf(listOf("dumpsys", "deviceidle", "whitelist", "+$APP"))

    /**
     * Installs AutoSwitch's own APK over itself, the normal way, which lifts that restriction and keeps
     * everything. Then allows location and opens AutoSwitch again. Android closes AutoSwitch to install
     * it, so this runs on its own.
     */
    val REINSTALL = listOf(
        "sh", "-c",
        "setsid sh -c 'pm install -r \"\$(pm path $APP | head -n 1 | cut -d: -f2)\"; " +
            ALLOW_LOCATION.joinToString("; ") { it.joinToString(" ") } +
            "; am start -n $APP/.ui.MainActivity' </dev/null >/dev/null 2>&1 &",
    )

    private val allowed: Set<List<String>> by lazy {
        buildSet {
            for (t in Toggle.entries) for (on in listOf(true, false)) addAll(forToggle(t, on))
            add(WIFI_STATUS)
            add(WIFI_DUMPSYS)
            add(LOCATION_FLAGS)
            add(BLUETOOTH_LIST)
            add(REINSTALL)
            addAll(ALLOW_LOCATION + ALLOW_NOTIFICATIONS + ALLOW_BATTERY)
        }
    }

    fun isAllowed(cmd: List<String>) = cmd in allowed || isConnect(cmd)

    /** The one command that isn't always the same: it ends with a Bluetooth address, and nothing else may differ. */
    private fun isConnect(cmd: List<String>): Boolean {
        val address = cmd.lastOrNull()?.takeLast(17) ?: return false
        return ADDRESS.matches(address) && cmd == bluetoothConnect(address)
    }
}
