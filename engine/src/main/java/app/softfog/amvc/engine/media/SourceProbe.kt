package app.softfog.amvc.engine.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.softfog.amvc.engine.geom.ColorMatrix
import app.softfog.amvc.engine.geom.ColorTransfer
import app.softfog.amvc.engine.jni.AmvcNative

/** One stream as FFmpeg's probe describes it (decode.h, amv_probe). Absent keys are null. */
data class ProbedStream(val index: Int, val values: Map<String, String>) {
    val type: String get() = values["type"] ?: "unknown"
    val isVideo: Boolean get() = type == "video"
    val isAudio: Boolean get() = type == "audio"
    val codec: String get() = values["codec"] ?: "unknown"
    val profile: String? get() = values["profile"]
    val profileId: Int? get() = values["profile_id"]?.toIntOrNull()
    val level: Int? get() = values["level"]?.toIntOrNull()
    val bitrate: Long? get() = values["bitrate"]?.toLongOrNull()?.takeIf { it > 0 }
    val durationUs: Long? get() = values["duration_us"]?.toLongOrNull()
    val language: String? get() = values["language"]
    val title: String? get() = values["title"]
    val disposition: Set<String> get() = values["disposition"]?.split(',')?.toSet() ?: emptySet()
    val isAttachedPicture: Boolean get() = "attached_pic" in disposition

    // Video
    val width: Int get() = values["width"]?.toIntOrNull() ?: 0
    val height: Int get() = values["height"]?.toIntOrNull() ?: 0
    val bits: Int get() = values["bits"]?.toIntOrNull() ?: 8
    /** 420, 422, 444, 411, 440, gray, rgb, pal, other or unknown. */
    val chroma: String get() = values["chroma"] ?: "unknown"
    val sar: Pair<Int, Int>
        get() = values["sar"]?.split(':')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }
            ?.let { it[0] to it[1] } ?: (1 to 1)
    /** Clockwise display rotation: 0, 90, 180 or 270. */
    val rotation: Int get() = values["rotation"]?.toIntOrNull() ?: 0
    /** progressive, tt, bb, tb, bt or unknown. */
    val fieldOrder: String get() = values["field_order"] ?: "unknown"
    val interlaced: Boolean get() = fieldOrder in setOf("tt", "bb", "tb", "bt")
    val topFieldFirst: Boolean get() = fieldOrder == "tt" || fieldOrder == "tb"
    val fps: Double?
        get() = (values["fps"] ?: values["r_fps"])?.split('/')?.mapNotNull(String::toDoubleOrNull)
            ?.takeIf { it.size == 2 && it[1] > 0 && it[0] > 0 }?.let { it[0] / it[1] }
    val fullRange: Boolean? get() = when (values["color_range"]) { "pc" -> true; "tv" -> false; else -> null }
    /** The matrix the stream states, or null (then H.273 practice by picture height). */
    val matrix: ColorMatrix?
        get() = when (values["color_space"]) {
            "bt709" -> ColorMatrix.BT709
            "bt2020nc", "bt2020c" -> ColorMatrix.BT2020
            "bt470bg", "smpte170m", "smpte240m", "fcc" -> ColorMatrix.BT601
            else -> null
        }
    val transfer: ColorTransfer
        get() = when (values["color_trc"]) { "smpte2084" -> ColorTransfer.PQ; "arib-std-b67" -> ColorTransfer.HLG; else -> ColorTransfer.SDR }
    val hdrPeakNits: Double? get() = values["hdr_peak"]?.toDoubleOrNull()?.takeIf { it > 0 }
    val doviProfile: Int? get() = values["dovi_profile"]?.toIntOrNull()
    val doviCompat: Int? get() = values["dovi_compat"]?.toIntOrNull()

    // Audio
    val channels: Int get() = values["channels"]?.toIntOrNull() ?: 0
    val layout: String? get() = values["layout"]
    val sampleRate: Int get() = values["sample_rate"]?.toIntOrNull() ?: 0

    /** Why amvc cannot convert this video stream, or null. */
    val unsupportedReason: String?
        get() = when {
            !isVideo -> null
            chroma == "rgb" || chroma == "pal" -> "RGB and palette video is not converted"
            chroma == "other" -> "pixel format ${values["pix_fmt"]} is not converted"
            doviProfile == 5 -> "Dolby Vision profile 5 has no HDR10 or SDR base layer"
            else -> null
        }

    /** One line for logs and reports. */
    val summary: String
        get() = buildString {
            append(codec)
            profile?.let { append(" $it") }
            if (isVideo) {
                append(" ${width}x$height")
                if (sar != 1 to 1) append(" SAR ${sar.first}:${sar.second}")
                if (rotation != 0) append(" rot $rotation")
                append(" · ${bits}-bit")
                if (chroma != "420") append(" $chroma")
                fps?.let { append(" · %.3f fps".format(it)) }
                if (interlaced) append(" · interlaced $fieldOrder")
                if (transfer != ColorTransfer.SDR) append(" · ${transfer.name}")
                doviProfile?.let { append(" · Dolby Vision $it") }
            } else if (isAudio) {
                append(" · ${layout ?: "$channels ch"} · $sampleRate Hz")
            }
            bitrate?.let { append(" · ${it / 1000} kb/s") }
            language?.let { append(" · $it") }
        }
}

/** A source file as FFmpeg's probe describes it. */
data class SourceInfo(
    val displayName: String,
    val sizeBytes: Long?,
    val format: String,
    val durationUs: Long,
    val bitrate: Long?,
    val streams: List<ProbedStream>,
) {
    /** The first video stream that is not cover art. */
    val video: ProbedStream? get() = streams.firstOrNull { it.isVideo && !it.isAttachedPicture }
    val audio: List<ProbedStream> get() = streams.filter { it.isAudio }

    /**
     * The video bitrate: the stream's own, else estimated from the file size and duration
     * minus the audio streams' stated bitrates.
     */
    val videoBitrate: Long?
        get() {
            video?.bitrate?.let { return it }
            val size = sizeBytes ?: return null
            if (durationUs <= 0) return null
            val total = size * 8 * 1_000_000 / durationUs
            return (total - audio.sumOf { it.bitrate ?: 0 }).takeIf { it > 0 }
        }
}

object SourceProbe {
    /** Probes [uri] with FFmpeg (native). Throws IllegalStateException when FFmpeg cannot read it. */
    fun probe(context: Context, uri: Uri): SourceInfo {
        var name = uri.lastPathSegment ?: "video"
        var size: Long? = null
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        val text = context.contentResolver.openFileDescriptor(uri, "r")!!.use { AmvcNative.probe(it.fd) }
        return parse(text, name, size)
    }

    /** Parses the probe's key=value lines. */
    fun parse(text: String, displayName: String, sizeBytes: Long? = null): SourceInfo {
        val top = HashMap<String, String>()
        val perStream = sortedMapOf<Int, HashMap<String, String>>()
        val streamKey = Regex("""s(\d+)\.(.+)""")
        for (line in text.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq)
            val value = line.substring(eq + 1)
            val m = streamKey.matchEntire(key)
            if (m != null) perStream.getOrPut(m.groupValues[1].toInt()) { HashMap() }[m.groupValues[2]] = value
            else top[key] = value
        }
        return SourceInfo(
            displayName = displayName,
            sizeBytes = sizeBytes ?: top["size"]?.toLongOrNull(),
            format = top["format"] ?: "unknown",
            durationUs = top["duration_us"]?.toLongOrNull() ?: 0L,
            bitrate = top["bitrate"]?.toLongOrNull(),
            streams = perStream.map { (i, v) -> ProbedStream(i, v) },
        )
    }
}
