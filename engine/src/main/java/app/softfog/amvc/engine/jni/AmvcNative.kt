package app.softfog.amvc.engine.jni

/** Entry points into libamvc.so (engine/src/main/cpp). Loading the library happens on first use. */
object AmvcNative {
    init {
        System.loadLibrary("amvc")
    }

    /** Raw build information, one item per line; see [NativeBuildInfo.parse] for the layout. */
    external fun buildInfo(): String
}

/** What libamvc.so was built from, as reported by the library itself. */
data class NativeBuildInfo(
    val ffmpegVersion: String,
    val dav1dVersion: String,
    val license: String,
    val decoders: Int,
    val encoders: Int,
    val demuxers: Int,
    val configuration: String,
) {
    /** One line for the HUD, e.g. "FFmpeg 9.1 · dav1d 1.5.5 · 50 decoders". */
    val summary: String get() = "FFmpeg $ffmpegVersion · dav1d $dav1dVersion · $decoders decoders"

    companion object {
        /** Reads the library's build information, or the failure (e.g. the .so did not load). */
        fun load(): Result<NativeBuildInfo> = runCatching { parse(AmvcNative.buildInfo()) }

        /**
         * Layout written by amvc_jni.c: FFmpeg version, dav1d version, license, decoder count,
         * encoder count, demuxer count, swresample version, configure line.
         */
        fun parse(raw: String): NativeBuildInfo {
            val lines = raw.split('\n')
            require(lines.size >= 8) { "Unexpected build info: $raw" }
            return NativeBuildInfo(
                ffmpegVersion = lines[0],
                dav1dVersion = lines[1],
                license = lines[2],
                decoders = lines[3].toInt(),
                encoders = lines[4].toInt(),
                demuxers = lines[5].toInt(),
                configuration = lines.drop(7).joinToString("\n"),
            )
        }
    }
}
