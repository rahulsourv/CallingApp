package com.callingapp.net

import android.os.Process
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import com.callingapp.data.WsClient
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * One UDP socket per call.
 *  - Media packets go through a pacer so a big keyframe never hits Wi-Fi as one burst.
 *  - Every media packet is kept in a history ring so NACKed packets can be resent.
 *  - Retransmissions jump to the front of the pacer queue.
 *  - Packets are DSCP-marked AF41 (video), which maps to the Wi-Fi WMM "video" access category.
 */
class Transport(private val bindPort: Int, private val stats: Stats) {

    interface Listener {
        /** buf is reused after return: copy what you keep. Called on the receive thread. */
        fun onPacket(buf: ByteArray, len: Int, from: InetSocketAddress)
        /** Called about every 4 ms on the receive thread. */
        fun onTick(nowNs: Long)
    }

    @Volatile var peer: InetSocketAddress? = null
    @Volatile var listener: Listener? = null
    @Volatile var simulatedLoss = 0.0
    @Volatile var pacingBps = 60_000_000L

    private val socket = DatagramSocket(null)
    private val queue = LinkedBlockingDeque<ByteArray>()
    private val history = arrayOfNulls<ByteArray>(HISTORY)
    private val historySeq = IntArray(HISTORY) { -1 }
    private var seq = 0 // touched only by the media (encoder) thread
    // stream 2: the camera while the screen is shared
    private val history2 = arrayOfNulls<ByteArray>(HISTORY2)
    private val historySeq2 = IntArray(HISTORY2) { -1 }
    private var seq2 = 0
    @Volatile private var running = false
    private var rx: Thread? = null
    private var tx: Thread? = null

    @Volatile private var started = false

    // ---------------------------------------------------------------- relay over WebSocket
    // For servers that can't do UDP (Render): datagrams to [wsRelayAddr] travel as WebSocket messages.
    // Received ones are queued and handled on the receive thread like any datagram.

    val wsRelayAddr: InetSocketAddress = InetSocketAddress.createUnresolved("ws-relay", 1)
    @Volatile private var wsRelay: WsClient? = null
    private val wsIn = ConcurrentLinkedQueue<ByteArray>()

    fun useWsRelay(host: String, port: Int, secure: Boolean, path: String) {
        if (wsRelay != null) return
        connectWsRelay(host, port, secure, path)
    }

    private fun connectWsRelay(host: String, port: Int, secure: Boolean, path: String) {
        val ws = WsClient(host, port, path, object : WsClient.Listener {
            override fun onOpen() { Log.i(TAG, "WebSocket relay connected") }
            override fun onText(text: String) = Unit
            override fun onBinary(data: ByteArray) { if (wsIn.size < 4096) wsIn.add(data) }
            override fun onClosed(reason: String) {
                Log.w(TAG, "WebSocket relay closed: $reason")
                if (running) thread(name = "ws-relay-retry") {
                    Thread.sleep(1000)
                    if (running) connectWsRelay(host, port, secure, path)
                }
            }
        }, secure)
        wsRelay = ws
        ws.connect()
    }

    /** Sends one datagram, over UDP or the WebSocket relay. */
    private fun out(p: ByteArray, len: Int, dst: InetSocketAddress): Boolean =
        if (dst === wsRelayAddr) wsRelay?.sendBinary(p, len) == true
        else try { socket.send(DatagramPacket(p, len, dst)); true } catch (_: IOException) { false }

    fun start() {
        if (started) return
        started = true
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(bindPort))
        socket.receiveBufferSize = 8 shl 20
        socket.sendBufferSize = 8 shl 20
        try { socket.trafficClass = 0x88 } catch (e: Exception) { Log.w(TAG, "DSCP not allowed", e) }
        socket.soTimeout = 4
        running = true
        rx = thread(name = "udp-rx") { rxLoop() }
        tx = thread(name = "udp-pacer") { txLoop() }
        Log.i(TAG, "bound :${socket.localPort} rcvbuf=${socket.receiveBufferSize} sndbuf=${socket.sendBufferSize}")
    }

    fun close() {
        if (!running && socket.isClosed) return
        running = false
        wsRelay?.close(); wsRelay = null
        socket.close()
        rx?.join(500); tx?.join(500)
    }

    // ---------------------------------------------------------------- sending media (encoder thread)

    fun sendConfig(cfg: StreamConfig, stream: Int = 0) {
        val p = ByteArray(Proto.MAX_DATAGRAM)
        val bb = ByteBuffer.wrap(p)
        val s = if (stream == 0) seq++ else seq2++
        bb.put(if (stream == 0) Proto.T_CONFIG else Proto.T_CONFIG2); bb.put(0); bb.putInt(s)
        cfg.write(bb)
        val pkt = p.copyOf(bb.position())
        remember(s, pkt, stream)
        queue.offerLast(pkt)
    }

    fun sendVideoFrame(frameId: Int, data: ByteArray, keyFrame: Boolean, captureUs: Long, stream: Int = 0) {
        val count = max(1, (data.size + Proto.VIDEO_PAYLOAD - 1) / Proto.VIDEO_PAYLOAD)
        var off = 0
        for (i in 0 until count) {
            val len = min(Proto.VIDEO_PAYLOAD, data.size - off)
            val p = ByteArray(Proto.VIDEO_HDR + len)
            val bb = ByteBuffer.wrap(p)
            val s = if (stream == 0) seq++ else seq2++
            bb.put(if (stream == 0) Proto.T_VIDEO else Proto.T_VIDEO2)
            bb.put((if (keyFrame) Proto.F_KEY else 0).toByte())
            bb.putInt(s); bb.putInt(frameId)
            bb.putShort(i.toShort()); bb.putShort(count.toShort())
            bb.putLong(captureUs)
            System.arraycopy(data, off, p, Proto.VIDEO_HDR, len)
            off += len
            remember(s, p, stream)
            queue.offerLast(p)
        }
    }

    private fun remember(s: Int, p: ByteArray, stream: Int) {
        if (stream == 0) synchronized(history) {
            val i = s and (HISTORY - 1)
            history[i] = p; historySeq[i] = s
        } else synchronized(history2) {
            val i = s and (HISTORY2 - 1)
            history2[i] = p; historySeq2[i] = s
        }
    }

    /** Resend packets the peer reported missing. Called on the receive thread. */
    fun retransmit(seqs: IntArray, n: Int, stream: Int = 0) {
        val h = if (stream == 0) history else history2
        val hs = if (stream == 0) historySeq else historySeq2
        for (k in 0 until n) {
            val s = seqs[k]
            val orig = synchronized(h) {
                val i = s and (h.size - 1)
                if (hs[i] == s) h[i] else null
            } ?: continue
            val copy = orig.copyOf()
            copy[1] = (copy[1].toInt() or Proto.F_RTX).toByte()
            queue.offerFirst(copy)
            stats.rtxPackets.incrementAndGet()
        }
    }

    val localPort: Int get() = socket.localPort

    /** Send straight to a given address (connectivity probes, relay binding). */
    fun sendTo(addr: InetSocketAddress, p: ByteArray, len: Int = p.size) {
        if (!out(p, len, addr)) stats.sendErrors.incrementAndGet()
    }

    /** Small control packets bypass the pacer. */
    fun sendControl(p: ByteArray, len: Int = p.size) {
        val dst = peer ?: return
        if (!out(p, len, dst)) stats.sendErrors.incrementAndGet()
    }

    // ---------------------------------------------------------------- threads

    private fun txLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        var next = System.nanoTime()
        while (running) {
            val p = try { queue.pollFirst(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null } ?: continue
            val dst = peer ?: continue
            var now = System.nanoTime()
            if (next > now) { LockSupport.parkNanos(next - now); now = System.nanoTime() }
            if (out(p, p.size, dst)) {
                stats.sentBytes.addAndGet(p.size.toLong())
                stats.sentPackets.incrementAndGet()
            } else {
                if (!running) break
                stats.sendErrors.incrementAndGet()
            }
            // Allow a small burst credit (BURST_NS) but otherwise space packets at pacingBps.
            next = max(next, now - BURST_NS) + p.size * 8L * 1_000_000_000L / pacingBps
        }
    }

    private fun rxLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val buf = ByteArray(2048)
        val dp = DatagramPacket(buf, buf.size)
        var lastTick = 0L
        while (running) {
            while (true) {
                val p = wsIn.poll() ?: break
                deliver(p, p.size, wsRelayAddr)
            }
            try {
                dp.setLength(buf.size)
                socket.receive(dp)
                deliver(buf, dp.length, dp.socketAddress as InetSocketAddress)
            } catch (_: SocketTimeoutException) {
            } catch (e: IOException) {
                if (!running) break
                Log.w(TAG, "receive", e)
            }
            val now = System.nanoTime()
            if (now - lastTick >= 4_000_000L) {
                lastTick = now
                listener?.onTick(now)
            }
        }
    }

    private fun deliver(buf: ByteArray, len: Int, from: InetSocketAddress) {
        if (len < 2 && !(len == 1 && buf[0] == Proto.RELAY_BOUND)) return // the relay's "bound" reply is 1 byte
        val t = buf[0]
        val media = t == Proto.T_VIDEO || t == Proto.T_CONFIG || t == Proto.T_VIDEO2 || t == Proto.T_CONFIG2
        if (media && simulatedLoss > 0 && Random.nextDouble() < simulatedLoss) {
            stats.simDropped.incrementAndGet()
            return
        }
        if (media) {
            stats.recvMediaBytes.addAndGet(len.toLong())
            stats.recvMediaPackets.incrementAndGet()
        }
        listener?.onPacket(buf, len, from)
    }

    companion object {
        private const val TAG = "Transport"
        private const val HISTORY = 1 shl 15 // ~32k packets ≈ 8 s of 40 Mbps video
        private const val HISTORY2 = 1 shl 12
        private const val BURST_NS = 2_000_000L
    }
}
