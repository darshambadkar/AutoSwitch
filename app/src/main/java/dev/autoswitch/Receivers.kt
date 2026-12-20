package dev.autoswitch

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Notifications.createChannels(this)
    }
}

private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** Keeps the process alive just long enough to finish [block], then lets it sleep again. */
private fun BroadcastReceiver.work(block: suspend () -> Unit) {
    val pending = goAsync()
    receiverScope.launch {
        try {
            withTimeoutOrNull(50_000) { block() }
        } catch (t: Throwable) {
            Store.log("Something went wrong", t.message ?: t.javaClass.simpleName, ok = false)
        } finally {
            pending.finish()
        }
    }
}

/** Android sends this when any Wi-Fi network connects, even if AutoSwitch isn't running. */
class WifiReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val s = Store.settings.value
        if (!s.enabled || s.ssids.isEmpty() || Store.sleepActive.value) return
        work {
            val snap = WifiHelper.snapshot(ctx)
            val trusted = snap.known.firstOrNull { s.isTrusted(it) }
            when {
                trusted != null -> Engine.onReturn(ctx, trusted)
                snap.hasUnknown && !Perms.locationOn(ctx) ->
                    Store.log("Connected to Wi-Fi, but couldn't read its name", "Turn Location on so AutoSwitch can tell which network it is.", ok = false)
                snap.hasUnknown && !Perms.backgroundLocation(ctx) ->
                    Store.log("Connected to Wi-Fi, but couldn't read its name", "Allow location \"All the time\" for AutoSwitch.", ok = false)
            }
        }
    }
}

/** Google Play services sends this when you leave your place. */
class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            if (event.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) {
                Store.log("Place tracking paused", "Location was turned off. Open AutoSwitch after turning it back on.", ok = false)
            }
            return
        }
        if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_EXIT) return
        val s = Store.settings.value
        if (!s.enabled || !s.locationEnabled || Store.sleepActive.value) return
        work {
            // Location can drift indoors. If you're still on your Wi-Fi you haven't really left.
            val snap = WifiHelper.snapshot(ctx)
            val stillOn = snap.known.firstOrNull { s.isTrusted(it) }
            if (stillOn != null) {
                Store.log("Left the place, but still on $stillOn", "Ignored, since you're still connected.")
            } else {
                Engine.onLeave(ctx, "Left your place")
            }
        }
    }
}

/** The one alarm AutoSwitch keeps: the start or end of sleep time. */
class SleepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        work { Engine.arm(ctx, fromUi = false) }
    }
}

/** Listeners and alarms don't survive a reboot or an app update, and a clock or
 *  time-zone change moves sleep time, so set everything up again. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        if (!Store.settings.value.enabled) return
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
        work {
            // After a reboot, Wi-Fi takes a while to reconnect. Don't mistake that for leaving.
            Engine.arm(ctx, fromUi = false, bootGraceMs = if (boot) 90_000L else 0L)
        }
    }
}
