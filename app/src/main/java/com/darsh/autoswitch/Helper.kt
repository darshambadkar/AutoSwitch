package com.darsh.autoswitch

import android.content.Context
import com.darsh.autoswitch.helper.HelperMain
import com.darsh.autoswitch.helper.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Talks to AutoSwitch's own helper process (see [HelperMain]) over 127.0.0.1. */
object Helper {
    /** Fixed loopback port. Nothing outside the phone can reach it. */
    const val PORT = 47853

    private val _running = MutableStateFlow(false)
    /** Whether the helper answered the last time we asked. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Version of the running helper, or 0. Lower than [Wire.VERSION] means it's from an older AutoSwitch. */
    @Volatile var version = 0
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("helper", Context.MODE_PRIVATE)

    /** The secret shared with the helper. Created once, kept in AutoSwitch's private storage. */
    @Synchronized
    fun secret(ctx: Context): String {
        val p = prefs(ctx)
        return p.getString("secret", null) ?: Wire.newSecret().also { p.edit().putString("secret", it).apply() }
    }

    private fun call(ctx: Context, req: Wire.Request, readTimeoutMs: Int): Wire.Response? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 1_000)
            s.soTimeout = readTimeoutMs
            Wire.call(s, secret(ctx), req)
        }
    } catch (_: IOException) {
        null
    }

    /** Asks the helper if it's there. Returns its version, or null. */
    suspend fun ping(ctx: Context): Int? = withContext(Dispatchers.IO) {
        val v = call(ctx, Wire.Request("ping"), 2_000)?.code
        version = v ?: 0
        _running.value = v != null
        v
    }

    /** Runs one of the [Commands] through the helper. Null if the helper couldn't be reached. */
    suspend fun exec(ctx: Context, cmd: List<String>): ExecResult? = withContext(Dispatchers.IO) {
        val r = call(ctx, Wire.Request("exec", cmd), 15_000)
        if (r == null) {
            _running.value = false
            version = 0
            null
        } else {
            ExecResult(r.code, r.out, r.err)
        }
    }

    /** Asks the helper to quit (used before starting a newer one). */
    suspend fun stop(ctx: Context) = withContext(Dispatchers.IO) {
        call(ctx, Wire.Request("exit"), 2_000)
        _running.value = false
        version = 0
    }

    /**
     * The shell command that starts the helper, run once over Wireless debugging. It stops any old
     * copy, then starts a new one in its own session with no terminal, so it keeps running after
     * the ADB connection closes.
     */
    fun launchCommand(ctx: Context): String {
        val apk = ctx.applicationInfo.sourceDir
        require(!apk.contains('\'')) { "Unexpected APK path" }
        val main = HelperMain::class.java.name
        // The subshell backgrounds the helper and exits at once, so the helper is handed to init.
        val run = "(CLASSPATH='$apk' ${HelperMain.SECRET_ENV}='${secret(ctx)}' \$S app_process /system/bin " +
            "--nice-name=${HelperMain.PROCESS_NAME} $main $PORT </dev/null >/dev/null 2>&1 &)"
        return listOf(
            "pkill -x ${HelperMain.PROCESS_NAME} 2>/dev/null",
            "sleep 0.3",
            "cd /",
            "if command -v setsid >/dev/null 2>&1; then S=setsid; else S=nohup; fi",
            run,
            "echo started",
        ).joinToString("; ")
    }
}
