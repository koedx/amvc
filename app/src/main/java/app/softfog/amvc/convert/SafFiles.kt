package app.softfog.amvc.convert

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** Storage Access Framework helpers for the output folder (a tree URI) and the source. */
object SafFiles {
    /** The picked folder itself, as a document. */
    fun folderDocUri(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** Display names in the output folder (not recursive). */
    fun names(resolver: ContentResolver, tree: Uri): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = mutableSetOf<String>()
        resolver.query(children, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) c.getString(0)?.let(out::add)
        }
        return out
    }

    /** The document [name] in the folder, or null. */
    fun find(resolver: ContentResolver, tree: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        return null
    }

    /** Creates an empty file in [folder] (a document); the provider may change the name if it is taken. */
    private fun create(resolver: ContentResolver, folder: Uri, name: String): Uri =
        DocumentsContract.createDocument(resolver, folder, "application/octet-stream", name)
            ?: error("could not create $name in the output folder")

    /**
     * Creates the file a conversion writes: `name.part`, renamed when it is finished. Where the
     * provider can't rename (Termux's can't), it is created under its final name at once, or the
     * first free one after it (spec/05-resume-state.md, Approach).
     */
    fun createOutput(resolver: ContentResolver, folder: Uri, name: String, taken: Set<String>): Uri {
        val part = create(resolver, folder, "$name.part")
        if (canRename(resolver, part)) return part
        DocumentsContract.deleteDocument(resolver, part)
        return create(resolver, folder, numbered(name, taken))
    }

    /** Whether the document's provider says it can be renamed; renaming throws where it can't. */
    fun canRename(resolver: ContentResolver, uri: Uri): Boolean =
        resolver.query(uri, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { c ->
            c.moveToFirst() && c.getInt(0) and Document.FLAG_SUPPORTS_RENAME != 0
        } ?: false

    /** "[AMV] ep.amv", then "[AMV] ep (1).amv", … : the first name not in [taken]. */
    fun numbered(name: String, taken: Set<String>): String {
        if (name !in taken) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var n = 1
        while (true) {
            val candidate = name.substring(0, dot) + " ($n)" + name.substring(dot)
            if (candidate !in taken) return candidate
            n++
        }
    }

    /** Size and last-modified time (ms) of a document, as its provider reports them. */
    fun sizeAndModified(resolver: ContentResolver, uri: Uri): Pair<Long, Long> {
        resolver.query(uri, arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
            if (c.moveToFirst()) return (if (c.isNull(0)) -1L else c.getLong(0)) to (if (c.isNull(1)) 0L else c.getLong(1))
        }
        return -1L to 0L
    }

    /** The default naming template's result, `[AMV] %(filename)s.amv` (06-batch-naming.md). */
    fun outputName(sourceName: String): String {
        val base = sourceName.substringBeforeLast('.', sourceName)
        val safe = base.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_")
        return "[AMV] $safe.amv"
    }
}
