package app.softfog.amvc.engine.storage

import android.system.Os
import android.system.OsConstants
import app.softfog.amvc.engine.jni.AmvcNative
import java.io.FileDescriptor

/** Outcome of reserving space for an output file. */
sealed interface ReserveResult {
    /** The blocks are allocated; the file's size is unchanged. */
    data object Reserved : ReserveResult

    /** The volume does not have that much free space. */
    data object NoSpace : ReserveResult

    /** The filesystem cannot reserve without growing the file; only free-space checks guard. */
    data class Unsupported(val errno: Int) : ReserveResult

    data class Failed(val errno: Int) : ReserveResult
}

/**
 * Disk reservation for `.part` files (spec/05-resume-state.md, Storage): blocks are reserved
 * past the end of the file without changing its size, so checkpoints and truncation are
 * unaffected, and a full disk shows up when the file is opened instead of hours in.
 * Truncating the file (resume, finish) releases the reservation past the new end.
 */
object Reservation {
    /** Reserves [length] bytes from [offset] (usually the current size) on the open file [fd]. */
    fun reserve(fd: Int, offset: Long, length: Long): ReserveResult =
        when (val errno = AmvcNative.storageReserve(fd, offset, length)) {
            0 -> ReserveResult.Reserved
            OsConstants.ENOSPC -> ReserveResult.NoSpace
            OsConstants.EOPNOTSUPP, OsConstants.ENOSYS -> ReserveResult.Unsupported(errno)
            else -> ReserveResult.Failed(errno)
        }

    /**
     * Sets the file's size to [size] with ftruncate, which also frees reserved blocks past it.
     * (Java's FileChannel.truncate does nothing when the size does not shrink.)
     */
    fun truncate(fd: FileDescriptor, size: Long) {
        Os.ftruncate(fd, size)
    }

    /** Bytes the file occupies on disk, reserved blocks included (st_blocks x 512). */
    fun allocatedBytes(fd: FileDescriptor): Long = Os.fstat(fd).st_blocks * 512

    /** Free bytes on the file's volume for an ordinary app. */
    fun freeBytes(fd: FileDescriptor): Long = Os.fstatvfs(fd).let { it.f_bavail * it.f_frsize }

    /** The errno's symbolic name, e.g. "EOPNOTSUPP". */
    fun errnoName(errno: Int): String = OsConstants.errnoName(errno) ?: "errno $errno"
}
