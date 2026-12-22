package com.darsh.autoswitch.helper

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How the app and the helper talk over 127.0.0.1. Both sides prove they know the shared secret
 * without ever sending it, so another app listening on (or connecting to) the port learns nothing:
 *
 *   helper → app:  "ASW1", helper nonce (16 bytes)
 *   app → helper:  app nonce (16), request length, request, HMAC("req" + helper nonce + app nonce + request)
 *   helper → app:  response length, response, HMAC("res" + app nonce + helper nonce + response)
 *
 * No Android classes here: the helper runs this inside a plain app_process.
 */
object Wire {
    /** Bumped when the helper's behaviour changes, so the app knows to restart an older one. */
    const val VERSION = 1

    /** 127.0.0.1, spelled out: Android's own "loopback address" is the IPv6 one, which some phones switch off. */
    val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private val MAGIC = "ASW1".toByteArray()
    private const val NONCE = 16
    private const val MAX = 64 * 1024
    private const val MAX_TEXT = 16_000
    private val random = SecureRandom()

    class Request(val op: String, val args: List<String> = emptyList())
    class Response(val code: Int, val out: String = "", val err: String = "")

    fun newSecret(): String = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun mac(secret: String, label: String, vararg parts: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        m.update(label.toByteArray())
        parts.forEach(m::update)
        return m.doFinal()
    }

    private fun encode(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(block) }.toByteArray()

    private fun clip(s: String) = if (s.length > MAX_TEXT) s.take(MAX_TEXT) else s

    private fun DataInputStream.readBlock(): ByteArray {
        val n = readInt()
        if (n < 0 || n > MAX) throw IOException("Bad length")
        return ByteArray(n).also(::readFully)
    }

    private fun DataInputStream.readBytes(n: Int) = ByteArray(n).also(::readFully)

    // ---------------------------------------------------------------- app side

    /** Sends [req] and returns the helper's answer, or null if nothing trustworthy answered. */
    fun call(socket: Socket, secret: String, req: Request): Response? {
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = DataOutputStream(socket.getOutputStream().buffered())
        if (!input.readBytes(MAGIC.size).contentEquals(MAGIC)) return null
        val helperNonce = input.readBytes(NONCE)
        val appNonce = ByteArray(NONCE).also(random::nextBytes)
        val body = encode {
            writeUTF(req.op)
            writeInt(req.args.size)
            req.args.forEach { writeUTF(it) }
        }
        output.write(appNonce)
        output.writeInt(body.size)
        output.write(body)
        output.write(mac(secret, "req", helperNonce, appNonce, body))
        output.flush()

        val reply = input.readBlock()
        val tag = input.readBytes(32)
        if (!MessageDigest.isEqual(tag, mac(secret, "res", appNonce, helperNonce, reply))) return null
        val r = DataInputStream(reply.inputStream())
        return Response(r.readInt(), r.readUTF(), r.readUTF())
    }

    // ---------------------------------------------------------------- helper side

    /** Answers one connection. Requests that don't carry a valid HMAC are dropped without a reply. */
    fun answer(socket: Socket, secret: String, handle: (Request) -> Response) {
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = DataOutputStream(socket.getOutputStream().buffered())
        val helperNonce = ByteArray(NONCE).also(random::nextBytes)
        output.write(MAGIC)
        output.write(helperNonce)
        output.flush()

        val appNonce = input.readBytes(NONCE)
        val body = input.readBlock()
        val tag = input.readBytes(32)
        if (!MessageDigest.isEqual(tag, mac(secret, "req", helperNonce, appNonce, body))) return

        val b = DataInputStream(body.inputStream())
        val op = b.readUTF()
        val argc = b.readInt()
        if (argc < 0 || argc > 64) return
        val req = Request(op, List(argc) { b.readUTF() })

        val res = handle(req)
        val reply = encode {
            writeInt(res.code)
            writeUTF(clip(res.out))
            writeUTF(clip(res.err))
        }
        output.writeInt(reply.size)
        output.write(reply)
        output.write(mac(secret, "res", appNonce, helperNonce, reply))
        output.flush()
    }
}
