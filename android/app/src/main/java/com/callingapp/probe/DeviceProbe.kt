package com.callingapp.probe

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Range
import android.util.Size
import com.callingapp.media.EncodeConfig
import kotlin.math.abs
import kotlin.math.roundToInt

/** Quality tier this phone can *send*. Receiving (decoding) is much cheaper and is checked separately. */
enum class Tier { ULTRA, HIGH, MEDIUM, LOW }

data class CodecProbe(
    val mime: String,
    val name: String,
    val hardware: Boolean,
    val fps1080: Int,
    val fps720: Int,
    val fps540: Int,
    val cbr: Boolean,
    val vbr: Boolean,
    val lowLatency: Boolean,
    val maxBitrate: Int,
)

data class CameraProbe(
    val id: String,
    val sensorOrientation: Int,
    val realtimeTimestamps: Boolean,
    val sizes: List<Size>,
    val fpsRanges: List<Range<Int>>,
    val maxFps1080: Int,
    val maxFps720: Int,
) {
    /** Closest camera output size to the wanted one, preferring the same aspect ratio. */
    fun bestSize(w: Int, h: Int): Size {
        sizes.firstOrNull { it.width == w && it.height == h }?.let { return it }
        val want = w.toDouble() / h
        return sizes
            .filter { abs(it.width.toDouble() / it.height - want) < 0.02 && it.width <= w }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { abs(it.width * it.height - w * h) }
            ?: Size(w, h)
    }
}

data class ProbeReport(
    val model: String,
    val soc: String,
    val sdk: Int,
    val ramGb: Double,
    val lowRam: Boolean,
    val hevcEnc: CodecProbe?,
    val avcEnc: CodecProbe?,
    val hevcDec: CodecProbe?,
    val avcDec: CodecProbe?,
    val camera: CameraProbe?,
    val tier: Tier,
    val recommended: EncodeConfig?,
) {
    fun text(): String = buildString {
        appendLine("Device  $model  ($soc)  Android API $sdk")
        appendLine("RAM     %.1f GB%s".format(ramGb, if (lowRam) "  [low-RAM device]" else ""))
        fun codec(label: String, c: CodecProbe?) {
            if (c == null) { appendLine("$label  none"); return }
            appendLine(
                "$label  ${c.name}${if (c.hardware) " [HW]" else " [SW]"}\n" +
                    "         1080p≤${c.fps1080}fps 720p≤${c.fps720}fps 540p≤${c.fps540}fps" +
                    "  max ${c.maxBitrate / 1_000_000}Mbps" +
                    (if (c.cbr) " CBR" else "") + (if (c.vbr) " VBR" else "") +
                    (if (c.lowLatency) " low-latency" else "")
            )
        }
        codec("HEVC enc", hevcEnc)
        codec("H264 enc", avcEnc)
        codec("HEVC dec", hevcDec)
        codec("H264 dec", avcDec)
        if (camera != null) {
            appendLine("Front cam id=${camera.id} orient=${camera.sensorOrientation}° ts=${if (camera.realtimeTimestamps) "realtime" else "monotonic"}")
            appendLine("         1080p≤${camera.maxFps1080}fps 720p≤${camera.maxFps720}fps  AE ranges ${camera.fpsRanges.joinToString(" ")}")
        } else appendLine("Front cam  none")
        appendLine("TIER    $tier")
        recommended?.let {
            append("Default ${if (it.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H.264"} ${it.width}x${it.height}@${it.fps} ${it.bitrate / 1_000_000} Mbps")
        }
    }
}

object DeviceProbe {

    fun run(ctx: Context): ProbeReport {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val ramGb = mem.totalMem / 1024.0 / 1024.0 / 1024.0
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE

        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val hevcEnc = probeCodec(list, MediaFormat.MIMETYPE_VIDEO_HEVC, encoder = true)
        val avcEnc = probeCodec(list, MediaFormat.MIMETYPE_VIDEO_AVC, encoder = true)
        val hevcDec = probeCodec(list, MediaFormat.MIMETYPE_VIDEO_HEVC, encoder = false)
        val avcDec = probeCodec(list, MediaFormat.MIMETYPE_VIDEO_AVC, encoder = false)
        val cam = try { probeFrontCamera(ctx) } catch (_: Exception) { null }

        val (tier, rec) = chooseTier(hevcEnc, avcEnc, cam, ramGb)
        return ProbeReport(
            Build.MANUFACTURER + " " + Build.MODEL, soc, Build.VERSION.SDK_INT, ramGb, am.isLowRamDevice,
            hevcEnc, avcEnc, hevcDec, avcDec, cam, tier, rec,
        )
    }

    private fun chooseTier(hevc: CodecProbe?, avc: CodecProbe?, cam: CameraProbe?, ramGb: Double): Pair<Tier, EncodeConfig?> {
        val camFps1080 = cam?.maxFps1080 ?: 30
        val camFps720 = cam?.maxFps720 ?: 30
        fun cfg(c: CodecProbe, w: Int, h: Int, fps: Int, mbps: Double): EncodeConfig {
            val size = cam?.bestSize(w, h) ?: Size(w, h)
            val bps = (mbps * 1_000_000).toInt().coerceAtMost(c.maxBitrate)
            return EncodeConfig(c.name, c.mime, size.width, size.height, fps, bps, cbr = false)
        }
        val hw = { c: CodecProbe? -> c != null && c.hardware }
        return when {
            hw(hevc) && hevc!!.fps1080 >= 60 && camFps1080 >= 60 && ramGb >= 5.5 ->
                Tier.ULTRA to cfg(hevc, 1920, 1080, 60, 30.0)
            hw(hevc) && hevc!!.fps1080 >= 30 && camFps1080 >= 30 ->
                Tier.HIGH to cfg(hevc, 1920, 1080, 30, 16.0)
            hw(avc) && avc!!.fps1080 >= 30 && camFps1080 >= 30 ->
                Tier.HIGH to cfg(avc, 1920, 1080, 30, 20.0)
            hw(hevc) && hevc!!.fps720 >= 30 && camFps720 >= 30 ->
                Tier.MEDIUM to cfg(hevc, 1280, 720, 30, 7.0)
            hw(avc) && avc!!.fps720 >= 30 ->
                Tier.MEDIUM to cfg(avc, 1280, 720, 30, 8.0)
            avc != null ->
                Tier.LOW to cfg(avc, 960, 540, 30, 3.0)
            else -> Tier.LOW to null
        }
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated
        val n = info.name.lowercase()
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw."))
    }

    private fun probeCodec(list: Array<MediaCodecInfo>, mime: String, encoder: Boolean): CodecProbe? {
        val candidates = list.filter { info ->
            info.isEncoder == encoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                !info.name.lowercase().contains("secure")
        }
        val info = candidates.firstOrNull { isHardware(it) } ?: candidates.firstOrNull() ?: return null
        val caps = info.getCapabilitiesForType(mime)
        val v = caps.videoCapabilities ?: return null
        val enc = if (encoder) caps.encoderCapabilities else null
        return CodecProbe(
            mime = mime,
            name = info.name,
            hardware = isHardware(info),
            fps1080 = maxFps(v, 1920, 1080),
            fps720 = maxFps(v, 1280, 720),
            fps540 = maxFps(v, 960, 540),
            cbr = enc?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) ?: false,
            vbr = enc?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) ?: false,
            lowLatency = if (!encoder && Build.VERSION.SDK_INT >= 30)
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) else false,
            maxBitrate = v.bitrateRange.upper,
        )
    }

    /** Best estimate of the sustained frame rate a codec can do at a size. */
    private fun maxFps(v: MediaCodecInfo.VideoCapabilities, w: Int, h: Int): Int {
        if (!v.isSizeSupported(w, h)) return 0
        val steps = intArrayOf(120, 60, 30, 24)
        if (Build.VERSION.SDK_INT >= 29) {
            val pps = v.supportedPerformancePoints
            if (!pps.isNullOrEmpty()) {
                for (f in steps) {
                    val want = MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, f)
                    if (pps.any { it.covers(want) }) return f
                }
            }
        }
        val measured = try { v.getAchievableFrameRatesFor(w, h) } catch (_: Exception) { null }
        if (measured != null) return measured.upper.roundToInt()
        for (f in steps) if (v.areSizeAndRateSupported(w, h, f.toDouble())) return f
        return 0
    }

    private fun probeFrontCamera(ctx: Context): CameraProbe? {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: cm.cameraIdList.firstOrNull() ?: return null
        val ch = cm.getCameraCharacteristics(id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = (map.getOutputSizes(MediaCodec::class.java) ?: map.getOutputSizes(SurfaceTexture::class.java))
            ?.toList().orEmpty().sortedByDescending { it.width * it.height }
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val aeMax = ranges.maxOfOrNull { it.upper } ?: 30
        fun fpsFor(w: Int, h: Int): Int {
            val s = sizes.firstOrNull { it.width == w && it.height == h } ?: return 0
            val dur = try { map.getOutputMinFrameDuration(MediaCodec::class.java, s) } catch (_: Exception) { 0L }
            val bySize = if (dur > 0) (1e9 / dur).roundToInt() else 30
            return minOf(bySize, aeMax)
        }
        return CameraProbe(
            id = id,
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270,
            realtimeTimestamps = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            sizes = sizes,
            fpsRanges = ranges,
            maxFps1080 = fpsFor(1920, 1080),
            maxFps720 = fpsFor(1280, 720),
        )
    }
}
