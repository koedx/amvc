package app.softfog.amvc.convert

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.system.Os
import android.system.StructStat
import android.system.StructStatVfs
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** The file calls of `android.system.Os` that amvc uses, on real files (Robolectric has none of them). */
@Implements(Os::class)
class RealFileOs {
    companion object {
        private fun number(fd: FileDescriptor) =
            FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }.getInt(fd)

        private fun <T> open(fd: FileDescriptor, mode: String, block: (RandomAccessFile) -> T): T =
            RandomAccessFile("/proc/self/fd/${number(fd)}", mode).use(block)

        @JvmStatic @Implementation
        fun pread(fd: FileDescriptor, dst: ByteBuffer, at: Long): Int = open(fd, "r") { it.channel.read(dst, at).coerceAtLeast(0) }

        @JvmStatic @Implementation
        fun pwrite(fd: FileDescriptor, src: ByteBuffer, at: Long): Int = open(fd, "rw") { it.channel.write(src, at) }

        @JvmStatic @Implementation
        fun ftruncate(fd: FileDescriptor, size: Long) = open(fd, "rw") { it.setLength(size) }

        @JvmStatic @Implementation
        fun fdatasync(fd: FileDescriptor) = Unit

        @JvmStatic @Implementation
        fun fstat(fd: FileDescriptor): StructStat =
            open(fd, "r") { StructStat(0, 0, 0, 0, 0, 0, 0, it.length(), 0, 0, 0, 4096, (it.length() + 511) / 512) }

        /** 16 GiB free. */
        @JvmStatic @Implementation
        fun fstatvfs(fd: FileDescriptor) = StructStatVfs(4096, 4096, 1L shl 22, 1L shl 22, 1L shl 22, 0, 0, 0, 0, 0, 255)
    }
}

/** A picked folder: [root] as a documents provider. */
class FolderProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "test.folder"
        const val ROOT = "root"
        lateinit var root: File

        /** False: like Termux's provider, which can't rename. */
        var canRename = true
    }

    private val all = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE,
    )

    private fun file(id: String) = if (id == ROOT) root else File(root, id.removePrefix("$ROOT/"))

    private fun MatrixCursor.add(id: String) {
        val f = file(id)
        if (!f.exists()) throw FileNotFoundException(id)
        val flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or if (canRename) Document.FLAG_SUPPORTS_RENAME else 0
        val row = newRow()
        for (c in columnNames) row.add(c, when (c) {
            Document.COLUMN_DOCUMENT_ID -> id
            Document.COLUMN_DISPLAY_NAME -> f.name
            Document.COLUMN_SIZE -> f.length()
            Document.COLUMN_LAST_MODIFIED -> f.lastModified()
            Document.COLUMN_FLAGS -> flags
            Document.COLUMN_MIME_TYPE -> if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
            else -> null
        })
    }

    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(emptyArray())
    override fun queryDocument(id: String, projection: Array<out String>?): Cursor = MatrixCursor(projection ?: all).apply { add(id) }
    override fun queryChildDocuments(id: String, projection: Array<out String>?, order: String?): Cursor =
        MatrixCursor(projection ?: all).apply { file(id).listFiles()!!.forEach { add("$ROOT/${it.name}") } }

    override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode))

    override fun isChildDocument(parent: String, id: String) = id.startsWith(parent)

    override fun createDocument(parent: String, mime: String, name: String): String {
        check(File(root, name).createNewFile())
        return "$ROOT/$name"
    }

    override fun deleteDocument(id: String) = check(file(id).delete())

    override fun renameDocument(id: String, name: String): String {
        if (!canRename) throw UnsupportedOperationException("Rename not supported")
        check(!File(root, name).exists() && file(id).renameTo(File(root, name)))
        return "$ROOT/$name"
    }
}

/** Robolectric queries with the old call, which documents providers refuse; this passes it on in the new form. */
class FolderProviderAdapter : ContentProvider() {
    private val inner = FolderProvider()

    override fun attachInfo(context: Context?, info: ProviderInfo?) {
        super.attachInfo(context, info)
        inner.attachInfo(context, info)
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? =
        inner.query(uri, projection, Bundle(), null)

    override fun query(uri: Uri, projection: Array<out String>?, args: Bundle?, signal: CancellationSignal?): Cursor? =
        inner.query(uri, projection, args, signal)

    override fun call(method: String, arg: String?, extras: Bundle?) = inner.call(method, arg, extras)
    override fun openFile(uri: Uri, mode: String) = inner.openFile(uri, mode)
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

internal fun folderUri(): Uri = DocumentsContract.buildTreeDocumentUri(FolderProvider.AUTHORITY, FolderProvider.ROOT)
