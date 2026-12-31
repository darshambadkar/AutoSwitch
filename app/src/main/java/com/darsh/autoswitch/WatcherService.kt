package com.darsh.autoswitch

import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs while AutoSwitch is on, except during sleep time. It registers a network callback and a
 * Wi-Fi on/off listener, then sits idle: no polling and no timers, so it uses no CPU until
 * Wi-Fi connects, disconnects or is switched off.
 *
 * - Your Wi-Fi drops while Wi-Fi is still on: wait the chosen delay, check again, then "leave".
 * - Wi-Fi is switched off at home: that is not leaving. Your place (geofence) takes over instead.
 * - One of your networks connects: "back home".
 */
class WatcherService : Service() {

    companion object {
        const val EXTRA_GRACE = "grace"
        const val DEFAULT_GRACE_MS = 3_000L
        private const val WIFI_ON_GRACE_MS = 15_000L

        @Volatile
        var instance: WatcherService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Connected Wi-Fi networks and their names (null when Android hides the name). */
    private val networks = LinkedHashMap<Network, String?>()

    /** Names read through the helper or Shizuku, for networks Android wouldn't name (e.g. Location off). */
    private var shellNames: List<String>? = null
    private var shellJob: Job? = null

    /** Set once the helper or Shizuku has been asked about the current networks, so signal changes don't ask again. */
    private var shellAsked = false

    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifiStateRegistered = false
    private var leaveJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var graceUntil = 0L
    private var lastTrusted: String? = null

    /** Whether the place is being watched (null = not known yet, apply on first look). */
    private var placeWatched: Boolean? = null

    /** The place can't be watched, e.g. Location couldn't be turned on. Try again once the helper or Shizuku is back. */
    @Volatile private var placeFailed = false
    private val evaluateRunnable = Runnable { evaluate() }

    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, 0) == WifiManager.WIFI_STATE_ENABLED
            // You switched Wi-Fi on at home: give it time to connect before that can count as leaving.
            if (on && !isInitialStickyBroadcast && Store.state.value.presence == Presence.HOME) {
                graceUntil = maxOf(graceUntil, SystemClock.elapsedRealtime() + WIFI_ON_GRACE_MS)
                holdWakeLock(WIFI_ON_GRACE_MS + 5_000L)
            }
            scheduleEvaluate()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Stops watching the Wireless debugging switch (see [WirelessAdb.watchWirelessDebugging]). */
    private var stopWatchingAdb: () -> Unit = {}

    override fun onCreate() {
        super.onCreate()
        instance = this
        stopWatchingAdb = WirelessAdb.watchWirelessDebugging(this)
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
        if (!wifiStateRegistered) {
            ContextCompat.registerReceiver(
                this, wifiStateReceiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            wifiStateRegistered = true
        }
        scheduleEvaluate()
        return START_STICKY
    }

    /** Look again (settings changed, a receiver fired). [force] re-applies the place watch too. */
    fun poke(force: Boolean = false) = main.post {
        if (force) placeWatched = null
        scheduleEvaluate()
    }

    private fun goForeground(text: String) {
        val n = Notifications.watcher(this, text)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, Notifications.ID_WATCHER, n, type)
    }

    private var lastNotice = ""

    @SuppressLint("MissingPermission") // checked by Perms.notifications
    private fun notice(text: String) {
        if (text == lastNotice || !Perms.notifications(this)) return
        lastNotice = text
        runCatching {
            NotificationManagerCompat.from(this).notify(Notifications.ID_WATCHER, Notifications.watcher(this, text))
        }
    }

    // ---------------------------------------------------------------- Wi-Fi callbacks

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
            networks[network] = WifiHelper.legacySsid(this)
            shellNames = null
            shellAsked = false
        }
        resolveNamesIfNeeded()
        scheduleEvaluate()
    }

    private fun onNetCaps(network: Network, caps: NetworkCapabilities) {
        val before = networks[network]
        val ssid = WifiHelper.ssidFrom(caps) ?: before ?: WifiHelper.legacySsid(this)
        networks[network] = ssid
        if (ssid != before) scheduleEvaluate()
        resolveNamesIfNeeded()
    }

    private fun onNetLost(network: Network) {
        networks.remove(network)
        shellNames = null
        shellAsked = false
        scheduleEvaluate()
    }

    /** If Android hides a network's name, ask the helper or Shizuku once for this set of networks. */
    private fun resolveNamesIfNeeded() {
        if (networks.values.none { it == null } || shellNames != null || shellAsked || shellJob?.isActive == true) return
        shellAsked = true
        shellJob = scope.launch {
            if (Shell.ready() == null) return@launch // switcherReady() asks again once something is up
            // Right after connecting, the system may need a moment to know the name.
            repeat(3) {
                val names = WifiHelper.shellSsids()
                if (!names.isNullOrEmpty()) {
                    shellNames = names
                    scheduleEvaluate()
                    return@launch
                }
                delay(5_000)
            }
        }
    }

    /** The helper or Shizuku just started: do what had to wait for it. */
    fun switcherReady() = main.post {
        shellAsked = false
        resolveNamesIfNeeded()
        if (placeFailed) poke(force = true)
    }

    // ---------------------------------------------------------------- deciding

    private fun scheduleEvaluate() {
        main.removeCallbacks(evaluateRunnable)
        // The grace is there so a slow Wi-Fi isn't taken for leaving. Once you're on your Wi-Fi there's nothing to wait for.
        val home = trustedNow(Store.settings.value) != null
        val wait = if (home) 0L else graceUntil - SystemClock.elapsedRealtime()
        if (wait > 0) main.postDelayed(evaluateRunnable, wait) else main.post(evaluateRunnable)
    }

    /** Names of connected Wi-Fi networks, and whether some network is still unnamed. */
    private fun names(): Pair<List<String>, Boolean> {
        val known = networks.values.filterNotNull().toMutableList()
        val unnamed = networks.values.any { it == null }
        if (!unnamed) return known to false
        val extra = shellNames
        if (extra.isNullOrEmpty()) return known to true
        known += extra.filter { it !in known }
        return known to false
    }

    private fun trustedNow(s: Settings) = names().first.firstOrNull { s.isTrusted(it) }

    /** Wi-Fi is on and we're sure you're not on one of your networks. */
    private fun surelyOffYourWifi(s: Settings): Boolean {
        if (networks.isEmpty()) return true
        val (known, unresolved) = names()
        return !unresolved && known.none { s.isTrusted(it) }
    }

    private fun evaluate() {
        val s = Store.settings.value
        if (!s.needsWatcher || Store.sleepActive.value) {
            stopSelf()
            return
        }
        val presence = Store.state.value.presence
        val wifiOn = WifiHelper.wifiEnabled(this)
        val trusted = trustedNow(s)
        Store.setWifiOffAtHome(!wifiOn && presence == Presence.HOME && trusted == null)

        // Home on Wi-Fi: the moment to (re)start the built-in helper, e.g. after a reboot.
        // Does nothing if it's running, isn't set up, or failed in the last few minutes.
        if (networks.isNotEmpty() && (trusted != null || presence == Presence.HOME)) WirelessAdb.autoStart(this)

        when {
            trusted != null -> {
                lastTrusted = trusted
                cancelLeave()
                watchPlace(false)
                notice("Home on $trusted. Switches when you leave.")
                if (presence != Presence.HOME) comeHome(trusted)
            }

            !wifiOn -> {
                // You switched Wi-Fi off. That isn't leaving; use the place instead (if there is one).
                cancelLeave()
                if (presence == Presence.HOME) {
                    val usePlace = s.locationEnabled && s.hasPlace
                    watchPlace(usePlace)
                    notice(
                        when {
                            !usePlace -> "Wi-Fi is off. Set a place to notice you leaving."
                            placeFailed -> "Wi-Fi is off and your place can't be watched. Open AutoSwitch to see why."
                            else -> "Wi-Fi is off, so your place tells when you leave."
                        },
                    )
                } else {
                    watchPlace(false)
                    notice("Away. Wi-Fi is off.")
                }
            }

            surelyOffYourWifi(s) -> {
                watchPlace(false)
                when (presence) {
                    Presence.HOME ->
                        if (s.wifiLeaveEnabled) scheduleLeave(s.leaveDelaySec)
                        else notice("Off your Wi-Fi. \"Leaving my Wi-Fi\" is turned off.")
                    Presence.UNKNOWN -> {
                        Store.setPresence(Presence.AWAY, "Not on your Wi-Fi")
                        notice("Away. Waiting for your Wi-Fi.")
                    }
                    Presence.AWAY -> notice("Away. Waiting for your Wi-Fi.")
                }
            }

            else -> notice("Can't read the Wi-Fi name. Is the helper or Shizuku running?")
        }
    }

    private fun watchPlace(on: Boolean) {
        if (placeWatched == on) return
        placeWatched = on
        placeFailed = false
        val ctx = this
        scope.launch {
            if (!on) {
                Geo.remove(ctx)
                return@launch
            }
            if (!Perms.locationOn(ctx)) {
                val r = Actions.run(ctx, mapOf(Toggle.LOCATION to Mode.ON))
                if (r.any { !it.ok }) {
                    placeFailed = true
                    Store.log("Can't watch your place", "Location is off. ${Actions.summarize(r)}.", ok = false)
                    poke() // to say so in the notification
                    return@launch
                }
                Store.log("Wi-Fi is off: turned Location on", "So AutoSwitch can notice you leaving your place.")
            } else {
                Store.log("Wi-Fi is off: watching your place", "Turning Wi-Fi off doesn't count as leaving.")
            }
            val problem = Geo.add(ctx, Store.settings.value) ?: return@launch
            placeFailed = true
            Store.log("Couldn't watch your place", problem, ok = false)
            poke() // to say so in the notification
        }
    }

    private var returnJob: Job? = null

    private fun comeHome(ssid: String) {
        if (returnJob?.isActive == true) return
        // The screen is often off when you get home. A short wake lock lets the switching finish.
        holdWakeLock(30_000L)
        returnJob = scope.launch {
            try {
                Engine.onReturn(this@WatcherService, ssid)
            } finally {
                if (leaveJob?.isActive != true) releaseWakeLock()
            }
        }
    }

    private fun scheduleLeave(delaySec: Int) {
        if (leaveJob?.isActive == true) return
        val name = lastTrusted ?: Store.state.value.detail.ifBlank { "your Wi-Fi" }
        notice("Left $name. Switching in ${delaySec}s unless it reconnects.")
        // A short wake lock so the countdown isn't stretched by deep sleep. Released as soon as it's done.
        holdWakeLock(delaySec * 1_000L + 20_000L)
        leaveJob = scope.launch {
            delay(delaySec * 1_000L)
            val s = Store.settings.value
            // Still off your Wi-Fi, and Wi-Fi wasn't simply switched off in the meantime?
            if (s.needsWatcher && s.wifiLeaveEnabled && WifiHelper.wifiEnabled(this@WatcherService) &&
                trustedNow(s) == null && surelyOffYourWifi(s)
            ) {
                Engine.onLeave(this@WatcherService, "Left $name")
            }
            releaseWakeLock()
            scheduleEvaluate()
        }
    }

    private fun cancelLeave() {
        if (leaveJob?.isActive == true) leaveJob?.cancel()
        leaveJob = null
        if (returnJob?.isActive != true) releaseWakeLock()
    }

    private fun holdWakeLock(ms: Long) {
        val wl = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoSwitch:switching").also {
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
        stopWatchingAdb()
        main.removeCallbacks(evaluateRunnable)
        callback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        callback = null
        if (wifiStateRegistered) runCatching { unregisterReceiver(wifiStateReceiver) }
        wifiStateRegistered = false
        Store.setWifiOffAtHome(false)
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }
}
