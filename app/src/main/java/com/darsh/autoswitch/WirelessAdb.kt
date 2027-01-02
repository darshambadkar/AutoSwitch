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
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.service.quicksettings.TileService
import android.util.AtomicFile
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import com.darsh.autoswitch.helper.Wire
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbProtocol
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import java.io.IOException
import java.math.BigInteger
import java.net.ConnectException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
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
 *
 * Some phones (OnePlus, for one) restart the ADB daemon each time they're unlocked, which ends the
 * helper too. For those there's a local port (see [localPortOn]), the way Shizuku+ does it.
 */
object WirelessAdb {
    enum class Phase { IDLE, WAITING, PAIRING, STARTING, READY, FAILED }
    data class Status(val phase: Phase = Phase.IDLE, val msg: String = "", val pairing: Boolean = false)

    private val _status = MutableStateFlow(Status())
    val status = _status.asStateFlow()

    /** Wireless debugging arrived in Android 11. */
    val supported get() = Build.VERSION.SDK_INT >= 30

    /** Android 13+ lets an app holding WRITE_SECURE_SETTINGS switch Wireless debugging on itself (r.android.com/2128832). */
    private val canSwitchOnItself get() = Build.VERSION.SDK_INT >= 33

    class NoWifiError : Exception("Connect to Wi-Fi first. Wireless debugging only works on Wi-Fi.")
    class SetupError(msg: String) : Exception(msg)

    const val KEY_CODE = "code"
    private const val HOST = "127.0.0.1" // works on most phones, whatever the Wi-Fi address
    private const val ADB_WIFI = "adb_wifi_enabled"
    private const val ADB_TIMEOUT = "adb_allowed_connection_time"
    private const val TRY_LOCAL = "Turn on \"Restart without Wi-Fi\" under How it switches if this keeps happening."
    private val AUTO_PORTS = 32_768..60_999 // where Android puts Wireless debugging and its pairing screen
    private val LOCAL_PORTS = 32_001..32_700 // below Android's range for outgoing connections, above the helper's own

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
            setThrowOnUnauthorised(true) // never raise Android's "Allow USB debugging?" prompt by ourselves
            val dir = File(ctx.noBackupFilesDir, "adb").apply { mkdirs() }
            // AtomicFile: if the phone dies while writing, the old file or none is left, never half of one.
            val kf = AtomicFile(File(dir, "key"))
            val cf = AtomicFile(File(dir, "cert"))
            val saved = runCatching {
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readFully())) to
                    CertificateFactory.getInstance("X.509").generateCertificate(cf.readFully().inputStream())
            }.getOrNull()
            if (saved != null) {
                pk = saved.first
                crt = saved.second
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
                kf.save(pk.encoded)
                cf.save(crt.encoded)
                // The phone doesn't know a new key, so an earlier pairing no longer counts.
                if (paired(ctx)) prefs(ctx).edit().putBoolean("paired", false).apply()
            }
        }

        private fun AtomicFile.save(bytes: ByteArray) {
            val out = startWrite()
            try {
                out.write(bytes)
                finishWrite(out)
            } catch (e: IOException) {
                failWrite(out)
                throw e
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

    // ---------------------------------------------------------------- the local port (Shizuku+ calls it TCP mode)

    private val _standby = MutableStateFlow(false)

    /** The helper isn't running, but the local port answers, so it can be started the moment it's needed. */
    val standby = _standby.asStateFlow()

    /**
     * "Restart without Wi-Fi": adbd also listens on a plain port, which it keeps when it's restarted
     * (until the phone itself restarts). AutoSwitch signs in there with the key it was paired with,
     * so it can start the helper anywhere, in about a second. Android can't limit that port to the
     * phone itself, so it's off unless you turn it on.
     */
    fun localPortOn(ctx: Context) = prefs(ctx).getBoolean("local", false)

    private fun localPort(ctx: Context) = prefs(ctx).getInt("local_port", 0)

    private suspend fun answers(port: Int, host: String = HOST): Boolean = withContext(Dispatchers.IO) {
        port > 0 && runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 1_000) } }.isSuccess
            .also { knockedAt = SystemClock.elapsedRealtime() }
    }

    /** Whether the helper can be started over the local port. Waits a moment in case adbd is just restarting. */
    private suspend fun localReady(ctx: Context): Boolean {
        if (!localPortOn(ctx) || localPort(ctx) <= 0) return false
        repeat(4) {
            if (it > 0) delay(750)
            if (answers(localPort(ctx))) return true
        }
        return false
    }

    suspend fun refreshStandby(ctx: Context) {
        _standby.value = Shell.helperChosen && supported && paired(ctx) && !stoppedByYou(ctx) && localReady(ctx)
    }

    /** After your phone ended the helper: checks AutoSwitch can still sign in, without starting anything. */
    private suspend fun signsInLocally(ctx: Context): Boolean = lock.withLock {
        val mg = mgr(ctx)
        val ok = connectLocal(ctx, mg)
        if (ok) runCatching { explainStops(ctx, mg) }
        runCatching { mg.disconnect() }
        ok
    }

    /**
     * Looks once for the usual reason a phone keeps stopping the helper. With a "Default USB
     * configuration" other than charging, Android changes the USB mode at every unlock, and stops
     * adbd (and everything started through it) to do so.
     */
    private suspend fun explainStops(ctx: Context, mg: Manager) {
        val p = prefs(ctx)
        if (!p.getBoolean("was_stopped", false) || p.getBoolean("told_usb", false)) return
        p.edit().putBoolean("told_usb", true).apply()
        // Android only prints this line when something is chosen there.
        val usb = exec(mg, "dumpsys usb 2>/dev/null | grep -m1 screen_unlocked_functions", 8_000)
        if (!usb.contains("screen_unlocked_functions")) return
        Store.log(
            "Why your phone stops the helper",
            "Each time you unlock it, your phone changes its USB mode, and that ends the helper (and Shizuku). To stop that, open " +
                "Developer options, Default USB configuration, and pick \"No data transfer\" or \"Charging only\". " +
                "You can still choose file transfer when you plug in a cable.",
            ok = false,
        )
    }

    private suspend fun connectLocal(ctx: Context, mg: Manager): Boolean =
        localPortOn(ctx) && answers(localPort(ctx)) && runCatching { tryConnect(mg, localPort(ctx)) }.getOrDefault(false)

    /** Sends adbd a request it answers by restarting itself, which also drops this connection. */
    private suspend fun restartAdbd(mg: Manager, request: String) {
        val job = scope.async { runCatching { mg.openStream(request).use { it.openInputStream().readBytes() } } }
        withTimeoutOrNull(5_000) { job.await() }
        runCatching { mg.disconnect() }
    }

    /** Connected over Wireless debugging: opens the local port and moves the connection there. False if it didn't open. */
    private suspend fun openLocalPort(ctx: Context, mg: Manager): Boolean {
        val p = prefs(ctx)
        val open = exec(mg, "getprop service.adb.tcp.port").trim().toIntOrNull() ?: 0
        if (open > 0) {
            // Already open: by us, or by another app such as Shizuku+. Share it, as changing it would stop theirs.
            if (open != localPort(ctx)) p.edit().putInt("local_port", open).putBoolean("local_ours", false).apply()
            return true
        }
        val port = localPort(ctx).takeIf { it > 0 } ?: LOCAL_PORTS.random()
        p.edit().putInt("local_port", port).putBoolean("local_ours", true).apply()
        restartAdbd(mg, "tcpip:$port")
        connectError = ""
        repeat(20) {
            delay(500)
            if (connectLocal(ctx, mg)) return true
        }
        p.edit().remove("local_port").apply() // something else may be using it, so pick another next time
        return false
    }

    /** The "Restart without Wi-Fi" switch. Restarts the helper, as changing the port restarts adbd. */
    fun setLocalPort(ctx: Context, on: Boolean) = scope.launch {
        val app = ctx.applicationContext
        if (on && !onWifi(app)) {
            _status.value = Status(Phase.FAILED, "Connect to your Wi-Fi first. After that it works without Wi-Fi.")
            return@launch
        }
        _status.value = Status(Phase.STARTING, if (on) "Opening the local port…" else "Closing the local port…")
        changingPort = true
        try {
            changeLocalPort(app, on)
        } finally {
            changingPort = false
        }
    }

    /** The helper ends while the port changes. That's expected, so [helperGone] stays out of it. */
    @Volatile private var changingPort = false

    private suspend fun changeLocalPort(app: Context, on: Boolean) {
        val p = prefs(app)
        if (on) {
            p.edit().putBoolean("local", true).apply()
        } else {
            // Leave the port alone if another app opened it.
            if (p.getBoolean("local_ours", false)) lock.withLock {
                val mg = mgr(app)
                if (connectLocal(app, mg)) restartAdbd(mg, "usb:")
            }
            p.edit().remove("local").remove("local_port").remove("local_ours").apply()
            _standby.value = false
            delay(2_000)
            if (Helper.ping(app) == null && !onWifi(app)) {
                _status.value = Status(Phase.IDLE)
                return
            }
        }
        startFromUi(app).join()
    }

    // ---------------------------------------------------------------- talking to adbd

    private class Found(val host: String, val port: Int)

    /**
     * Finds where Wireless debugging listens. For about two minutes Android can answer with an old port,
     * so each answer is checked, and AutoSwitch keeps asking until one really answers.
     */
    private suspend fun search(ctx: Context, type: String, ms: Long): Found? {
        val seen = Channel<Found>(Channel.UNLIMITED)
        val mdns = AdbMdns(ctx, type) { host, port ->
            if (host != null && port > 0) seen.trySend(Found(host.hostAddress ?: HOST, port))
        }
        try {
            mdns.start()
            return withTimeoutOrNull(ms) {
                var found: Found? = null
                while (found == null) {
                    val answer = withTimeoutOrNull(1_500) { seen.receive() }
                    if (answer != null) found = check(type, answer)
                    if (found == null) {
                        if (answer != null) delay(1_000)
                        mdns.resolveNext()
                    }
                }
                found
            }
        } catch (e: RuntimeException) { // the phone doesn't let apps search
            if (e is CancellationException) throw e
            return null
        } finally {
            runCatching { mdns.stop() }
        }
    }

    /**
     * Finds the port to connect to. Some phones (Vivo, for one) can block that search for apps in the
     * background. Then it's found by knocking: adbd is one of the few that listen in Android's range
     * for automatic ports, and the only one that answers in ADB.
     */
    private suspend fun discover(ctx: Context, ms: Long): Found? {
        val p = prefs(ctx)
        // Once the search has let us down, knock first: that takes a few seconds instead of up to 30.
        val knockFirst = p.getBoolean("knock", false)
        if (knockFirst && wirelessOn(ctx)) knock()?.let { return it }
        search(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT, ms)?.let {
            if (knockFirst) p.edit().remove("knock").apply()
            return it
        }
        // Android keeps it off while it asks you to allow this network, so nothing answers yet. Your answer starts this again.
        if (!wirelessOn(ctx)) return null
        return knock()?.also { p.edit().putBoolean("knock", true).apply() }
    }

    private suspend fun knock(): Found? {
        val silent = mutableListOf<Int>()
        firstListening { port ->
            if (speaksAdb(port, 2_000)) return@firstListening Found(HOST, port)
            silent += port
            null
        }?.let { return it }
        // A phone that's very busy, like right after a restart, can take a few seconds to answer.
        return withContext(Dispatchers.IO) { silent.firstOrNull { speaksAdb(it, 10_000) } }?.let { Found(HOST, it) }
    }

    /**
     * Gives [use] each port something on this phone listens on, in the range Android picks from, until it
     * returns something. Linux gives listeners odd ports if it can, so those go first.
     */
    private suspend fun <T : Any> firstListening(use: (Int) -> T?): T? = withContext(Dispatchers.IO) {
        val here = InetAddress.getByName(HOST)
        for (first in listOf(AUTO_PORTS.first + 1, AUTO_PORTS.first)) {
            for (port in first..AUTO_PORTS.last step 2) {
                ensureActive()
                if (taken(here, port)) use(port)?.let { return@withContext it }
            }
        }
        null
    }

    /** Says hello the way ADB does. Wireless debugging answers by asking for a secure connection. */
    private fun speaksAdb(port: Int, ms: Int): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(HOST, port), 1_000)
            s.soTimeout = ms
            s.getOutputStream().write(AdbProtocol.generateConnect(Build.VERSION.SDK_INT))
            val reply = ByteArray(4)
            java.io.DataInputStream(s.getInputStream()).readFully(reply)
            java.nio.ByteBuffer.wrap(reply).order(java.nio.ByteOrder.LITTLE_ENDIAN).int == AdbProtocol.A_STLS
        }
    }.getOrDefault(false).also { knockedAt = SystemClock.elapsedRealtime() }

    /** When AutoSwitch last opened a connection only to see who's there. */
    @Volatile private var knockedAt = 0L

    /** Some phones only listen on their Wi-Fi address, so that's tried after 127.0.0.1. Null if neither answers. */
    private suspend fun check(type: String, f: Found): Found? {
        for (host in listOf(HOST, f.host).distinct()) {
            // The pairing screen closes after any connection, so for that one only see if the port is taken.
            val there = if (type == AdbMdns.SERVICE_TYPE_TLS_PAIRING) taken(host, f.port) else answers(f.port, host)
            if (there) return Found(host, f.port)
        }
        return null
    }

    private suspend fun taken(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching { taken(InetAddress.getByName(host), port) }.getOrDefault(false)
    }

    /** If something listens on [port]. Straight system calls, because [firstListening] does this thousands of times. */
    private fun taken(address: InetAddress, port: Int): Boolean {
        val fd = Os.socket(if (address is Inet6Address) OsConstants.AF_INET6 else OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
        return try {
            Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1) // old, closed connections don't count
            Os.bind(fd, address, port)
            false
        } catch (e: ErrnoException) {
            e.errno == OsConstants.EADDRINUSE
        } finally {
            Os.close(fd)
        }
    }

    /**
     * Signs in. adbd tells connections apart by a number it uses again, so one that comes in while it's
     * still clearing up after [answers] or [speaksAdb] gets dropped. Leave it a moment first, and if it
     * happens anyway, try once more without knocking.
     */
    private suspend fun tryConnect(mg: Manager, port: Int, host: String = HOST): Boolean {
        delay(knockedAt + 500 - SystemClock.elapsedRealtime())
        for (last in listOf(false, true)) {
            try {
                return mg.connect(host, port) || mg.isConnected
            } catch (e: AdbPairingRequiredException) {
                throw e
            } catch (e: Exception) {
                connectError = describe(e)
                if (last || e is ConnectException) return false // nothing listens there
            }
            delay(1_500)
        }
        return false
    }

    /** Why the last connection attempt failed, for the activity log. */
    private var connectError = ""

    /**
     * Connects to adbd: the local port first (if it's on), then the last known port, then mDNS,
     * switching Wireless debugging on where Android allows it. Returns true if AutoSwitch switched
     * it on (so it can switch it off again). [wireless] = false only tries the local port.
     */
    private suspend fun connect(ctx: Context, mg: Manager, wireless: Boolean): Boolean {
        if (mg.isConnected) return false
        if (connectLocal(ctx, mg)) return false
        if (!wireless) throw SetupError("The local port didn't let AutoSwitch in. The helper starts again when you're back on your Wi-Fi.")
        val p = prefs(ctx)
        val last = p.getInt("port", 0)
        // Forgotten pairings are handled below, where we know it's really Wireless debugging answering.
        if (last > 0 && runCatching { tryConnect(mg, last, p.getString("host", HOST) ?: HOST) }.getOrDefault(false)) return false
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
        var restarted = false
        for (attempt in 1..3) {
            // Just switched on: Android may ask to allow this network, so give that time.
            var at = discover(ctx, if (wasOn || attempt > 1) 15_000 else 30_000)
            if (at == null && toggle && wasOn && !restarted && wirelessOn(ctx)) {
                // On but silent (Wi-Fi changed, adbd stuck): restart it once.
                restarted = true
                runCatching {
                    Settings.Global.putInt(cr, ADB_WIFI, 0)
                    delay(1_500)
                    Settings.Global.putInt(cr, ADB_WIFI, 1)
                }
                at = discover(ctx, 15_000)
            }
            if (at == null) {
                // Android keeps it off while it asks you to allow this network. On by now? Then you just did: look once more.
                if (attempt == 1 && wirelessOn(ctx)) continue
                break
            }
            val ok = try {
                tryConnect(mg, at.port, at.host)
            } catch (_: AdbPairingRequiredException) {
                p.edit().putBoolean("paired", false).apply()
                throw SetupError("This phone forgot AutoSwitch. Pair it again.")
            }
            if (ok) {
                p.edit().putInt("port", at.port).putString("host", at.host).apply()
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
     * Makes sure the helper is running, starting it over the local port or Wireless debugging if
     * needed ([wireless] = false: only the local port). Callers at the same time share one attempt.
     */
    suspend fun start(ctx: Context, wireless: Boolean = true): Boolean {
        val app = ctx.applicationContext
        val job = synchronized(this) {
            inFlight?.takeIf { it.isActive } ?: scope.async { lock.withLock { doStart(app, wireless) } }.also { inFlight = it }
        }
        return job.await()
    }

    private suspend fun doStart(ctx: Context, wireless: Boolean): Boolean {
        val running = Helper.ping(ctx)
        // With the local port on but not open yet, carry on: opening it ends the helper, so it's started again.
        if (running != null && running >= Wire.VERSION && (!localPortOn(ctx) || answers(localPort(ctx)))) {
            up(ctx)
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
            switchedOn = connect(ctx, mg, wireless)
            try {
                if (!canToggle(ctx)) {
                    val said = exec(mg, "pm grant ${ctx.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS} 2>&1")
                    if (!canToggle(ctx)) permissionRefused(ctx, said)
                }
                keepAdbAlive(ctx, mg)
                if (localPortOn(ctx) && !openLocalPort(ctx, mg)) {
                    Store.log(
                        "The local port didn't open",
                        "The helper works without it for now. AutoSwitch tries again when it next starts the helper. $connectError".trim(),
                        ok = false,
                    )
                    switchedOn = connect(ctx, mg, wireless) || switchedOn
                }
                for (attempt in 1..2) {
                    val said = try {
                        exec(mg, Helper.launchCommand(ctx), 45_000).trim()
                    } catch (e: SetupError) {
                        // A very busy phone can take longer than that, or drop the connection, and still start it.
                        if (!waitForHelper(ctx)) throw e
                        started = true
                        break
                    }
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
                if (started) runCatching { explainStops(ctx, mg) }
            } finally {
                runCatching { mg.disconnect() }
            }
            if (!started) throw SetupError("The helper didn't start. See Activity for why, or use Shizuku.")
            up(ctx)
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
     * Some phones (OPPO, realme, OnePlus, Xiaomi, maybe Vivo) don't let ADB hand out permissions until a switch in
     * Developer options is changed. The helper still works without it, but can't restart by itself.
     */
    private fun permissionRefused(ctx: Context, said: String) {
        val p = prefs(ctx)
        if (p.getBoolean("told_grant", false)) return
        p.edit().putBoolean("told_grant", true).apply()
        Store.log(
            "The helper can't restart by itself yet",
            "Your phone stops ADB from giving permissions. In Developer options turn on \"Disable permission monitoring\" " +
                "(OPPO, realme, OnePlus) or \"USB debugging (Security settings)\" (Xiaomi, Vivo). Then under How it switches tap Stop helper, then Start. " +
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

    /** Home on Wi-Fi: the only place AutoSwitch switches Wireless debugging on by itself. */
    fun homeOnWifi(ctx: Context) = onWifi(ctx) && Store.state.value.presence == Presence.HOME

    /**
     * Whether AutoSwitch may start the helper by itself right now: anywhere if the local port answers,
     * otherwise when you're home on Wi-Fi.
     */
    suspend fun mayAutoStart(ctx: Context): Boolean =
        Shell.helperChosen && supported && paired(ctx) && !stoppedByYou(ctx) &&
            (localReady(ctx) || (homeOnWifi(ctx) && System.currentTimeMillis() - lastAutoFail > 5 * 60_000))

    /** Whether AutoSwitch can start the helper after a restart without you switching anything on. */
    fun restartsItself(ctx: Context) = canSwitchOnItself && canToggle(ctx)

    fun stoppedByYou(ctx: Context) = prefs(ctx).getBoolean("stopped", false)

    /** The Stop button: stays stopped until you tap Start or pair again. */
    suspend fun stopHelper(ctx: Context) {
        prefs(ctx).edit().putBoolean("stopped", true).apply()
        _standby.value = false
        Helper.stop(ctx)
        if (_status.value.phase == Phase.READY) _status.value = Status() // it said "The helper is running."
    }

    /** Your choice under How it switches. The one you didn't choose is left alone, so it uses no battery. */
    fun choose(ctx: Context, s: Switcher) {
        val app = ctx.applicationContext
        if (s == Store.switcher.value) return
        Store.setSwitcher(s)
        if (s == Switcher.SHIZUKU) {
            stopSetup(app)
            Notifications.cancel(app, Notifications.ID_HELPER)
            _standby.value = false
            if (inFlight?.isActive != true) _status.value = Status()
            scope.launch { Helper.stop(app) }
        } else if (supported && paired(app)) {
            HelperSetupService.start(app)
        }
        // Whichever it is now may already be up, with some switching left to do.
        WatcherService.instance?.switcherReady()
        scope.launch { Engine.catchUp(app) }
    }

    /** The helper is running: hear about it if it dies, and do any switching that was missed. */
    private fun up(ctx: Context) {
        if (!Shell.helperChosen) { // you chose Shizuku while it was starting
            scope.launch { Helper.stop(ctx) }
            return
        }
        Shell.helperWorks()
        keepWatch(ctx)
        WatcherService.instance?.switcherReady()
        scope.launch { Engine.catchUp(ctx) }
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
            if (!Shell.helperChosen || changingPort || inFlight?.isActive == true || stoppedByYou(ctx) || !paired(ctx)) return@launch
            if (_status.value.phase == Phase.READY) _status.value = Status(Phase.IDLE) // it said "The helper is running."
            prefs(ctx).edit().putBoolean("was_stopped", true).apply()
            if (localPortOn(ctx)) {
                // Nothing to do but check: it's started over the local port once something needs switching,
                // which costs far less battery than starting it after every unlock.
                repeat(8) {
                    delay(2_000)
                    if (signsInLocally(ctx)) {
                        _standby.value = true
                        return@launch
                    }
                }
                _standby.value = false
            }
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
                    "AutoSwitch tries again next time your Wi-Fi connects. " + if (localPortOn(ctx)) "" else TRY_LOCAL,
                    ok = false,
                )
                homeOnWifi(ctx) && mayAutoStart(ctx) -> {
                    Store.log("Your phone stopped the helper", "Starting it again.")
                    autoStart(ctx)
                }
                else -> Store.log(
                    "Your phone stopped the helper",
                    "It starts again when you're back on your Wi-Fi. " + if (localPortOn(ctx)) "" else TRY_LOCAL,
                    ok = false,
                )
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
        if (!Shell.helperChosen || !supported || !paired(app) || stoppedByYou(app) || Helper.watched || inFlight?.isActive == true) return
        if (pairingAgain) return afterPairing(app)
        if (!byUser && System.currentTimeMillis() - lastAutoFail < 5 * 60_000) return
        scope.launch {
            val v = Helper.ping(app)
            // Already up (AutoSwitch itself had restarted). Unless the local port still has to be opened.
            if (v != null && v >= Wire.VERSION && (!localPortOn(app) || answers(localPort(app)))) {
                up(app)
                return@launch
            }
            // Nothing needs switching right now, so being able to start it is enough.
            if (_standby.value && !byUser && signsInLocally(app)) return@launch
            _standby.value = false
            val err = runCatching { start(app) }.exceptionOrNull()
            if (err == null && Helper.running.value) {
                autoRetries = 0
                Store.log("Started the built-in helper", "Switching works again.")
                Notifications.cancel(app, Notifications.ID_HELPER)
                return@launch
            }
            lastAutoFail = System.currentTimeMillis()
            if (Helper.ping(app) != null) { // couldn't update it (the older one still works), or it was just slow
                up(app)
                return@launch
            }
            val needsYou = !wirelessOn(app) && !restartsItself(app)
            if (!needsYou) retryLater(app)
            if (Shell.shizukuStatus() == ShizukuStatus.READY) {
                Shell.shizukuStandsIn()
                return@launch
            }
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
            if (WatcherService.instance != null && !Helper.watched && homeOnWifi(ctx) && mayAutoStart(ctx)) autoStart(ctx)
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

    /**
     * For the Pair again button, before [startSetup]. The pairing you have stays until the new one has worked:
     * with a wrong code, or if you change your mind, the helper still starts after a restart.
     */
    fun pairAgain() {
        pairingSince = SystemClock.elapsedRealtime()
    }

    @Volatile private var pairingSince = 0L

    /** While you're pairing again. Starting the helper then would cover the notification that asks for the code. */
    private val pairingAgain get() = pairingSince != 0L && SystemClock.elapsedRealtime() - pairingSince < PAIRING_AGAIN_MS
    private const val PAIRING_AGAIN_MS = 10 * 60_000L

    @Volatile private var waitingSince = 0L

    /** The helper had to wait because you're pairing again. If you change your mind, start it once that time is over. */
    private fun afterPairing(ctx: Context) {
        val since = pairingSince
        if (waitingSince == since) return
        waitingSince = since
        scope.launch {
            delay(since + PAIRING_AGAIN_MS - SystemClock.elapsedRealtime() + 1_000)
            if (WatcherService.instance != null && homeOnWifi(ctx)) autoStart(ctx)
        }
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
                override fun onChange(selfChange: Boolean) {
                    if (!paired(app) || pairingAgain) return advance(app, open = false)
                    // You gave up on pairing again, and AutoSwitch goes on with the pairing it has.
                    stopSetup(app)
                    if (_status.value.pairing) {
                        _status.value = Status()
                        Notifications.cancel(app, Notifications.ID_HELPER)
                    }
                }
            }.also { o ->
                listOf(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, ADB_WIFI).forEach {
                    app.contentResolver.registerContentObserver(Settings.Global.getUriFor(it), false, o)
                }
            }
        }
        advance(app, open = true)
    }

    private fun stopSetup(ctx: Context) {
        observer?.let { ctx.applicationContext.contentResolver.unregisterContentObserver(it) }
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
                .firstOrNull { it.exported && it.name.contains("DevelopmentSettings") }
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
        _status.value = Status(Phase.WAITING, title, pairing = true)
        post(ctx, title, text, open = activity(ctx, intent), askCode = askCode)
        if (open) runCatching { ctx.startActivity(intent) }
    }

    private data class Step(val intent: Intent, val title: String, val text: String, val askCode: Boolean)

    suspend fun pair(ctx: Context, code: String) = withContext(Dispatchers.IO) {
        _status.value = Status(Phase.PAIRING, "Pairing…")
        post(ctx, "Pairing…", "Keep the pairing code on screen for a moment.", quiet = true)
        var worked = false
        try {
            val at = search(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING, 10_000)
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
                // Android 11 has no public API for the TLS key export pairing needs (12+ does).
                runCatching { HiddenApiBypass.addHiddenApiExemptions("Lcom/android/org/conscrypt/") }
            }
            try {
                if (at != null) mgr(ctx).pair(at.host, at.port, code) else pairByKnocking(ctx, code)
            } catch (e: SetupError) {
                throw e
            } catch (e: Exception) {
                Store.log("Pairing failed", describe(e), ok = false)
                throw SetupError(
                    if (looksLikeWrongCode(e)) "Wrong or expired code. Try again with the code on screen now."
                    else "Pairing failed (${e.javaClass.simpleName}). Try again, or use Shizuku.",
                )
            }
            worked = true
            pairingSince = 0L
            prefs(ctx).edit().putBoolean("paired", true)
                .apply { listOf("port", "stopped", "was_stopped", "told_boot", "told_grant", "told_usb").forEach(::remove) }
                .apply { if (at != null) remove("knock") }
                .apply()
            stopSetup(ctx)
            _status.value = Status(Phase.STARTING, "Paired. Starting the helper…")
            post(ctx, "Paired", "Starting the helper…", quiet = true)
            start(ctx)
            val canTurnOff = global(ctx, Settings.Global.ADB_ENABLED)
            _status.value = Status(
                Phase.READY,
                "The helper is running." +
                    if (canTurnOff) " You can turn Wireless debugging off again." else "",
            )
            Store.log("Built-in helper set up", "Paired with Wireless debugging and started the helper.")
            post(ctx, "AutoSwitch is ready", "The built-in helper is running.", done = true, open = Notifications.openApp(ctx))
        } catch (e: Exception) {
            if (e !is SetupError && e !is NoWifiError) Store.log("Setup failed", describe(e), ok = false)
            val why = (e as? SetupError ?: e as? NoWifiError)?.message ?: "Pairing failed. Try again."
            val msg = if (!worked && paired(ctx)) "$why The pairing you had is kept." else why
            _status.value = Status(Phase.FAILED, msg, pairing = !worked)
            post(
                ctx, if (worked) "Couldn't start the helper" else "Pairing didn't work", msg,
                open = if (worked) Notifications.openApp(ctx) else activity(ctx, wirelessDebugging(ctx)),
                askCode = !worked,
            )
        }
    }

    /**
     * The phone wouldn't say which port the pairing screen uses, so try the code on each one that could be it.
     * Only the pairing screen can answer to it. Don't greet the ports first, as [speaksAdb] does: the
     * pairing screen closes after any connection.
     */
    private suspend fun pairByKnocking(ctx: Context, code: String) {
        val mg = mgr(ctx)
        var closest: Exception? = null
        val paired = firstListening { port ->
            try {
                mg.pair(HOST, port, code)
                true
            } catch (e: Exception) {
                if (looksLikeWrongCode(e)) closest = e
                null
            }
        }
        if (paired == null) throw closest ?: SetupError("Couldn't find the pairing code screen. Open \"Pair device with pairing code\" and try again.")
        prefs(ctx).edit().putBoolean("knock", true).apply()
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
        pairingSince = 0L // tapping Start means you've changed your mind about pairing again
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
