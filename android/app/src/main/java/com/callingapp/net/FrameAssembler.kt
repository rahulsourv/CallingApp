package com.callingapp.net

import java.nio.ByteBuffer
import java.util.TreeMap

/**
 * Receiver side of the protocol. Runs entirely on the transport's receive thread.
 *
 *  - Rebuilds frames from fragments.
 *  - Detects missing sequence numbers and NACKs them (with retries, spaced by RTT).
 *  - Delivers frames strictly in order and only when complete. It never hands the decoder a
 *    broken frame, so there are no smeared/blocky artefacts.
 *  - If a frame can't be completed in time, it skips to the next complete keyframe and sends a PLI.
 */
class FrameAssembler(private val stats: Stats, private val out: Output) {

    interface Output {
        fun onStreamConfig(cfg: StreamConfig)
        fun onFrame(data: ByteArray, keyFrame: Boolean, captureUs: Long)
        fun sendNack(seqs: IntArray, n: Int)
        fun requestKeyFrame()
    }

    private class Partial(val count: Int, val key: Boolean, val captureUs: Long) {
        val parts = arrayOfNulls<ByteArray>(count)
        var got = 0
        val complete get() = got == count
    }

    private class Miss(val detectedNs: Long) {
        var lastNackNs = 0L
        var tries = 0
    }

    private val frames = TreeMap<Int, Partial>()
    private val missing = LinkedHashMap<Int, Miss>()
    private val nackBuf = IntArray(Proto.MAX_NACK_PER_PACKET)
    private var highestSeq = Int.MIN_VALUE
    private var nextFrame = 0
    private var waitingKey = true
    private var blockedSinceNs = 0L
    private var lastPliNs = 0L
    private var config: StreamConfig? = null
    @Volatile private var resync = false

    /** Drop frames until the next keyframe (e.g. a new decoder was attached). Thread-safe. */
    fun requestResync() { resync = true }

    /** Smoothed round-trip time, set by the session from PING/PONG. */
    @Volatile var rttNs = 10_000_000L

    fun onPacket(buf: ByteArray, len: Int, nowNs: Long) {
        val bb = ByteBuffer.wrap(buf, 0, len)
        if (resync) { resync = false; waitingKey = true }
        val type = bb.get()
        val flags = bb.get().toInt()
        val seq = bb.getInt()
        trackSeq(seq, nowNs)
        when (type) {
            Proto.T_CONFIG, Proto.T_CONFIG2 -> {
                val cfg = StreamConfig.read(bb)
                if (cfg != config) {
                    config = cfg
                    waitingKey = true // new decoder needs a fresh keyframe
                    out.onStreamConfig(cfg)
                }
                tryDeliver(nowNs)
            }
            Proto.T_VIDEO, Proto.T_VIDEO2 -> {
                if (len < Proto.VIDEO_HDR) return
                val frameId = bb.getInt()
                val idx = bb.getShort().toInt() and 0xFFFF
                val count = bb.getShort().toInt() and 0xFFFF
                val captureUs = bb.getLong()
                if (count == 0 || idx >= count) return
                if (!waitingKey && frameId < nextFrame) {
                    if (frameId < nextFrame - 100_000) reset() else return // sender restarted, or a late duplicate
                }
                val p = frames.getOrPut(frameId) { Partial(count, (flags and Proto.F_KEY) != 0, captureUs) }
                if (idx >= p.count || p.parts[idx] != null) return
                p.parts[idx] = buf.copyOfRange(Proto.VIDEO_HDR, len)
                p.got++
                if (p.complete) tryDeliver(nowNs)
                else if (frameId > nextFrame && blockedSinceNs == 0L && !waitingKey) blockedSinceNs = nowNs
            }
        }
    }

    private fun reset() {
        frames.clear(); missing.clear()
        highestSeq = Int.MIN_VALUE
        waitingKey = true
        blockedSinceNs = 0
    }

    private fun trackSeq(seq: Int, now: Long) {
        if (highestSeq == Int.MIN_VALUE) { highestSeq = seq; return }
        if (seq > highestSeq) {
            val gap = seq - highestSeq - 1
            if (gap in 1..MAX_GAP) {
                for (s in highestSeq + 1 until seq) missing[s] = Miss(now)
                stats.missingDetected.addAndGet(gap.toLong())
            } else if (gap > MAX_GAP) {
                missing.clear() // huge jump: don't try to repair, resync on a keyframe
            }
            highestSeq = seq
        } else if (seq < highestSeq - 1_000_000) {
            reset(); highestSeq = seq // peer restarted its counter
        } else if (missing.remove(seq) != null) {
            stats.recovered.incrementAndGet()
        }
    }

    private fun tryDeliver(now: Long) {
        while (true) {
            if (waitingKey) {
                if (config == null) return
                val k = frames.entries.firstOrNull { it.value.key && it.value.complete }?.key ?: return
                while (frames.isNotEmpty() && frames.firstKey() < k) frames.pollFirstEntry()
                nextFrame = k
                waitingKey = false
                blockedSinceNs = 0
            }
            val p = frames[nextFrame]
            if (p != null && p.complete) {
                frames.remove(nextFrame)
                out.onFrame(join(p), p.key, p.captureUs)
                stats.framesAssembled.incrementAndGet()
                nextFrame++
                blockedSinceNs = 0
                continue
            }
            if (blockedSinceNs == 0L && frames.isNotEmpty() && frames.lastKey() > nextFrame) blockedSinceNs = now
            return
        }
    }

    fun onTick(now: Long) {
        sendNacks(now)
        if (!waitingKey && blockedSinceNs != 0L) {
            val maxWait = (rttNs * 4).coerceIn(MIN_WAIT_NS, MAX_WAIT_NS)
            if (now - blockedSinceNs > maxWait) {
                stats.framesSkipped.incrementAndGet()
                waitingKey = true
                blockedSinceNs = 0
                tryDeliver(now)
            }
        }
        if (waitingKey && now - lastPliNs > PLI_INTERVAL_NS) {
            lastPliNs = now
            out.requestKeyFrame()
            stats.pliSent.incrementAndGet()
        }
        if (frames.size > 2000) { frames.clear(); waitingKey = true }
    }

    private fun sendNacks(now: Long) {
        if (missing.isEmpty()) return
        val retryNs = maxOf(rttNs * 3 / 2, MIN_RETRY_NS)
        var n = 0
        val it = missing.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val m = e.value
            if ((m.tries >= MAX_TRIES && now - m.lastNackNs > retryNs * 8) || now - m.detectedNs > GIVE_UP_NS) {
                it.remove(); stats.unrecovered.incrementAndGet(); continue
            }
            if (now - m.detectedNs < REORDER_NS) continue
            // Exponential backoff: 1x, 2x, 4x, 8x the retry interval, so a slow retransmission isn't given up on.
            if (m.tries > 0 && now - m.lastNackNs < retryNs shl minOf(m.tries - 1, 3)) continue
            m.tries++; m.lastNackNs = now
            nackBuf[n++] = e.key
            if (n == nackBuf.size) { out.sendNack(nackBuf, n); n = 0 }
        }
        if (n > 0) out.sendNack(nackBuf, n)
    }

    private fun join(p: Partial): ByteArray {
        var total = 0
        for (part in p.parts) total += part!!.size
        val out = ByteArray(total)
        var off = 0
        for (part in p.parts) { System.arraycopy(part!!, 0, out, off, part.size); off += part.size }
        return out
    }

    companion object {
        private const val MAX_GAP = 5000
        private const val REORDER_NS = 2_000_000L
        private const val MIN_RETRY_NS = 8_000_000L
        private const val MAX_TRIES = 15
        private const val GIVE_UP_NS = 1_500_000_000L
        private const val MIN_WAIT_NS = 80_000_000L
        private const val MAX_WAIT_NS = 400_000_000L
        private const val PLI_INTERVAL_NS = 300_000_000L
    }
}
