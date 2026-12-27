package com.darsh.autoswitch.helper

import com.darsh.autoswitch.Commands
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * AutoSwitch's built-in helper, the same idea as Shizuku's server.
 *
 * AutoSwitch starts it once over the phone's own Wireless debugging, from its own APK:
 *   CLASSPATH=<apk> AUTOSWITCH_SECRET=<secret> app_process /system/bin --nice-name=autoswitchd \
 *       com.darsh.autoswitch.helper.HelperMain <port>
 * so it runs as the shell user (the same rights as `adb shell`) until the phone restarts.
 *
 * It listens on 127.0.0.1 only, answers only requests signed with the secret (see [Wire]), and
 * only runs the commands listed in [Commands]. While nothing is asked it sleeps in accept(),
 * using no CPU at all.
 */
object HelperMain {
    const val PROCESS_NAME = "autoswitchd"
    const val SECRET_ENV = "AUTOSWITCH_SECRET"

    /** Printed once the helper accepts requests. The start command waits for this word. */
    const val LISTENING = "listening"

    // What it prints goes to a log file AutoSwitch reads over Wireless debugging when a start fails.
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.firstOrNull()?.toIntOrNull()
        val secret = System.getenv(SECRET_ENV)
        if (port == null || secret.isNullOrEmpty()) {
            System.err.println("$PROCESS_NAME: started without a port or secret")
            exitProcess(2)
        }
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            System.err.println("$PROCESS_NAME: crash in ${t.name}")
            e.printStackTrace()
            exitProcess(1)
        }

        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(Wire.LOOPBACK, port), 16)
            }
        } catch (e: IOException) {
            System.err.println("$PROCESS_NAME: can't listen on 127.0.0.1:$port ($e)")
            exitProcess(3) // port taken: AutoSwitch picks another and tries again
        }
        val uid = runCatching { android.os.Process.myUid() }.getOrDefault(-1)
        println("$PROCESS_NAME ${Wire.VERSION}: $LISTENING on 127.0.0.1:$port as uid $uid")
        System.out.flush()
        serve(server, secret, ::run) { exitProcess(0) }
    }

    /** The accept loop. Split out from [main] so it can be exercised off-device. */
    fun serve(server: ServerSocket, secret: String, runner: (List<String>) -> Wire.Response, exit: () -> Unit) {
        val uid = runCatching { android.os.Process.myUid() }.getOrDefault(-1)
        while (!server.isClosed) {
            val socket: Socket = try {
                server.accept()
            } catch (_: IOException) {
                if (server.isClosed) return
                Thread.sleep(1_000) // e.g. out of file descriptors: don't spin
                continue
            }
            thread(isDaemon = true, name = "client") {
                var leaving = false
                var stay = false
                socket.use { s ->
                    runCatching {
                        s.soTimeout = 15_000
                        Wire.answer(s, secret) { req ->
                            when (req.op) {
                                "ping" -> Wire.Response(Wire.VERSION, "uid=$uid")
                                "exec" ->
                                    if (Commands.isAllowed(req.args)) runner(req.args)
                                    else Wire.Response(-2, "", "Not allowed")
                                "watch" -> {
                                    stay = true
                                    Wire.Response(Wire.VERSION)
                                }
                                "exit" -> {
                                    leaving = true
                                    Wire.Response(0)
                                }
                                else -> Wire.Response(-3, "", "Unknown request")
                            }
                        }
                        // AutoSwitch keeps this open to notice if the helper dies. Just wait until it closes.
                        if (stay) {
                            s.soTimeout = 0
                            s.getInputStream().read()
                        }
                    }
                }
                if (leaving) {
                    runCatching { server.close() }
                    exit()
                }
            }
        }
    }

    /** Runs one allowed command as the shell user. */
    fun run(cmd: List<String>): Wire.Response = try {
        val pb = ProcessBuilder(cmd)
        // Children don't need (and shouldn't see) how the helper was started.
        pb.environment().remove("CLASSPATH")
        pb.environment().remove(SECRET_ENV)
        val p = pb.start()
        p.outputStream.close()
        val out = StringBuilder()
        val err = StringBuilder()
        val tOut = thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }
        val tErr = thread { runCatching { err.append(p.errorStream.bufferedReader().readText()) } }
        if (!p.waitFor(Commands.timeoutMs(cmd), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            Wire.Response(-1, out.toString(), "Timed out")
        } else {
            tOut.join(1_000)
            tErr.join(1_000)
            Wire.Response(p.exitValue(), out.toString().trim(), err.toString().trim())
        }
    } catch (t: Throwable) {
        Wire.Response(-1, "", t.javaClass.simpleName + ": " + (t.message ?: ""))
    }
}
