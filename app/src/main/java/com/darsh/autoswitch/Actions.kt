package com.darsh.autoswitch

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import kotlinx.coroutines.delay

/** [notReady]: neither the helper nor Shizuku could be used, so this is done once one is back. [message] says why it failed, or when it takes effect. */
data class ActionResult(val toggle: Toggle, val mode: Mode, val ok: Boolean, val message: String, val notReady: Boolean = false)

object Actions {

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

        if (Shell.ready() == null) {
            val why = when {
                Shell.helperChosen && WirelessAdb.paired(ctx) -> "the Wireless debugging helper isn't running"
                Shell.shizukuStatus() == ShizukuStatus.NO_PERMISSION -> "AutoSwitch has no Shizuku permission"
                Shell.helperChosen -> "Wireless debugging isn't set up"
                else -> "Shizuku isn't running"
            }
            return todo.map { ActionResult(it.key, it.value, false, why, notReady = true) }
        }

        val results = todo.associateTo(LinkedHashMap()) { (t, m) -> t to tryCommands(ctx, t, m, 0) }
        fun unchanged() = results.values.filter { it.ok && Platform.isOn(ctx, it.toggle) == (it.mode != Mode.ON) }

        // Android never turns Battery Saver on while charging, so don't wait long for that one.
        fun needsUnplug(r: ActionResult) = r.toggle == Toggle.BATTERY_SAVER && r.mode == Mode.ON && Platform.charging(ctx)

        waitUntil(1_000) { unchanged().isEmpty() }
        waitUntil(SETTLE_MS) { unchanged().all(::needsUnplug) }
        val stuck = unchanged().filter { it.toggle != Toggle.BATTERY_SAVER }
        if (stuck.isNotEmpty()) {
            // It said yes but nothing happened, so try the other way of doing it.
            for (r in stuck) tryCommands(ctx, r.toggle, r.mode, 1).let { if (it.notReady) results[r.toggle] = it }
            waitUntil(LAST_CHANCE_MS) { unchanged().all(::needsUnplug) }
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
    private suspend fun tryCommands(ctx: Context, t: Toggle, m: Mode, from: Int): ActionResult {
        val commands = Commands.forToggle(t, m == Mode.ON).drop(from)
        var r = Shell.firstWorking(commands)
        val end = SystemClock.elapsedRealtime() + STARTING_MS
        while (stillStarting(ctx, t, r) && SystemClock.elapsedRealtime() < end) {
            delay(2_000)
            r = Shell.firstWorking(commands)
        }
        if (r.ok) return ActionResult(t, m, true, "")
        if (stillStarting(ctx, t, r)) {
            Engine.catchUpSoon(ctx)
            return ActionResult(t, m, false, "Android was still starting", notReady = true)
        }
        // The helper or Shizuku may have been stopped while we were switching. Then this is caught up later too.
        if (!Shell.available()) return ActionResult(t, m, false, "it was stopped halfway", notReady = true)
        return ActionResult(t, m, false, r.err.ifBlank { r.out }.ifBlank { "exit ${r.code}" }.take(120))
    }

    /**
     * Right after a restart (or if it crashed), the part of Android that does the switching may not be
     * there yet. A tablet without mobile data never has the phone part, so that's a plain failure.
     */
    private fun stillStarting(ctx: Context, t: Toggle, r: ExecResult) =
        !r.ok && "Can't find service" in r.err + r.out &&
            (t != Toggle.MOBILE_DATA || ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))

    private suspend fun waitUntil(timeoutMs: Long, done: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!done() && SystemClock.elapsedRealtime() < end) delay(150)
    }

    /** Wi-Fi and Bluetooth can take a few seconds to change on a busy phone. */
    private const val SETTLE_MS = 5_000L

    /** Longer before calling it a failure: right after a restart everything is slow. Only waited for when something's wrong. */
    private const val LAST_CHANCE_MS = 15_000L

    /** How long to wait for a part of Android that's still starting, before doing it later. */
    private const val STARTING_MS = 12_000L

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
