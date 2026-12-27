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
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/** Talks to AutoSwitch's own helper process (see [HelperMain]) over 127.0.0.1. */
object Helper {
    /** Where the helper writes how its start went (shell can write there, apps can't read it). */
    const val LOG = "/data/local/tmp/autoswitchd.log"

    private val _running = MutableStateFlow(false)
    /** Whether the helper answered the last time we asked. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Version of the running helper, or 0. Lower than [Wire.VERSION] means it's from an older AutoSwitch. */
    @Volatile var version = 0
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("helper", Context.MODE_PRIVATE)

    /**
     * The loopback port the helper listens on, picked at random once per install (below Android's
     * range for outgoing connections). Nothing outside the phone can reach it.
     */
    @Synchronized
    fun port(ctx: Context): Int {
        val p = prefs(ctx)
        return p.getInt("port", 0).takeIf { it in PORTS } ?: newPort(ctx)
    }

    /** Picks another port, for when something else already uses ours. */
    @Synchronized
    fun newPort(ctx: Context): Int {
        val old = prefs(ctx).getInt("port", 0)
        var port: Int
        do port = PORTS.random() while (port == old)
        prefs(ctx).edit().putInt("port", port).apply()
        return port
    }

    private val PORTS = 20_000..32_000

    /** The secret shared with the running helper, kept in AutoSwitch's private storage. */
    @Synchronized
    fun secret(ctx: Context): String = prefs(ctx).getString("secret", null) ?: newSecret(ctx)

    /** Each start gets its own secret, so one that ended up in the wrong hands is worth nothing. */
    @Synchronized
    private fun newSecret(ctx: Context): String =
        Wire.newSecret().also { prefs(ctx).edit().putString("secret", it).apply() }

    private fun call(ctx: Context, req: Wire.Request, readTimeoutMs: Int): Wire.Response? = try {
        Socket().use { s ->
            // If the helper is gone Android refuses at once, so only a very busy phone ever waits this long.
            s.connect(InetSocketAddress(Wire.LOOPBACK, port(ctx)), 3_000)
            s.soTimeout = readTimeoutMs
            Wire.call(s, secret(ctx), req)
        }
    } catch (_: IOException) {
        null
    }

    /** Asks the helper if it's there. Returns its version, or null. */
    suspend fun ping(ctx: Context): Int? = withContext(Dispatchers.IO) {
        val v = call(ctx, Wire.Request("ping"), 6_000)?.code
        version = v ?: 0
        _running.value = v != null
        v
    }

    /** Runs one of the [Commands] through the helper. Null if the helper couldn't be reached. */
    suspend fun exec(ctx: Context, cmd: List<String>): ExecResult? = withContext(Dispatchers.IO) {
        val r = call(ctx, Wire.Request("exec", cmd), Commands.timeoutMs(cmd).toInt() + 5_000)
        if (r == null) {
            _running.value = false
            version = 0
            null
        } else {
            ExecResult(r.code, r.out, r.err)
        }
    }

    @Volatile private var watcher: Thread? = null

    /** Whether we hold a connection to a helper that's alive right now (see [watch]). */
    val watched get() = watcher?.isAlive == true

    /**
     * Keeps one silent connection open to the helper. Android closes it the moment the helper dies,
     * and then [onGone] runs. Until that happens both ends just wait, so it uses no CPU.
     */
    @Synchronized
    fun watch(ctx: Context, onGone: () -> Unit) {
        if (watched) return
        watcher = thread(isDaemon = true, name = "helper-watch") {
            val held = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(Wire.LOOPBACK, port(ctx)), 3_000)
                    s.soTimeout = 6_000
                    val v = Wire.call(s, secret(ctx), Wire.Request("watch"))?.code ?: -1
                    val ok = v >= 0
                    if (ok) {
                        version = maxOf(v, version)
                        _running.value = true
                        s.soTimeout = 0
                        runCatching { s.getInputStream().read() }
                    }
                    ok
                }
            } catch (_: IOException) {
                false
            }
            watcher = null
            if (held) {
                _running.value = false
                onGone()
            }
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
     * copy, starts a new one in its own session with no terminal, and stays until the helper says
     * it's listening (or stops). Staying matters: when this shell ends, Android's debugging service
     * ends whatever it started that hasn't moved to its own session yet, and a helper that was only
     * just launched hasn't. After that the helper keeps running on its own.
     *
     * Prints "pid=N running" or "pid=N stopped", then what the helper printed (kept in [LOG]).
     */
    fun launchCommand(ctx: Context): String {
        val apk = ctx.applicationInfo.sourceDir
        require(!apk.contains('\'')) { "Unexpected APK path" }
        val main = HelperMain::class.java.name
        return listOf(
            // Match the command line: Android calls the process itself "main".
            "pkill -f '^${HelperMain.PROCESS_NAME}' 2>/dev/null",
            "sleep 0.3",
            "cd /",
            "L=$LOG",
            "(: > \$L) 2>/dev/null || L=/dev/null",
            "S=setsid",
            "command -v setsid >/dev/null 2>&1 || S=nohup",
            "CLASSPATH='$apk' ${HelperMain.SECRET_ENV}='${newSecret(ctx)}' \$S app_process /system/bin " +
                "--nice-name=${HelperMain.PROCESS_NAME} $main ${port(ctx)} </dev/null >\$L 2>&1 & P=\$!",
            "i=0",
            "while [ \$i -lt 60 ] && [ -d /proc/\$P ] && ! grep -q ${HelperMain.LISTENING} \$L; do sleep 0.25; i=\$((i+1)); done",
            "if [ -d /proc/\$P ]; then echo \"pid=\$P running\"; else echo \"pid=\$P stopped\"; fi",
            "tail -c 1000 \$L",
        ).joinToString("; ")
    }

    /** What Android logged about the process [pid] (and no other), to explain a helper that didn't start. */
    fun logcatCommand(pid: Int) = "logcat -d -v brief --pid=$pid '*:W' 2>/dev/null | grep -v '^-' | tail -n 8"
}
