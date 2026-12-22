package com.darsh.autoswitch

/** [notReady]: nothing was tried, as neither the helper nor Shizuku could switch. */
data class ActionResult(val toggle: Toggle, val mode: Mode, val ok: Boolean, val message: String, val notReady: Boolean = false)

object Actions {

    /** Runs the chosen switches. Mobile data goes last so a dropped link can't cut us off mid-way. */
    suspend fun run(actions: Map<Toggle, Mode>): List<ActionResult> {
        val todo = actions.filterValues { it != Mode.SKIP }
            .entries.sortedBy { if (it.key == Toggle.MOBILE_DATA) 1 else 0 }
        if (todo.isEmpty()) return emptyList()

        if (Shell.ready() == null) {
            val why = when {
                Shell.shizukuStatus() == ShizukuStatus.NO_PERMISSION -> "AutoSwitch has no Shizuku permission"
                WirelessAdb.paired(App.context) -> "the helper isn't running"
                else -> "set up the helper or Shizuku"
            }
            return todo.map { ActionResult(it.key, it.value, false, why, notReady = true) }
        }

        return todo.map { (t, m) ->
            val r = Shell.firstWorking(Commands.forToggle(t, m == Mode.ON))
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
