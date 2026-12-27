package com.darsh.autoswitch

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The small state machine: HOME (on one of your networks) and AWAY. */
object Engine {
    private val mutex = Mutex()

    /** You connected to one of your Wi-Fi networks. */
    suspend fun onReturn(ctx: Context, ssid: String) {
        mutex.withLock {
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value) return
            LeaveDevice.cancel(ctx)
            val prev = Store.state.value.presence
            Store.setPresence(Presence.HOME, ssid)
            if (prev != Presence.HOME) {
                val results = Actions.run(ctx, s.returnActions)
                remember(Missed.HOME, results)
                report(ctx, s, "Back on $ssid", results, Notifications.ID_RETURN)
                Notifications.cancel(ctx, Notifications.ID_LEAVE)
            }
            if (s.needsWatcher) startWatcher(ctx)
        }
    }

    /** You left your Wi-Fi or your place. [justNow] is false if you were already away when sleep time ended. */
    suspend fun onLeave(ctx: Context, reason: String, justNow: Boolean = true) {
        mutex.withLock {
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value) return
            if (Store.state.value.presence == Presence.AWAY) return
            Store.setPresence(Presence.AWAY, reason)
            // You've left, so the place no longer matters until you're back on your Wi-Fi.
            // Dropping the geofence means Play services does no location work for us while away.
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
            val results = Actions.run(ctx, s.effectiveLeaveActions)
            remember(Missed.AWAY, results)
            report(ctx, s, reason, results, Notifications.ID_LEAVE)
            // If nothing was there to do the switching, catchUp connects the device too.
            Store.connectTry = if (justNow && s.leaveDevice != null) 1 else 0
            if (results.none(ActionResult::notReady)) LeaveDevice.start(ctx)
            Notifications.cancel(ctx, Notifications.ID_RETURN)
            WatcherService.instance?.poke()
        }
    }

    /** Notes switching that couldn't happen, for [catchUp]. Newer switching replaces what was noted before. */
    fun remember(what: Missed, results: List<ActionResult>) {
        // Coming or going right after sleep time doesn't undo the wake-up switches still to do.
        val keep = when (what) {
            Missed.HOME, Missed.AWAY -> Store.missed intersect setOf(Missed.WAKE, Missed.UNPLUG)
            Missed.UNPLUG -> Store.missed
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
                if (Missed.BEDTIME in missed) actions = actions + s.sleepActions.filterValues { it != Mode.SKIP }
            } else {
                if (Missed.WAKE in missed) actions = actions + s.effectiveWakeActions.filterValues { it != Mode.SKIP }
                if (Missed.HOME in missed && presence == Presence.HOME) actions = actions + s.returnActions.filterValues { it != Mode.SKIP }
                if (Missed.AWAY in missed && presence == Presence.AWAY) actions = actions + s.effectiveLeaveActions.filterValues { it != Mode.SKIP }
            }
            val results = Actions.run(ctx, actions)
            if (results.isEmpty()) return
            if (results.any(ActionResult::notReady)) Store.setMissed(missed) // it stopped again: next time
            Notifications.cancel(ctx, Notifications.ID_PROBLEM)
            report(ctx, s, "Caught up on missed switching", results, Notifications.ID_RETURN)
            if (Missed.AWAY in missed && results.none(ActionResult::notReady)) LeaveDevice.start(ctx)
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
        // Start or end sleep time if the clock says so, and set the alarm for the next change.
        val woke = Sleep.sync(ctx)
        val s = Store.settings.value
        if (!s.enabled) {
            Store.setMissed(emptySet())
            UnplugService.cancel(ctx)
        } else if (Store.saverWaiting) {
            UnplugService.start(ctx) // e.g. after a restart
        }
        if (!s.enabled || Store.sleepActive.value) {
            // Off or asleep: nothing is registered, so nothing can wake AutoSwitch except its one alarm.
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
            LeaveDevice.cancel(ctx)
            stopWatcher(ctx)
            return
        }

        if (woke) resumeAfterSleep(ctx, s)

        if (fromUi && Store.state.value.presence == Presence.UNKNOWN && s.ssids.isNotEmpty()) {
            val snap = WifiHelper.snapshot(ctx)
            val trusted = snap.known.firstOrNull { s.isTrusted(it) }
            when {
                trusted != null -> Store.setPresence(Presence.HOME, trusted)
                !snap.hasUnknown -> Store.setPresence(Presence.AWAY, "Not on your Wi-Fi")
            }
        }

        // The place is only watched while you're home with Wi-Fi off; the watcher decides that.
        val away = Store.state.value.presence == Presence.AWAY
        if (!s.locationEnabled || !s.hasPlace || away) {
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
        }

        if (s.needsWatcher) {
            startWatcher(ctx, if (bootGraceMs > 0) bootGraceMs else WatcherService.DEFAULT_GRACE_MS)
            WatcherService.instance?.poke(force = true)
        } else {
            stopWatcher(ctx)
        }
    }

    /** After sleep time, work out where you are and apply the matching home or away switches. */
    private suspend fun resumeAfterSleep(ctx: Context, s: Settings) {
        Store.setPresence(Presence.UNKNOWN, "")
        if (s.ssids.isEmpty()) return
        var snap = WifiHelper.snapshot(ctx)
        if (!snap.connected && s.effectiveWakeActions[Toggle.WIFI] == Mode.ON) {
            // Wi-Fi was just switched back on: give it up to 20 s to reconnect.
            repeat(10) {
                if (snap.connected) return@repeat
                delay(2_000)
                snap = WifiHelper.snapshot(ctx)
            }
        }
        val trusted = snap.known.firstOrNull { s.isTrusted(it) }
        when {
            trusted != null -> onReturn(ctx, trusted)
            !snap.hasUnknown -> onLeave(ctx, "Away from your Wi-Fi after sleep time", justNow = false)
            // Connected, but the name is hidden: wait for the next Wi-Fi event to decide.
        }
    }

    fun startWatcher(ctx: Context, graceMs: Long = WatcherService.DEFAULT_GRACE_MS) {
        if (Store.sleepActive.value) return
        WatcherService.instance?.let {
            it.poke()
            return
        }
        val intent = Intent(ctx, WatcherService::class.java).putExtra(WatcherService.EXTRA_GRACE, graceMs)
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

    fun stopWatcher(ctx: Context) {
        ctx.stopService(Intent(ctx, WatcherService::class.java))
    }
}
