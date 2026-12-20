package com.darsh.autoswitch

import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class ShizukuStatus { NOT_RUNNING, NO_PERMISSION, READY }

data class ExecResult(val code: Int, val out: String, val err: String) {
    val ok get() = code == 0 && !looksLikeError(out) && !looksLikeError(err)

    private fun looksLikeError(s: String) = s.contains("Unknown command", true) ||
        s.contains("usage:", true) || s.contains("Exception", false) || s.contains("Error", false)
}

/** Runs shell commands with ADB (shell) privileges through Shizuku. */
object Shell {

    fun status(): ShizukuStatus = try {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuStatus.NOT_RUNNING
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> ShizukuStatus.NO_PERMISSION
            else -> ShizukuStatus.READY
        }
    } catch (_: Throwable) {
        ShizukuStatus.NOT_RUNNING
    }

    /** After a cold start Shizuku hands us its binder a moment later, so wait for it. */
    suspend fun awaitReady(timeoutMs: Long = 6_000): ShizukuStatus {
        val end = System.currentTimeMillis() + timeoutMs
        var s = status()
        while (s == ShizukuStatus.NOT_RUNNING && System.currentTimeMillis() < end) {
            delay(200)
            s = status()
        }
        return s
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

    suspend fun exec(vararg cmd: String, timeoutMs: Long = 8_000): ExecResult = withContext(Dispatchers.IO) {
        try {
            val p = newProcess.invoke(null, arrayOf(*cmd), null, null) as ShizukuRemoteProcess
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
    suspend fun firstWorking(vararg commands: Array<String>): ExecResult {
        var last = ExecResult(-1, "", "No command")
        for (c in commands) {
            last = exec(*c)
            if (last.ok) return last
        }
        return last
    }
}
