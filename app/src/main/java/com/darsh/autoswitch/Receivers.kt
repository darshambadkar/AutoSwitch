package com.darsh.autoswitch

import android.annotation.SuppressLint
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
import rikka.shizuku.Shizuku

class App : Application() {
    companion object {
        /** The application context, for code that runs outside any component (Shell, Actions). */
        @SuppressLint("StaticFieldLeak") // the Application itself, which lives as long as the process
        lateinit var context: Context
            private set
    }

    override fun onCreate() {
        super.onCreate()
        context = applicationContext
        Store.init(this)
        Notifications.createChannels(this)
        // Shizuku tells us when it starts, so there's no need to keep checking for it.
        // Sticky: it may already have done so before this ran.
        Shizuku.addBinderReceivedListenerSticky { shizukuReady() }
    }

    /** Shizuku started, or now allows AutoSwitch: read hidden Wi-Fi names and do any missed switching. */
    fun shizukuReady() {
        WatcherService.instance?.switcherReady()
        receiverScope.launch { runCatching { Engine.catchUp(this@App) } }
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

/** Google Play services sends this when you leave your place (only watched while Wi-Fi is off at home). */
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
            // Make sure the watcher is running to notice you coming back.
            if (Store.settings.value.needsWatcher) Engine.startWatcher(ctx)
        }
    }
}

/** The device chosen for leaving didn't connect: time for the second or third try. */
class ConnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        work {
            val attempt = LeaveDevice.start(ctx)
            // After answering, the try goes on by itself: it has its own wake lock.
            if (LeaveDevice.fastLine) withTimeoutOrNull(6_000) { attempt?.join() } else attempt?.join()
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
