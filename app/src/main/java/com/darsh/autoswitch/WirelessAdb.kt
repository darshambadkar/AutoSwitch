package com.darsh.autoswitch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import com.darsh.autoswitch.helper.Wire
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.asn1.x500.X500Name
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * AutoSwitch's own Wireless debugging (ADB) client, used the way Shizuku uses it:
 *
 *  1. Pair once with the phone's own Wireless debugging (6-digit code, typed into a notification).
 *  2. Connect to it on 127.0.0.1 and start the helper ([com.darsh.autoswitch.helper.HelperMain]) as
 *     the shell user. AutoSwitch also grants itself WRITE_SECURE_SETTINGS on the first connection.
 *  3. Disconnect. The helper keeps running, even off Wi-Fi, until the phone restarts.
 *  4. After a restart, on Android 13+ AutoSwitch switches Wireless debugging back on by itself the
 *     next time you're on your Wi-Fi and starts the helper again. On Android 11 and 12 Android
 *     doesn't allow that, so AutoSwitch asks you to turn Wireless debugging on.
 */
object WirelessAdb {
    enum class Phase { IDLE, WAITING, PAIRING, STARTING, READY, FAILED }
    data class Status(val phase: Phase = Phase.IDLE, val msg: String = "")

    private val _status = MutableStateFlow(Status())
    val status = _status.asStateFlow()

    /** Wireless debugging arrived in Android 11. */
    val supported get() = Build.VERSION.SDK_INT >= 30

    /** Android 13+ lets an app holding WRITE_SECURE_SETTINGS switch Wireless debugging on itself (r.android.com/2128832). */
    private val canSwitchOnItself get() = Build.VERSION.SDK_INT >= 33

    class NoWifiError : Exception("Connect to Wi-Fi first. Wireless debugging only works on Wi-Fi.")
    class SetupError(msg: String) : Exception(msg)

    const val KEY_CODE = "code"
    private const val HOST = "127.0.0.1" // adbd listens on every interface, so this works whatever the Wi-Fi address
    private const val ADB_WIFI = "adb_wifi_enabled"
    private const val ADB_TIMEOUT = "adb_allowed_connection_time"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var inFlight: Deferred<Boolean>? = null
    @Volatile private var lastAutoFail = 0L

    // ---------------------------------------------------------------- identity

    /** The RSA key the phone remembers after pairing. Kept in no-backup storage, so it never leaves the phone. */
    private class Manager(ctx: Context) : AbsAdbConnectionManager() {
        private val pk: PrivateKey
        private val crt: Certificate

        init {
            setApi(Build.VERSION.SDK_INT)
            setTimeout(10, TimeUnit.SECONDS)
            val dir = File(ctx.noBackupFilesDir, "adb").apply { mkdirs() }
            val kf = File(dir, "key")
            val cf = File(dir, "cert")
            if (kf.exists() && cf.exists()) {
                pk = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
                crt = cf.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            } else {
                val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=AutoSwitch")
                val now = System.currentTimeMillis()
                crt = JcaX509CertificateConverter().getCertificate(
                    JcaX509v3CertificateBuilder(
                        name, BigInteger.valueOf(now), Date(now - 86_400_000), Date(now + 3650L * 86_400_000), name, kp.public,
                    ).build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private)),
                )
                pk = kp.private
                kf.writeBytes(pk.encoded)
                cf.writeBytes(crt.encoded)
            }
        }

        override fun getPrivateKey() = pk
        override fun getCertificate() = crt
        override fun getDeviceName() = "AutoSwitch"
    }

    @Volatile private var m: Manager? = null
    private fun mgr(ctx: Context) = m ?: synchronized(this) { m ?: Manager(ctx.applicationContext).also { m = it } }
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("wireless_adb", Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- state of the phone

    fun paired(ctx: Context) = prefs(ctx).getBoolean("paired", false)

    @Suppress("DEPRECATION") // allNetworks: still the simplest way to see a Wi-Fi network behind a VPN
    fun onWifi(ctx: Context): Boolean = ctx.getSystemService(ConnectivityManager::class.java).let { cm ->
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun global(ctx: Context, key: String) =
        runCatching { Settings.Global.getInt(ctx.contentResolver, key, 0) == 1 }.getOrDefault(false)

    fun devOptions(ctx: Context) = global(ctx, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
    fun wirelessOn(ctx: Context) = global(ctx, ADB_WIFI)
    fun canToggle(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /**
     * Same as Shizuku: keep USB debugging on so the ADB daemon (and with it the helper) isn't stopped
     * when Wi-Fi drops and Wireless debugging switches itself off, and stop Android from forgetting
     * the pairing after 7 days without a connection.
     */
    private suspend fun keepAdbAlive(ctx: Context, mg: Manager) {
        val cr = ctx.contentResolver
        if (canToggle(ctx)) {
            runCatching { Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1) }
            runCatching { Settings.Global.putLong(cr, ADB_TIMEOUT, 0L) }
        } else {
            // AutoSwitch wasn't given the permission, but ADB itself may still be allowed to.
            exec(mg, "settings put global ${Settings.Global.ADB_ENABLED} 1; settings put global $ADB_TIMEOUT 0")
        }
    }

    // ---------------------------------------------------------------- talking to adbd

    private suspend fun discover(ctx: Context, type: String, ms: Long): Int? {
        val found = CompletableDeferred<Int>()
        val mdns = AdbMdns(ctx, type) { host, port -> if (host != null && port > 0) found.complete(port) }
        mdns.start()
        return try {
            withTimeoutOrNull(ms) { found.await() }
        } finally {
            runCatching { mdns.stop() }
        }
    }

    private fun tryConnect(mg: Manager, port: Int): Boolean = try {
        mg.connect(HOST, port) || mg.isConnected
    } catch (e: AdbPairingRequiredException) {
        throw e
    } catch (e: Exception) {
        connectError = describe(e)
        false
    }

    /** Why the last connection attempt failed, for the activity log. */
    private var connectError = ""

    /**
     * Connects to adbd: the last known port first, then mDNS, switching Wireless debugging on where
     * Android allows it. Returns true if AutoSwitch switched it on (so it can switch it off again).
     */
    private suspend fun connect(ctx: Context, mg: Manager): Boolean {
        if (mg.isConnected) return false
        val p = prefs(ctx)
        val last = p.getInt("port", 0)
        // Forgotten pairings are handled below, where we know it's really Wireless debugging answering.
        if (last > 0 && runCatching { tryConnect(mg, last) }.getOrDefault(false)) return false
        if (!onWifi(ctx)) throw NoWifiError()
        if (!devOptions(ctx)) throw SetupError("Developer options are off. Turn them on, then try again.")

        val cr = ctx.contentResolver
        val toggle = canSwitchOnItself && canToggle(ctx)
        val wasOn = wirelessOn(ctx)
        if (!wasOn) {
            if (!toggle) throw SetupError("Wireless debugging is off. Turn it on, then try again.")
            runCatching { Settings.Global.putInt(cr, ADB_WIFI, 1) }
        }
        try {
            return findAndConnect(ctx, mg, toggle, wasOn)
        } catch (e: Exception) {
            if (!wasOn) runCatching { Settings.Global.putInt(cr, ADB_WIFI, 0) } // put it back as it was
            throw e
        }
    }

    private suspend fun findAndConnect(ctx: Context, mg: Manager, toggle: Boolean, wasOn: Boolean): Boolean {
        val cr = ctx.contentResolver
        val p = prefs(ctx)
        // The first tries can fail while Wireless debugging is still starting (say, right after the phone
        // restarted), and its port changes each time it's switched on, so look the port up again each time.
        connectError = ""
        for (attempt in 1..3) {
            // Just switched on: Android may ask to allow this network, so give that time.
            var port = discover(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT, if (wasOn || attempt > 1) 15_000 else 30_000)
            if (port == null && toggle && wasOn) {
                // On but silent (Wi-Fi changed, adbd stuck): restart it once.
                runCatching {
                    Settings.Global.putInt(cr, ADB_WIFI, 0)
                    delay(1_500)
                    Settings.Global.putInt(cr, ADB_WIFI, 1)
                }
                port = discover(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT, 15_000)
            }
            if (port == null) break
            val ok = try {
                tryConnect(mg, port)
            } catch (_: AdbPairingRequiredException) {
                p.edit().putBoolean("paired", false).apply()
                throw SetupError("This phone forgot AutoSwitch. Pair it again.")
            }
            if (ok) {
                p.edit().putInt("port", port).apply()
                return !wasOn
            }
            if (attempt < 3) delay(3_000)
        }
        throw SetupError(
            if (connectError.isEmpty()) "Wireless debugging didn't answer. Check it's on and allowed on this Wi-Fi."
            else "Couldn't connect to Wireless debugging ($connectError).",
        )
    }

    /** Runs a shell command over ADB and returns its output. A command adbd never finishes is cut off. */
    private suspend fun exec(mg: Manager, cmd: String, ms: Long = 20_000): String {
        val job = scope.async {
            mg.openStream("exec:$cmd").use { s -> s.openInputStream().bufferedReader().readText() }
        }
        val out = withTimeoutOrNull(ms) { runCatching { job.await() } }
        if (out == null) {
            runCatching { mg.disconnect() }
            throw SetupError("Wireless debugging stopped answering. Try again.")
        }
        return out.getOrElse { throw SetupError("Wireless debugging dropped the connection. Try again.") }
    }

    // ---------------------------------------------------------------- the helper

    /**
     * Makes sure the helper is running, starting it over Wireless debugging if needed.
     * Callers at the same time share one attempt.
     */
    suspend fun start(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val job = synchronized(this) {
            inFlight?.takeIf { it.isActive } ?: scope.async { lock.withLock { doStart(app) } }.also { inFlight = it }
        }
        return job.await()
    }

    private suspend fun doStart(ctx: Context): Boolean {
        val running = Helper.ping(ctx)
        if (running != null && running >= Wire.VERSION) {
            keepWatch(ctx)
            return true
        }
        if (!supported) throw SetupError("The built-in helper needs Android 11 or newer.")
        if (!paired(ctx)) throw SetupError("Pair AutoSwitch with Wireless debugging first.")

        // Keep the phone awake for the few seconds this takes, even with the screen off.
        val wake = ctx.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoSwitch:helper")
            .apply { setReferenceCounted(false); acquire(170_000) }
        val mg = mgr(ctx)
        var switchedOn = false
        var started = false
        try {
            switchedOn = connect(ctx, mg)
            try {
                if (!canToggle(ctx)) {
                    val said = exec(mg, "pm grant ${ctx.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS} 2>&1")
                    if (!canToggle(ctx)) permissionRefused(ctx, said)
                }
                keepAdbAlive(ctx, mg)
                for (attempt in 1..2) {
                    val said = exec(mg, Helper.launchCommand(ctx), 45_000).trim()
                    val pid = Regex("pid=(\\d+) (running|stopped)").find(said)
                    if (pid?.groupValues?.get(2) != "stopped" && waitForHelper(ctx)) {
                        started = true
                        break
                    }
                    // Say why in the activity log, then try once more on another port in case ours is taken.
                    val logged = pid?.groupValues?.get(1)?.toIntOrNull()?.let {
                        runCatching { exec(mg, Helper.logcatCommand(it), 8_000) }.getOrNull()
                    }
                    Store.log(
                        "The helper didn't start",
                        "$said\n${logged.orEmpty()}".lines().filter(String::isNotBlank).joinToString("\n")
                            .ifEmpty { "The start command printed nothing." }.take(1_500),
                        ok = false,
                    )
                    if (attempt == 1) Helper.newPort(ctx)
                }
            } finally {
                runCatching { mg.disconnect() }
            }
            if (!started) throw SetupError("The helper didn't start. See Activity for why, or use Shizuku.")
            keepWatch(ctx)
            return true
        } finally {
            // Leave Wireless debugging as it was. With USB debugging kept on, a running helper doesn't need it.
            if (switchedOn && (!started || global(ctx, Settings.Global.ADB_ENABLED))) {
                runCatching { Settings.Global.putInt(ctx.contentResolver, ADB_WIFI, 0) }
            }
            runCatching { wake.release() }
        }
    }

    /**
     * Some phones (OPPO, realme, OnePlus, Xiaomi) don't let ADB hand out permissions until a switch in
     * Developer options is changed. The helper still works without it, but can't restart by itself.
     */
    private fun permissionRefused(ctx: Context, said: String) {
        val p = prefs(ctx)
        if (p.getBoolean("told_grant", false)) return
        p.edit().putBoolean("told_grant", true).apply()
        Store.log(
            "The helper can't restart by itself yet",
            "Your phone stops ADB from giving permissions. In Developer options turn on \"Disable permission monitoring\" " +
                "(OPPO, realme, OnePlus) or \"USB debugging (Security settings)\" (Xiaomi). Then under How it switches tap Stop helper, then Start. " +
                said.trim().lineSequence().firstOrNull { it.contains("Exception") }.orEmpty().take(200),
            ok = false,
        )
    }

    /** Waits up to 10 seconds for a freshly launched helper to answer AutoSwitch. */
    private suspend fun waitForHelper(ctx: Context): Boolean {
        repeat(40) {
            delay(250)
            if (Helper.ping(ctx) != null) return true
        }
        return false
    }

    /** Whether AutoSwitch may start the helper by itself right now (it isn't running, and you're home on Wi-Fi). */
    fun mayAutoStart(ctx: Context): Boolean =
        supported && paired(ctx) && !stoppedByYou(ctx) && onWifi(ctx) && Store.state.value.presence == Presence.HOME &&
            System.currentTimeMillis() - lastAutoFail > 5 * 60_000

    /** Whether AutoSwitch can start the helper after a restart without you switching anything on. */
    fun restartsItself(ctx: Context) = canSwitchOnItself && canToggle(ctx)

    fun stoppedByYou(ctx: Context) = prefs(ctx).getBoolean("stopped", false)

    /** The Stop button: stays stopped until you tap Start or pair again. */
    suspend fun stopHelper(ctx: Context) {
        prefs(ctx).edit().putBoolean("stopped", true).apply()
        Helper.stop(ctx)
    }

    private fun keepWatch(ctx: Context) = Helper.watch(ctx) { helperGone(ctx) }

    /** When the helper disappeared in the last hour, so a phone that keeps killing it can't make us loop. */
    private val gone = ArrayDeque<Long>()

    /** The helper just died (the phone stopped it, or it crashed). Start it again while you're still home. */
    private fun helperGone(ctx: Context) {
        scope.launch {
            if (Helper.ping(ctx) != null) { // replaced by a newer one
                keepWatch(ctx)
                return@launch
            }
            if (inFlight?.isActive == true || stoppedByYou(ctx) || !paired(ctx)) return@launch
            // Off or asleep: the watcher checks the helper when it starts again.
            if (WatcherService.instance == null) return@launch
            val now = System.currentTimeMillis()
            val tooOften = synchronized(gone) {
                gone.addLast(now)
                gone.removeAll { now - it > 60 * 60_000 }
                gone.size > 3
            }
            when {
                tooOften -> Store.log(
                    "Your phone keeps stopping the helper",
                    "AutoSwitch tries again next time your Wi-Fi connects. Setting AutoSwitch's battery use to Unrestricted can help.",
                    ok = false,
                )
                mayAutoStart(ctx) -> {
                    Store.log("Your phone stopped the helper", "Starting it again.")
                    autoStart(ctx)
                }
                else -> Store.log("Your phone stopped the helper", "It starts again when you're back on your Wi-Fi.", ok = false)
            }
        }
    }

    /**
     * Called by the Wi-Fi watcher when you're on your Wi-Fi, and when you switch Wireless debugging
     * on ([byUser]). Restarts the helper after a reboot. Unless [byUser], waits 5 minutes after a
     * failure before trying again. Tells you once per boot if it can't.
     */
    fun autoStart(ctx: Context, byUser: Boolean = false) {
        val app = ctx.applicationContext
        if (!supported || !paired(app) || stoppedByYou(app) || Helper.watched || inFlight?.isActive == true) return
        if (!byUser && System.currentTimeMillis() - lastAutoFail < 5 * 60_000) return
        scope.launch {
            val v = Helper.ping(app)
            if (v != null && v >= Wire.VERSION) { // already up (AutoSwitch itself had restarted)
                keepWatch(app)
                return@launch
            }
            val err = runCatching { start(app) }.exceptionOrNull()
            if (err == null && Helper.running.value) {
                autoRetries = 0
                Store.log("Started the built-in helper", "Switching works again.")
                Notifications.cancel(app, Notifications.ID_HELPER)
                return@launch
            }
            lastAutoFail = System.currentTimeMillis()
            if (Helper.ping(app) != null) return@launch // couldn't update it, but the older one still works
            val needsYou = !wirelessOn(app) && !restartsItself(app)
            if (!needsYou) retryLater(app)
            if (Shell.shizukuStatus() == ShizukuStatus.READY) return@launch
            val boot = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)
            val p = prefs(app)
            if (!byUser && p.getInt("told_boot", -2) == boot) return@launch
            p.edit().putInt("told_boot", boot).apply()
            val why = err?.message ?: "It didn't start."
            Store.log("Built-in helper isn't running", why, ok = false)
            post(
                app, "AutoSwitch can't switch yet",
                if (needsYou) "Its helper isn't running. Turn on Wireless debugging once, and AutoSwitch starts it by itself."
                else "$why Tap to open AutoSwitch.",
                open = if (needsYou) activity(app, wirelessDebugging(app)) else Notifications.openApp(app),
            )
        }
    }

    @Volatile private var autoRetries = 0

    /** Tries a failed automatic start again, twice at most, in case Wi-Fi was just slow after a restart. */
    private fun retryLater(ctx: Context) {
        if (autoRetries >= 2) return
        autoRetries++
        scope.launch {
            delay(5 * 60_000 + 5_000)
            if (WatcherService.instance != null && !Helper.watched && mayAutoStart(ctx)) autoStart(ctx)
        }
    }

    /**
     * Watches the Wireless debugging switch while the Wi-Fi watcher runs, so switching it on (after
     * a restart on Android 11 and 12, say) is all it takes to start the helper. Costs nothing: Android
     * only calls it when the switch changes. Returns a function that stops watching.
     */
    fun watchWirelessDebugging(ctx: Context): () -> Unit {
        if (!supported) return {}
        val app = ctx.applicationContext
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (wirelessOn(app) && paired(app)) autoStart(app, byUser = true)
            }
        }
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(ADB_WIFI), false, o)
        return { runCatching { app.contentResolver.unregisterContentObserver(o) } }
    }

    /** Forgets the pairing. The phone may still list "AutoSwitch" under paired devices; you can remove it there. */
    fun forget(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        File(ctx.noBackupFilesDir, "adb").deleteRecursively()
        m = null
        _status.value = Status()
    }

    // ---------------------------------------------------------------- guided pairing
    // Settings closes its pairing dialog when it leaves the screen, so (like Shizuku) each step is a
    // notification. It moves on by itself as the switches change, and takes the code as a reply.

    private var observer: ContentObserver? = null

    fun startSetup(ctx: Context) {
        val app = ctx.applicationContext
        if (_status.value.phase != Phase.PAIRING && _status.value.phase != Phase.STARTING) _status.value = Status()
        if (observer == null) {
            observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = advance(app, open = false)
            }.also { o ->
                listOf(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, ADB_WIFI).forEach {
                    app.contentResolver.registerContentObserver(Settings.Global.getUriFor(it), false, o)
                }
            }
        }
        advance(app, open = true)
    }

    private fun stopSetup(ctx: Context) {
        observer?.let { ctx.contentResolver.unregisterContentObserver(it) }
        observer = null
    }

    // Clears any Settings page left open, which could otherwise come back instead of the one asked for.
    private const val FRESH = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK

    private fun aboutPhone() = Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(FRESH)

    /**
     * The Wireless debugging page itself: the one its Quick Settings tile opens when you hold it.
     * On phones without that shortcut, Developer options.
     */
    private fun wirelessDebugging(ctx: Context): Intent {
        val settings = "com.android.settings"
        val page = Intent(TileService.ACTION_QS_TILE_PREFERENCES)
            .setPackage(settings)
            .putExtra(
                Intent.EXTRA_COMPONENT_NAME,
                ComponentName(settings, "$settings.development.qstile.DevelopmentTiles\$WirelessDebugging"),
            )
            .addFlags(FRESH)
        val found = runCatching {
            ctx.packageManager.queryIntentActivities(page, 0).map { it.activityInfo }
                .firstOrNull { it.exported && it.name.contains("DevelopmentSettingsDashboard") }
        }.getOrNull()
        if (found != null) return page.setClassName(found.packageName, found.name)
        return Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .addFlags(FRESH)
    }

    private fun advance(ctx: Context, open: Boolean) {
        val phase = _status.value.phase
        if (phase == Phase.PAIRING || phase == Phase.STARTING || phase == Phase.READY) return
        if (!onWifi(ctx)) {
            _status.value = Status(Phase.FAILED, "Connect to your Wi-Fi first. Wireless debugging only works on Wi-Fi.")
            return
        }
        val (intent, title, text, askCode) = when {
            !devOptions(ctx) -> Step(
                aboutPhone(), "Step 1 of 3: turn on Developer options",
                "Tap Build number 7 times (on some phones it's under Software information). AutoSwitch moves on by itself.",
                false,
            )
            !wirelessOn(ctx) -> Step(
                wirelessDebugging(ctx), "Step 2 of 3: turn on Wireless debugging",
                "Tap here and switch on Wireless debugging (it's in Developer options). Tick \"Always allow on this network\" and tap Allow.",
                false,
            )
            else -> Step(
                wirelessDebugging(ctx), "Step 3 of 3: pair AutoSwitch",
                "On the Wireless debugging page tap \"Pair device with pairing code\". Then tap Enter code here and type the 6 digits.",
                true,
            )
        }
        _status.value = Status(Phase.WAITING, title)
        post(ctx, title, text, open = activity(ctx, intent), askCode = askCode)
        if (open) runCatching { ctx.startActivity(intent) }
    }

    private data class Step(val intent: Intent, val title: String, val text: String, val askCode: Boolean)

    suspend fun pair(ctx: Context, code: String) = withContext(Dispatchers.IO) {
        _status.value = Status(Phase.PAIRING, "Pairing…")
        post(ctx, "Pairing…", "Keep the pairing code on screen for a moment.", quiet = true)
        try {
            val port = discover(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING, 10_000)
                ?: throw SetupError("Couldn't find the pairing code screen. Open \"Pair device with pairing code\" and try again.")
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
                // Android 11 has no public API for the TLS key export pairing needs (12+ does).
                runCatching { HiddenApiBypass.addHiddenApiExemptions("Lcom/android/org/conscrypt/") }
            }
            try {
                mgr(ctx).pair(HOST, port, code)
            } catch (e: Exception) {
                Store.log("Pairing failed", describe(e), ok = false)
                throw SetupError(
                    if (looksLikeWrongCode(e)) "Wrong or expired code. Try again with the code on screen now."
                    else "Pairing failed (${e.javaClass.simpleName}). Try again, or use Shizuku.",
                )
            }
            prefs(ctx).edit().putBoolean("paired", true).remove("port").remove("stopped").apply()
            stopSetup(ctx)
            _status.value = Status(Phase.STARTING, "Paired. Starting the helper…")
            post(ctx, "Paired", "Starting the helper…", quiet = true)
            start(ctx)
            val canTurnOff = global(ctx, Settings.Global.ADB_ENABLED)
            _status.value = Status(
                Phase.READY,
                "The helper is running. AutoSwitch no longer needs Shizuku." +
                    if (canTurnOff) " You can turn Wireless debugging off again." else "",
            )
            Store.log("Built-in helper set up", "Paired with Wireless debugging and started the helper.")
            post(ctx, "AutoSwitch is ready", "The built-in helper is running.", done = true, open = Notifications.openApp(ctx))
        } catch (e: Exception) {
            if (e !is SetupError && e !is NoWifiError) Store.log("Setup failed", describe(e), ok = false)
            val msg = (e as? SetupError ?: e as? NoWifiError)?.message ?: "Pairing failed. Try again."
            val pairedNow = paired(ctx)
            _status.value = Status(Phase.FAILED, msg)
            post(
                ctx, if (pairedNow) "Couldn't start the helper" else "Pairing didn't work", msg,
                open = if (pairedNow) Notifications.openApp(ctx) else activity(ctx, wirelessDebugging(ctx)),
                askCode = !pairedNow,
            )
        }
    }

    /** adbd just drops the connection when the code is wrong, so these are what a wrong code looks like. */
    private fun looksLikeWrongCode(e: Exception): Boolean {
        val m = e.message.orEmpty()
        return e is java.io.EOFException || m.startsWith("Exchanging message") || m.startsWith("Could not exchange peer info") ||
            m.contains("Connection reset") || m.contains("Broken pipe")
    }

    private fun describe(t: Throwable): String {
        val root = generateSequence(t) { it.cause?.takeIf { c -> c !== it } }.last()
        val first = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
        return if (root === t) first else "$first (${root.javaClass.simpleName}: ${root.message.orEmpty()})"
    }

    fun pairAsync(ctx: Context, code: String) = scope.launch { pair(ctx.applicationContext, code) }

    /** Starts the helper from a button press, showing progress in the app. */
    fun startFromUi(ctx: Context) = scope.launch {
        val app = ctx.applicationContext
        prefs(app).edit().remove("stopped").remove("told_grant").apply()
        _status.value = Status(Phase.STARTING, "Starting the helper…")
        val err = runCatching { start(app) }.exceptionOrNull()
        _status.value = if (err == null) {
            Notifications.cancel(app, Notifications.ID_HELPER)
            Status(Phase.READY, "The helper is running.")
        } else {
            if (err !is SetupError && err !is NoWifiError) Store.log("Helper didn't start", describe(err), ok = false)
            Status(Phase.FAILED, err.message ?: "The helper didn't start.")
        }
    }

    // ---------------------------------------------------------------- notifications

    private fun activity(ctx: Context, intent: Intent): PendingIntent =
        PendingIntent.getActivity(ctx, 3, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** True while [HelperSetupService] shows the helper notification as its own. */
    @Volatile var inService = false

    /** The last notification posted while the service ran, shown on its own once the service ends. */
    @Volatile private var held: Notification? = null

    private fun builder(ctx: Context, title: String, text: String) =
        NotificationCompat.Builder(ctx, Notifications.CH_HELPER)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)

    /** The setup service's own notification. */
    fun progress(ctx: Context, title: String): Notification =
        builder(ctx, title, "This takes a few seconds.").setOnlyAlertOnce(true).setSilent(true).setOngoing(true).build()

    @SuppressLint("MissingPermission")
    fun postHeld(ctx: Context) {
        val n = held ?: return
        held = null
        val nm = NotificationManagerCompat.from(ctx)
        if (nm.areNotificationsEnabled()) nm.notify(Notifications.ID_HELPER, n)
    }

    fun dropHeld() {
        held = null
    }

    @SuppressLint("MissingPermission")
    private fun post(
        ctx: Context, title: String, text: String,
        open: PendingIntent? = null, askCode: Boolean = false, done: Boolean = false, quiet: Boolean = false,
    ) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val n = builder(ctx, title, text)
            .setOnlyAlertOnce(quiet)
            .setAutoCancel(done)
        if (done) n.setTimeoutAfter(15_000)
        open?.let(n::setContentIntent)
        if (askCode) {
            val reply = PendingIntent.getBroadcast(
                ctx, 0, Intent(ctx, AdbPairReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            n.addAction(
                NotificationCompat.Action.Builder(0, "Enter code", reply)
                    .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6-digit pairing code").build())
                    .build(),
            )
        }
        if (inService) {
            // The service owns this notification for now: update it quietly, show the last one when it ends.
            held = n.build()
            nm.notify(Notifications.ID_HELPER, n.setOnlyAlertOnce(true).setSilent(true).setOngoing(true).build())
        } else {
            nm.notify(Notifications.ID_HELPER, n.build())
        }
    }
}

/** Receives the pairing code typed into the notification. */
class AdbPairReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(WirelessAdb.KEY_CODE)
            ?.filter(Char::isDigit)?.toString()
        if (code.isNullOrEmpty()) return
        // Pairing and starting take longer than a receiver may run, so a short service does it.
        HelperSetupService.pair(ctx, code)
    }
}
