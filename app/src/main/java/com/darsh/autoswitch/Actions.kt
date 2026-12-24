package com.darsh.autoswitch

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.delay

/** [notReady]: Shizuku couldn't be used, so this is done once it's back. [message] says why it failed, or when it takes effect. */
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

    /**
     * Runs the chosen switches, then checks that the phone really changed: some phones accept a
     * command and do nothing. Mobile data goes last so a dropped link can't cut us off mid-way.
     */
    suspend fun run(ctx: Context, actions: Map<Toggle, Mode>): List<ActionResult> {
        val todo = actions.filterValues { it != Mode.SKIP }
            .entries.sortedBy { if (it.key == Toggle.MOBILE_DATA) 1 else 0 }
        if (todo.isEmpty()) return emptyList()

        val saver = actions[Toggle.BATTERY_SAVER]
        if (saver != null && saver != Mode.SKIP) UnplugService.cancel(ctx)

        when (Shell.awaitReady()) {
            ShizukuStatus.NOT_RUNNING -> return todo.map {
                ActionResult(it.key, it.value, false, "Shizuku isn't running", notReady = true)
            }
            ShizukuStatus.NO_PERMISSION -> return todo.map {
                ActionResult(it.key, it.value, false, "AutoSwitch has no Shizuku permission", notReady = true)
            }
            ShizukuStatus.READY -> Unit
        }

        val results = todo.associateTo(LinkedHashMap()) { (t, m) -> t to tryCommands(t, m, 0) }
        fun unchanged() = results.values.filter { it.ok && Platform.isOn(ctx, it.toggle) == (it.mode != Mode.ON) }

        // Android never turns Battery Saver on while charging, so don't wait long for that one.
        fun needsUnplug(r: ActionResult) = r.toggle == Toggle.BATTERY_SAVER && r.mode == Mode.ON && Platform.charging(ctx)

        waitUntil(1_000) { unchanged().isEmpty() }
        waitUntil(SETTLE_MS) { unchanged().all(::needsUnplug) }
        val stuck = unchanged().filter { it.toggle != Toggle.BATTERY_SAVER }
        if (stuck.isNotEmpty()) {
            // It said yes but nothing happened, so try the other way of doing it.
            for (r in stuck) tryCommands(r.toggle, r.mode, 1).let { if (it.notReady) results[r.toggle] = it }
            waitUntil(SETTLE_MS) { unchanged().all(::needsUnplug) }
        }
        for (r in unchanged()) {
            results[r.toggle] = if (needsUnplug(r)) {
                UnplugService.await(ctx)
                r.copy(message = "once you unplug the charger")
            } else {
                r.copy(ok = false, message = "the phone ignored it")
            }
        }
        return results.values.toList()
    }

    /** Runs the commands for [t] from number [from] on, until one is accepted. */
    private suspend fun tryCommands(t: Toggle, m: Mode, from: Int): ActionResult {
        val r = Shell.firstWorking(*commands(t, m == Mode.ON).drop(from).toTypedArray())
        if (r.ok) return ActionResult(t, m, true, "")
        // Shizuku may have been stopped while we were switching. Then this is caught up later too.
        if (Shell.status() != ShizukuStatus.READY) return ActionResult(t, m, false, "Shizuku stopped", notReady = true)
        return ActionResult(t, m, false, r.err.ifBlank { r.out }.ifBlank { "exit ${r.code}" }.take(120))
    }

    private suspend fun waitUntil(timeoutMs: Long, done: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!done() && SystemClock.elapsedRealtime() < end) delay(150)
    }

    /** Wi-Fi and Bluetooth can take a few seconds to change on a busy phone. */
    private const val SETTLE_MS = 5_000L

    fun describe(actions: Map<Toggle, Mode>): String =
        actions.filterValues { it != Mode.SKIP }.entries
            .sortedBy { it.key.ordinal }
            .joinToString(", ") { "${it.key.label} ${if (it.value == Mode.ON) "on" else "off"}" }
            .ifEmpty { "nothing" }

    fun summarize(results: List<ActionResult>): String =
        results.joinToString(", ") { r ->
            val s = "${r.toggle.label} ${if (r.mode == Mode.ON) "on" else "off"}"
            when {
                !r.ok -> "$s failed (${r.message})"
                r.message.isNotEmpty() -> "$s ${r.message}"
                else -> s
            }
        }.ifEmpty { "Nothing to switch" }
}
