package dev.autoswitch

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs only while you are on one of your Wi-Fi networks. It registers a network callback and then
 * sits idle: no polling, no timers, no location. When the last of your networks drops it waits the
 * chosen delay, double-checks, runs the "leave" switches and stops itself.
 */
class WatcherService : Service() {

    companion object {
        const val EXTRA_GRACE = "grace"
        const val DEFAULT_GRACE_MS = 3_000L

        @Volatile
        var instance: WatcherService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val networks = LinkedHashMap<Network, String?>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var leaveJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var graceUntil = 0L
    private var lastTrusted: String? = null
    private val evaluateRunnable = Runnable { evaluate() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground("Starting…")
        if (!Store.settings.value.needsWatcher || Store.sleepActive.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        val grace = intent?.getLongExtra(EXTRA_GRACE, DEFAULT_GRACE_MS) ?: DEFAULT_GRACE_MS
        graceUntil = maxOf(graceUntil, SystemClock.elapsedRealtime() + grace)
        if (callback == null) registerCallback()
        scheduleEvaluate()
        return START_STICKY
    }

    /** Called when the app wants us to look again (settings changed, Wi-Fi connected). */
    fun poke() = main.post { scheduleEvaluate() }

    private fun goForeground(text: String) {
        val n = Notifications.watcher(this, text)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, Notifications.ID_WATCHER, n, type)
    }

    private fun updateNotification(text: String) {
        if (!Perms.notifications(this)) return
        runCatching {
            NotificationManagerCompat.from(this).notify(Notifications.ID_WATCHER, Notifications.watcher(this, text))
        }
    }

    private fun registerCallback() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = onNetAvailable(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onNetCaps(network, caps)
                override fun onLost(network: Network) = onNetLost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onNetAvailable(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onNetCaps(network, caps)
                override fun onLost(network: Network) = onNetLost(network)
            }
        }
        cm.registerNetworkCallback(WifiHelper.wifiRequest(), cb, main)
        callback = cb
    }

    private fun onNetAvailable(network: Network) {
        if (!networks.containsKey(network)) {
            networks[network] = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) WifiHelper.legacySsid(this) else null
        }
        scheduleEvaluate()
    }

    private fun onNetCaps(network: Network, caps: NetworkCapabilities) {
        val ssid = WifiHelper.ssidFrom(caps) ?: networks[network] ?: WifiHelper.legacySsid(this)
        networks[network] = ssid
        scheduleEvaluate()
    }

    private fun onNetLost(network: Network) {
        networks.remove(network)
        scheduleEvaluate()
    }

    private fun scheduleEvaluate() {
        main.removeCallbacks(evaluateRunnable)
        val wait = graceUntil - SystemClock.elapsedRealtime()
        if (wait > 0) {
            main.postDelayed(evaluateRunnable, wait)
        } else {
            main.post(evaluateRunnable)
        }
    }

    private fun trustedNow(s: Settings) = networks.values.firstOrNull { s.isTrusted(it) }

    /** True only when we are sure: no Wi-Fi at all, or every Wi-Fi has a known name that isn't yours. */
    private fun surelyAway(s: Settings) =
        networks.isEmpty() || networks.values.all { it != null && !s.isTrusted(it) }

    private fun evaluate() {
        val s = Store.settings.value
        if (!s.needsWatcher || Store.sleepActive.value) {
            stopSelf()
            return
        }
        val trusted = trustedNow(s)
        when {
            trusted != null -> {
                lastTrusted = trusted
                cancelLeave()
                releaseWakeLock()
                updateNotification("On $trusted. Switches when you leave.")
                if (Store.state.value.presence != Presence.HOME) {
                    scope.launch { Engine.onReturn(this@WatcherService, trusted) }
                }
            }
            surelyAway(s) -> {
                if (Store.state.value.presence == Presence.HOME) {
                    scheduleLeave(s.leaveDelaySec)
                } else {
                    stopSelf()
                }
            }
            else -> {
                // Wi-Fi is connected but its name is hidden from us (usually Location is off). Wait.
                releaseWakeLock()
                updateNotification("Can't read the Wi-Fi name. Is Location on?")
            }
        }
    }

    private fun scheduleLeave(delaySec: Int) {
        if (leaveJob?.isActive == true) return
        val name = lastTrusted ?: Store.state.value.detail.ifBlank { "your Wi-Fi" }
        updateNotification(if (delaySec > 0) "Left $name. Switching in ${delaySec}s unless it reconnects." else "Left $name.")
        // A short wake lock so the countdown isn't stretched by deep sleep. Released as soon as it's done.
        holdWakeLock(delaySec * 1_000L + 20_000L)
        leaveJob = scope.launch {
            if (delaySec > 0) delay(delaySec * 1_000L)
            val s = Store.settings.value
            if (s.needsWatcher && trustedNow(s) == null && surelyAway(s)) {
                Engine.onLeave(this@WatcherService, "Left $name")
                stopSelf()
            }
            releaseWakeLock()
        }
    }

    private fun cancelLeave() {
        leaveJob?.cancel()
        leaveJob = null
    }

    private fun holdWakeLock(ms: Long) {
        val wl = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoSwitch:leave").also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
        wl.acquire(ms)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(evaluateRunnable)
        callback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        callback = null
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }
}
