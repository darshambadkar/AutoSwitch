package com.darsh.autoswitch

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The small state machine: HOME (on one of your networks) and AWAY. */
object Engine {
    private val mutex = Mutex()

    /** You connected to one of your Wi-Fi networks. */
    suspend fun onReturn(ctx: Context, ssid: String) {
        mutex.withLock {
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value) return
            val prev = Store.state.value.presence
            Store.setPresence(Presence.HOME, ssid)
            if (Store.sleepWaiting.value) {
                val started =
                    if (prev == Presence.HOME) Sleep.start(ctx, "Sleep time started")
                    else Sleep.start(ctx, "Back on $ssid, sleep time started", s.returnActions)
                if (started) {
                    Notifications.cancel(ctx, Notifications.ID_LEAVE)
                    unregister(ctx)
                    return
                }
            }
            if (prev != Presence.HOME) {
                val results = Actions.run(ctx, s.returnActions)
                remember(Missed.HOME, results)
                report(ctx, s, "Back on $ssid", results, Notifications.ID_RETURN)
                Notifications.cancel(ctx, Notifications.ID_LEAVE)
            }
            if (s.needsWatcher) startWatcher(ctx)
        }
    }

    /** You're home without your Wi-Fi, e.g. it's switched off. Starts sleep time if that was waiting for you. */
    suspend fun startSleep(ctx: Context, title: String) {
        mutex.withLock {
            if (!Sleep.start(ctx, title)) return
            Notifications.cancel(ctx, Notifications.ID_LEAVE)
            unregister(ctx)
        }
    }

    @Volatile private var leftAt = 0L

    /** You left a short while ago, so you may still be near your place without being on your way home. */
    val justLeft get() = leftAt != 0L && SystemClock.elapsedRealtime() - leftAt < 15 * 60_000L

    /** You left your Wi-Fi or your place. */
    suspend fun onLeave(ctx: Context, reason: String) {
        mutex.withLock {
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value) return
            if (Store.state.value.presence == Presence.AWAY) return
            Store.setPresence(Presence.AWAY, reason)
            leftAt = SystemClock.elapsedRealtime()
            // You've left, so the place no longer matters until you're back on your Wi-Fi.
            // Dropping the geofence means Play services does no location work for us while away.
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
            val results = Actions.run(ctx, s.leaveActions)
            remember(Missed.AWAY, results)
            report(ctx, s, reason, results, Notifications.ID_LEAVE)
            Notifications.cancel(ctx, Notifications.ID_RETURN)
            // Only when sleep time waits for you is the place watched again, to notice you coming home.
            WatcherService.instance?.poke(force = Store.sleepWaiting.value)
        }
    }

    /** Notes switching that couldn't happen, for [catchUp]. Newer switching replaces what was noted before. */
    fun remember(what: Missed, results: List<ActionResult>) {
        // Coming or going right after sleep time doesn't undo the wake-up switches still to do.
        val keep = when (what) {
            Missed.HOME, Missed.AWAY -> Store.missed intersect setOf(Missed.WAKE, Missed.UNPLUG)
            Missed.UNPLUG -> Store.missed
            // Came home during sleep time: both are still to do.
            Missed.BEDTIME -> if (results.any(ActionResult::notReady)) Store.missed intersect setOf(Missed.HOME) else emptySet()
            else -> emptySet()
        }
        Store.setMissed(if (results.any(ActionResult::notReady)) keep + what else keep)
        if (results.none(ActionResult::notReady)) laterTries = 0
    }

    /** The helper or Shizuku is back: does the switching that was missed, unless you've come or gone since. */
    suspend fun catchUp(ctx: Context) {
        mutex.withLock {
            val missed = Store.missed
            if (missed.isEmpty() || Shell.ready(start = false) == null) return
            Store.setMissed(emptySet())
            val s = Store.settings.value
            if (!s.enabled) return
            val presence = Store.state.value.presence
            var actions = if (Missed.UNPLUG in missed) SAVER_ON else emptyMap()
            if (Store.sleepActive.value) {
                if (Missed.HOME in missed && presence == Presence.HOME) actions = actions + s.returnActions.filterValues { it != Mode.SKIP }
                if (Missed.BEDTIME in missed) actions = actions + s.sleepActions.filterValues { it != Mode.SKIP }
            } else {
                if (Missed.WAKE in missed) actions = actions + s.effectiveWakeActions.filterValues { it != Mode.SKIP }
                if (Missed.HOME in missed && presence == Presence.HOME) actions = actions + s.returnActions.filterValues { it != Mode.SKIP }
                if (Missed.AWAY in missed && presence == Presence.AWAY) actions = actions + s.leaveActions.filterValues { it != Mode.SKIP }
            }
            val results = Actions.run(ctx, actions)
            if (results.isEmpty()) return
            if (results.any(ActionResult::notReady)) Store.setMissed(missed) // it stopped again: next time
            Notifications.cancel(ctx, Notifications.ID_PROBLEM)
            report(ctx, s, "Caught up on missed switching", results, Notifications.ID_RETURN)
        }
    }

    private val later = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var laterTries = 0
    @Volatile private var laterJob: Job? = null

    /** Android wasn't ready for some switching: try again in a minute, a few times at most to save battery. */
    fun catchUpSoon(ctx: Context) {
        val app = ctx.applicationContext
        if (laterJob?.isActive == true || laterTries >= 5) return
        laterJob = later.launch {
            delay(60_000)
            laterTries++
            laterJob = null // so that this try can ask for another one
            catchUp(app)
            if (Store.missed.isEmpty()) laterTries = 0
        }
    }

    private val SAVER_ON = mapOf(Toggle.BATTERY_SAVER to Mode.ON)

    /** The charger was unplugged, so Battery Saver can come on now. */
    suspend fun onUnplugged(ctx: Context) {
        mutex.withLock {
            if (!Store.saverWaiting) return
            Store.saverWaiting = false
            val results = Actions.run(ctx, SAVER_ON)
            if (Store.saverWaiting) return // plugged in again already, so it's waiting again
            remember(Missed.UNPLUG, results)
            report(ctx, Store.settings.value, "Charger unplugged", results, Notifications.ID_SLEEP)
        }
    }

    fun report(ctx: Context, s: Settings, title: String, results: List<ActionResult>, id: Int) {
        val ok = results.all { it.ok }
        val text = Actions.summarize(results)
        Store.log(title, text, ok)
        if (results.any(ActionResult::notReady)) {
            Notifications.post(
                ctx, Notifications.ID_PROBLEM, "AutoSwitch couldn't switch ${if (results.any { it.ok }) "everything" else "anything"}",
                "${results.first(ActionResult::notReady).message.replaceFirstChar { it.uppercase() }}. Once that's sorted, it catches up by itself.",
            )
        } else if (!ok) {
            Notifications.post(ctx, Notifications.ID_PROBLEM, "AutoSwitch couldn't switch everything", text)
        } else if (s.notifyOnRun && results.isNotEmpty()) {
            Notifications.post(ctx, id, title, text)
        }
    }

    /**
     * Brings the listeners in line with the settings. Cheap and safe to call again.
     * [fromUi] means the app is open, so we may also work out where you are right now.
     */
    suspend fun arm(ctx: Context, fromUi: Boolean, bootGraceMs: Long = 0L) {
        if (fromUi) lookWhereYouAre(ctx) // first, because sleep time only starts when you're home
        // Start or end sleep time if the clock says so, and set the alarm for the next change.
        val woke = Sleep.sync(ctx, unsure = bootGraceMs > 0)
        val s = Store.settings.value
        if (!s.enabled) {
            Store.setMissed(emptySet())
            UnplugService.cancel()
        } else if (Store.saverWaiting) {
            UnplugService.start(ctx) // e.g. after a restart
        }
        if (!s.enabled || Store.sleepActive.value) {
            unregister(ctx)
            return
        }

        // The place is only watched while you're home with Wi-Fi off, or out during sleep time; the watcher decides that.
        val away = Store.state.value.presence == Presence.AWAY && !Store.sleepWaiting.value
        if (!s.locationEnabled || !s.hasPlace || away) {
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
        }

        if (s.needsWatcher) {
            val grace = when {
                bootGraceMs > 0 -> bootGraceMs
                woke -> graceAfterSleep(s)
                else -> WatcherService.DEFAULT_GRACE_MS
            }
            startWatcher(ctx, grace)
            WatcherService.instance?.poke(force = true, graceMs = if (woke) grace else 0L)
        } else {
            stopWatcher()
        }
        if (woke) resumeAfterSleep(ctx, s)
    }

    /** Off or asleep: nothing stays registered, so nothing can wake AutoSwitch except its one alarm. */
    private suspend fun unregister(ctx: Context) {
        Geo.remove(ctx)
        Store.setWifiOffAtHome(false)
        stopWatcher()
    }

    /** The app is open and it isn't known yet whether you're home: look right away. */
    private suspend fun lookWhereYouAre(ctx: Context) {
        val s = Store.settings.value
        if (!s.enabled || Store.sleepActive.value || s.ssids.isEmpty()) return
        val now = Store.state.value
        if (now.presence != Presence.UNKNOWN || now.detail == AFTER_SLEEP) return // known, or the watcher is at it
        val snap = WifiHelper.snapshot(ctx)
        val trusted = snap.known.firstOrNull { s.isTrusted(it) }
        when {
            trusted != null -> Store.setPresence(Presence.HOME, trusted)
            !snap.hasUnknown -> Store.setPresence(Presence.AWAY, "Not on your Wi-Fi")
        }
    }

    /** Kept with the unknown presence after sleep time: once it's clear you're not home, the away switches are due. */
    const val AFTER_SLEEP = "Away from your Wi-Fi after sleep time"

    /** The watcher works out where you are after sleep time. If Android didn't let it start, look once here. */
    private suspend fun resumeAfterSleep(ctx: Context, s: Settings) {
        if (s.ssids.isEmpty()) return
        // Stays awake until that's known; the watcher gives Wi-Fi time to reconnect.
        withTimeoutOrNull(AFTER_SLEEP_GRACE_MS + 10_000) { Store.state.first { it.presence != Presence.UNKNOWN } }
        if (WatcherService.instance != null || Store.state.value.presence != Presence.UNKNOWN) return
        val snap = WifiHelper.snapshot(ctx)
        val trusted = snap.known.firstOrNull { s.isTrusted(it) }
        when {
            trusted != null -> onReturn(ctx, trusted)
            !snap.hasUnknown -> onLeave(ctx, AFTER_SLEEP)
            // Connected, but the name is hidden: wait for the next Wi-Fi event to decide.
        }
    }

    /** How long Wi-Fi gets to reconnect when sleep time ends and switches it back on. */
    private const val AFTER_SLEEP_GRACE_MS = 20_000L

    fun graceAfterSleep(s: Settings) =
        if (s.effectiveWakeActions[Toggle.WIFI] == Mode.ON) AFTER_SLEEP_GRACE_MS else WatcherService.DEFAULT_GRACE_MS

    /** [arrived]: you just got to your place. */
    fun startWatcher(ctx: Context, graceMs: Long = WatcherService.DEFAULT_GRACE_MS, arrived: Boolean = false) {
        if (Store.sleepActive.value) return
        WatcherService.instance?.let {
            if (arrived) it.arrived() else it.poke()
            return
        }
        val intent = Intent(ctx, WatcherService::class.java)
            .putExtra(WatcherService.EXTRA_GRACE, graceMs)
            .putExtra(WatcherService.EXTRA_ARRIVED, arrived)
        try {
            ContextCompat.startForegroundService(ctx, intent)
            Notifications.cancel(ctx, Notifications.ID_PROBLEM)
        } catch (t: Throwable) {
            // Android 12+ blocks starting it from the background unless battery use is "Unrestricted".
            val tap = PendingIntent.getForegroundService(
                ctx, 3, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            Store.log(
                "Couldn't start the Wi-Fi watcher",
                "Set AutoSwitch's battery use to Unrestricted so Android lets it start in the background.",
                ok = false,
            )
            Notifications.post(
                ctx, Notifications.ID_PROBLEM, "Tap to keep watching your Wi-Fi",
                "Android blocked AutoSwitch from starting in the background. " +
                    "Set its battery use to Unrestricted to stop this happening.",
                tap,
            )
        }
    }

    fun stopWatcher() {
        WatcherService.instance?.stopIfNotNeeded()
    }
}
