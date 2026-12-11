package com.callingapp.data

import android.util.Base64
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Minimal RFC 6455 WebSocket client (no third-party libraries).
 * One reader thread per connection; send() is thread-safe.
 */
class WsClient(
    private val host: String,
    private val port: Int,
    private val path: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onClosed(reason: String)
    }

    private val rnd = SecureRandom()
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private val writeLock = Any()
    @Volatile private var closed = false

    fun connect() {
        thread(name = "ws-reader") {
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 8000)
                s.soTimeout = 75_000
                socket = s
                val input = BufferedInputStream(s.getInputStream())
                out = s.getOutputStream()
                handshake(input)
                listener.onOpen()
                readLoop(input)
            } catch (e: Exception) {
                close()
                listener.onClosed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun handshake(input: InputStream) {
        val keyBytes = ByteArray(16).also { rnd.nextBytes(it) }
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val req = "GET $path HTTP/1.1\r\nHost: $host:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n"
        out!!.write(req.toByteArray())
        out!!.flush()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0) throw EOFException("handshake EOF")
            head.append(c.toChar())
            if (head.length > 8192) throw IOException("handshake too long")
        }
        val lines = head.split("\r\n")
        if (!lines[0].contains(" 101 ")) throw IOException("server said: ${lines[0]}")
        val expect = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray()), Base64.NO_WRAP,
        )
        val accept = lines.firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()
        if (accept != expect) throw IOException("bad Sec-WebSocket-Accept")
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return b
    }

    private fun readLoop(input: InputStream) {
        var msg: java.io.ByteArrayOutputStream? = null
        while (!closed) {
            val h = readFully(input, 2)
            val fin = h[0].toInt() and 0x80 != 0
            val op = h[0].toInt() and 0x0F
            var len = (h[1].toInt() and 0x7F).toLong()
            if (len == 126L) {
                val b = readFully(input, 2); len = ((b[0].toLong() and 0xFF) shl 8) or (b[1].toLong() and 0xFF)
            } else if (len == 127L) {
                val b = readFully(input, 8); len = 0
                for (x in b) len = (len shl 8) or (x.toLong() and 0xFF)
            }
            if (len > MAX_MESSAGE) throw IOException("frame too large")
            val payload = readFully(input, len.toInt())
            when (op) {
                0x9 -> sendFrame(0xA, payload)
                0xA -> Unit
                0x8 -> { close(); listener.onClosed("server closed"); return }
                0x1, 0x2, 0x0 -> {
                    if (op != 0) msg = java.io.ByteArrayOutputStream()
                    msg?.write(payload)
                    if (fin) {
                        msg?.let { listener.onText(it.toString("UTF-8")) }
                        msg = null
                    }
                }
            }
        }
    }

    fun send(text: String): Boolean = try {
        sendFrame(0x1, text.toByteArray(Charsets.UTF_8)); true
    } catch (_: IOException) { false }

    fun ping(): Boolean = try { sendFrame(0x9, ByteArray(0)); true } catch (_: IOException) { false }

    private fun sendFrame(op: Int, payload: ByteArray) {
        val o = out ?: throw IOException("not connected")
        val mask = ByteArray(4).also { rnd.nextBytes(it) }
        val n = payload.size
        val hdr = java.io.ByteArrayOutputStream(14)
        hdr.write(0x80 or op)
        when {
            n < 126 -> hdr.write(0x80 or n)
            n <= 0xFFFF -> { hdr.write(0x80 or 126); hdr.write(n shr 8); hdr.write(n and 0xFF) }
            else -> { hdr.write(0x80 or 127); for (i in 7 downTo 0) hdr.write(((n.toLong() shr (8 * i)) and 0xFF).toInt()) }
        }
        hdr.write(mask)
        val masked = ByteArray(n) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
        synchronized(writeLock) {
            o.write(hdr.toByteArray())
            o.write(masked)
            o.flush()
        }
    }

    fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) {}
    }

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_MESSAGE = 4L shl 20
    }
}
