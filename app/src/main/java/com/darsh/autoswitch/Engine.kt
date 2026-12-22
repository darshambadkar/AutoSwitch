package com.darsh.autoswitch

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The small state machine: HOME (on one of your networks) and AWAY. */
object Engine {
    private val mutex = Mutex()

    /** Where you were when nothing could switch, so it can be done once the helper is back. */
    private var missed: Presence? = null

    /** You connected to one of your Wi-Fi networks. */
    suspend fun onReturn(ctx: Context, ssid: String) {
        mutex.withLock {
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value) return
            val prev = Store.state.value.presence
            Store.setPresence(Presence.HOME, ssid)
            if (prev != Presence.HOME) {
                val results = Actions.run(s.returnActions)
                missed = Presence.HOME.takeIf { results.any(ActionResult::notReady) }
                report(ctx, s, "Back on $ssid", results, Notifications.ID_RETURN)
                Notifications.cancel(ctx, Notifications.ID_LEAVE)
            }
            if (s.needsWatcher) startWatcher(ctx)
        }
    }

    /** You left your Wi-Fi or your place. */
    suspend fun onLeave(ctx: Context, reason: String) {
        mutex.withLock {
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value) return
            if (Store.state.value.presence == Presence.AWAY) return
            Store.setPresence(Presence.AWAY, reason)
            // You've left, so the place no longer matters until you're back on your Wi-Fi.
            // Dropping the geofence means Play services does no location work for us while away.
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
            val results = Actions.run(s.leaveActions)
            missed = Presence.AWAY.takeIf { results.any(ActionResult::notReady) }
            report(ctx, s, reason, results, Notifications.ID_LEAVE)
            Notifications.cancel(ctx, Notifications.ID_RETURN)
            WatcherService.instance?.poke()
        }
    }

    /** The helper just came up: does the switching that was missed, unless you've come or gone since. */
    suspend fun catchUp(ctx: Context) {
        mutex.withLock {
            val where = missed ?: return
            missed = null
            val s = Store.settings.value
            if (!s.enabled || Store.sleepActive.value || Store.state.value.presence != where) return
            Notifications.cancel(ctx, Notifications.ID_PROBLEM)
            if (where == Presence.HOME) {
                report(ctx, s, "Switched for being home", Actions.run(s.returnActions), Notifications.ID_RETURN)
            } else {
                report(ctx, s, "Switched for being away", Actions.run(s.leaveActions), Notifications.ID_LEAVE)
            }
        }
    }

    fun report(ctx: Context, s: Settings, title: String, results: List<ActionResult>, id: Int) {
        val ok = results.all { it.ok }
        val text = Actions.summarize(results)
        Store.log(title, text, ok)
        if (!ok) {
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
        if (!s.enabled || Store.sleepActive.value) {
            // Off or asleep: nothing is registered, so nothing can wake AutoSwitch except its one alarm.
            Geo.remove(ctx)
            Store.setWifiOffAtHome(false)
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
            !snap.hasUnknown -> onLeave(ctx, "Away from your Wi-Fi after sleep time")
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
