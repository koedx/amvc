package app.softfog.amvc.engine.media

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** The facts about a video stream the decoder rule looks at. */
data class StreamFacts(
    /** FFmpeg codec name: h264, hevc, vp8, vp9, av1, mpeg2video, ... */
    val codec: String,
    val bits: Int,
    val chroma420: Boolean,
    val width: Int,
    val height: Int,
    /** Video bitrate (stated or estimated), bits per second. */
    val bitrate: Long?,
    val fps: Double?,
) {
    /** Bits per pixel per frame, or null when the bitrate is unknown. */
    val bitsPerPixel: Double?
        get() = bitrate?.let { it / (width.toDouble() * height * (fps ?: 25.0)) }

    companion object {
        fun of(source: SourceInfo, video: ProbedStream) = StreamFacts(
            codec = video.codec, bits = video.bits, chroma420 = video.chroma == "420",
            width = video.width, height = video.height, bitrate = source.videoBitrate, fps = video.fps,
        )
    }
}

/** What the rule needs from the device: its chip (Android hardware name), API level, and decoders. */
data class DeviceFacts(
    val hardwareName: String,
    val apiLevel: Int,
)

/** The decoder for one source: [hardware] names a MediaCodec decoder, or null for FFmpeg software. */
data class DecoderDecision(val hardware: String?, val reason: String) {
    val useHardware: Boolean get() = hardware != null
}

/**
 * v0.1 decoder rule (spec/04-engine.md, Decoder rule; D-056). Hardware means a vendor hardware
 * MediaCodec decoder that advertises the exact stream; [hardwareDecoder] is that decoder's name
 * (null when none does) and [hardwareP010] whether it gives 10-bit P010 pictures.
 */
object DecoderRule {
    /** The chip the rule's table was measured on (Keefe Score 7T). */
    const val MEASURED_CHIP = "mt8168"

    /** H.264 above 720p goes to hardware from this many bits per pixel per frame (about 2 Mbps at 1080p25). */
    const val H264_HARDWARE_BPP = 0.04

    private const val P720 = 1280L * 720

    fun decide(stream: StreamFacts, device: DeviceFacts, hardwareDecoder: String?, hardwareP010: Boolean): DecoderDecision {
        fun software(why: String) = DecoderDecision(null, "software: $why")
        fun hardware(why: String) =
            if (hardwareDecoder != null) DecoderDecision(hardwareDecoder, "hardware: $why")
            else software("no hardware decoder advertises this stream")
        val pixels = stream.width.toLong() * stream.height
        if (device.hardwareName.equals(MEASURED_CHIP, ignoreCase = true)) {
            return when {
                stream.bits > 8 -> software("${stream.bits}-bit (measured chip)")
                !stream.chroma420 -> software("not 4:2:0")
                stream.codec == "av1" -> software("AV1 (no hardware AV1 on the measured chip)")
                stream.codec !in setOf("h264", "hevc", "vp9") -> software("${stream.codec} (measured chip)")
                pixels <= P720 -> software("720p and below (measured chip)")
                stream.codec == "hevc" -> hardware("HEVC above 720p (measured chip)")
                stream.codec == "vp9" -> hardware("VP9 above 720p (measured chip)")
                else -> {
                    val bpp = stream.bitsPerPixel
                    when {
                        bpp == null -> hardware("H.264 above 720p, bitrate unknown (measured chip)")
                        bpp >= H264_HARDWARE_BPP -> hardware("H.264 above 720p at %.3f bits per pixel (measured chip)".format(bpp))
                        else -> software("H.264 above 720p at %.3f bits per pixel, below %.2f (measured chip)".format(bpp, H264_HARDWARE_BPP))
                    }
                }
            }
        }
        return when {
            stream.codec !in setOf("h264", "hevc", "vp8", "vp9", "av1") -> software("${stream.codec} has no hardware path")
            !stream.chroma420 -> software("not 4:2:0")
            stream.bits > 8 && device.apiLevel < 33 -> software("${stream.bits}-bit before Android 13")
            stream.bits > 8 && !hardwareP010 -> software("${stream.bits}-bit without P010 output")
            else -> hardware("advertised by the device")
        }
    }

    /** MediaCodec type for an FFmpeg codec name, for the codecs with a hardware path. */
    fun mimeFor(codec: String): String? = when (codec) {
        "h264" -> MediaFormat.MIMETYPE_VIDEO_AVC
        "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
        "vp9" -> MediaFormat.MIMETYPE_VIDEO_VP9
        "av1" -> MediaFormat.MIMETYPE_VIDEO_AV1
        else -> null
    }

    /** MediaCodec profile for FFmpeg's profile id, where the mapping is known. */
    fun profileFor(codec: String, ffProfile: Int?, bits: Int): Int? {
        if (codec == "av1") return if (bits > 8) CodecProfileLevel.AV1ProfileMain10 else CodecProfileLevel.AV1ProfileMain8
        val p = ffProfile ?: return null
        return when (codec) {
            "h264" -> when (p and 0xff) {   // constrained and intra flags dropped
                66 -> CodecProfileLevel.AVCProfileBaseline
                77 -> CodecProfileLevel.AVCProfileMain
                88 -> CodecProfileLevel.AVCProfileExtended
                100 -> CodecProfileLevel.AVCProfileHigh
                110 -> CodecProfileLevel.AVCProfileHigh10
                122 -> CodecProfileLevel.AVCProfileHigh422
                244 -> CodecProfileLevel.AVCProfileHigh444
                else -> null
            }
            "hevc" -> when (p) {
                1 -> CodecProfileLevel.HEVCProfileMain
                2 -> CodecProfileLevel.HEVCProfileMain10
                3 -> CodecProfileLevel.HEVCProfileMainStill
                else -> null
            }
            "vp9" -> when (p) {
                0 -> CodecProfileLevel.VP9Profile0
                1 -> CodecProfileLevel.VP9Profile1
                2 -> CodecProfileLevel.VP9Profile2
                3 -> CodecProfileLevel.VP9Profile3
                else -> null
            }
            else -> null
        }
    }

    /** MediaCodec level for FFmpeg's level (H.264 level_idc, HEVC general_level_idc), where known. */
    fun levelFor(codec: String, ffLevel: Int?): Int? {
        val l = ffLevel ?: return null
        return when (codec) {
            "h264" -> mapOf(
                10 to CodecProfileLevel.AVCLevel1, 9 to CodecProfileLevel.AVCLevel1b, 11 to CodecProfileLevel.AVCLevel11,
                12 to CodecProfileLevel.AVCLevel12, 13 to CodecProfileLevel.AVCLevel13, 20 to CodecProfileLevel.AVCLevel2,
                21 to CodecProfileLevel.AVCLevel21, 22 to CodecProfileLevel.AVCLevel22, 30 to CodecProfileLevel.AVCLevel3,
                31 to CodecProfileLevel.AVCLevel31, 32 to CodecProfileLevel.AVCLevel32, 40 to CodecProfileLevel.AVCLevel4,
                41 to CodecProfileLevel.AVCLevel41, 42 to CodecProfileLevel.AVCLevel42, 50 to CodecProfileLevel.AVCLevel5,
                51 to CodecProfileLevel.AVCLevel51, 52 to CodecProfileLevel.AVCLevel52, 60 to CodecProfileLevel.AVCLevel6,
                61 to CodecProfileLevel.AVCLevel61, 62 to CodecProfileLevel.AVCLevel62,
            )[l]
            "hevc" -> mapOf(   // main tier
                30 to CodecProfileLevel.HEVCMainTierLevel1, 60 to CodecProfileLevel.HEVCMainTierLevel2,
                63 to CodecProfileLevel.HEVCMainTierLevel21, 90 to CodecProfileLevel.HEVCMainTierLevel3,
                93 to CodecProfileLevel.HEVCMainTierLevel31, 120 to CodecProfileLevel.HEVCMainTierLevel4,
                123 to CodecProfileLevel.HEVCMainTierLevel41, 150 to CodecProfileLevel.HEVCMainTierLevel5,
                153 to CodecProfileLevel.HEVCMainTierLevel51, 156 to CodecProfileLevel.HEVCMainTierLevel52,
                180 to CodecProfileLevel.HEVCMainTierLevel6, 183 to CodecProfileLevel.HEVCMainTierLevel61,
                186 to CodecProfileLevel.HEVCMainTierLevel62,
            )[l]
            else -> null
        }
    }
}

/** One MediaCodec decoder for a stream, as the bench lists them. */
data class HardwareDecoderOption(
    val name: String,
    val isHardware: Boolean,
    val isVendor: Boolean,
    /** Whether it advertises the exact stream (type, size, profile, level). */
    val covers: Boolean,
    val p010: Boolean,
)

/** The device's side of the rule: which MediaCodec decoders advertise a probed stream. */
object DeviceDecoders {
    val device: DeviceFacts get() = DeviceFacts(Build.HARDWARE, Build.VERSION.SDK_INT)

    /** Every MediaCodec decoder for the stream's type, vendor hardware ones that cover it first. */
    fun optionsFor(video: ProbedStream): List<HardwareDecoderOption> {
        val mime = DecoderRule.mimeFor(video.codec) ?: return emptyList()
        val format = MediaFormat.createVideoFormat(mime, video.width, video.height).apply {
            DecoderRule.profileFor(video.codec, video.profileId, video.bits)?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
            DecoderRule.levelFor(video.codec, video.level)?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
        }
        return MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .asSequence()
            .filter { !it.isEncoder && !it.isAlias && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
            .map { ci ->
                val caps = ci.getCapabilitiesForType(mime)
                HardwareDecoderOption(
                    name = ci.name,
                    isHardware = ci.isHardwareAccelerated,
                    isVendor = ci.isVendor,
                    covers = runCatching { caps.isFormatSupported(format) }.getOrDefault(false),
                    p010 = Build.VERSION.SDK_INT >= 33 && CodecCapabilities.COLOR_FormatYUVP010 in caps.colorFormats,
                )
            }
            .sortedWith(compareByDescending<HardwareDecoderOption> { it.isHardware && it.isVendor && it.covers }
                .thenByDescending { it.isHardware }.thenByDescending { it.covers })
            .toList()
    }

    /** The rule's decision for a probed source on this device. */
    fun decide(source: SourceInfo, video: ProbedStream, options: List<HardwareDecoderOption> = optionsFor(video)): DecoderDecision {
        val hw = options.firstOrNull { it.isHardware && it.isVendor && it.covers }
        return DecoderRule.decide(StreamFacts.of(source, video), device, hw?.name, hw?.p010 == true)
    }
}
