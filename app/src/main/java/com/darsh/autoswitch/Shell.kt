package com.darsh.autoswitch

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class ShizukuStatus { NOT_RUNNING, NO_PERMISSION, READY }

/** What runs AutoSwitch's shell commands: its built-in helper, started through Wireless debugging, or Shizuku. */
enum class Switcher { HELPER, SHIZUKU }

data class ExecResult(val code: Int, val out: String, val err: String) {
    val ok get() = code == 0 && !looksLikeError(out) && !looksLikeError(err)

    private fun looksLikeError(s: String) = s.contains("Unknown command", true) ||
        s.contains("usage:", true) || s.contains("Exception", false) || s.contains("Error", false)
}

/**
 * Runs shell commands with ADB (shell) rights, through what you chose: AutoSwitch's built-in helper
 * (Wireless debugging) or Shizuku. While the helper can't be used, Shizuku stands in for it if it's
 * there. The choice itself doesn't change, so it goes back to the helper by itself.
 */
object Shell {
    private val ctx: Context get() = App.context

    /** Shizuku+ first: its optional companion app uses the original Shizuku's name, but only the main app can start it. */
    private val SHIZUKU_PACKAGES = listOf("af.shizuku.plus.api", "moe.shizuku.privileged.api")

    /** How long your switches wait for the helper to start when Shizuku can do them right away. */
    private const val STAND_IN_MS = 10_000L

    /** Opens Shizuku (or Shizuku+). Null if it isn't installed. */
    fun shizukuApp(ctx: Context): Intent? =
        SHIZUKU_PACKAGES.firstNotNullOfOrNull(ctx.packageManager::getLaunchIntentForPackage)

    /** Before you've chosen: what already works on this phone, otherwise what needs no other app. */
    fun firstChoice(ctx: Context): Switcher = when {
        !WirelessAdb.supported -> Switcher.SHIZUKU
        WirelessAdb.paired(ctx) -> Switcher.HELPER
        shizukuApp(ctx) != null -> Switcher.SHIZUKU
        else -> Switcher.HELPER
    }

    val helperChosen get() = Store.switcher.value == Switcher.HELPER

    fun shizukuStatus(): ShizukuStatus = try {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuStatus.NOT_RUNNING
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> ShizukuStatus.NO_PERMISSION
            else -> ShizukuStatus.READY
        }
    } catch (_: Throwable) {
        ShizukuStatus.NOT_RUNNING
    }

    /** Quick check without waiting: the helper answered last time, or Shizuku is ready. */
    fun available() = (helperChosen && Helper.running.value) || shizukuStatus() == ShizukuStatus.READY

    /**
     * Finds what can run commands now. With the helper chosen that's the helper, started first where
     * that's possible (anywhere with the local port on, else home on Wi-Fi; not if [start] is false),
     * and Shizuku only if that didn't work.
     */
    suspend fun ready(start: Boolean = true): Switcher? {
        if (!helperChosen) return if (awaitShizuku()) Switcher.SHIZUKU else null
        if (Helper.ping(ctx) != null || (start && WirelessAdb.mayAutoStart(ctx) && startHelper())) {
            helperWorks()
            return Switcher.HELPER
        }
        if (!awaitShizuku()) return null
        shizukuStandsIn()
        return Switcher.SHIZUKU
    }

    /** The helper works, so Shizuku no longer has to stand in for it. */
    fun helperWorks() {
        if (Store.setStandIn(false)) Store.log("Back to Wireless debugging", "It works again, so Shizuku isn't needed for now.")
    }

    fun shizukuStandsIn() {
        if (!helperChosen || !Store.setStandIn(true)) return
        Store.log(
            "Using Shizuku for now",
            if (WirelessAdb.paired(ctx)) "Wireless debugging isn't working. AutoSwitch goes back to it by itself once it does."
            else "Wireless debugging isn't set up yet.",
        )
    }

    private suspend fun awaitShizuku(): Boolean {
        // After a cold start Shizuku hands over its binder a moment later, so wait for it.
        val end = System.currentTimeMillis() + 6_000
        var s = shizukuStatus()
        while (s == ShizukuStatus.NOT_RUNNING && System.currentTimeMillis() < end) {
            delay(200)
            s = shizukuStatus()
        }
        return s == ShizukuStatus.READY
    }

    /** Starts the helper. If that takes long and Shizuku can step in, doesn't wait for it: it carries on starting meanwhile. */
    private suspend fun startHelper(): Boolean {
        suspend fun go() = runCatching { WirelessAdb.start(ctx, wireless = WirelessAdb.homeOnWifi(ctx)) }.getOrDefault(false) ||
            Helper.ping(ctx) != null
        return if (shizukuStatus() == ShizukuStatus.READY) withTimeoutOrNull(STAND_IN_MS) { go() } ?: false else go()
    }

    /** Runs one of the [Commands]: through the helper if it's chosen and up, else through Shizuku. */
    suspend fun exec(cmd: List<String>, timeoutMs: Long = 8_000): ExecResult {
        if (helperChosen && Helper.running.value) {
            Helper.exec(ctx, cmd)?.let { return it }
            // Your phone ended the helper just now (an unlock can do that on some): start it and try once more.
            if (WirelessAdb.localPortOn(ctx) && WirelessAdb.mayAutoStart(ctx) && startHelper()) {
                Helper.exec(ctx, cmd)?.let { return it }
            }
            if (shizukuStatus() == ShizukuStatus.READY) shizukuStandsIn()
        }
        return shizukuExec(cmd, timeoutMs)
    }

    // Shizuku 13 keeps newProcess private (it nudges apps towards UserService).
    // It still works and is the simplest way to run one-shot commands.
    private val newProcess by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        ).apply { isAccessible = true }
    }

    private suspend fun shizukuExec(cmd: List<String>, timeoutMs: Long): ExecResult = withContext(Dispatchers.IO) {
        if (shizukuStatus() != ShizukuStatus.READY) {
            return@withContext ExecResult(-1, "", if (helperChosen) "Neither the helper nor Shizuku is running" else "Shizuku isn't running")
        }
        try {
            val p = newProcess.invoke(null, cmd.toTypedArray(), null, null) as ShizukuRemoteProcess
            val out = StringBuilder()
            val err = StringBuilder()
            val tOut = thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }
            val tErr = thread { runCatching { err.append(p.errorStream.bufferedReader().readText()) } }
            val finished = p.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { p.destroy() }
                return@withContext ExecResult(-1, out.toString(), "Timed out")
            }
            tOut.join(1_000)
            tErr.join(1_000)
            ExecResult(p.exitValue(), out.toString().trim(), err.toString().trim())
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            ExecResult(-1, "", cause.javaClass.simpleName + ": " + (cause.message ?: ""))
        }
    }

    /** Tries each command in turn until one works. */
    suspend fun firstWorking(commands: List<List<String>>): ExecResult {
        var last = ExecResult(-1, "", "No command")
        for (c in commands) {
            last = exec(c)
            if (last.ok) return last
        }
        return last
    }
}
