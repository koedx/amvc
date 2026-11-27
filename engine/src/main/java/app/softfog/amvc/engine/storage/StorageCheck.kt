package app.softfog.amvc.engine.storage

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * One-off check of what [Reservation] does on a volume (UNVERIFIED in spec/status.md):
 * whether keep-size fallocate works, and whether truncating releases the reservation, both
 * below the end (resume) and at the end (finish). Runs on an empty file the caller created;
 * writes [DATA_BYTES] of data and reserves [RESERVE_BYTES]. The caller deletes the file.
 */
object StorageCheck {
    const val RESERVE_BYTES = 64L shl 20
    const val DATA_BYTES = 2L shl 20

    /** Free space needed before starting: the reservation, the data and a margin. */
    const val NEEDED_BYTES = RESERVE_BYTES + DATA_BYTES + (64L shl 20)

    /** Runs the check and returns report lines. */
    fun run(pfd: ParcelFileDescriptor, label: String): List<String> {
        val fd = pfd.fileDescriptor
        val lines = mutableListOf("Storage check: $label")
        fun mib(bytes: Long) = "%.1f MiB".format(bytes / 1048576.0)
        fun state(step: String) {
            val st = Os.fstat(fd)
            lines += "$step: size ${mib(st.st_size)}, on disk ${mib(st.st_blocks * 512)}, " +
                "volume free ${mib(Reservation.freeBytes(fd))}"
        }

        val free = Reservation.freeBytes(fd)
        if (free < NEEDED_BYTES) {
            lines += "Not run: ${mib(free)} free, ${mib(NEEDED_BYTES)} needed"
            return lines
        }
        state("Empty file")

        // Output data as the muxer would write it, forced to disk.
        FileOutputStream(fd).channel.let { ch ->
            val chunk = ByteBuffer.allocate(256 * 1024)
            var pos = 0L
            while (pos < DATA_BYTES) {
                chunk.clear()
                while (chunk.hasRemaining()) pos += ch.write(chunk, pos)
            }
            ch.force(false)
        }
        state("Wrote ${mib(DATA_BYTES)}")

        val result = Reservation.reserve(pfd.fd, DATA_BYTES, RESERVE_BYTES)
        lines += "Reserve ${mib(RESERVE_BYTES)} keep-size: ${describe(result)}"
        state("After reserve")
        if (result != ReserveResult.Reserved) {
            lines += "Result: reservation unavailable here; only free-space checks guard this volume"
            return lines
        }
        val reservedOnDisk = Os.fstat(fd).st_blocks * 512

        Reservation.truncate(fd, DATA_BYTES / 2)
        state("Truncate below the end (resume)")
        val afterResume = Os.fstat(fd).st_blocks * 512

        Reservation.reserve(pfd.fd, DATA_BYTES / 2, RESERVE_BYTES)
        state("Reserve again")
        Reservation.truncate(fd, DATA_BYTES / 2)
        state("Truncate at the end (finish)")
        val afterFinish = Os.fstat(fd).st_blocks * 512

        val slack = 1L shl 20 // filesystem rounding and metadata blocks
        lines += "Result: reserve ${yes(reservedOnDisk >= DATA_BYTES + RESERVE_BYTES - slack)}, " +
            "release on resume truncate ${yes(afterResume <= DATA_BYTES / 2 + slack)}, " +
            "release on finish truncate ${yes(afterFinish <= DATA_BYTES / 2 + slack)}"
        return lines
    }

    private fun describe(r: ReserveResult) = when (r) {
        ReserveResult.Reserved -> "reserved"
        ReserveResult.NoSpace -> "no space (ENOSPC)"
        is ReserveResult.Unsupported -> "unsupported (${Reservation.errnoName(r.errno)})"
        is ReserveResult.Failed -> "failed (${Reservation.errnoName(r.errno)})"
    }

    private fun yes(ok: Boolean) = if (ok) "yes" else "NO"
}
