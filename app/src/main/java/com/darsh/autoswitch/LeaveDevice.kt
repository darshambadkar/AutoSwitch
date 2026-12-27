package com.darsh.autoswitch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.darsh.autoswitch.helper.BtMain
import com.darsh.autoswitch.helper.Wire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Connects the Bluetooth device chosen under "When I leave". It tries as soon as you've left, again
 * 1 minute after that failed and once more 2 minutes after that. Then it stops until you leave again.
 * In between nothing runs: one alarm wakes AutoSwitch for the next try. Coming home ends it.
 */
object LeaveDevice {
    /** Before Android 13 the shell user can't connect Bluetooth devices either. */
    val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /** How many minutes to wait after the first and the second try. So there are three tries. */
    private val WAITS_MIN = listOf(1, 2)
    private val TRIES = WAITS_MIN.size + 1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var job: Job? = null

    /** Does the next try ([Store.connectTry]), if there is one. */
    @Synchronized
    fun start(ctx: Context): Job? {
        if (!wanted()) return null
        job?.takeIf { it.isActive }?.let { return it }
        val app = ctx.applicationContext
        // The screen is off when you walk out. A short wake lock lets this try finish.
        val wl = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoSwitch:connecting")
        wl.setReferenceCounted(false)
        wl.acquire(70_000L)
        return scope.launch {
            try {
                attempt(app, Store.connectTry)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Store.log("Something went wrong", t.message ?: t.javaClass.simpleName, ok = false)
            } finally {
                runCatching { wl.release() }
            }
        }.also { job = it }
    }

    /** You're back, it's sleep time or AutoSwitch was turned off: no more tries. */
    @Synchronized
    fun cancel(ctx: Context) {
        job?.cancel()
        job = null
        if (Store.connectTry == 0) return
        Store.connectTry = 0
        ctx.getSystemService(AlarmManager::class.java)?.cancel(alarm(ctx))
    }

    private fun wanted(): Boolean {
        val s = Store.settings.value
        return Store.connectTry in 1..TRIES && s.enabled && s.leaveDevice != null &&
            !Store.sleepActive.value && Store.state.value.presence == Presence.AWAY
    }

    private suspend fun attempt(ctx: Context, n: Int) {
        val s = Store.settings.value
        val device = s.leaveDevice ?: return
        if (n > 1 && Platform.isOn(ctx, Toggle.BLUETOOTH) == false) {
            Store.connectTry = 0
            Store.log("Stopped trying to connect ${device.name}", "Bluetooth was turned off.")
            return
        }
        val problem = connect(device)
        synchronized(this) {
            if (!wanted()) return // you came home meanwhile
            when {
                problem == null -> {
                    Store.connectTry = 0
                    Store.log("Connected to ${device.name}", "Try $n of $TRIES.")
                    if (s.notifyOnRun) Notifications.post(ctx, Notifications.ID_DEVICE, "Connected to ${device.name}", "Because you left.")
                }
                n < TRIES && problem != UNPAIRED -> {
                    val wait = WAITS_MIN[n - 1]
                    Store.connectTry = n + 1
                    Store.log(
                        "${device.name} didn't connect",
                        "Try $n of $TRIES: $problem. Next try in ${if (wait == 1) "1 minute" else "$wait minutes"}.", ok = false,
                    )
                    schedule(ctx, wait)
                }
                else -> {
                    Store.connectTry = 0
                    val text = if (problem == UNPAIRED) "It's $problem. Choose it again in AutoSwitch after pairing it."
                    else "Try $n of $TRIES: $problem. That was the last try until you leave again."
                    Store.log("Couldn't connect to ${device.name}", text, ok = false)
                    if (s.notifyOnRun) Notifications.post(ctx, Notifications.ID_DEVICE, "Couldn't connect to ${device.name}", text)
                }
            }
        }
    }

    private const val UNPAIRED = "no longer paired with this phone"

    /** Connects [device] now. Returns null once it's connected, otherwise what went wrong. */
    suspend fun connect(device: BtDevice): String? = problem(run(Commands.bluetoothConnect(device.address)))

    /** The phone's paired [devices], or the [problem] that kept them from being read. */
    class Found(val devices: List<BtDevice>, val problem: String?)

    suspend fun paired(): Found {
        val r = run(Commands.BLUETOOTH_LIST)
        val devices = r.out.lines().filter { it.startsWith(BtMain.ROW) }.mapNotNull { line ->
            val part = line.removePrefix(BtMain.ROW).split('\t')
            if (part.size == 2) BtDevice(part[0], part[1]) else null
        }
        return Found(devices.sortedBy { it.name.lowercase() }, problem(r))
    }

    private suspend fun run(cmd: List<String>): ExecResult {
        val ready = Shell.ready() ?: return ExecResult(-1, "", "neither the helper nor Shizuku is running")
        // Right after an update the helper may still be the old one, which doesn't know this command yet.
        if (ready == Switcher.HELPER && Helper.version < Wire.VERSION) {
            val ctx = App.context
            val renewed = WirelessAdb.mayAutoStart(ctx) &&
                runCatching { WirelessAdb.start(ctx, wireless = WirelessAdb.homeOnWifi(ctx)) }.getOrDefault(false)
            if (!renewed) return ExecResult(-1, "", "the helper is still the one from before the update. Connect to Wi-Fi and open AutoSwitch once")
        }
        return Shell.exec(cmd)
    }

    private fun problem(r: ExecResult): String? = when (r.code) {
        BtMain.CONNECTED -> null
        BtMain.NOT_CONNECTED -> "it didn't answer"
        BtMain.BLUETOOTH_OFF -> "Bluetooth is off"
        BtMain.NOT_PAIRED -> UNPAIRED
        else -> r.err.ifBlank { r.out }.ifBlank { "exit ${r.code}" }.lines().last().take(120)
    }

    /**
     * Up to Android 13 all apps' background alarms wait in one line, so another app that hangs can hold up
     * the next try. The foreground line is a separate one, but it wants an answer within 10 seconds.
     */
    val fastLine get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    private fun alarm(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 5,
        Intent(ctx, ConnectReceiver::class.java).apply { if (fastLine) addFlags(Intent.FLAG_RECEIVER_FOREGROUND) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun schedule(ctx: Context, minutes: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = SystemClock.elapsedRealtime() + minutes * 60_000L
        runCatching { am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(ctx)) }
            .onFailure { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(ctx)) }
    }
}
