package com.darsh.autoswitch

/** [notReady]: nothing was tried, as Shizuku couldn't be used. */
data class ActionResult(val toggle: Toggle, val mode: Mode, val ok: Boolean, val message: String, val notReady: Boolean = false)

object Actions {

    private fun commands(t: Toggle, on: Boolean): Array<Array<String>> {
        val enable = if (on) "enable" else "disable"
        return when (t) {
            Toggle.MOBILE_DATA -> arrayOf(
                arrayOf("svc", "data", enable),
                arrayOf("cmd", "phone", "data", enable),
            )
            Toggle.BLUETOOTH -> arrayOf(
                arrayOf("svc", "bluetooth", enable),
                arrayOf("cmd", "bluetooth_manager", enable),
            )
            Toggle.WIFI -> arrayOf(
                arrayOf("svc", "wifi", enable),
                arrayOf("cmd", "wifi", "set-wifi-enabled", if (on) "enabled" else "disabled"),
            )
            Toggle.BATTERY_SAVER -> arrayOf(
                arrayOf("cmd", "power", "set-mode", if (on) "1" else "0"),
                arrayOf("settings", "put", "global", "low_power", if (on) "1" else "0"),
            )
            Toggle.LOCATION -> arrayOf(
                arrayOf("cmd", "location", "set-location-enabled", if (on) "true" else "false"),
                arrayOf("settings", "put", "secure", "location_mode", if (on) "3" else "0"),
            )
        }
    }

    /** Runs the chosen switches. Mobile data goes last so a dropped link can't cut us off mid-way. */
    suspend fun run(actions: Map<Toggle, Mode>): List<ActionResult> {
        val todo = actions.filterValues { it != Mode.SKIP }
            .entries.sortedBy { if (it.key == Toggle.MOBILE_DATA) 1 else 0 }
        if (todo.isEmpty()) return emptyList()

        when (Shell.awaitReady()) {
            ShizukuStatus.NOT_RUNNING -> return todo.map {
                ActionResult(it.key, it.value, false, "Shizuku isn't running", notReady = true)
            }
            ShizukuStatus.NO_PERMISSION -> return todo.map {
                ActionResult(it.key, it.value, false, "AutoSwitch has no Shizuku permission", notReady = true)
            }
            ShizukuStatus.READY -> Unit
        }

        return todo.map { (t, m) ->
            val r = Shell.firstWorking(*commands(t, m == Mode.ON))
            val msg = if (r.ok) "" else (r.err.ifBlank { r.out }.ifBlank { "exit ${r.code}" }).take(120)
            ActionResult(t, m, r.ok, msg)
        }
    }

    fun describe(actions: Map<Toggle, Mode>): String =
        actions.filterValues { it != Mode.SKIP }.entries
            .sortedBy { it.key.ordinal }
            .joinToString(", ") { "${it.key.label} ${if (it.value == Mode.ON) "on" else "off"}" }
            .ifEmpty { "nothing" }

    fun summarize(results: List<ActionResult>): String =
        results.joinToString(", ") { r ->
            val s = "${r.toggle.label} ${if (r.mode == Mode.ON) "on" else "off"}"
            if (r.ok) s else "$s failed (${r.message})"
        }.ifEmpty { "Nothing to switch" }
}
