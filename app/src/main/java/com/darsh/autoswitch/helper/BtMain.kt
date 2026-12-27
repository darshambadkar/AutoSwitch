package com.darsh.autoswitch.helper

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlin.system.exitProcess

/**
 * Lists the paired Bluetooth devices, or connects one. Android keeps connecting from apps, but allows it
 * to the shell user (Android 13 and up), so this runs for a few seconds in its own process, started
 * by the helper or Shizuku (see Commands.BLUETOOTH_LIST and Commands.bluetoothConnect).
 *
 *   list               one line for each paired device: "BT", address, name (with tabs in between)
 *   connect <address>  ends with 0 once it's connected
 */
// Runs as shell in a bare process, where the limits for apps (permissions, hidden calls) don't apply.
@SuppressLint("MissingPermission", "PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
object BtMain {
    const val CONNECTED = 0
    const val NOT_CONNECTED = 10
    const val BLUETOOTH_OFF = 11
    const val NOT_PAIRED = 12
    const val FAILED = 13

    /** Starts each line about a device, to tell it from anything else that's printed. */
    const val ROW = "BT\t"

    /** Bluetooth was often switched on only just now. */
    private const val TURNING_ON_MS = 15_000L

    /** Android gives up calling a device that isn't there after about 5 seconds, and may try it in two ways. */
    private const val CONNECT_MS = 15_000L

    /** A device that refuses hangs up again within a few seconds, so don't cheer too early. */
    private const val STEADY_MS = 2_500L
    private const val STEADY_ALONE_MS = 6_000L

    @JvmStatic
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun main(args: Array<String>) {
        val code = try {
            @Suppress("DEPRECATION")
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            // Tells this bare process where the Bluetooth service is, as Android does for every app.
            Class.forName("android.app.ActivityThread").getDeclaredMethod("initializeMainlineModules")
                .apply { isAccessible = true }.invoke(null)
            @Suppress("DEPRECATION")
            val adapter = BluetoothAdapter.getDefaultAdapter()
            when {
                adapter == null -> BLUETOOTH_OFF
                args.firstOrNull() == "list" -> list(adapter)
                args.firstOrNull() == "connect" && args.size == 2 -> connect(adapter, args[1])
                else -> FAILED
            }
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            System.err.println("${cause.javaClass.simpleName}: ${cause.message}")
            FAILED
        }
        System.out.flush()
        exitProcess(code)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun list(adapter: BluetoothAdapter): Int {
        if (!adapter.isEnabled) return BLUETOOTH_OFF
        for (d in adapter.bondedDevices.orEmpty()) {
            val name = (d.alias ?: d.name ?: d.address).replace(Regex("\\s+"), " ").trim()
            println(ROW + d.address + "\t" + name.ifEmpty { d.address })
        }
        return CONNECTED
    }

    private fun connect(adapter: BluetoothAdapter, address: String): Int {
        var end = SystemClock.elapsedRealtime() + TURNING_ON_MS
        while (!adapter.isEnabled) {
            if (SystemClock.elapsedRealtime() > end) return BLUETOOTH_OFF
            Thread.sleep(250)
        }
        val device = adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED) return NOT_PAIRED

        // The same call as tapping the device in Android's Bluetooth settings.
        val answer = BluetoothDevice::class.java.getMethod("connect").invoke(device)
        System.err.println("answer $answer")

        // Connected means the phone and the device talk; the adapter also says when they use it for something.
        val linked = BluetoothDevice::class.java.getMethod("isConnected")
        val inUse = BluetoothAdapter::class.java.getMethod("getConnectionState")
        var since = 0L
        end = SystemClock.elapsedRealtime() + CONNECT_MS
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (linked.invoke(device) == true) {
                if (since == 0L) since = now
                val needed = if (inUse.invoke(adapter) == BluetoothProfile.STATE_CONNECTED) STEADY_MS else STEADY_ALONE_MS
                if (now - since >= needed) return CONNECTED
            } else {
                since = 0L
                if (now > end) return NOT_CONNECTED
            }
            if (now > end + STEADY_ALONE_MS) return NOT_CONNECTED
            Thread.sleep(250)
        }
    }
}
