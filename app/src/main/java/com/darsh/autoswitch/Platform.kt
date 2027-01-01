package com.darsh.autoswitch

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.darsh.autoswitch.ui.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await

object Perms {
    private fun has(ctx: Context, p: String) = runCatching {
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun fineLocation(ctx: Context) = has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)

    fun backgroundLocation(ctx: Context) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        else fineLocation(ctx)

    fun locationOn(ctx: Context) = runCatching {
        LocationManagerCompat.isLocationEnabled(ctx.getSystemService(LocationManager::class.java))
    }.getOrDefault(false)

    fun notifications(ctx: Context) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) has(ctx, Manifest.permission.POST_NOTIFICATIONS)
        else true

    fun batteryUnrestricted(ctx: Context) = runCatching {
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
    }.getOrDefault(false)
}

object Platform {
    /** Whether [t] is on right now, or null if the phone won't say. */
    @SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE is enough for isDataEnabled, and a refusal gives null
    fun isOn(ctx: Context, t: Toggle): Boolean? = runCatching {
        when (t) {
            Toggle.MOBILE_DATA -> {
                val sim = SubscriptionManager.getDefaultDataSubscriptionId()
                if (sim == SubscriptionManager.INVALID_SUBSCRIPTION_ID) null
                else ctx.getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim).isDataEnabled
            }
            Toggle.BLUETOOTH -> Settings.Global.getInt(ctx.contentResolver, Settings.Global.BLUETOOTH_ON) != 0
            Toggle.WIFI -> ctx.applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled
            Toggle.BATTERY_SAVER -> ctx.getSystemService(PowerManager::class.java).isPowerSaveMode
            Toggle.LOCATION -> LocationManagerCompat.isLocationEnabled(ctx.getSystemService(LocationManager::class.java))
        }
    }.getOrNull()

    fun charging(ctx: Context): Boolean =
        (ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
}

/** What Wi-Fi the phone is on right now. [ssids] holds null for a network whose name can't be read. */
data class WifiSnapshot(val ssids: List<String?>) {
    val connected get() = ssids.isNotEmpty()
    val known get() = ssids.filterNotNull()
    val hasUnknown get() = ssids.any { it == null }
}

object WifiHelper {

    fun clean(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == WifiManager.UNKNOWN_SSID || raw == "<unknown ssid>") return null
        return raw.removeSurrounding("\"")
    }

    fun wifiRequest(): NetworkRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    fun wifiEnabled(ctx: Context): Boolean =
        runCatching { ctx.applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled }.getOrDefault(true)

    /** Pulls the connected network names out of `cmd wifi status` (or `dumpsys wifi`) output. */
    fun parseShellStatus(text: String): List<String> {
        val connected = Regex("""(?m)^Wifi is connected to "(.*)"\s*$""").findAll(text).map { it.groupValues[1] }.toList()
        if (connected.isNotEmpty()) return connected.distinct()
        return Regex("""mWifiInfo SSID: "(.*?)", BSSID""").findAll(text).map { it.groupValues[1] }.toList().distinct()
    }

    /**
     * Reads the connected Wi-Fi names through the helper or Shizuku. Unlike the app APIs this works
     * with Location switched off, so AutoSwitch can still recognise your network.
     */
    suspend fun shellSsids(): List<String>? {
        if (!Shell.available()) return null
        val r = Shell.exec(Commands.WIFI_STATUS)
        var names = parseShellStatus(r.out)
        if (names.isEmpty() && !r.out.contains("Wifi is", ignoreCase = true)) {
            names = parseShellStatus(Shell.exec(Commands.WIFI_DUMPSYS).out)
        }
        return names.mapNotNull { clean(it) }
    }

    @Suppress("DEPRECATION")
    fun legacySsid(ctx: Context): String? =
        runCatching { clean(ctx.applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.ssid) }
            .getOrNull()

    fun ssidFrom(caps: NetworkCapabilities?): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return clean((caps?.transportInfo as? WifiInfo)?.ssid)
    }

    /** Takes a short look at the connected Wi-Fi networks and their names. */
    suspend fun snapshot(ctx: Context): WifiSnapshot {
        val cm: ConnectivityManager = ctx.getSystemService(ConnectivityManager::class.java)
            ?: return WifiSnapshot(emptyList())
        val found = LinkedHashMap<Network, String?>()
        val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) { synchronized(found) { found.putIfAbsent(network, null) } }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    synchronized(found) { found[network] = ssidFrom(caps) ?: found[network] }
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { synchronized(found) { found.putIfAbsent(network, null) } }
            }
        }
        try {
            cm.registerNetworkCallback(wifiRequest(), cb, Handler(Looper.getMainLooper()))
            delay(600)
        } catch (_: Throwable) {
        } finally {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        val list = synchronized(found) { found.values.toMutableList() }
        val extra = ArrayList<String>()
        legacySsid(ctx)?.let { extra += it }
        if (list.any { it == null }) shellSsids()?.let { extra += it }
        // Fill unnamed networks with names found the other ways.
        for (name in extra.distinct()) {
            if (name in list) continue
            val i = list.indexOf(null)
            if (i >= 0) list[i] = name else if (list.isEmpty()) list += name
        }
        return WifiSnapshot(list)
    }

    @SuppressLint("MissingPermission")
    fun nearby(ctx: Context): List<String> = runCatching {
        @Suppress("DEPRECATION")
        ctx.applicationContext.getSystemService(WifiManager::class.java).scanResults
            .sortedByDescending { it.level }
            .mapNotNull { clean(it.SSID) }
            .distinct()
    }.getOrDefault(emptyList())
}

/**
 * Geofence around your place, handled by Google Play services' low-power location.
 * Only registered while you're home with Wi-Fi switched off, to notice you leaving, or while sleep
 * time waits for you to come home, to notice you arriving.
 */
object Geo {
    private const val FENCE_ID = "place"

    private fun intent(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 2, Intent(ctx, GeofenceReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
    )

    private const val NEEDS_PERMISSION = "Allow location \"All the time\" for AutoSwitch."

    /** Starts watching your place for you leaving or [arriving]. Returns null if that worked, or else what's wrong. */
    @SuppressLint("MissingPermission")
    suspend fun add(ctx: Context, s: com.darsh.autoswitch.Settings, arriving: Boolean): String? {
        val lat = s.lat ?: return "No place is set."
        val lng = s.lng ?: return "No place is set."
        if (!Perms.fineLocation(ctx) || !Perms.backgroundLocation(ctx)) return NEEDS_PERMISSION
        val fence = Geofence.Builder()
            .setRequestId(FENCE_ID)
            .setCircularRegion(lat, lng, s.radiusM.toFloat())
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(
                if (arriving) Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT
                else Geofence.GEOFENCE_TRANSITION_EXIT,
            )
            // A relaxed 5-minute delivery window lets Play services check location rarely
            // and batch the work with other apps, which is the cheapest setting it offers.
            // Coming home is only watched on nights you're out, and shouldn't take that long.
            .setNotificationResponsiveness(if (arriving) 120_000 else 300_000)
            .build()
        val req = GeofencingRequest.Builder()
            .setInitialTrigger(
                when {
                    // If you're already outside when Wi-Fi goes off, count that as leaving straight away.
                    !arriving -> GeofencingRequest.INITIAL_TRIGGER_EXIT
                    // You've only just left and may still be near: wait until you've been away and come back.
                    Engine.justLeft -> 0
                    else -> GeofencingRequest.INITIAL_TRIGGER_ENTER
                },
            )
            .addGeofence(fence)
            .build()
        return runCatching {
            LocationServices.getGeofencingClient(ctx).addGeofences(req, intent(ctx)).await()
            null
        }.getOrElse { reason(it) }
    }

    /** What to do when Google Play services refuses. */
    private fun reason(e: Throwable) = when ((e as? ApiException)?.statusCode) {
        GeofenceStatusCodes.GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION -> NEEDS_PERMISSION
        GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE ->
            "Turn on Location, and Google Location Accuracy in the phone's location settings."
        CommonStatusCodes.API_NOT_CONNECTED ->
            "This needs Google Play services, which this phone doesn't have or has turned off."
        else -> "Google Play services said: ${e.message ?: e.javaClass.simpleName}"
    }

    suspend fun remove(ctx: Context) {
        runCatching { LocationServices.getGeofencingClient(ctx).removeGeofences(intent(ctx)).await() }
    }

    @SuppressLint("MissingPermission")
    suspend fun currentLocation(ctx: Context): Pair<Double, Double>? = runCatching {
        val client = LocationServices.getFusedLocationProviderClient(ctx)
        val loc = client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token).await()
            ?: client.lastLocation.await()
        loc?.let { it.latitude to it.longitude }
    }.getOrNull()
}

object Notifications {
    const val CH_WATCHER = "watcher"
    const val CH_EVENTS = "events"
    const val CH_HELPER = "helper"
    const val ID_WATCHER = 1
    const val ID_LEAVE = 10
    const val ID_RETURN = 11
    const val ID_PROBLEM = 12
    const val ID_SLEEP = 13
    const val ID_HELPER = 14
    const val ID_UNPLUG = 15

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_WATCHER, "Wi-Fi watcher", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while AutoSwitch waits for you to leave your Wi-Fi. You can hide it."
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_EVENTS, "Switches", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Tells you what AutoSwitch turned on or off."
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_HELPER, "Built-in helper", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Pairing with Wireless debugging, and telling you if the helper can't start."
                setShowBadge(false)
            },
        )
    }

    fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun watcher(ctx: Context, text: String, title: String = "Watching your Wi-Fi") =
        NotificationCompat.Builder(ctx, CH_WATCHER)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(openApp(ctx))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()

    @SuppressLint("MissingPermission")
    fun post(ctx: Context, id: Int, title: String, text: String, action: PendingIntent? = null) {
        if (!Perms.notifications(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(action ?: openApp(ctx))
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(id, n) }
    }

    fun cancel(ctx: Context, id: Int) = NotificationManagerCompat.from(ctx).cancel(id)
}
