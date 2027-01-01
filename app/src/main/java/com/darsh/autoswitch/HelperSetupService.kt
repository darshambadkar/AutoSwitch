package com.darsh.autoswitch

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job

/**
 * A short foreground service that keeps AutoSwitch running while it pairs with Wireless debugging
 * or starts the helper. That takes up to a minute, usually while you're in Settings, and without it
 * Android may freeze or stop AutoSwitch halfway. Shizuku pairs the same way. It stops itself as
 * soon as the work is done.
 */
class HelperSetupService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var jobs = 0
    private var keepNotification = false
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val code = intent?.getStringExtra(EXTRA_CODE)
        val n = WirelessAdb.progress(this, if (code != null) "Pairing…" else "Starting the helper…")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0
        runCatching { ServiceCompat.startForeground(this, Notifications.ID_HELPER, n, type) }
        WirelessAdb.inService = true
        jobs++
        if (code != null) keepNotification = true
        val job = if (code != null) WirelessAdb.pairAsync(this, code) else WirelessAdb.startFromUi(this)
        job.invokeOnCompletion { main.post(::jobDone) }
        return START_NOT_STICKY
    }

    private fun jobDone() {
        if (--jobs > 0) return
        finish()
    }

    private fun finish() {
        WirelessAdb.inService = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Pairing ends with "ready" or "try again" (with the code box): show that one, now on its own.
        if (keepNotification) WirelessAdb.postHeld(this) else WirelessAdb.dropHeld()
        stopSelf(lastStart) // not one that's still on its way: that makes Android crash the app
    }

    /** Android 14+ gives a short service about 3 minutes. Pairing and starting take far less. */
    override fun onTimeout(startId: Int) {
        finish()
        stopSelf()
    }

    override fun onDestroy() {
        WirelessAdb.inService = false
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_CODE = "code"

        /** Pairs with [code] and starts the helper, kept alive by the service. */
        fun pair(ctx: Context, code: String) = begin(ctx, code) { WirelessAdb.pairAsync(ctx, code) }

        /** Starts the helper, kept alive by the service. */
        fun start(ctx: Context) = begin(ctx, null) { WirelessAdb.startFromUi(ctx) }

        // Starting it is allowed from the app's screen and from a tap on its notification. If Android
        // refuses anyway, do the work without it.
        private fun begin(ctx: Context, code: String?, without: () -> Job) {
            val i = Intent(ctx, HelperSetupService::class.java)
            if (code != null) i.putExtra(EXTRA_CODE, code)
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (_: Exception) {
                without()
            }
        }
    }
}
