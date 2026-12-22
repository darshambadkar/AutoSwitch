package com.darsh.autoswitch

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class ShizukuStatus { NOT_RUNNING, NO_PERMISSION, READY }

/** What runs AutoSwitch's shell commands. */
enum class Switcher { HELPER, SHIZUKU }

data class ExecResult(val code: Int, val out: String, val err: String) {
    val ok get() = code == 0 && !looksLikeError(out) && !looksLikeError(err)

    private fun looksLikeError(s: String) = s.contains("Unknown command", true) ||
        s.contains("usage:", true) || s.contains("Exception", false) || s.contains("Error", false)
}

/**
 * Runs shell commands with ADB (shell) rights: through AutoSwitch's built-in helper when it's
 * running, otherwise through Shizuku.
 */
object Shell {
    private val ctx: Context get() = App.context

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
    fun available() = Helper.running.value || shizukuStatus() == ShizukuStatus.READY

    /**
     * Finds something that can run commands: the helper, then Shizuku. If neither is up, starts the
     * helper where that's possible: anywhere with the local port on, else home on Wi-Fi.
     * [start] = false skips that.
     */
    suspend fun ready(start: Boolean = true): Switcher? {
        if (Helper.ping(ctx) != null) return Switcher.HELPER
        if (shizukuStatus() == ShizukuStatus.READY) return Switcher.SHIZUKU
        if (start && WirelessAdb.mayAutoStart(ctx)) {
            if (startHelper()) return Switcher.HELPER
        }
        // After a cold start Shizuku hands over its binder a moment later, so wait for it.
        val end = System.currentTimeMillis() + 6_000
        var s = shizukuStatus()
        while (s == ShizukuStatus.NOT_RUNNING && System.currentTimeMillis() < end) {
            delay(200)
            s = shizukuStatus()
        }
        return if (s == ShizukuStatus.READY) Switcher.SHIZUKU else null
    }

    private suspend fun startHelper() =
        runCatching { WirelessAdb.start(ctx, wireless = WirelessAdb.homeOnWifi(ctx)) }.getOrDefault(false) ||
            Helper.ping(ctx) != null

    /** Runs one of the [Commands]: through the helper if it's up, else through Shizuku. */
    suspend fun exec(cmd: List<String>, timeoutMs: Long = 8_000): ExecResult {
        if (Helper.running.value) {
            Helper.exec(ctx, cmd)?.let { return it }
            // Your phone ended the helper just now (an unlock can do that on some): start it and try once more.
            if (shizukuStatus() != ShizukuStatus.READY && WirelessAdb.localPortOn(ctx) &&
                WirelessAdb.mayAutoStart(ctx) && startHelper()
            ) Helper.exec(ctx, cmd)?.let { return it }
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
            return@withContext ExecResult(-1, "", "Neither the helper nor Shizuku is running")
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
