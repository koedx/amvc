package app.softfog.amvc.engine.jni

import java.nio.ByteBuffer

/** Entry points into libamvc.so (engine/src/main/cpp). Loading the library happens on first use. */
object AmvcNative {
    init {
        System.loadLibrary("amvc")
    }

    /** Raw build information, one item per line; see [NativeBuildInfo.parse] for the layout. */
    external fun buildInfo(): String

    // AMV encoders (engine/src/main/cpp/amv_encoders.h). Use the wrappers in
    // app.softfog.amvc.engine.amv; handles are native pointers. Failures throw
    // IllegalStateException (FFmpeg errors) or IllegalArgumentException (bad buffers).
    external fun videoOpen(width: Int, height: Int, fps: Int): Long
    external fun videoPlane(handle: Long, plane: Int, rows: Int): ByteBuffer
    external fun videoStride(handle: Long, plane: Int): Int
    external fun videoMaxPacket(handle: Long): Int
    external fun videoEncode(handle: Long, out: ByteBuffer): Int
    external fun videoClose(handle: Long)

    external fun audioOpen(samplesPerBlock: Int): Long
    external fun audioBlockBytes(handle: Long): Int
    external fun audioEncode(handle: Long, pcm: ByteBuffer, count: Int, out: ByteBuffer): Int
    external fun audioClose(handle: Long)

    // Storage (engine/src/main/cpp/storage.h). Use app.softfog.amvc.engine.storage.Reservation.
    /** fallocate(fd, KEEP_SIZE, offset, length): 0 or the errno. */
    external fun storageReserve(fd: Int, offset: Long, length: Long): Int

    // Downscale (engine/src/main/cpp/scale.h). Use app.softfog.amvc.engine.scale.NativeScaler.
    external fun scalerOpen(ints: IntArray, doubles: DoubleArray, neon: Boolean): Long
    external fun scalerScale(
        handle: Long, y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, cStride: Int,
        cropLeft: Int, cropTop: Int, field: Int, outY: ByteBuffer, outU: ByteBuffer, outV: ByteBuffer, outStrides: IntArray,
    )
    external fun scalerClose(handle: Long)
    external fun scalerHasNeon(): Boolean
    /** Address of [b] minus address of [a]; both direct buffers. */
    external fun bufferDistance(a: ByteBuffer, b: ByteBuffer): Long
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
