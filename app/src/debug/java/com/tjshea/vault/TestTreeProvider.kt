package com.tjshea.vault

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/**
 * Debug builds only. A plain folder (files/testtree) served the way the tablet's storage serves the vault
 * folder (ids "t:root/a/b", unique names on a clash like Android's own storage), so the on-device tests can
 * run SafBlobStore for real without a person picking a folder.
 */
class TestTreeProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "com.tjshea.vault.testtree"
        const val ROOT_ID = "t:root"
        private val DOC_COLS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        fun base(c: android.content.Context) = File(c.filesDir, "testtree")
    }

    override fun onCreate(): Boolean = true

    private fun base() = base(context!!).apply { mkdirs() }

    private fun fileOf(id: String): File {
        if (id == ROOT_ID) return base()
        if (!id.startsWith("$ROOT_ID/")) throw FileNotFoundException(id)
        return File(base(), id.removePrefix("$ROOT_ID/"))
    }

    private fun idOf(f: File): String {
        val rel = f.relativeTo(base()).path
        return if (rel.isEmpty()) ROOT_ID else "$ROOT_ID/$rel"
    }

    private fun row(c: MatrixCursor, f: File) {
        val dir = f.isDirectory
        c.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, idOf(f))
            .add(Document.COLUMN_DISPLAY_NAME, f.name)
            .add(Document.COLUMN_SIZE, if (dir) 0L else f.length())
            .add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
            .add(Document.COLUMN_MIME_TYPE, if (dir) Document.MIME_TYPE_DIR else "application/octet-stream")
            .add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE or (if (dir) Document.FLAG_DIR_SUPPORTS_CREATE else 0))
    }

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS)).apply {
        newRow().add(Root.COLUMN_ROOT_ID, "t").add(Root.COLUMN_DOCUMENT_ID, ROOT_ID).add(Root.COLUMN_TITLE, "Test").add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE)
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val f = fileOf(documentId)
        if (!f.exists()) throw FileNotFoundException(documentId)
        return MatrixCursor(DOC_COLS).also { row(it, f) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(DOC_COLS).also { c -> fileOf(parentDocumentId).listFiles()?.sortedBy { it.name }?.forEach { row(c, it) } }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(fileOf(documentId), ParcelFileDescriptor.parseMode(mode))

    /** Like Android's own storage: a name already taken becomes "name (1)". */
    private fun unique(dir: File, name: String): File {
        var f = File(dir, name)
        var n = 1
        while (f.exists()) f = File(dir, "$name (${n++})")
        return f
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val f = unique(fileOf(parentDocumentId), displayName)
        if (mimeType == Document.MIME_TYPE_DIR) f.mkdir() else f.createNewFile()
        return idOf(f)
    }

    override fun deleteDocument(documentId: String) {
        if (!fileOf(documentId).deleteRecursively()) throw FileNotFoundException(documentId)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val f = fileOf(documentId)
        val to = unique(f.parentFile!!, displayName)
        if (!f.renameTo(to)) throw IllegalStateException("rename failed")
        return idOf(to)
    }

    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String): String {
        val f = fileOf(sourceDocumentId)
        val to = unique(fileOf(targetParentDocumentId), f.name)
        if (!f.renameTo(to)) throw IllegalStateException("move failed")
        return idOf(to)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        documentId == parentDocumentId || documentId.startsWith("$parentDocumentId/")
}
