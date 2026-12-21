package com.darsh.autoswitch

/**
 * Every shell command AutoSwitch runs. The built-in helper refuses anything that isn't listed here,
 * so even a stolen helper secret could only flip these switches.
 *
 * Kept free of Android classes: the helper loads this from the APK inside a plain app_process.
 */
object Commands {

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

    /** Reads the connected Wi-Fi name when Android hides it from apps (for example with Location off). */
    val WIFI_STATUS = listOf("cmd", "wifi", "status")
    val WIFI_DUMPSYS = listOf("sh", "-c", "dumpsys wifi | grep -m 3 'mWifiInfo SSID'")

    private val allowed: Set<List<String>> by lazy {
        buildSet {
            for (t in Toggle.entries) for (on in listOf(true, false)) addAll(forToggle(t, on))
            add(WIFI_STATUS)
            add(WIFI_DUMPSYS)
        }
    }

    fun isAllowed(cmd: List<String>) = cmd in allowed
}
