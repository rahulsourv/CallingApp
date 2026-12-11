package com.callingapp.net

import java.util.concurrent.atomic.AtomicLong

/** Counters shared by all threads of a call. The UI samples them to compute rates. */
class Stats {
    // sender
    val sentBytes = AtomicLong()
    val sentPackets = AtomicLong()
    val rtxPackets = AtomicLong()
    val encFrames = AtomicLong()
    val encKeyFrames = AtomicLong()
    val encBytes = AtomicLong()
    val pliReceived = AtomicLong()
    val sendErrors = AtomicLong()

    // receiver
    val recvMediaBytes = AtomicLong()
    val recvMediaPackets = AtomicLong()
    val missingDetected = AtomicLong()
    val recovered = AtomicLong()
    val unrecovered = AtomicLong()
    val nackPackets = AtomicLong()
    val pliSent = AtomicLong()
    val framesAssembled = AtomicLong()
    val framesSkipped = AtomicLong()
    val decFrames = AtomicLong()
    val simDropped = AtomicLong()
    val latencySumUs = AtomicLong()
    val latencyCount = AtomicLong()

    @Volatile var rttUs: Long = 0
    @Volatile var clockOffsetUs: Long = 0 // peer clock - my clock
    @Volatile var rxDesc: String = "waiting for video…"
    @Volatile var lastRawLatencyUs: Long = 0
    @Volatile var pathDesc: String = "connecting"

    private var last: LongArray? = null
    private var lastNs = 0L

    private fun snapshot() = longArrayOf(
        sentBytes.get(), sentPackets.get(), rtxPackets.get(), encFrames.get(), encBytes.get(),
        recvMediaBytes.get(), recvMediaPackets.get(), missingDetected.get(), decFrames.get(),
        latencySumUs.get(), latencyCount.get(),
    )

    /** Called from the UI thread only. */
    fun report(txDesc: String, extra: String): String {
        val now = System.nanoTime()
        val cur = snapshot()
        val prev = last ?: cur
        val dt = if (last == null) 1.0 else (now - lastNs) / 1e9
        last = cur; lastNs = now
        fun d(i: Int) = (cur[i] - prev[i]).toDouble()
        val sendMbps = d(0) * 8 / dt / 1e6
        val encMbps = d(4) * 8 / dt / 1e6
        val encFps = d(3) / dt
        val recvMbps = d(5) * 8 / dt / 1e6
        val decFps = d(8) / dt
        val lossPct = if (d(6) + d(7) > 0) 100.0 * d(7) / (d(6) + d(7)) else 0.0
        val lat = if (d(10) > 0) d(9) / d(10) / 1000.0 else Double.NaN
        val rtxPct = if (d(1) > 0) 100.0 * d(2) / d(1) else 0.0
        return buildString {
            appendLine("TX  $txDesc")
            appendLine("    enc %.1f fps  %.1f Mbps   wire %.1f Mbps  rtx %.2f%%".format(encFps, encMbps, sendMbps, rtxPct))
            appendLine("    keyframes ${encKeyFrames.get()}  PLI-in ${pliReceived.get()}")
            appendLine("RX  $rxDesc")
            appendLine("    dec %.1f fps  %.1f Mbps   net-loss %.2f%%".format(decFps, recvMbps, lossPct))
            appendLine("    recovered ${recovered.get()}  lost ${unrecovered.get()}  skipped ${framesSkipped.get()}  PLI-out ${pliSent.get()}")
            appendLine("PATH $pathDesc")
            appendLine("NET rtt %.1f ms   latency %s".format(rttUs / 1000.0, if (lat.isNaN()) "– (raw ${lastRawLatencyUs / 1000} ms)" else "%.0f ms (capture→decode)".format(lat)))
            if (simDropped.get() > 0) appendLine("    simulated drops ${simDropped.get()}")
            append(extra)
        }
    }
}
