package com.callingapp.net

import android.media.MediaFormat
import java.nio.ByteBuffer

/**
 * Callingapp real-time media protocol (v0), carried in UDP datagrams of at most 1200 bytes
 * (fits any path MTU, so we never get IP fragmentation).
 *
 * Common header: [type:1][flags:1]
 *
 * VIDEO  : [type][flags][seq:4][frameId:4][fragIdx:2][fragCount:2][captureUs:8][payload...]   (22 B header)
 * CONFIG : [type][flags][seq:4][codec:1][width:2][height:2][rotation:2][fps:1][csdLen:2][csd...]
 * NACK   : [type][0][count:2][seq:4 * count]          receiver -> sender: "resend these"
 * PLI    : [type][0]                                   receiver -> sender: "I need a keyframe"
 * PING   : [type][0][t0Us:8]                           RTT + clock offset
 * PONG   : [type][0][t0Us:8][t1Us:8]
 *
 * seq is one counter over all media packets (VIDEO + CONFIG) so the receiver can detect any gap.
 * Stream 2 (the sharer's camera while their screen is stream 1) uses VIDEO2/CONFIG2/NACK2/PLI2:
 * same layouts, its own seq counter.
 * STATE  : [type][flags]   flags bit0 = my camera is on (sent with every PING and on change)
 * flags: bit0 = keyframe, bit1 = retransmission.
 */
object Proto {
    const val T_VIDEO: Byte = 1
    const val T_CONFIG: Byte = 2
    const val T_NACK: Byte = 3
    const val T_PLI: Byte = 4
    const val T_PING: Byte = 5
    const val T_PONG: Byte = 6
    const val T_AUDIO: Byte = 7       // [type][flags][seq:4][captureUs:8][pcm s16le mono 48 kHz, 10 ms]
    const val T_VIDEO2: Byte = 8
    const val T_CONFIG2: Byte = 9
    const val T_NACK2: Byte = 0x0A
    const val T_PLI2: Byte = 0x0B
    const val T_STATE: Byte = 0x0C
    const val T_PROBE: Byte = 0x10    // [type][0][nonce:8]  direct-path connectivity check
    const val T_PROBE_ACK: Byte = 0x11
    const val RELAY_BIND: Byte = 0xF0.toByte()   // [type][side:1][token:16]
    const val RELAY_BOUND: Byte = 0xF1.toByte()
    const val AUDIO_HDR = 14

    const val F_KEY = 1
    const val F_RTX = 2

    const val MAX_DATAGRAM = 1200
    const val VIDEO_HDR = 22
    const val MEDIA_SEQ_OFFSET = 2
    const val VIDEO_PAYLOAD = MAX_DATAGRAM - VIDEO_HDR
    const val MAX_NACK_PER_PACKET = 256
}

data class StreamConfig(
    val codec: Int, // 0 = H.264, 1 = HEVC
    val width: Int,
    val height: Int,
    val rotation: Int,
    val fps: Int,
    val csd: ByteArray,
    val screen: Boolean = false, // screen share (show whole frame, never crop)
) {
    val mime: String get() = if (codec == 1) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    val codecLabel: String get() = if (codec == 1) "HEVC" else "H.264"

    fun write(bb: ByteBuffer) {
        bb.put((codec or if (screen) 0x80 else 0).toByte())
        bb.putShort(width.toShort()); bb.putShort(height.toShort()); bb.putShort(rotation.toShort())
        bb.put(fps.toByte())
        bb.putShort(csd.size.toShort()); bb.put(csd)
    }

    override fun equals(other: Any?): Boolean =
        other is StreamConfig && codec == other.codec && width == other.width && height == other.height &&
            rotation == other.rotation && fps == other.fps && screen == other.screen && csd.contentEquals(other.csd)

    override fun hashCode(): Int = ((codec * 31 + width) * 31 + height) * 31 + csd.contentHashCode()

    companion object {
        fun codecId(mime: String) = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) 1 else 0

        fun read(bb: ByteBuffer): StreamConfig {
            val c0 = bb.get().toInt() and 0xFF
            val codec = c0 and 0x7F
            val w = bb.getShort().toInt() and 0xFFFF
            val h = bb.getShort().toInt() and 0xFFFF
            val rot = bb.getShort().toInt()
            val fps = bb.get().toInt() and 0xFF
            val n = bb.getShort().toInt() and 0xFFFF
            val csd = ByteArray(n).also { bb.get(it) }
            return StreamConfig(codec, w, h, rot, fps, csd, screen = c0 and 0x80 != 0)
        }
    }
}
