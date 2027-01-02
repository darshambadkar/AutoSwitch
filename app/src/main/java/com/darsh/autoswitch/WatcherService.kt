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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs while AutoSwitch is on, except during sleep time. It registers a network callback and a
 * Wi-Fi on/off listener, then sits idle: no polling and no timers, so it uses no CPU until
 * Wi-Fi connects, disconnects or is switched off.
 *
 * - Your Wi-Fi drops while Wi-Fi is still on: wait the chosen delay, check again, then "leave".
 * - Wi-Fi is switched off at home: that is not leaving. Your place (geofence) takes over instead.
 * - One of your networks connects: "back home".
 * - You're out at bedtime: sleep time starts when you're back on your Wi-Fi, or at your place for a minute.
 */
class WatcherService : Service() {

    companion object {
        const val EXTRA_GRACE = "grace"
        const val EXTRA_ARRIVED = "arrived"
        const val DEFAULT_GRACE_MS = 3_000L
        private const val WIFI_ON_GRACE_MS = 15_000L

        /** At your place, how long Wi-Fi gets to connect before sleep time starts without it. */
        private const val ARRIVED_MS = 60_000L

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
    @Volatile private var graceUntil = 0L

    /** Gives Wi-Fi [ms] to connect before not being on it can mean that you're out. */
    fun giveTime(ms: Long) {
        graceUntil = maxOf(graceUntil, SystemClock.elapsedRealtime() + ms)
    }
    private var lastTrusted: String? = null

    /** Wi-Fi is on, but not connected to one of your networks. */
    @Volatile var offYourWifi = false
        private set

    private enum class Place { IGNORE, LEAVING, ARRIVING }

    /** What the place is being watched for (null = not known yet, apply on first look). */
    private var placeWatched: Place? = null

    /** The place can't be watched, e.g. Location couldn't be turned on. Try again once the helper or Shizuku is back. */
    @Volatile private var placeFailed = false
    private val evaluateRunnable = Runnable { evaluate() }

    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, 0) == WifiManager.WIFI_STATE_ENABLED
            // You switched Wi-Fi on at home: give it time to connect before that can count as leaving.
            if (on && !isInitialStickyBroadcast && Store.state.value.presence == Presence.HOME) {
                giveTime(WIFI_ON_GRACE_MS)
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

    private val needed get() = Store.settings.value.needsWatcher && !Store.sleepActive.value
    private var lastStart = 0

    /**
     * Only ends the starts that have arrived here. Stopping one that's still on its way makes Android crash
     * the app, and that one sees for itself in [onStartCommand] whether it's needed.
     */
    private fun stopNow() {
        if (stopSelfResult(lastStart) && instance === this) instance = null
    }

    fun stopIfNotNeeded() = main.post { if (!needed) stopNow() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        goForeground("Starting…")
        if (!needed) {
            stopNow()
            return START_NOT_STICKY
        }
        val grace = intent?.getLongExtra(EXTRA_GRACE, DEFAULT_GRACE_MS) ?: DEFAULT_GRACE_MS
        giveTime(grace)
        if (callback == null) registerCallback()
        if (!wifiStateRegistered) {
            ContextCompat.registerReceiver(
                this, wifiStateReceiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            wifiStateRegistered = true
        }
        if (intent?.getBooleanExtra(EXTRA_ARRIVED, false) == true) arrived()
        scheduleEvaluate()
        return START_STICKY
    }

    /** Look again (settings changed, a receiver fired). [force] re-applies the place watch too. [graceMs]: give Wi-Fi time to connect. */
    fun poke(force: Boolean = false, graceMs: Long = 0L) = main.post {
        if (instance !== this) { // was just stopped
            if (needed) Engine.startWatcher(applicationContext, graceMs.coerceAtLeast(DEFAULT_GRACE_MS))
            return@post
        }
        if (force) placeWatched = null
        if (graceMs > 0) giveTime(graceMs)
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
        if (Sleep.busy) {
            // Decide (or stop) after the bedtime or wake-up switches: without this service Android may freeze the app halfway.
            main.removeCallbacks(evaluateRunnable)
            main.postDelayed(evaluateRunnable, 1_000)
            return
        }
        if (!needed) {
            stopNow()
            return
        }
        val presence = Store.state.value.presence
        val sleepWaits = Store.sleepWaiting.value
        // While sleep time waits for you to come home, your place tells when you do.
        val awayPlace = if (sleepWaits && s.locationEnabled && s.hasPlace) Place.ARRIVING else Place.IGNORE
        val wifiOn = WifiHelper.wifiEnabled(this)
        val trusted = trustedNow(s)
        Store.setWifiOffAtHome(!wifiOn && presence == Presence.HOME && trusted == null)
        offYourWifi = wifiOn && trusted == null && surelyOffYourWifi(s)

        // Home on Wi-Fi: the moment to (re)start the built-in helper, e.g. after a reboot.
        // Does nothing if it's running, isn't set up, or failed in the last few minutes.
        if (networks.isNotEmpty() && (trusted != null || presence == Presence.HOME)) WirelessAdb.autoStart(this)

        // Sleep time is over and you're not home: the away switches are still to do.
        if (presence == Presence.UNKNOWN && Store.state.value.detail == Engine.AFTER_SLEEP && (!wifiOn || offYourWifi)) {
            // It looks again every second while the wake-up switches run, so the time Wi-Fi gets may not be over yet.
            if (SystemClock.elapsedRealtime() < graceUntil) scheduleEvaluate()
            else homeWork { Engine.onLeave(this, Engine.AFTER_SLEEP) }
            return
        }

        when {
            trusted != null -> {
                lastTrusted = trusted
                cancelLeave()
                watchPlace(Place.IGNORE)
                notice("Home on $trusted. Switches when you leave.")
                if (presence != Presence.HOME || sleepWaits) comeHome(trusted)
            }

            !wifiOn -> {
                // You switched Wi-Fi off. That isn't leaving; use the place instead (if there is one).
                cancelLeave()
                if (presence == Presence.HOME && sleepWaits) {
                    // You were home last. Your place can tell if you still are; without one, take that as home.
                    if (awayPlace == Place.ARRIVING && !(placeWatched == awayPlace && placeFailed)) {
                        watchPlace(awayPlace)
                        notice(sleepNotice())
                    } else {
                        startSleep("Sleep time started")
                    }
                } else if (presence == Presence.HOME) {
                    val usePlace = s.locationEnabled && s.hasPlace
                    watchPlace(if (usePlace) Place.LEAVING else Place.IGNORE)
                    notice(
                        when {
                            !usePlace -> "Wi-Fi is off. Set a place to notice you leaving."
                            placeFailed -> "Wi-Fi is off and your place can't be watched. Open AutoSwitch to see why."
                            else -> "Wi-Fi is off, so your place tells when you leave."
                        },
                    )
                } else {
                    watchPlace(awayPlace)
                    notice(if (sleepWaits) sleepNotice() else "Away. Wi-Fi is off.")
                }
            }

            surelyOffYourWifi(s) -> {
                watchPlace(if (presence == Presence.HOME && s.wifiLeaveEnabled) Place.IGNORE else awayPlace)
                when (presence) {
                    Presence.HOME -> when {
                        s.wifiLeaveEnabled -> scheduleLeave(s.leaveDelaySec)
                        sleepWaits -> notice(sleepNotice())
                        else -> notice("Off your Wi-Fi. \"Leaving my Wi-Fi\" is turned off.")
                    }
                    Presence.UNKNOWN -> {
                        Store.setPresence(Presence.AWAY, "Not on your Wi-Fi")
                        notice(if (sleepWaits) sleepNotice() else "Away. Waiting for your Wi-Fi.")
                    }
                    Presence.AWAY -> notice(if (sleepWaits) sleepNotice() else "Away. Waiting for your Wi-Fi.")
                }
            }

            // Connected to a Wi-Fi without a readable name. You were home and nothing says you left.
            sleepWaits && presence == Presence.HOME && leaveJob?.isActive != true -> startSleep("Sleep time started")

            else -> notice("Can't read the Wi-Fi name. Is the helper or Shizuku running?")
        }
    }

    private fun sleepNotice() =
        if (arriveJob?.isActive == true) "At your place. Sleep time starts when Wi-Fi connects, or in a minute."
        else "Sleep time starts when you're home."

    private fun watchPlace(what: Place) {
        if (placeWatched == what) return
        placeWatched = what
        placeFailed = false
        val ctx = this
        scope.launch {
            if (what == Place.IGNORE) {
                Geo.remove(ctx)
                return@launch
            }
            val arriving = what == Place.ARRIVING
            if (!Perms.locationOn(ctx)) {
                // You chose to have Location off while you're out, so only your Wi-Fi tells that you're home.
                if (arriving && Store.settings.value.leaveActions[Toggle.LOCATION] == Mode.OFF) {
                    placeFailed = true
                    poke()
                    return@launch
                }
                val r = Actions.run(ctx, mapOf(Toggle.LOCATION to Mode.ON))
                if (r.any { !it.ok }) {
                    placeFailed = true
                    Store.log("Can't watch your place", "Location is off. ${Actions.summarize(r)}.", ok = false)
                    poke() // to say so in the notification
                    return@launch
                }
                if (arriving) Store.log("Out during sleep time: turned Location on", "So AutoSwitch can notice you reaching your place.")
                else Store.log("Wi-Fi is off: turned Location on", "So AutoSwitch can notice you leaving your place.")
            } else if (!arriving) {
                Store.log("Wi-Fi is off: watching your place", "Turning Wi-Fi off doesn't count as leaving.")
            }
            val problem = Geo.add(ctx, Store.settings.value, arriving) ?: return@launch
            placeFailed = true
            Store.log("Couldn't watch your place", problem, ok = false)
            poke() // to say so in the notification
        }
    }

    private var returnJob: Job? = null

    /** Something changed while coming home was still being handled. */
    private var returnAgain = false

    private fun comeHome(ssid: String) = homeWork { Engine.onReturn(this, ssid) }

    private fun startSleep(title: String) = homeWork { Engine.startSleep(this, title) }

    private fun homeWork(block: suspend () -> Unit) {
        if (returnJob?.isCompleted == false) {
            returnAgain = true
            return
        }
        // The screen is often off when you get home. A wake lock lets the switching finish, and is released
        // as soon as it has. It can take a while if the helper has to be started first.
        holdWakeLock(120_000L)
        returnJob = scope.launch {
            // Starting sleep time stops this watcher, and that mustn't cut the switching short.
            withContext(NonCancellable) { block() }
        }.also { job ->
            job.invokeOnCompletion {
                releaseWakeLock()
                if (instance === this && returnAgain) scheduleEvaluate()
                returnAgain = false
            }
        }
    }

    private var arriveJob: Job? = null

    /** Sleep time was waiting and you're at your place. Wi-Fi may not reach you yet, so give it a minute to connect. */
    fun arrived() = main.post {
        if (!Store.sleepWaiting.value || arriveJob?.isActive == true) return@post
        holdWakeLock(ARRIVED_MS + 30_000L)
        arriveJob = scope.launch {
            delay(ARRIVED_MS)
            startSleep("At your place, sleep time started")
        }.also { job -> job.invokeOnCompletion { releaseWakeLock() } }
        scheduleEvaluate()
    }

    /** You left your place again within that minute, so you were only passing by. */
    fun passedBy() = main.post {
        arriveJob?.cancel()
        scheduleEvaluate()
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
            scheduleEvaluate()
        }.also { job -> job.invokeOnCompletion { releaseWakeLock() } }
    }

    private fun cancelLeave() {
        leaveJob?.cancel()
        leaveJob = null
        releaseWakeLock()
    }

    private fun holdWakeLock(ms: Long) {
        val wl = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoSwitch:switching").also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
        wl.acquire(ms)
    }

    /** Lets the phone sleep again, unless something else here still needs it awake. */
    private fun releaseWakeLock() {
        if (listOf(leaveJob, returnJob, arriveJob).any { it?.isCompleted == false }) return
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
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
