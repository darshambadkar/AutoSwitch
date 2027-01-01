package com.darsh.autoswitch

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android refuses to turn Battery Saver on while charging, and doesn't do it afterwards either.
 * So this waits for the charger to be unplugged, turns it on and stops. It only ever runs on
 * charger power, and just listens, so it costs no battery.
 */
class UnplugService : Service() {

    companion object {
        /** Turn Battery Saver on as soon as the charger is unplugged. */
        fun await(ctx: Context) {
            Store.saverWaiting = true
            start(ctx)
        }

        fun start(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, UnplugService::class.java)) }
                .onFailure {
                    Store.log(
                        "Can't wait for the charger",
                        "Set AutoSwitch's battery use to Unrestricted so Battery saver can turn on when you unplug.",
                        ok = false,
                    )
                }
        }

        /** Battery Saver was switched some other way since, or AutoSwitch was turned off. */
        fun cancel() {
            if (!Store.saverWaiting) return
            Store.saverWaiting = false
            instance?.stopIfDone()
        }

        @Volatile private var instance: UnplugService? = null
    }

    @Volatile private var lastStart = 0

    /** A start that's still on its way sees for itself that it isn't needed. Stopping that one too makes Android crash the app. */
    private fun stopIfDone() {
        if (!Store.saverWaiting) stopSelf(lastStart)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var registered = false
    private var job: Job? = null

    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = turnOn()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(
            this, Notifications.ID_UNPLUG,
            Notifications.watcher(this, "Battery saver turns on when you unplug.", title = "Waiting for the charger"), type,
        )
        if (!Store.saverWaiting) {
            stopIfDone()
            return START_NOT_STICKY
        }
        if (!registered) {
            ContextCompat.registerReceiver(
                this, unplugged, IntentFilter(Intent.ACTION_POWER_DISCONNECTED), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
        }
        // It may have been unplugged before we were listening.
        if (!Platform.charging(this)) turnOn()
        return START_STICKY
    }

    private fun turnOn() {
        if (job?.isActive == true) return
        // The screen may be off. A short wake lock lets the switching finish.
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoSwitch:unplugged")
        wl.setReferenceCounted(false)
        wl.acquire(40_000L)
        job = scope.launch {
            try {
                Engine.onUnplugged(applicationContext)
            } finally {
                wl.release()
                stopIfDone()
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        if (registered) runCatching { unregisterReceiver(unplugged) }
        registered = false
        scope.cancel()
        super.onDestroy()
    }
}
