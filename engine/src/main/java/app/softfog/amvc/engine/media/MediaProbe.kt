package app.softfog.amvc.engine.media

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns

/** Facts about a source's first video track. */
data class VideoTrackInfo(
    val displayName: String,
    val sizeBytes: Long?,
    val trackIndex: Int,
    val mime: String,
    /** Coded picture size as reported by the container. */
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val frameRate: Float?,
    val durationUs: Long,
    val bitrate: Int?,
    val profile: Int?,
    val level: Int?,
    val colorTransfer: Int?,
    /** MediaFormat.COLOR_STANDARD_* when the container says. */
    val colorStandard: Int? = null,
    /** MediaFormat.COLOR_RANGE_* when the container says. */
    val colorRange: Int? = null,
) {
    /** Size as displayed, with rotation applied. */
    val displayWidth: Int get() = if (rotationDegrees % 180 == 0) width else height
    val displayHeight: Int get() = if (rotationDegrees % 180 == 0) height else width

    /** HDR transfer (PQ or HLG), which the 8-bit path cannot show correctly without tone mapping. */
    val isHdr: Boolean
        get() = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || colorTransfer == MediaFormat.COLOR_TRANSFER_HLG

    val codecLabel: String get() = mime.substringAfter('/').uppercase()
}

/** One decoder the device offers for a track. */
data class DecoderInfo(
    val name: String,
    val isHardware: Boolean,
    val isVendor: Boolean,
    /** Whether the decoder claims it can handle this exact track (size, profile, level). */
    val supportsTrack: Boolean,
    val maxInstances: Int,
    /** Frame rates the device measured for this size, when the vendor publishes them. */
    val measuredFpsLow: Double?,
    val measuredFpsHigh: Double?,
) {
    val label: String
        get() = buildString {
            append(name)
            append(if (isHardware) " · hardware" else " · software")
            if (measuredFpsHigh != null) append(" · ~${measuredFpsLow!!.toInt()}–${measuredFpsHigh.toInt()} fps")
            if (!supportsTrack) append(" · may not support this file")
        }
}

object MediaProbe {

    fun openExtractor(context: Context, uri: Uri): MediaExtractor =
        MediaExtractor().apply { setDataSource(context, uri, null) }

    /** Probes the first video track. Throws if the file has none. */
    fun probe(context: Context, uri: Uri): VideoTrackInfo {
        var name = uri.lastPathSegment ?: "video"
        var size: Long? = null
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }

        val extractor = openExtractor(context, uri)
        try {
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                return VideoTrackInfo(
                    displayName = name,
                    sizeBytes = size,
                    trackIndex = i,
                    mime = mime,
                    width = f.getInteger(MediaFormat.KEY_WIDTH),
                    height = f.getInteger(MediaFormat.KEY_HEIGHT),
                    rotationDegrees = f.intOrNull(MediaFormat.KEY_ROTATION) ?: 0,
                    frameRate = f.numberOrNull(MediaFormat.KEY_FRAME_RATE)?.toFloat(),
                    durationUs = f.longOrNull(MediaFormat.KEY_DURATION) ?: 0L,
                    bitrate = f.intOrNull(MediaFormat.KEY_BIT_RATE),
                    profile = f.intOrNull(MediaFormat.KEY_PROFILE),
                    level = f.intOrNull(MediaFormat.KEY_LEVEL),
                    colorTransfer = f.intOrNull(MediaFormat.KEY_COLOR_TRANSFER),
                    colorStandard = f.intOrNull(MediaFormat.KEY_COLOR_STANDARD),
                    colorRange = f.intOrNull(MediaFormat.KEY_COLOR_RANGE),
                )
            }
            throw IllegalArgumentException("No video track in $name")
        } finally {
            extractor.release()
        }
    }

    /** Decoders for the track, hardware first. Aliases are skipped. */
    fun decodersFor(info: VideoTrackInfo): List<DecoderInfo> {
        val probeFormat = MediaFormat.createVideoFormat(info.mime, info.width, info.height).apply {
            info.profile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
            info.level?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
        }
        return MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .asSequence()
            .filter { !it.isEncoder && !it.isAlias && info.mime in it.supportedTypes.map(String::lowercase) }
            .map { ci -> describe(ci, info, probeFormat) }
            .sortedWith(compareByDescending<DecoderInfo> { it.isHardware }.thenByDescending { it.supportsTrack })
            .toList()
    }

    private fun describe(ci: MediaCodecInfo, info: VideoTrackInfo, format: MediaFormat): DecoderInfo {
        val caps = ci.getCapabilitiesForType(info.mime)
        val supported = runCatching { caps.isFormatSupported(format) }.getOrDefault(false)
        val measured = runCatching { caps.videoCapabilities?.getAchievableFrameRatesFor(info.width, info.height) }.getOrNull()
        return DecoderInfo(
            name = ci.name,
            isHardware = ci.isHardwareAccelerated,
            isVendor = ci.isVendor,
            supportsTrack = supported,
            maxInstances = caps.maxSupportedInstances,
            measuredFpsLow = measured?.lower,
            measuredFpsHigh = measured?.upper,
        )
    }

    private fun MediaFormat.intOrNull(key: String): Int? =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

    private fun MediaFormat.longOrNull(key: String): Long? =
        if (containsKey(key)) runCatching { getLong(key) }.getOrNull() else null

    /** Some containers store frame rate as an int, others as a float. */
    private fun MediaFormat.numberOrNull(key: String): Number? =
        if (containsKey(key)) runCatching<Number> { getInteger(key) }.recoverCatching { getFloat(key) }.getOrNull() else null
}
