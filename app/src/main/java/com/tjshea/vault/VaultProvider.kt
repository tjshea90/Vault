package com.tjshea.vault

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import com.tjshea.vault.core.ContentReader
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.Vault
import com.tjshea.vault.core.isInside
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lets other apps reach the vault like a storage place, only while it is unlocked:
 *  - Vault opens a movie or a document in a player or viewer through this (seekable, unscrambled on the fly,
 *    nothing is ever written out unscrambled);
 *  - the system file picker and the Files app show a "Vault" place while it is unlocked, so files can be
 *    saved into it or opened from it in any app. When locked it disappears.
 * Document ids are "d:" + the path inside the vault.
 */
class VaultProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "com.tjshea.vault.documents"
        private const val ROOT = "vault"
        private const val PREFIX = "d:"
        /** Players and viewers reading right now; the app does not lock while they read. */
        val openReads = AtomicInteger()
        /** Saves from other apps, one at a time, on their own thread. */
        private val saves = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vault-saves") }

        private val ROOT_COLS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_MIME_TYPES,
        )
        private val DOC_COLS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )

        fun idOf(path: String) = PREFIX + path
        fun uriOf(path: String): Uri = DocumentsContract.buildDocumentUri(AUTHORITY, idOf(path))

        fun notifyRoots(c: Context) {
            c.contentResolver.notifyChange(DocumentsContract.buildRootsUri(AUTHORITY), null)
        }

        fun notifyChanged(c: Context) {
            // Every open folder listing re-reads; listings are cheap (all in memory).
            c.contentResolver.notifyChange(DocumentsContract.buildDocumentUri(AUTHORITY, PREFIX), null, true)
            c.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTHORITY, PREFIX), null, true)
        }

        private val proxyThread by lazy { HandlerThread("vault-proxy").apply { start() } }
        val proxyHandler: Handler by lazy { Handler(proxyThread.looper) }
    }

    override fun onCreate(): Boolean = true

    private fun vault(): Vault = VaultApp.app.vault ?: throw FileNotFoundException("Vault is locked")

    private fun pathOf(id: String): String {
        if (!id.startsWith(PREFIX)) throw FileNotFoundException(id)
        return id.substring(PREFIX.length)
    }

    private fun entryOf(v: Vault, id: String): Entry? {
        val p = pathOf(id)
        if (p.isEmpty()) return null
        return v.entry(p) ?: throw FileNotFoundException("Not in the vault")
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: ROOT_COLS)
        val v = VaultApp.app.vault
        if (v != null) {
            val ctx = context!!
            val free = v.store.freeSpace()
            c.newRow().apply {
                add(Root.COLUMN_ROOT_ID, ROOT)
                add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_SEARCH or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
                add(Root.COLUMN_TITLE, ctx.getString(R.string.app_name))
                add(Root.COLUMN_SUMMARY, "${v.count()} items")
                add(Root.COLUMN_DOCUMENT_ID, PREFIX)
                add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                if (free >= 0) add(Root.COLUMN_AVAILABLE_BYTES, free)
                add(Root.COLUMN_MIME_TYPES, "*/*")
            }
        }
        c.setNotificationUri(context!!.contentResolver, DocumentsContract.buildRootsUri(AUTHORITY))
        return c
    }

    private fun addRow(c: MatrixCursor, id: String, e: Entry?) {
        val row = c.newRow()
        if (e == null) {
            row.add(Document.COLUMN_DOCUMENT_ID, id)
            row.add(Document.COLUMN_DISPLAY_NAME, context!!.getString(R.string.app_name))
            row.add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            row.add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE)
            return
        }
        row.add(Document.COLUMN_DOCUMENT_ID, idOf(e.path))
        row.add(Document.COLUMN_DISPLAY_NAME, e.name)
        row.add(Document.COLUMN_LAST_MODIFIED, e.modified)
        if (e.isDir) {
            row.add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            row.add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME)
        } else {
            row.add(Document.COLUMN_MIME_TYPE, Files.mime(e.name))
            row.add(Document.COLUMN_SIZE, e.size)
            var f = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
            if (Thumbs.canHave(e)) f = f or Document.FLAG_SUPPORTS_THUMBNAIL
            row.add(Document.COLUMN_FLAGS, f)
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val v = vault()
        val c = MatrixCursor(projection ?: DOC_COLS)
        addRow(c, documentId, entryOf(v, documentId))
        return c
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val v = vault()
        val dir = pathOf(parentDocumentId)
        val c = MatrixCursor(projection ?: DOC_COLS)
        for (e in Files.sorted(v.children(dir), Settings.SORT_NAME)) addRow(c, idOf(e.path), e)
        c.setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
        return c
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor {
        val v = vault()
        val c = MatrixCursor(projection ?: DOC_COLS)
        for (e in v.search(query, 300)) addRow(c, idOf(e.path), e)
        return c
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        runCatching { isInside(pathOf(documentId), pathOf(parentDocumentId)) }.getOrDefault(false)

    override fun getDocumentType(documentId: String): String {
        val e = entryOf(vault(), documentId) ?: return Document.MIME_TYPE_DIR
        return if (e.isDir) Document.MIME_TYPE_DIR else Files.mime(e.name)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val v = vault()
        val e = entryOf(v, documentId) ?: throw FileNotFoundException("A folder")
        if (e.isDir) throw FileNotFoundException("A folder")
        val sm = context!!.getSystemService(StorageManager::class.java)
        // Only a whole new copy ("w", "wt") is taken. "rw" and "a" would need the old bytes in place, and treating them as
        // a full replace would cut the file down to whatever the other app happens to write.
        if (mode == "w" || mode == "wt") return openForWrite(v, e)
        if (mode != "r") throw FileNotFoundException("Vault takes only whole saves (mode $mode)")
        // Android serves the file through a small FUSE mount that it sometimes fails to bring back up ("mount point is
        // unavailable"): a few tries, each with a fresh reader, before giving up.
        var last: Throwable? = null
        for (attempt in 0 until 4) {
            if (attempt > 0) Thread.sleep(150L * attempt)
            val reader = v.reader(e)
            openReads.incrementAndGet()
            try {
                return sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, ReadCallback(v, reader), proxyHandler)
            } catch (t: Throwable) {
                last = t
                openReads.decrementAndGet()
                runCatching { reader.close() }
                android.util.Log.w("Vault", "proxy open failed (try ${attempt + 1})", t)
            }
        }
        throw FileNotFoundException("Could not open ${e.name}: ${last?.message}")
    }

    /** Serves an open file to another app; once the vault locks, it reads nothing more. */
    private class ReadCallback(private val v: Vault, private val r: ContentReader) : ProxyFileDescriptorCallback() {
        private var released = false
        override fun onGetSize(): Long = r.size
        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (VaultApp.app.vault !== v) { android.util.Log.w("Vault", "read refused: the vault is locked or was reopened"); throw ErrnoException("read", OsConstants.EACCES) }
            if (offset >= r.size) return 0
            try {
                var done = 0
                while (done < size) {
                    val n = r.read(offset + done, data, done, size - done)
                    if (n <= 0) break
                    done += n
                }
                // A stored file shorter than it should be is an error, never a quiet end: a copy made from it would be cut.
                if (done < size && offset + done < r.size) throw java.io.IOException("short read")
                return done
            } catch (t: Throwable) {
                android.util.Log.w("Vault", "read failed at $offset+$size", t)
                throw ErrnoException("read", OsConstants.EIO)
            }
        }
        override fun onRelease() {
            if (released) return
            released = true
            runCatching { r.close() }
            openReads.decrementAndGet()
        }
    }

    /** Another app saving into the vault: what it writes is stored scrambled, then replaces the old copy. */
    private fun openForWrite(v: Vault, e: Entry): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val readSide = pipe[0]
        // Its own thread: never queued behind (or waiting on) a job of Vault's own.
        saves.execute {
            try {
                SaveInput(readSide, e.size).use { input ->
                    v.overwrite(e.path, input, -1, System.currentTimeMillis())
                }
            } catch (t: Throwable) {
                runCatching { readSide.closeWithError(t.message ?: "Could not save into the vault") }
            }
        }
        return pipe[1]
    }

    /**
     * What another app writes. At its end it checks that the writer closed cleanly (an app that crashed or gave up
     * mid-save is an error, so the old copy stays), and an empty save never replaces a file that had content.
     */
    private class SaveInput(private val pfd: ParcelFileDescriptor, private val oldSize: Long) : java.io.InputStream() {
        private val inner = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        private var total = 0L
        private fun end(): Int {
            pfd.checkError()
            if (total == 0L && oldSize > 0) throw java.io.IOException("Nothing was written; the file was kept as it was")
            return -1
        }
        override fun read(): Int { val b = inner.read(); if (b < 0) return end(); total++; return b }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n < 0) return end()
            total += n
            return n
        }
        override fun close() = inner.close()
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val v = vault()
        val dir = pathOf(parentDocumentId)
        if (!v.isDir(dir)) throw FileNotFoundException("That folder is gone")
        if (mimeType == Document.MIME_TYPE_DIR) return idOf(v.mkdir(dir, displayName).path)
        var name = displayName
        if (Files.ext(name).isEmpty()) {
            android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.let { name = "$name.$it" }
        }
        val made = v.importStream(dir, name, java.io.ByteArrayInputStream(ByteArray(0)), 0, System.currentTimeMillis())
        return idOf(made.path)
    }

    override fun deleteDocument(documentId: String) {
        val v = vault()
        val p = pathOf(documentId)
        if (p.isEmpty()) throw UnsupportedOperationException("The vault itself cannot be deleted")
        v.delete(listOf(p))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val v = vault()
        val p = pathOf(documentId)
        if (p.isEmpty()) throw UnsupportedOperationException()
        return idOf(v.rename(p, displayName))
    }

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor {
        val v = vault()
        val e = entryOf(v, documentId) ?: throw FileNotFoundException()
        val jpg = Thumbs.jpeg(v, e) ?: throw FileNotFoundException("No picture")
        // Handed over through a pipe: the picture is never written anywhere unsealed.
        val pipe = ParcelFileDescriptor.createPipe()
        Thread({
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(jpg) } }
        }, "vault-thumb").start()
        return AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }
}
